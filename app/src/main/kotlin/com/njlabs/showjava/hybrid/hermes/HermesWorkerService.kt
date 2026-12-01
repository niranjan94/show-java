package com.njlabs.showjava.hybrid.hermes

import android.app.Service
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import com.njlabs.showjava.hybrid.HYBRID_HERMES_PAGE_SIZE
import com.njlabs.showjava.hybrid.HybridHermesException
import com.njlabs.showjava.hybrid.HybridHermesFailure
import com.njlabs.showjava.hybrid.hermes.HermesWorkerProtocol.Status
import java.io.BufferedOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

internal class HermesWorkerService : Service() {
    private val started = AtomicBoolean()
    private val messenger by lazy {
        Messenger(Handler(Looper.getMainLooper(), ::handle))
    }

    override fun onBind(intent: Intent): IBinder = messenger.binder

    @Suppress("DEPRECATION")
    private fun handle(message: Message): Boolean {
        val data = message.data
        val input = data.getParcelable<ParcelFileDescriptor>(HermesWorkerProtocol.INPUT)
        val output = data.getParcelable<ParcelFileDescriptor>(HermesWorkerProtocol.OUTPUT)
        if (input == null || output == null || !started.compareAndSet(false, true)) {
            input?.close()
            output?.close()
            return true
        }
        val type = message.what
        val selection = message.arg1
        val version = data.getInt(HermesWorkerProtocol.VERSION)
        Thread({ process(input, output, type, selection, version) }, "hermes-reader").start()
        return true
    }

    private fun process(
        input: ParcelFileDescriptor,
        output: ParcelFileDescriptor,
        type: Int,
        selection: Int,
        version: Int,
    ) {
        try {
            ParcelFileDescriptor.AutoCloseInputStream(input).use { source ->
                BufferedOutputStream(ParcelFileDescriptor.AutoCloseOutputStream(output)).use { sink ->
                    val reply = HermesWorkerProtocol.Reply(sink)
                    val startedAt = SystemClock.elapsedRealtime()
                    fun checkpoint() {
                        if (SystemClock.elapsedRealtime() - startedAt >= 12_000) {
                            throw HybridHermesException(HybridHermesFailure.LIMIT)
                        }
                    }
                    val status = try {
                        val decoder = HermesDecoder.open(source.channel, ::checkpoint)
                        if (decoder.version != version || selection !in 0 until decoder.functionCount) {
                            Status.MALFORMED
                        } else {
                            when (type) {
                                HermesWorkerProtocol.FUNCTION_PAGE -> HermesWorkerProtocol.writePage(
                                    decoder.functionCount, decoder.functions(selection, HYBRID_HERMES_PAGE_SIZE), reply::write,
                                )
                                HermesWorkerProtocol.DISASSEMBLE -> decoder.disassemble(selection) { line ->
                                    checkpoint()
                                    reply.write((line + '\n').toByteArray(Charsets.UTF_8))
                                }
                                else -> return
                            }
                            Status.SUCCESS
                        }
                    } catch (error: HermesDecodeException) {
                        when (error.kind) {
                            HermesDecodeFailure.UNSUPPORTED -> Status.UNSUPPORTED
                            HermesDecodeFailure.MALFORMED -> Status.MALFORMED
                            HermesDecodeFailure.LIMIT -> Status.LIMIT
                        }
                    } catch (error: HybridHermesException) {
                        if (error.reason == HybridHermesFailure.LIMIT) Status.LIMIT else Status.INTERRUPTED
                    }
                    reply.finish(status)
                }
            }
        } catch (_: IOException) {
            // The broker closes the pipe when the request is cancelled.
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        Process.killProcess(Process.myPid())
    }
}
