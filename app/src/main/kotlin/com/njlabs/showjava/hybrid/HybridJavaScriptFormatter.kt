package com.njlabs.showjava.hybrid

internal const val HYBRID_FORMAT_INPUT_BYTES = 2 * 1024 * 1024

internal object HybridJavaScriptFormatter {
    private const val MAX_DEPTH = 64
    private const val MAX_OUTPUT_BYTES = 4 * 1024 * 1024
    private const val FORMAT_TIME_NS = 1_000_000_000L

    fun format(source: String, checkpoint: () -> Unit = {}): String? {
        if (source.length > HYBRID_FORMAT_INPUT_BYTES) return null
        return try {
            val started = System.nanoTime()
            fun checkWork() {
                checkpoint()
                if (System.nanoTime() - started > FORMAT_TIME_NS) throw CannotFormat()
            }
            if (source.utf8Length(::checkWork) > HYBRID_FORMAT_INPUT_BYTES) return null
            val output = FormattedText(source)
            Scanner(source, ::checkWork).scan(output, templateExpression = false, depth = 0)
            output.finish(::checkWork)
        } catch (_: CannotFormat) {
            null
        }
    }

    private enum class Slash { REGEX, DIVISION, AMBIGUOUS }

    private enum class Delimiter(val closing: Char) {
        BLOCK('}'), EXPRESSION(')'), CONTROL(')'), ARRAY(']'),
    }

    private class Scanner(private val source: String, private val checkpoint: () -> Unit) {
        private var index = 0
        private var nextCheck = 0

        fun scan(output: FormattedText?, templateExpression: Boolean, depth: Int) {
            if (depth > MAX_DEPTH) throw CannotFormat()
            val delimiters = ArrayDeque<Delimiter>()
            var blocks = 0
            var slash = Slash.REGEX
            var control = false
            var member = false
            var previous: Char? = null
            while (index < source.length) {
                val start = index
                val character = take()
                if (character.isWhitespace() || character == '\uFEFF') {
                    while (peek()?.let { it.isWhitespace() || it == '\uFEFF' } == true) take()
                    output?.whitespace(start, index)
                    continue
                }

                if (character == '/' && peek() == '/' || start == 0 && character == '#' && peek() == '!') {
                    while (peek()?.isLineBreak() == false) take()
                    output?.append(start, index)
                    continue
                }
                if (character == '/' && peek() == '*') {
                    take()
                    while (peek() != '*' || peek(1) != '/') take()
                    take()
                    take()
                    output?.append(start, index, blockComment = true)
                    continue
                }

                val opensControl = control
                val isMember = member
                control = false
                member = false
                var breakBefore: Int? = null
                var breakAfter: Int? = null
                when {
                    character == '"' || character == '\'' -> {
                        string(character)
                        slash = Slash.DIVISION
                    }
                    character == '`' -> {
                        template(depth + delimiters.size + 1)
                        slash = Slash.DIVISION
                    }
                    character == '/' -> {
                        when (slash) {
                            Slash.REGEX -> regex()
                            Slash.DIVISION -> if (peek() == '=') take()
                            Slash.AMBIGUOUS -> throw CannotFormat()
                        }
                        slash = if (slash == Slash.REGEX) Slash.DIVISION else Slash.REGEX
                    }
                    character == '(' || character == '[' || character == '{' -> {
                        if (depth + delimiters.size == MAX_DEPTH) throw CannotFormat()
                        delimiters.addLast(when (character) {
                            '(' -> if (opensControl) Delimiter.CONTROL else Delimiter.EXPRESSION
                            '[' -> Delimiter.ARRAY
                            else -> Delimiter.BLOCK
                        })
                        if (character == '{') breakAfter = ++blocks
                        slash = Slash.REGEX
                    }
                    character == ')' || character == ']' || character == '}' -> {
                        val delimiter = delimiters.removeLastOrNull()
                        if (delimiter == null && character == '}' && templateExpression) return
                        if (delimiter?.closing != character) throw CannotFormat()
                        slash = when (delimiter) {
                            Delimiter.CONTROL -> Slash.REGEX
                            Delimiter.BLOCK -> {
                                blocks--
                                if (previous != '{') breakBefore = blocks
                                Slash.AMBIGUOUS
                            }
                            else -> Slash.DIVISION
                        }
                    }
                    character == ';' || character == ',' -> {
                        val inner = delimiters.lastOrNull()
                        if (inner == Delimiter.BLOCK || character == ';' && inner == null) breakAfter = blocks
                        slash = Slash.REGEX
                    }
                    character == '.' -> {
                        if (peek() == '.' && peek(1) == '.') {
                            take()
                            take()
                            slash = Slash.REGEX
                        } else {
                            member = true
                            slash = Slash.DIVISION
                        }
                    }
                    character == '+' && peek() == '+' || character == '-' && peek() == '-' -> take()
                    character == '<' && slash == Slash.REGEX && peek()?.let { it == '>' || it.isJsIdentifierStart() } == true ->
                        throw CannotFormat()
                    character.isJsIdentifierStart() || character.isDigit() -> {
                        if (character == '\\') identifierEscape()
                        while (peek()?.isJsIdentifierPart() == true) {
                            if (take() == '\\') identifierEscape()
                        }
                        val word = if (!isMember && index - start <= 10) source.substring(start, index) else ""
                        control = word in controlKeywords || opensControl && word == "await"
                        slash = if (control || word in prefixKeywords) Slash.REGEX else Slash.DIVISION
                    }
                    else -> slash = Slash.REGEX
                }
                val emptyBlock = character == '}' && previous == '{'
                output?.append(start, index, breakBefore = breakBefore, omitPending = emptyBlock)
                if (breakAfter != null) output?.scheduleBreak(breakAfter)
                previous = character
            }
            if (templateExpression || delimiters.isNotEmpty()) throw CannotFormat()
        }

