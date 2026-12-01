package com.njlabs.showjava.decompiler

import jadx.api.plugins.pass.impl.OrderedJadxPassInfo
import jadx.api.plugins.pass.types.JadxPreparePass
import jadx.core.Consts
import jadx.core.deobf.DeobfPresets
import jadx.core.dex.attributes.AType
import jadx.core.dex.nodes.ClassNode
import jadx.core.dex.nodes.RootNode
import java.io.File
import java.io.InterruptedIOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

internal class JadxMappingPass(private val file: File) : JadxPreparePass {
    private var result: Result<Boolean>? = null

    override fun getInfo() = OrderedJadxPassInfo("ShowJavaMappings", "Apply user symbol mappings")
        .after("OverrideMethodVisitor").before("DeobfuscatorVisitor")

    override fun init(root: RootNode) {
        // JADX logs and swallows prepare-pass exceptions.
        result = try {
            val path = file.toPath()
            require(Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.size(path) in 1..DEOBFUSCATION_MAPPING_LIMIT_BYTES)
            val applied = when {
                file.extension.equals("jobf", ignoreCase = true) -> applyJobf(root, file)
                file.extension.equals("txt", ignoreCase = true) -> applyProGuard(root, file)
                else -> false
            }
            Result.success(applied)
        } catch (failure: Exception) {
            Result.failure(failure)
        }
    }

    fun checkApplied() {
        val failure = result?.exceptionOrNull()
        if (failure is InterruptedIOException) throw failure
        if (result?.getOrNull() != true) throw InvalidDeobfuscationMappingException(failure)
    }
}

private fun File.forEachMappingLine(consume: (String) -> Unit) {
    Files.newBufferedReader(toPath()).use { reader ->
        var first = true
        while (true) {
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Mapping import interrupted")
            val line = reader.readLine() ?: return
            consume(if (first) line.removePrefix("\uFEFF").trim() else line.trim())
            first = false
        }
    }
}

private fun applyJobf(root: RootNode, file: File): Boolean {
    val presets = DeobfPresets.build(root)
    file.forEachMappingLine { line ->
        if (line.isEmpty() || line.startsWith('#')) return@forEachMappingLine
        val separator = line.lastIndexOf('=')
        require(separator >= 2 && line[1].isWhitespace())
        val raw = line.substring(2, separator).trim()
        val alias = line.substring(separator + 1).trim()
        val entries = when (line[0]) {
            'p' -> presets.pkgPresetMap
            'c' -> presets.clsPresetMap
            'f' -> presets.fldPresetMap
            'm' -> presets.mthPresetMap
            'v' -> return@forEachMappingLine // Deprecated variable mappings have no native effect.
            else -> error("Unknown JOBF record")
        }
        if (line[0] == 'p') {
            require(alias.replace('/', '.').removePrefix(".").split('.').all(::isSymbol))
        } else {
            require(raw.isNotEmpty() && isSymbol(alias))
        }
        val previous = entries.put(raw, alias)
        require(previous == null || previous == alias)
    }
    val matches = root.packages.any { it.fullName in presets.pkgPresetMap } || root.classes.any { cls ->
        presets.getForCls(cls.classInfo) != null ||
            cls.fields.any { presets.getForFld(it.fieldInfo) != null } ||
            cls.methods.any { presets.getForMth(it.methodInfo) != null }
    }
    if (matches) presets.apply(root)
    return matches
}

private val classRecord = Regex("""(\S+)\s+->\s+(\S+):""")
private val methodSignature = Regex("""(?:(\d+:\d+):)?(\S+)\s+([^\s(]+)\(([^)]*)\)(?::(\d+(?::\d+)?))?""")
private val residualId = Regex("""["']?id["']?\s*:\s*["']com\.android\.tools\.r8\.residualsignature["']""")
private val residualSignature = Regex("""["']?signature["']?\s*:\s*["']([^"']+)["']""")

private data class MappedMember(
    val name: String,
    val obfuscatedName: String,
    val descriptor: String,
    val range: String? = null,
    val method: Boolean = false,
    val inlineCaller: Boolean = false,
) {
    fun shortId(residual: String): String = obfuscatedName + (if (method) "" else ":") + residual
}

