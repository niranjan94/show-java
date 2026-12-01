package com.njlabs.showjava.decompiler

import org.benf.cfr.reader.api.CfrDriver
import org.benf.cfr.reader.api.OutputSinkFactory
import org.benf.cfr.reader.api.OutputSinkFactory.Sink
import org.benf.cfr.reader.api.OutputSinkFactory.SinkClass
import org.benf.cfr.reader.api.OutputSinkFactory.SinkType
import org.benf.cfr.reader.api.SinkReturns
import java.io.IOException

object CfrEngine : DecompilerEngine {
    override val version = "0.152"
    override val supportedFormats = setOf(InputFormat.JAR, InputFormat.APK)

    override fun decompile(request: DecompilerRequest): Int {
        val output = SourceOutput(request, this)
        request.withClassJar { input ->
            CfrDriver.Builder()
                .withOptions(mapOf("analyseas" to "JAR", "lomem" to "true"))
                .withOutputSink(CfrOutputSink(output))
                .build()
                .analyse(listOf(input.absolutePath))
        }
        return output.finish()
    }

    private class CfrOutputSink(private val output: SourceOutput) : OutputSinkFactory {
        override fun getSupportedSinks(type: SinkType, available: Collection<SinkClass>): List<SinkClass> {
            val preferred = when (type) {
                SinkType.JAVA -> SinkClass.DECOMPILED_MULTIVER
                SinkType.EXCEPTION -> SinkClass.EXCEPTION_MESSAGE
                else -> return emptyList()
            }
            return listOf(preferred).filter { it in available }
        }

        override fun <T> getSink(type: SinkType, sinkClass: SinkClass): Sink<T> = when (sinkClass) {
            SinkClass.DECOMPILED_MULTIVER -> Sink { item ->
                val source = item as SinkReturns.DecompiledMultiVer
                output.write(source.packageName, source.className, source.java, source.runtimeFrom)
            }
            SinkClass.EXCEPTION_MESSAGE -> Sink { item ->
                val failure = item as SinkReturns.ExceptionMessage
                throw failure.thrownException as? IOException ?: IOException(failure.message, failure.thrownException)
            }
            else -> Sink { }
        }
    }
}
