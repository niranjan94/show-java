package com.njlabs.showjava.decompiler

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File

class DecompilerWorkerRequestTest {
    @Test
    fun preservesEngineOptionsAndSplitInputOrder() {
        val request = DecompilerRequest(
            File("/job/base.apk"), InputFormat.APK, File("/job/sources"), File("/job/work/engine"),
            listOf(File("/job/split-1.apk"), File("/job/split-2.apk")),
            DeobfuscationOptions(mappingFile = File("/job/work/mapping.jobf")),
        )
        val worker = DecompilerWorkerRequest("JADX", 29, request)
        assertEquals(worker, DecompilerWorkerRequest.decode(worker.encode()))
        val heuristicOnly = worker.copy(request = request.copy(deobfuscation = DeobfuscationOptions(enabled = true)))
        assertEquals(heuristicOnly, DecompilerWorkerRequest.decode(heuristicOnly.encode()))
        val raw = worker.copy(engine = "CFR", request = request.copy(deobfuscation = DeobfuscationOptions()))
        assertEquals(raw, DecompilerWorkerRequest.decode(raw.encode()))
        assertThrows(IllegalArgumentException::class.java) {
            DecompilerWorkerRequest.decode(worker.copy(engine = "VINEFLOWER").encode())
        }
    }
}
