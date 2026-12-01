package com.njlabs.showjava.decompiler

import jadx.api.JadxDecompiler
import jadx.api.plugins.input.data.attributes.JadxAttrType
import jadx.core.dex.attributes.AType
import jadx.core.dex.attributes.nodes.MethodThrowsAttr
import jadx.core.dex.nodes.ClassNode
import jadx.core.dex.nodes.MethodNode
import jadx.core.dex.visitors.MethodThrowsVisitor
import java.util.IdentityHashMap

internal fun installStableThrows(jadx: JadxDecompiler) {
    val root = jadx.root
    val passes = root.passes
    val index = passes.indexOfFirst { it.javaClass == MethodThrowsVisitor::class.java }
    check(index >= 0) { "JADX's method throws visitor is missing" }
    passes[index] = StableJadxThrowsVisitor().apply { init(root) }
}

private class StableJadxThrowsVisitor : MethodThrowsVisitor() {
    private var owner: ClassNode? = null
    private val originalAttributes = IdentityHashMap<MethodNode, MethodThrowsAttr?>()

    override fun visit(method: MethodNode) {
        val topLevelClass = method.topParentClass
        val currentOwner = owner
        if (currentOwner != null) {
            if (currentOwner === topLevelClass) {
                super.visit(method)
            } else if (!originalAttributes.containsKey(method)) {
                // A foreign method's inferred exceptions depend on which classes this session already processed.
                originalAttributes[method] = method.get(AType.METHOD_THROWS)
                val declarations = method.get(JadxAttrType.EXCEPTIONS)?.list.orEmpty()
                method.addAttr(MethodThrowsAttr(declarations.toHashSet()))
            }
            return
        }

        owner = topLevelClass
        try {
            super.visit(method)
        } finally {
            for ((callee, original) in originalAttributes) {
                if (original == null) callee.remove(AType.METHOD_THROWS) else callee.addAttr(original)
            }
            originalAttributes.clear()
            owner = null
        }
    }
}
