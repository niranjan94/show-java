package com.njlabs.showjava.hotspot

import com.njlabs.showjava.decompiler.CfrEngine
import com.njlabs.showjava.decompiler.DecompilerWorkerRequest
import com.njlabs.showjava.decompiler.InvalidDeobfuscationMappingException
import com.njlabs.showjava.decompiler.JadxAdapter
import com.njlabs.showjava.decompiler.VineflowerEngine
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

object WorkerMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val worker = DecompilerWorkerRequest.decode(Files.readAllLines(Path.of("request.txt")))
        val engine = when (worker.engine) {
            "CFR" -> CfrEngine
            "JADX" -> JadxAdapter(worker.androidSdk)
            "VINEFLOWER" -> VineflowerEngine
            else -> error("Unknown decompiler engine")
        }
        require(worker.request.format in engine.supportedFormats) { "Unsupported input format" }
        var nextProgressAt = System.nanoTime()
        val request = worker.request.copy(onClassProgress = { done, total ->
            val now = System.nanoTime()
            if (done == 0 || done == total || now - nextProgressAt >= 0) {
                nextProgressAt = now + TimeUnit.MILLISECONDS.toNanos(500)
                println("SHOWJAVA PROGRESS $done $total")
            }
        })
        println("SHOWJAVA READY")
        val sampler = if (Files.isRegularFile(Path.of("sample-heap"))) sampleHeap() else null
        try {
            val count = engine.decompile(request)
            println("SHOWJAVA SUCCESS $count")
        } catch (error: InvalidDeobfuscationMappingException) {
            println("SHOWJAVA INVALID_MAPPING")
            throw error
        } catch (error: OutOfMemoryError) {
            println("SHOWJAVA OOM")
            throw error
        } finally {
            sampler?.interrupt()
        }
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
