package net.exoad.kira.compiler.analysis.types.typer

import net.exoad.kira.compiler.analysis.types.*

import net.exoad.kira.compiler.frontend.parser.ast.expressions.Builder
import net.exoad.kira.compiler.frontend.parser.ast.expressions.BuilderExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.Expr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.ObjectInitExpr

/**
 * `@listOf`, `@arrOf`, `@setOf` and `@mapOf`: a List, Arr, Set or Map of the elements, which
 * are one `TupleN<T>` (a Map's keys and values come in turn). The element type is the type
 * argument, else the expected type's, else the first element's; then every element is checked
 * against it, and with neither a type argument nor an expected type each element has exactly
 * the first one's type (no conversion). An empty builder needs one of the two. `@arrOf` under
 * an expected `Arr<T, N>` is that type and holds exactly N elements.
 */
internal class BuilderTyper(private val c: PhaseC) {
    private val model get() = c.model
    private val facts get() = c.facts

    /** What a collection's braces make of their values: [values] is what the construction's `values` field takes (a [BuilderExpr] made of the elements, or the one collection to copy), null after an error was reported. */
    class Collected(val values: Expr?)

    /**
     * `List<T> { a, b }`, `Set<T> { a, b }` and `Map<K, V> { T2<K, V> { k, v }, ... }`: the braces take the elements as one tuple
     * (a Map's each a pair written as a tuple construction, `Pair<K, V> { k, v }` too). One value is told by its type: an element
     * of the collection, else a collection of its own type to copy (an element wins when the value fits both, unless it is of the
     * collection's exact type). The old `@listOf(..)`, `@setOf(..)` and `@mapOf(..)` as the one value stay a collection to copy.
     * Every value is typed once; the elements become a [BuilderExpr] of the construction's own kind, recorded in the model, so
     * the targets lower them as they lower the intrinsic. Null (the error reported) when the values are wrong.
     */
    fun collection(e: ObjectInitExpr, t: KType.Nominal, name: String, ctx: BodyContext, scope: Scope): Collected {
        val args = e.positionalArgs
        val typeArgs = t.typeArgs()
        val isMap = name == "Map"
        val element: KType = if (isMap) facts.tuple2Of(typeArgs.getOrElse(0) { KType.Error }, typeArgs.getOrElse(1) { KType.Error }) else typeArgs.firstOrNull() ?: KType.Error
        if (t.containsError() || element.containsError()) {
            args.forEach { c.exprs.synth(it, ctx, scope) }
            return Collected(null)
        }
        val kind = when (name) {
            "Set" -> Builder.SET
            "Map" -> Builder.MAP
            else -> Builder.LIST
        }
        val what = "an element of ${t.display()}"
        if (args.size == 1) {
            val x = args[0]
            // An old intrinsic as the one value is the collection, typed against it as before.
            if (x is BuilderExpr && x.kind != Builder.ARR) {
                c.exprs.check(x, t, ctx, scope, "the value of ${t.display()}")
                return Collected(x)
            }
            val actual = c.exprs.synth(x, ctx, scope)
            if (actual.containsError()) {
                return Collected(null)
            }
            val fitsElement = c.coercions.fit(x, actual, element) !is CoercionRules.Fit.No
            val fitsCollection = c.coercions.fit(x, actual, t) !is CoercionRules.Fit.No
            return when {
                actual == t || (!fitsElement && fitsCollection) -> {
                    c.coercions.assign(x, actual, t, "the value of ${t.display()}")
                    Collected(x)
                }
                fitsElement -> {
                    if (isMap) {
                        pair(x, actual, element, t)?.let { built(e, t, kind, it, ctx) } ?: Collected(null)
                    } else {
                        c.coercions.assign(x, actual, element, what)
                        built(e, t, kind, listOf(x), ctx)
                    }
                }
                else -> {
                    c.report(
                        "types.collection.value",
                        "${t.display()} { } takes its elements, each ${element.display()}, or one ${t.display()} to copy; this is ${actual.display()}" +
                            if (isMap) " (a Map's elements are pairs, written ${element.display()} { key, value })." else ".",
                        x,
                    )
                    Collected(null)
                }
            }
        }
        val flat = ArrayList<Expr>()
        var failed = false
        args.forEachIndexed { i, x ->
            if (isMap) {
                val actual = c.exprs.type(x, element, ctx, scope)
                val parts = if (actual.containsError()) null else pair(x, actual, element, t)
                if (parts == null) failed = true else flat += parts
            } else {
                c.exprs.check(x, element, ctx, scope, "element ${i + 1} of ${t.display()}")
                if (model.types[x]?.containsError() == true) failed = true
                flat += x
            }
        }
        return if (failed) Collected(null) else built(e, t, kind, flat, ctx)
    }

