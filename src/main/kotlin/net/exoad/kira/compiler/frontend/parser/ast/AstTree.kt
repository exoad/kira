package net.exoad.kira.compiler.frontend.parser.ast


import net.exoad.kira.compiler.frontend.parser.ast.ASTNode
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap

/**
 * The children of any AST node, found by reflection over its fields so that a node class or
 * field added later (the frontend grows in parallel) is never silently skipped. A child is
 * any field value that is an [ASTNode], or a collection, array or map value of them, or a
 * non-node object from the AST package that holds them (an interpolation part). Each child
 * appears once, in field declaration order, base class first.
 */
object AstTree {
    private const val AST_PACKAGE = "net.exoad.kira.compiler.frontend.parser.ast"
    private val fieldCache = ConcurrentHashMap<Class<*>, List<Field>>()

    fun children(node: Any): List<ASTNode> {
        val out = ArrayList<ASTNode>()
        val seen = IdentityHashMap<Any, Boolean>()
        seen[node] = true
        collectFields(node, out, seen)
        return out
    }

    /** Pre-order walk of [root] and everything under it; each node is visited once. */
    fun walk(root: ASTNode, visit: (ASTNode) -> Unit) {
        val seen = IdentityHashMap<ASTNode, Boolean>()
        val stack = ArrayDeque<ASTNode>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            val node = stack.removeLast()
            if (seen.put(node, true) != null) {
                continue
            }
            visit(node)
            val kids = children(node)
            for (i in kids.indices.reversed()) {
                stack.addLast(kids[i])
            }
        }
    }

    private fun collectFields(obj: Any, out: MutableList<ASTNode>, seen: IdentityHashMap<Any, Boolean>) {
        for (field in fieldsOf(obj.javaClass)) {
            val value = try {
                field.get(obj)
            } catch (_: Exception) {
                null
            } ?: continue
            collectValue(value, out, seen)
        }
    }

    private fun collectValue(value: Any, out: MutableList<ASTNode>, seen: IdentityHashMap<Any, Boolean>) {
        when (value) {
            is ASTNode -> if (seen.put(value, true) == null) out.add(value)
            is Collection<*> -> value.forEach { it?.let { v -> collectValue(v, out, seen) } }
            is Array<*> -> value.forEach { it?.let { v -> collectValue(v, out, seen) } }
            is Map<*, *> -> value.values.forEach { it?.let { v -> collectValue(v, out, seen) } }
            is Enum<*> -> {}
            else -> {
                if (value.javaClass.name.startsWith(AST_PACKAGE) && seen.put(value, true) == null) {
                    collectFields(value, out, seen)
                }
            }
        }
    }

    private fun fieldsOf(c: Class<*>): List<Field> = fieldCache.getOrPut(c) {
        val chain = generateSequence(c) { it.superclass }.takeWhile { it != Any::class.java }.toList().reversed()
        chain.flatMap { k ->
            k.declaredFields.filter { f ->
                !Modifier.isStatic(f.modifiers) && !f.isSynthetic && !f.type.isPrimitive && f.type != String::class.java
            }.onEach { it.isAccessible = true }
        }
    }
}
