package com.njlabs.showjava.results

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight

internal fun highlightJavaSource(
    lines: List<String>,
    keywordColor: Color,
    stringColor: Color,
    commentColor: Color,
): List<AnnotatedString> {
    val keyword = SpanStyle(color = keywordColor, fontWeight = FontWeight.SemiBold)
    val literal = SpanStyle(color = stringColor)
    val string = SpanStyle(color = Color(0xFFB7E099))
    val comment = SpanStyle(color = commentColor)
    var inComment = false
    var inTextBlock = false
    return lines.map { line ->
        buildAnnotatedString {
            append(line)
            var index = 0
            while (index < line.length) {
                when {
                    inComment || line.startsWith("/*", index) -> {
                        val end = line.indexOf("*/", index + if (inComment) 0 else 2)
                        val limit = if (end == -1) line.length else end + 2
                        addStyle(comment, index, limit)
                        inComment = end == -1
                        index = limit
                    }
                    inTextBlock || line.startsWith(TEXT_BLOCK, index) -> {
                        val end = line.endOfLiteral(index + if (inTextBlock) 0 else TEXT_BLOCK.length, TEXT_BLOCK)
                        val limit = end ?: line.length
                        addStyle(string, index, limit)
                        inTextBlock = end == null
                        index = limit
                    }
                    line.startsWith("//", index) -> {
                        addStyle(comment, index, line.length)
                        index = line.length
                    }
                    line[index] == '"' || line[index] == '\'' -> {
                        val limit = line.endOfLiteral(index + 1, line[index].toString()) ?: line.length
                        addStyle(string, index, limit)
                        index = limit
                    }
                    line[index] == '@' && line.getOrNull(index + 1)?.let(Character::isJavaIdentifierStart) == true -> {
                        val limit = (index + 2 until line.length).firstOrNull { !Character.isJavaIdentifierPart(line[it]) }
                            ?: line.length
                        if (!line.startsWith("@interface", index) || limit != index + "@interface".length) {
                            addStyle(comment, index, limit)
                        } else {
                            addStyle(keyword, index + 1, limit)
                        }
                        index = limit
                    }
                    Character.isJavaIdentifierStart(line[index]) -> {
                        val start = index++
                        while (index < line.length && Character.isJavaIdentifierPart(line[index])) index++
                        val identifier = line.substring(start, index)
                        when {
                            identifier in JAVA_KEYWORDS -> addStyle(keyword, start, index)
                            identifier.first().isUpperCase() && identifier.any(Char::isLowerCase) -> addStyle(literal, start, index)
                        }
                    }
                    else -> index++
                }
            }
        }
    }
}

private fun String.endOfLiteral(start: Int, delimiter: String): Int? {
    var index = start
    while (index < length) {
        if (this[index] == '\\') {
            index += 2
        } else if (startsWith(delimiter, index)) {
            return index + delimiter.length
        } else {
            index++
        }
    }
    return null
}

private const val TEXT_BLOCK = "\"\"\""

private val JAVA_KEYWORDS = setOf(
    "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char", "class", "const", "continue",
    "default", "do", "double", "else", "enum", "extends", "false", "final", "finally", "float", "for", "goto",
    "if", "implements", "import", "instanceof", "int", "interface", "long", "native", "new", "null", "package",
    "private", "protected", "public", "record", "return", "sealed", "short", "static", "strictfp", "super",
    "switch", "synchronized", "this", "throw", "throws", "transient", "true", "try", "var", "void", "volatile",
    "while", "yield",
)