    /** A Map's pair [x] (of [actual]) as its key and value, which must be written as the construction `T2<K, V> { k, v }`; null (reported) otherwise. */
    private fun pair(x: Expr, actual: KType, element: KType, t: KType.Nominal): List<Expr>? {
        if (!c.coercions.assign(x, actual, element, "a pair of ${t.display()}")) {
            return null
        }
        val init = (x as? ObjectInitExpr)?.let { model.inits[it] }
        val given = init?.fields?.map { (it as? FieldInit.Given)?.expr }
        if (given == null || given.size != 2 || given.any { it == null }) {
            c.report(
                "types.collection.pair",
                "${t.display()} takes each pair written as a tuple construction, ${element.display()} { key, value } (or Pair<${(element as KType.Nominal).typeArgs().joinToString(", ") { it.display() }}> { key, value }).",
                x,
            )
            return null
        }
        return given.map { it!! }
    }

    /** A [BuilderExpr] of [kind] over [elements], typed [t], that [e]'s `values` takes. */
    private fun built(e: ObjectInitExpr, t: KType, kind: Builder, elements: List<Expr>, ctx: BodyContext): Collected {
        val b = BuilderExpr(kind, emptyList(), elements)
        model.types[b] = t
        ctx.module.source.astOrigins[e]?.let { ctx.module.source.astOrigins[b] = it }
        return Collected(b)
    }

    fun builder(e: BuilderExpr, hint: KType?, ctx: BodyContext, scope: Scope): KType = when (e.kind) {
        Builder.MAP -> map(e, hint, ctx, scope)
        else -> sequence(e, hint, ctx, scope)
    }

    private fun sequence(e: BuilderExpr, hint: KType?, ctx: BodyContext, scope: Scope): KType {
        val name = "@${e.kind.intrinsic}"
        val explicit = typeArgs(e, 1) ?: return elementsOnly(e, ctx, scope)
        val wanted = hint?.takeIf { isKind(it, e.kind) } as? KType.Nominal
        val element = explicit.firstOrNull() ?: wanted?.let { facts.elementOf(it) }
        val t = if (element != null) {
            e.elements.forEachIndexed { i, v -> c.exprs.check(v, element, ctx, scope, "element ${i + 1} of $name") }
            element
        } else {
            byFirst(e, e.elements, name, "element", ctx, scope) ?: return KType.Error
        }
        if (t.containsError()) {
            return KType.Error
        }
        return when (e.kind) {
            Builder.ARR -> {
                val fixed = wanted?.takeIf { facts.isFixedArr(it) && facts.elementOf(it) == t }
                val size = fixed?.constArgs()?.firstOrNull()
                if (size != null && e.elements.size.toLong() != size) {
                    c.report(
                        "types.const.arr-size",
                        "This @arrOf has ${e.elements.size} element${if (e.elements.size == 1) "" else "s"}, but ${fixed.display()} holds exactly $size.",
                        e,
                    )
                }
                fixed ?: facts.arrOf(t)
            }
            Builder.SET -> {
                key(e, t, "a Set's element")
                facts.setOf(t)
            }
            else -> facts.listOf(t)
        }
    }