        private fun take(): Char {
            if (index == source.length) throw CannotFormat()
            if (index >= nextCheck) {
                checkpoint()
                nextCheck = index + 4096
            }
            return source[index++]
        }

        private fun peek(offset: Int = 0): Char? = source.getOrNull(index + offset)

        private fun string(quote: Char) {
            while (true) {
                val character = take()
                if (character == quote) return
                if (character == '\\') {
                    if (take() == '\r' && peek() == '\n') take()
                } else if (character == '\r' || character == '\n') {
                    throw CannotFormat()
                }
            }
        }

        private fun regex() {
            var characterClass = false
            while (true) {
                when (val character = take()) {
                    '\\' -> if (take().isLineBreak()) throw CannotFormat()
                    '[' -> characterClass = true
                    ']' -> characterClass = false
                    '/' -> if (!characterClass) break
                    else -> if (character.isLineBreak()) throw CannotFormat()
                }
            }
            while (peek()?.isJsIdentifierPart() == true) {
                if (take() == '\\') identifierEscape()
            }
        }

        private fun template(depth: Int) {
            if (depth > MAX_DEPTH) throw CannotFormat()
            while (true) {
                when (take()) {
                    '`' -> return
                    '\\' -> take()
                    '$' -> if (peek() == '{') {
                        take()
                        scan(null, templateExpression = true, depth = depth)
                    }
                }
            }
        }

        private fun identifierEscape() {
            if (take() != 'u') throw CannotFormat()
            if (peek() == '{') {
                take()
                var digits = 0
                while (peek()?.isHexDigit() == true) {
                    take()
                    if (++digits > 6) throw CannotFormat()
                }
                if (digits == 0 || take() != '}') throw CannotFormat()
            } else {
                repeat(4) { if (!take().isHexDigit()) throw CannotFormat() }
            }
        }
    }

    private class FormattedText(private val source: String) {
        private val result = StringBuilder(source.length)
        private var pendingIndent: Int? = null

        fun whitespace(start: Int, end: Int) {
            if (pendingIndent != null && (start until end).none { source[it].isLineBreak() }) return
            pendingIndent = null
            appendRaw(start, end)
        }

        fun append(
            start: Int,
            end: Int,
            breakBefore: Int? = null,
            omitPending: Boolean = false,
            blockComment: Boolean = false,
        ) {
            val indent = breakBefore ?: pendingIndent?.takeUnless { omitPending }
            pendingIndent = null
            if (indent != null && result.isNotEmpty()) {
                if (!result.last().isLineBreak()) result.append('\n')
                repeat(indent * 2) { result.append(' ') }
            }
            appendRaw(start, end)
            if (blockComment) pendingIndent = indent
        }

        fun scheduleBreak(indent: Int) {
            pendingIndent = indent
        }

        fun finish(checkpoint: () -> Unit): String {
            val formatted = result.toString()
            if (formatted.utf8Length(checkpoint) > MAX_OUTPUT_BYTES) throw CannotFormat()
            return formatted
        }

        private fun appendRaw(start: Int, end: Int) {
            if (result.length + end - start > MAX_OUTPUT_BYTES) throw CannotFormat()
            result.append(source, start, end)
        }
    }

    private class CannotFormat : RuntimeException()

    private val controlKeywords = setOf("if", "while", "for", "with", "switch", "catch")
    private val prefixKeywords = setOf(
        "await", "break", "case", "continue", "debugger", "default", "delete", "do", "else", "extends",
        "in", "instanceof", "new", "of", "return", "throw", "typeof", "void", "yield",
    )
}

private fun Char.isLineBreak() = this == '\r' || this == '\n' || this == '\u2028' || this == '\u2029'

private fun Char.isJsIdentifierStart() =
    this == '_' || this == '$' || this == '\\' || this == '#' || isSurrogate() || Character.isUnicodeIdentifierStart(this)

private fun Char.isJsIdentifierPart() = isJsIdentifierStart() || Character.isUnicodeIdentifierPart(this)

private fun Char.isHexDigit() = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'
