package com.njlabs.showjava.decompiler

import org.benf.cfr.reader.api.CfrDriver
import org.benf.cfr.reader.api.OutputSinkFactory
import org.benf.cfr.reader.api.OutputSinkFactory.Sink
import org.benf.cfr.reader.api.OutputSinkFactory.SinkClass
import org.benf.cfr.reader.api.OutputSinkFactory.SinkType
import org.benf.cfr.reader.api.SinkReturns
import org.benf.cfr.reader.util.output.IllegalIdentifierReplacement
import java.io.IOException

object CfrEngine : DecompilerEngine {
    override val version = "0.152"
    override val supportedFormats = setOf(InputFormat.JAR, InputFormat.APK)

    override fun decompile(request: DecompilerRequest): Int {
        val output = SourceOutput(request, this)
        val options = mutableMapOf("analyseas" to "JAR", "lomem" to "true")
        if (request.deobfuscation.enabled) {
            options["renameillegalidents"] = "true"
            options["renamedupmembers"] = "true"
            options["renamesmallmembers"] = "1"
            // CFR 0.152 rewrites enum declarations after earlier classes may have printed their references.
            options["renameenumidents"] = "false"
        }
        request.withClassJar { input ->
            val renaming = if (request.deobfuscation.enabled) IllegalIdentifierReplacement.openJob(input) else null
            renaming.use {
                CfrDriver.Builder()
                    .withOptions(options)
                    .withOutputSink(CfrOutputSink(output, renaming))
                    .build()
                    .analyse(listOf(input.absolutePath))
            }
        }
        return output.finish()
    }

    private class CfrOutputSink(
        private val output: SourceOutput,
        private val renaming: IllegalIdentifierReplacement?,
    ) : OutputSinkFactory {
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
                val name = when (val className = source.className) {
                    "module-info", "package-info" -> className
                    else -> renaming?.getLegalShortName(className) ?: className
                }
                output.write(source.packageName, name, source.java, source.runtimeFrom)
            }
            SinkClass.EXCEPTION_MESSAGE -> Sink { item ->
                val failure = item as SinkReturns.ExceptionMessage
                throw failure.thrownException as? IOException ?: IOException(failure.message, failure.thrownException)
            }
            else -> Sink { }
        }
    }
}
