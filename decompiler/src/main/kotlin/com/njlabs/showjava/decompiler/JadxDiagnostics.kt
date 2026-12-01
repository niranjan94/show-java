package com.njlabs.showjava.decompiler

internal fun stableJadxDiagnostics(source: String): String {
    if ("JADX WARN:" !in source && "JADX ERROR:" !in source) return source

    var result: StringBuilder? = null
    var copied = 0
    var offset = 0
    while (offset < source.length) {
        when {
            source[offset] == '\'' || source[offset] == '"' -> offset = endOfJavaLiteral(source, offset)
            source.startsWith("//", offset) -> offset = source.lineEnd(offset)
            source.startsWith("/*", offset) -> {
                val end = source.indexOf("*/", offset + 2)
                if (end == -1) break
                val message = source.skipIndent(offset + 2, end)
                if (source.startsWith("JADX WARN:", message) || source.startsWith("JADX ERROR:", message)) {
                    val lineEnd = source.lineEnd(message)
                    if (lineEnd < end && hasStackFrame(source, lineEnd + 1, end)) {
                        // The stack trace describes the decompiler JVM rather than the input program.
                        val output = result ?: StringBuilder(source.length).also { result = it }
                        var headingEnd = lineEnd
                        while (source[headingEnd - 1].isWhitespace()) headingEnd--
                        output.append(source, copied, headingEnd).append(" */")
                        copied = end + 2
                    }
                }
                offset = end + 2
            }
            else -> offset++
        }
    }
    return result?.append(source, copied, source.length)?.toString() ?: source
}

private fun String.lineEnd(from: Int): Int = indexOf('\n', from).takeIf { it >= 0 } ?: length

private fun String.skipIndent(from: Int, end: Int): Int {
    var offset = from
    while (offset < end && (this[offset] == ' ' || this[offset] == '\t')) offset++
    return offset
}

private fun hasStackFrame(source: String, from: Int, end: Int): Boolean {
    var start = from
    while (start < end) {
        val lineEnd = minOf(source.lineEnd(start), end)
        val frame = source.skipIndent(start, lineEnd)
        if (source.startsWith("at ", frame)) {
            val location = source.indexOf('(', frame + 3)
            if (location in (frame + 4) until lineEnd && source.lastIndexOf('.', location) >= frame + 3) {
                if (source.indexOf(')', location + 1) in (location + 1) until lineEnd) return true
            }
        }
        start = lineEnd + 1
    }
    return false
}

private fun endOfJavaLiteral(source: String, start: Int): Int {
    val quote = source[start]
    val textBlock = source.startsWith("\"\"\"", start)
    var offset = start + if (textBlock) 3 else 1
    while (offset < source.length) {
        when {
            source[offset] == '\\' -> offset += 2
            textBlock && source.startsWith("\"\"\"", offset) -> return offset + 3
            !textBlock && source[offset] == quote -> return offset + 1
            else -> offset++
        }
    }
    return source.length
}