private fun applyProGuard(root: RootNode, file: File): Boolean {
    val obfuscatedNames = HashMap<String, String>()
    val usedNames = HashSet<String>()
    val mergedNames = HashSet<String>()
    file.forEachMappingLine { line ->
        if (line.startsWith('#')) return@forEachMappingLine
        val header = classRecord.matchEntire(line) ?: return@forEachMappingLine
        val (original, obfuscated) = header.destructured
        require(original.split('.').all(::isSymbol) && obfuscated.split('.').all(::isSymbol))
        require(obfuscatedNames.put(original, obfuscated) == null)
        if (!usedNames.add(obfuscated)) mergedNames += obfuscated
    }
    require(obfuscatedNames.isNotEmpty())
    usedNames.clear()

    var block: ProGuardClass? = null
    var matched = false
    file.forEachMappingLine { line ->
        if (line.isEmpty()) return@forEachMappingLine
        if (line.startsWith('#')) {
            if (residualId.containsMatchIn(line)) {
                val descriptor = residualSignature.find(line)?.groupValues?.get(1) ?: error("Missing residual signature")
                requireNotNull(block).addResidual(descriptor)
            }
            return@forEachMappingLine
        }
        val header = classRecord.matchEntire(line)
        if (header != null) {
            if (block?.apply() == true) matched = true
            val (original, obfuscated) = header.destructured
            val clazz = if (obfuscated in mergedNames) null else root.resolveRawClass(obfuscated)
            block = ProGuardClass(clazz, original, obfuscatedNames)
        } else {
            requireNotNull(block).addMember(parseMember(line, obfuscatedNames))
        }
    }
    return (block?.apply() == true) || matched
}

private class ProGuardClass(
    private val clazz: ClassNode?,
    private val original: String,
    private val obfuscatedNames: Map<String, String>,
) {
    private val members = HashMap<MappedMember, String>()
    private var pending: MappedMember? = null
    private var residual: String? = null

    fun addMember(member: MappedMember) {
        val previous = pending
        // An enclosing inline frame uses a single source line, not an original range.
        if (!member.inlineCaller || member.range == null ||
            previous?.range != member.range || previous.obfuscatedName != member.obfuscatedName
        ) {
            finishMember()
        }
        pending = member
        residual = null
    }

    fun addResidual(descriptor: String) {
        val member = requireNotNull(pending)
        require(isResidualDescriptor(descriptor, member.method))
        require(residual == null || residual == descriptor)
        residual = descriptor
    }

    private fun finishMember() {
        val member = pending ?: return
        if (clazz == null || !isSymbol(member.name)) return
        val key = member.copy(range = null, inlineCaller = false)
        val signature = residual
        if (signature == null) {
            members.putIfAbsent(key, member.descriptor)
        } else {
            val previous = members.put(key, signature)
            require(previous == null || previous == member.descriptor || previous == signature)
        }
    }

    fun apply(): Boolean {
        val cls = clazz ?: return false
        finishMember()
        val mappedFields = mutableMapOf<String, String?>()
        val mappedMethods = mutableMapOf<String, String?>()
        for ((member, descriptor) in members) {
            val ids = if (member.method) mappedMethods else mappedFields
            val id = member.shortId(descriptor)
            if (!ids.containsKey(id)) ids[id] = member.name
            else if (ids[id] != member.name) ids[id] = null
        }
        var renamed = renameClass(cls)
        for (field in cls.fields) {
            val name = mappedFields[field.fieldInfo.shortId] ?: continue
            field.rename(name)
            renamed = true
        }
        for (method in cls.methods) {
            val info = method.methodInfo
            if (info.name.startsWith('<')) continue
            val name = mappedMethods[info.shortId] ?: continue
            val related = method.get(AType.METHOD_OVERRIDE)?.relatedMthNodes.orEmpty()
            require(related.none { it.methodInfo.hasAlias() && it.alias != name })
            method.rename(name)
            renamed = true
        }
        return renamed
    }

    private fun renameClass(cls: ClassNode): Boolean {
        val parent = cls.classInfo.parentClass
        if (parent != null) {
            val originalParent = original.substringBeforeLast('$', missingDelimiterValue = "")
            if (originalParent.isEmpty() || (obfuscatedNames[originalParent] ?: originalParent) != parent.rawName) {
                return false
            }
            cls.rename(original.substringAfterLast('$'))
        } else {
            val alias = if ('.' in original || cls.classInfo.isDefaultPackage) original else Consts.DEFAULT_PACKAGE_NAME + "." + original
            cls.rename(alias)
        }
        return true
    }
}

