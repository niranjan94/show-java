package com.njlabs.showjava.hotspot

import com.njlabs.showjava.decompiler.CfrEngine
import com.njlabs.showjava.decompiler.DecompilerRequest
import com.njlabs.showjava.decompiler.InputFormat
import com.njlabs.showjava.decompiler.JadxAdapter
import com.njlabs.showjava.decompiler.VineflowerEngine
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

object WorkerMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val manifest = Files.readAllLines(Path.of("request.txt"))
        require(manifest.size >= 7 && manifest.first() == "SHOWJAVA/2") { "Invalid worker request" }
        val engine = when (manifest[1]) {
            "CFR" -> CfrEngine
            "JADX" -> JadxAdapter(manifest[3].toInt())
            "VINEFLOWER" -> VineflowerEngine
            else -> error("Unknown decompiler engine")
        }
        val format = InputFormat.valueOf(manifest[2])
        require(format in engine.supportedFormats) { "Unsupported input format" }
        val source = absolutePath(manifest[4])
        val work = absolutePath(manifest[5])
        val input = manifest.drop(6).map { absolutePath(it).toFile() }
        var nextProgressAt = System.nanoTime()
        val request = DecompilerRequest(input.first(), format, source.toFile(), work.toFile(), input.drop(1)) { done, total ->
            val now = System.nanoTime()
            if (done == 0 || done == total || now - nextProgressAt >= 0) {
                nextProgressAt = now + TimeUnit.MILLISECONDS.toNanos(500)
                println("SHOWJAVA PROGRESS $done $total")
            }
        }
        println("SHOWJAVA READY")
        val sampler = if (Files.isRegularFile(Path.of("sample-heap"))) sampleHeap() else null
        try {
            val count = engine.decompile(request)
            println("SHOWJAVA SUCCESS $count")
        } catch (error: OutOfMemoryError) {
            println("SHOWJAVA OOM")
            throw error
        } finally {
            sampler?.interrupt()
        }
    }

    private fun absolutePath(value: String): Path = Path.of(value).also {
        require(it.isAbsolute) { "Worker paths must be absolute" }
    }

    private fun sampleHeap(): Thread = thread(isDaemon = true, name = "HeapSample") {
        val runtime = Runtime.getRuntime()
        try {
            while (!Thread.currentThread().isInterrupted) {
                println("SHOWJAVA HEAP ${runtime.totalMemory() - runtime.freeMemory()} ${runtime.maxMemory()}")
                Thread.sleep(500)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: OutOfMemoryError) {
            Thread.currentThread().interrupt()
        }
    }
}
