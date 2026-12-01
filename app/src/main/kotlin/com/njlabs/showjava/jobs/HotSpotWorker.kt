package com.njlabs.showjava.jobs

import android.app.ActivityManager
import android.content.Context
import android.content.res.AssetManager
import android.os.Build
import android.util.Log
import com.njlabs.showjava.decompiler.DecompilerRequest
import com.njlabs.showjava.decompiler.DecompilerWorkerRequest
import com.njlabs.showjava.decompiler.InvalidDeobfuscationMappingException
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

internal enum class DecompileBackend { AUTO, ART, HOTSPOT }

internal class HotSpotWorker private constructor(
    private val context: Context,
    private val nativeDirectory: File,
) {
    private val launcher = nativeDirectory.resolve(LAUNCHER)

    @Volatile
    var heap: WorkerMemory? = null
        private set

    private fun isAvailable(): Boolean {
        if (Build.VERSION.SDK_INT < 31 || !android.os.Process.is64Bit() ||
            "arm64-v8a" !in Build.SUPPORTED_64_BIT_ABIS || !launcher.canExecute()
        ) return false

        val manager = context.getSystemService(ActivityManager::class.java) ?: return false
        val memory = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(memory)
        return !memory.lowMemory && memory.availMem - memory.threshold >= MINIMUM_AVAILABLE_BYTES
    }

    class StartFailure(cause: Exception) : IOException("Could not start HotSpot worker", cause)

    fun decompile(engine: JobEngine, request: DecompilerRequest, sampleHeap: Boolean): Int {
        var ready = false
        var home: Path? = null
        var child: Process? = null
        try {
            val runtime = Files.createTempDirectory(request.workDirectory.toPath(), "hotspot-")
            home = runtime
            copyAssets("hotspot", runtime)
            val jar = runtime.resolve("worker.jar")
            if (!Files.isRegularFile(jar) || !Files.isRegularFile(runtime.resolve("lib/modules"))) {
                throw IOException("Incomplete HotSpot runtime")
            }
            linkLibraries(runtime)
            val work = Files.createDirectory(runtime.resolve("engine"))
            val arguments = DecompilerWorkerRequest(
                engine.name,
                Build.VERSION.SDK_INT,
                request.copy(workDirectory = work.toFile()),
            ).encode()
            Files.write(runtime.resolve("request.txt"), arguments, Charsets.UTF_8)
            if (sampleHeap) Files.createFile(runtime.resolve("sample-heap"))

            val builder = ProcessBuilder(
                launcher.absolutePath,
                android.os.Process.myPid().toString(),
                nativeDirectory.absolutePath,
                runtime.toString(),
                jar.toString(),
            ).directory(runtime.toFile()).redirectErrorStream(true)
            builder.environment().apply {
                put("JAVA_HOME", runtime.toString())
                put("HOME", runtime.toString())
                put("TMPDIR", runtime.toString())
                put("LD_LIBRARY_PATH", nativeDirectory.absolutePath)
                remove("JAVA_TOOL_OPTIONS")
                remove("_JAVA_OPTIONS")
                remove("JDK_JAVA_OPTIONS")
            }
            val process = builder.start()
            child = process
            process.outputStream.close()
            var count: Int? = null
            process.inputStream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    if (line.startsWith("CHILD_STARTED pid=")) {
                        line.substringAfter("pid=").substringBefore(' ').toIntOrNull()?.let { pid ->
                            Log.i(TAG, "HotSpot worker PID: $pid")
                        }
                    }
                    if (!line.startsWith("SHOWJAVA ")) continue
                    val fields = line.split(' ', limit = 5)
                    when (fields.getOrNull(1)) {
                        "READY" -> {
                            if (ready || fields.size != 2) throw IOException("Invalid HotSpot startup marker")
                            ready = true
                            Log.i(TAG, "HotSpot worker ready")
                        }
                        "PROGRESS" -> if (ready) {
                            val done = fields.getOrNull(2)?.toIntOrNull()
                            val total = fields.getOrNull(3)?.toIntOrNull()
                            if (done != null && total != null && total > 0 && done in 0..total) {
                                request.onClassProgress?.invoke(done, total)
                            }
                        }
                        "HEAP" -> if (ready && sampleHeap) {
                            val used = fields.getOrNull(2)?.toLongOrNull()
                            val limit = fields.getOrNull(3)?.toLongOrNull()
                            if (used != null && limit != null && limit > 0 && used in 0..limit) {
                                heap = WorkerMemory(used, limit)
                            }
                        }
                        "SUCCESS" -> {
                            if (!ready || count != null) throw IOException("Invalid HotSpot result marker")
                            count = fields.getOrNull(2)?.toIntOrNull()?.takeIf { it > 0 }
                                ?: throw IOException("Invalid HotSpot file count")
                        }
                        "INVALID_MAPPING" -> if (ready) throw InvalidDeobfuscationMappingException()
                        "OOM" -> throw OutOfMemoryError("HotSpot worker exceeded its heap")
                    }
                }
            }
            val status = process.waitFor()
            if (status != 0 || count == null) {
                Log.w(TAG, "HotSpot worker exited with status $status, ready=$ready")
                throw IOException("HotSpot worker exited without a successful result")
            }
            return checkNotNull(count)
        } catch (failure: IOException) {
            if (!ready) throw StartFailure(failure)
            throw failure
        } catch (failure: SecurityException) {
            if (!ready) throw StartFailure(failure)
            throw failure
        } finally {
            if (child?.isAlive == true) {
                child.destroyForcibly()
                if (!child.waitFor(5, TimeUnit.SECONDS)) {
                    // The service's parent-death signal also covers a child in kernel I/O.
                    android.os.Process.killProcess(android.os.Process.myPid())
                }
            }
            home?.toFile()?.deleteRecursively()
        }
    }

    private fun copyAssets(name: String, destination: Path) {
        val children = context.assets.list(name)
        if (children.isNullOrEmpty()) {
            context.assets.open(name, AssetManager.ACCESS_STREAMING).use { Files.copy(it, destination) }
        } else {
            Files.createDirectories(destination)
            for (child in children) copyAssets("$name/$child", destination.resolve(child))
        }
    }

    private fun linkLibraries(runtime: Path) {
        val libraryDir = runtime.resolve("lib")
        Files.newDirectoryStream(nativeDirectory.toPath(), "lib*.so").use { libraries ->
            for (library in libraries) {
                if (library.fileName.toString() != LAUNCHER) {
                    Files.createSymbolicLink(libraryDir.resolve(library.fileName), library)
                }
            }
        }
        val server = Files.createDirectories(libraryDir.resolve("server"))
        Files.createSymbolicLink(server.resolve("libjvm.so"), nativeDirectory.resolve("libjvm.so").toPath())
    }

    companion object {
        private const val LAUNCHER = "libshowjava_hotspot.so"
        private const val MINIMUM_AVAILABLE_BYTES = 1536L * 1024 * 1024
        private const val TAG = "HotSpotWorker"

        fun available(context: Context): HotSpotWorker? {
            val nativeDirectory = context.applicationInfo.nativeLibraryDir?.let(::File) ?: return null
            return HotSpotWorker(context, nativeDirectory).takeIf(HotSpotWorker::isAvailable)
        }
    }
}