private fun parseMember(line: String, obfuscatedNames: Map<String, String>): MappedMember {
    val separator = line.lastIndexOf("->")
    require(separator > 0 && line[separator - 1].isWhitespace() && line.getOrNull(separator + 2)?.isWhitespace() == true)
    val signature = line.substring(0, separator).trimEnd()
    val obfuscated = line.substring(separator + 2).trimStart()
    require(isSymbol(obfuscated) || obfuscated == "<init>" || obfuscated == "<clinit>")
    val method = methodSignature.matchEntire(signature)
    if (method != null) {
        val (range, type, name, args, originalLines) = method.destructured
        require(name.split('.').all { isSymbol(it) || it == "<init>" || it == "<clinit>" })
        val descriptor = buildString {
            append('(')
            if (args.isNotEmpty()) {
                for (arg in args.split(',')) append(typeDescriptor(arg.trim(), obfuscatedNames, allowVoid = false))
            }
            append(')')
            append(typeDescriptor(type, obfuscatedNames, allowVoid = true))
        }
        return MappedMember(
            name, obfuscated, descriptor, range.takeIf(String::isNotEmpty),
            method = true, inlineCaller = originalLines.isNotEmpty() && ':' !in originalLines,
        )
    }
    val typeEnd = signature.indexOfFirst(Char::isWhitespace)
    require(typeEnd > 0)
    val type = signature.substring(0, typeEnd)
    val name = signature.substring(typeEnd).trimStart()
    require(name.split('.').all(::isSymbol))
    return MappedMember(name, obfuscated, typeDescriptor(type, obfuscatedNames, allowVoid = false))
}

private fun typeDescriptor(type: String, obfuscatedNames: Map<String, String>, allowVoid: Boolean): String {
    val base = type.substringBefore('[')
    val arrays = type.removePrefix(base)
    require(arrays.length / 2 <= 255 && arrays == "[]".repeat(arrays.length / 2))
    val descriptor = when (base) {
        "void" -> "V".also { require(allowVoid && arrays.isEmpty()) }
        "boolean" -> "Z"
        "byte" -> "B"
        "char" -> "C"
        "short" -> "S"
        "int" -> "I"
        "long" -> "J"
        "float" -> "F"
        "double" -> "D"
        else -> {
            require(base.split('.').all(::isSymbol))
            "L" + (obfuscatedNames[base] ?: base).replace('.', '/') + ";"
        }
    }
    return "[".repeat(arrays.length / 2) + descriptor
}

private fun isSymbol(value: String): Boolean = value.isNotEmpty() &&
    value.none { it.isWhitespace() || it.isISOControl() || it in ".:/\\;[]()<>" }

private fun isResidualDescriptor(descriptor: String, method: Boolean): Boolean {
    var offset = 0
    fun consumeType(allowVoid: Boolean): Boolean {
        val start = offset
        while (descriptor.getOrNull(offset) == '[') offset++
        if (offset - start > 255) return false
        return when (descriptor.getOrNull(offset++)) {
            'B', 'C', 'D', 'F', 'I', 'J', 'S', 'Z' -> true
            'V' -> allowVoid && offset == start + 1
            'L' -> {
                val end = descriptor.indexOf(';', offset)
                if (end < 0 || !descriptor.substring(offset, end).split('/').all(::isSymbol)) return false
                offset = end + 1
                true
            }
            else -> false
        }
    }
    if (method) {
        if (descriptor.getOrNull(offset++) != '(') return false
        while (descriptor.getOrNull(offset) != ')') if (!consumeType(false)) return false
        offset++
    }
    return consumeType(method) && offset == descriptor.length
}