    private fun map(e: BuilderExpr, hint: KType?, ctx: BodyContext, scope: Scope): KType {
        val explicit = typeArgs(e, 2) ?: return elementsOnly(e, ctx, scope)
        if (e.elements.size % 2 != 0) {
            c.report(
                "types.builder.pairs",
                "@mapOf takes each key and then its value, @mapOf(k1, v1, k2, v2); this one has ${e.elements.size} elements.",
                e,
            )
            elementsOnly(e, ctx, scope)
            return KType.Error
        }
        val wanted = (hint?.takeIf { facts.isMap(it) } as? KType.Nominal)?.typeArgs()
        val keys = e.elements.filterIndexed { i, _ -> i % 2 == 0 }
        val values = e.elements.filterIndexed { i, _ -> i % 2 == 1 }
        val k = side(e, keys, explicit.getOrNull(0) ?: wanted?.getOrNull(0), "key", ctx, scope) ?: return KType.Error
        val v = side(e, values, explicit.getOrNull(1) ?: wanted?.getOrNull(1), "value", ctx, scope) ?: return KType.Error
        if (k.containsError() || v.containsError()) {
            return KType.Error
        }
        key(e, k, "a Map's key")
        return facts.mapOf(k, v)
    }

    /** A Map's keys or values against [known], else by the first of them; null when empty and unknown. */
    private fun side(e: BuilderExpr, items: List<Expr>, known: KType?, what: String, ctx: BodyContext, scope: Scope): KType? {
        if (known == null) {
            return byFirst(e, items, "@mapOf", what, ctx, scope)
        }
        items.forEachIndexed { i, x -> c.exprs.check(x, known, ctx, scope, "$what ${i + 1} of @mapOf") }
        return known
    }

    /** The first element's type, every other element exactly of it; null (reported) when there is none. */
    private fun byFirst(e: BuilderExpr, items: List<Expr>, name: String, what: String, ctx: BodyContext, scope: Scope): KType? {
        if (items.isEmpty()) {
            c.report(
                "types.builder.untyped",
                "An empty $name needs its ${if (name == "@mapOf") "key and value types" else "element type"}: from its context " +
                    "(`x: ${example(name)} = $name()`) or written ($name<${if (name == "@mapOf") "Str, Int32" else "Int32"}>()).",
                e,
            )
            return null
        }
        val first = c.exprs.synth(items[0], ctx, scope)
        items.drop(1).forEachIndexed { i, x ->
            val t = c.exprs.type(x, first.takeIf { !it.containsError() }, ctx, scope)
            if (!t.containsError() && !first.containsError() && t != first) {
                c.report(
                    "types.builder.element",
                    "The ${what}s of $name have one type, which its context or a type argument can give: " +
                        "$what ${i + 2} is ${t.display()}, $what 1 ${first.display()}.",
                    x,
                )
            }
        }
        return first
    }

    private fun example(name: String): String = when (name) {
        "@arrOf" -> "Arr<Int32>"
        "@setOf" -> "Set<Int32>"
        "@mapOf" -> "Map<Str, Int32>"
        else -> "List<Int32>"
    }

    /** The written type arguments, which must be [n] or none; null (reported) otherwise. */
    private fun typeArgs(e: BuilderExpr, n: Int): List<KType>? {
        if (e.typeArgs.isEmpty()) {
            return emptyList()
        }
        if (e.typeArgs.size != n) {
            c.report(
                "types.builder.type-args",
                "@${e.kind.intrinsic} takes ${if (n == 1) "one type argument, its element's" else "two type arguments, its key's and its value's"}, not ${e.typeArgs.size}.",
                e,
            )
            return null
        }
        return e.typeArgs.map { c.typeOf(it) }
    }

    private fun elementsOnly(e: BuilderExpr, ctx: BodyContext, scope: Scope): KType {
        e.elements.forEach { c.exprs.synth(it, ctx, scope) }
        return KType.Error
    }

    private fun isKind(t: KType, kind: Builder): Boolean = when (kind) {
        Builder.LIST -> facts.isList(t)
        Builder.ARR -> facts.isArr(t)
        Builder.SET -> facts.isMagic(t, "Set")
        else -> false
    }

    private fun key(e: BuilderExpr, t: KType, what: String) {
        if (!isKeyType(t)) {
            c.report("types.type.key", "@${e.kind.intrinsic} makes ${t.display()} $what; $KEY_RULE.", e)
        }
    }
}
