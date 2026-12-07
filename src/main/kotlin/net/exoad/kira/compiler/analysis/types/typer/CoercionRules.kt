package net.exoad.kira.compiler.analysis.types.typer

import net.exoad.kira.compiler.analysis.types.*

import net.exoad.kira.compiler.frontend.parser.ast.expressions.Expr
import net.exoad.kira.compiler.frontend.parser.ast.literals.StringLiteral

/**
 * What a type is, asked the same way everywhere in phase C. A magic container is recognised
 * by its magic [ClassSymbol]'s name (`Maybe`, `Arr`, `View`, ...), never by a user class that
 * happens to share the name: that one is an ordinary nominal and shadows the builtin.
 */
internal class TypeFacts(private val builtins: Builtins) {
    /** The builtin name of a magic nominal (`Maybe`, `Arr`, `Str`'s class is not one: Str is its own KType). */
    fun magicName(t: KType): String? {
        val sym = (t as? KType.Nominal)?.sym as? ClassSymbol ?: return null
        return if (sym.kind == ClassKind.MAGIC) sym.name else null
    }

    fun isMagic(t: KType, name: String): Boolean = magicName(t) == name

    fun isMaybe(t: KType): Boolean = isMagic(t, "Maybe")

    /** `T` of `Maybe<T>`, else null. */
    fun maybeInner(t: KType): KType? = if (isMaybe(t)) (t as KType.Nominal).typeArgs().firstOrNull() else null

    fun maybeOf(inner: KType): KType = nominal("Maybe", inner)

    fun viewOf(element: KType): KType = nominal("View", element)

    fun mutViewOf(element: KType): KType = nominal("MutView", element)

    fun arrOf(element: KType): KType = nominal("Arr", element)

    fun tuple2Of(a: KType, b: KType): KType = nominal("T2", a, b)

    fun listOf(element: KType): KType = nominal("List", element)

    fun setOf(element: KType): KType = nominal("Set", element)

    fun mapOf(key: KType, value: KType): KType = nominal("Map", key, value)

    private fun nominal(name: String, vararg args: KType): KType {
        val cls = builtins.classFor(name) ?: return KType.Error
        return KType.Nominal(cls, args.map { TypeArg.Ty(it) })
    }

    /** `Arr<T>` or `Arr<T, N>`. */
    fun isArr(t: KType): Boolean = isMagic(t, "Arr")

    fun isFixedArr(t: KType): Boolean = isArr(t) && (t as KType.Nominal).constArgs().isNotEmpty()

    fun isList(t: KType): Boolean = isMagic(t, "List")

    fun isView(t: KType): Boolean = isMagic(t, "View")

    fun isMutView(t: KType): Boolean = isMagic(t, "MutView")

    fun isMap(t: KType): Boolean = isMagic(t, "Map")

    fun isStrBuf(t: KType): Boolean = isMagic(t, "StrBuf")

    /** The first type argument of a magic container (its element), else null. */
    fun elementOf(t: KType): KType? = (t as? KType.Nominal)?.typeArgs()?.firstOrNull()

    /** A user class (or an extern class): a reference type held by Rc. */
    fun isClass(t: KType): Boolean {
        val sym = (t as? KType.Nominal)?.sym as? ClassSymbol ?: return false
        return sym.kind == ClassKind.CLASS || sym.kind == ClassKind.OPAQUE
    }

    fun isTrait(t: KType): Boolean = (t as? KType.Nominal)?.sym is TraitSymbol

    fun isStruct(t: KType): Boolean = ((t as? KType.Nominal)?.sym as? ClassSymbol)?.kind == ClassKind.STRUCT

    /**
     * A type declared `Mutable<P>` (stage 4): a user type, a trait, or a stdlib one such as List; or a type parameter
     * bounded by one, which only Mutable types satisfy.
     */
    fun isMutableType(t: KType?, seen: MutableSet<TypeParamSymbol> = HashSet()): Boolean = when (t) {
        is KType.Nominal -> (t.sym as? TypeSymbol)?.isMutable == true
        is KType.Param -> seen.add(t.sym) && t.sym.bounds.any { isMutableType(it, seen) }
        else -> false
    }

    /**
     * Whether a value of [t] is shared and changes through any binding (stage 4's rule): a Mutable
     * type's value is held by reference, so `xs.add(v)` needs no Mutable binding, only `xs = ...` does.
     */
    fun shares(t: KType?): Boolean = isMutableType(t)

    /**
     * Whether a value of [t] changes, or holds one that does (stage 4's contagion): a Mutable type, or a Maybe, a
     * Result or a tuple of one. A type parameter, a function or a value type holds none it says.
     */
    fun carriesMutable(t: KType?, seen: MutableSet<KType> = HashSet()): Boolean {
        val n = t as? KType.Nominal ?: return false
        if (isMutableType(n)) return true
        val sym = n.sym as? ClassSymbol ?: return false
        if (sym.kind != ClassKind.MAGIC || !seen.add(n)) return false
        val wraps = sym.name == "Maybe" || sym.name == "Result" || Builtins.tupleArity(sym.name) != null
        return wraps && n.typeArgs().any { carriesMutable(it, seen) }
    }

    /**
     * A value whose copies share one object: a class or trait reference, a `Ref<T>` (D46), a
     * `Weak<T>`, an `Unsafe<T>`, a stdlib module's class (kira:sync's Atomic, an `Rc` as the
     * rule passes hold it). Writing through one does not write a copy. A type parameter
     * is one when a bound of it is a class: only that class and its subclasses satisfy the
     * bound, and every one is an `Rc`. A trait bound is not enough (a struct may implement
     * the trait, and a struct is copied).
     */
    fun isReference(t: KType): Boolean = when (t) {
        is KType.Param -> boundNominals(t).any { isClass(it) }
        else -> isClass(t) || isTrait(t) || isMagic(t, "Ref") || isMagic(t, "Weak") || isMagic(t, "Unsafe") ||
            ((t as? KType.Nominal)?.sym as? ClassSymbol)?.let { it.kind == ClassKind.MAGIC && it.name !in Builtins.NOMINAL_PARAMS } == true
    }

    /**
     * The nominal bounds of a type parameter, in declaration order, a bound that is itself a
     * type parameter replaced by its own bounds. A cycle (`<T: T>`, `<T: U, U: T>`, which
     * phase B does not refuse) contributes nothing past its first visit, so the walk ends.
     */
    fun boundNominals(p: KType.Param): List<KType.Nominal> {
        val out = mutableListOf<KType.Nominal>()
        val seen = HashSet<TypeParamSymbol>()
        fun walk(q: KType.Param) {
            if (!seen.add(q.sym)) {
                return
            }
            for (b in q.sym.bounds) {
                when (b) {
                    is KType.Nominal -> out.add(b)
                    is KType.Param -> walk(b)
                    else -> {}
                }
            }
        }
        walk(p)
        return out
    }

    /**
     * A literal type (C++ [basic.types]) on the gcc 11.4 floor, so a constant of it is
     * `inline constexpr` and a value of it can take part in a constant expression: the
     * scalars, `Bool`, `Char`, `Arr<T, N>` (std::array), a tuple or a `Maybe` of
     * literal types, `View`, `MutView`, `Unsafe`, and a struct whose fields are all literal.
     * Not `Str` (std::string), not `Arr<T>` or `List<T>` (std::vector: constexpr only from GCC
     * 12), not a Map, Set, Deque, StrBuf, class, trait or Fx: a global of one of those is
     * `inline const`, built at run time, and reading it is no constant. This is the same rule
     * the C++ emitter's CppDeclEmitter spells a global by; the two must agree.
     *
     * A generic struct's fields are read with the instance's type arguments (`Box<Int32>` is
     * literal, `Box<List<Int32>>` is not; a bare `T` is not). A struct that contains itself
     * (`Node { next: Maybe<Node> }`, `Tree { kids: Arr<Tree, 2> }`, through however many
     * others) has no C++ spelling at all, so it is no literal type; the walk keeps the path
     * of nominals it is inside and answers false on meeting one again, instead of recursing
     * without end. A struct met twice on separate branches (`P { a: V2, b: V2 }`) is asked
     * twice and answered from its fields both times.
     */
    fun isLiteralType(t: KType): Boolean = isLiteral(t, HashSet())

    private fun isLiteral(t: KType, path: MutableSet<KType>): Boolean = when (t) {
        is KType.Scalar -> true
        is KType.Nominal -> when (val sym = t.sym) {
            is ClassSymbol -> when {
                sym.kind == ClassKind.MAGIC -> when {
                    sym.name == Builtins.ARR && t.args.size >= 2 -> t.typeArgs().all { isLiteral(it, path) }
                    sym.name == "Maybe" || Builtins.tupleArity(sym.name) != null -> t.typeArgs().all { isLiteral(it, path) }
                    sym.name == "View" || sym.name == "MutView" || sym.name == "Unsafe" -> true
                    else -> false
                }
                sym.kind == ClassKind.STRUCT -> {
                    if (!path.add(t)) {
                        false
                    } else {
                        val sub = sym.typeParams.zip(t.typeArgs()).toMap()
                        val literal = sym.fields.all { isLiteral(it.type.substitute(sub), path) }
                        path.remove(t)
                        literal
                    }
                }
                else -> false
            }
            else -> false
        }
        else -> false
    }

    fun isInteger(t: KType): Boolean = t.prim?.isInteger == true

    fun isFloat(t: KType): Boolean = t.prim?.isFloat == true

    fun isNumeric(t: KType): Boolean = isInteger(t) || isFloat(t)

    /** A type parameter bounded by Num (`T: Num`, `T: IntNum`): its values are ordered like a number's. */
    fun isNumParam(t: KType): Boolean {
        val num = builtins.classFor("Num")?.let { KType.Nominal(it, emptyList()) } ?: return false
        return t is KType.Param && boundNominals(t).any { isSubtype(it, num) }
    }

    /**
     * A type that `"${e}"`, `e as Str` and the print family can format (D42): every scalar,
     * `Char`, `Bool` and `Str`.
     */
    fun isShowable(t: KType): Boolean = t is KType.Scalar || t == KType.Str

    /**
     * Every direct parent of [t] with [t]'s type arguments substituted: a class's superclass and
     * traits, a trait's parent traits. A magic class's parents count too (`Int32: Num`).
     */
    fun parents(t: KType.Nominal): List<KType.Nominal> {
        return when (val sym = t.sym) {
            is ClassSymbol -> {
                val sub = sym.typeParams.zip(t.typeArgs()).toMap()
                (listOfNotNull(sym.superclass) + sym.traits).map { it.substitute(sub) as KType.Nominal }
            }
            is TraitSymbol -> {
                val sub = sym.typeParams.zip(t.typeArgs()).toMap()
                sym.parents.map { it.substitute(sub) as KType.Nominal }
            }
            else -> emptyList()
        }
    }

    /** True when [from] is [to] or reaches it through [parents]. */
    fun isSubtype(from: KType.Nominal, to: KType.Nominal): Boolean {
        val seen = HashSet<KType>()
        val queue = ArrayDeque<KType.Nominal>()
        queue.add(from)
        while (queue.isNotEmpty()) {
            val n = queue.removeFirst()
            if (n == to) {
                return true
            }
            if (!seen.add(n)) {
                continue
            }
            queue.addAll(parents(n))
        }
        return false
    }

    /** The [TraitSymbol] or [ClassSymbol] a type-parameter bound names, satisfied by [t]? */
    fun satisfies(t: KType, bound: KType): Boolean {
        if (t == bound || t.containsError() || bound.containsError()) {
            return true
        }
        val boundNominal = bound as? KType.Nominal ?: return false
        val self: KType.Nominal = when (t) {
            is KType.Nominal -> t
            else -> builtins.classOf(t)?.let { cls ->
                KType.Nominal(cls, emptyList())
            } ?: return false
        }
        return isSubtype(self, boundNominal)
    }
}

/**
 * Whether a value of one type may stand where another is expected, and the implicit
 * conversion that makes it so (design 3.3): `null` into `Maybe<T>` ([Coercion.NoneOf]), a `T`
 * into `Maybe<T>` ([Coercion.WrapSome], at every use site), a class to its superclass or a
 * trait it implements ([Coercion.Upcast]), and an `Arr`/`List` (a place or a temporary) or a
 * `MutView` (or a string literal, for `View<Char>`) into a `View` ([Coercion.ToView]). Nothing else converts
 * implicitly: no numeric widening, no int to float.
 *
 * A `T` whose class is a subclass of `Maybe`'s inner type is one [Coercion.WrapSome] whose
 * `inner` differs from the expression's own type: the upcast is implied (a nullable Rc of the
 * base, in C++).
 */
internal class CoercionRules(private val c: PhaseC) {
    private val facts get() = c.facts

    sealed interface Fit {
        /** Already the expected type. */
        data object Same : Fit

        data class Coerce(val coercion: Coercion) : Fit

        /** Does not fit; [reason] explains why when there is more to say than the two types. */
        data class No(val reason: String? = null, val code: String = "types.assign.mismatch") : Fit
    }

    /** Whether [actual] fits [expected]. [e] is the expression (its shape and place matter for views). */
    fun fit(e: Expr, actual: KType, expected: KType): Fit {
        if (actual == expected || actual.containsError() || expected.containsError() || actual == KType.Never) {
            return Fit.Same
        }
        if (facts.isMaybe(expected)) {
            val inner = facts.maybeInner(expected) ?: return Fit.Same
            if (actual == KType.NullT) {
                return Fit.Coerce(Coercion.NoneOf(inner))
            }
            val actualInner = facts.maybeInner(actual)
            if (actualInner != null) {
                val a = actualInner as? KType.Nominal
                val b = inner as? KType.Nominal
                if (a != null && b != null && (facts.isClass(a) || facts.isTrait(a)) && facts.isSubtype(a, b)) {
                    return Fit.Coerce(Coercion.Upcast(actual, expected))
                }
                return Fit.No()
            }
            return when (val f = fit(e, actual, inner)) {
                Fit.Same -> Fit.Coerce(Coercion.WrapSome(inner))
                is Fit.Coerce -> if (f.coercion is Coercion.Upcast) Fit.Coerce(Coercion.WrapSome(inner)) else Fit.No(
                    "a value becomes a Maybe only as itself or through an upcast"
                )
                is Fit.No -> f
            }
        }
        if (actual == KType.NullT) {
            return Fit.No(
                "null is a value of Maybe<T> only; declare the slot as Maybe<${expected.display()}>",
                "types.null.not-maybe",
            )
        }
        if (actual is KType.Nominal && expected is KType.Nominal) {
            if ((facts.isClass(actual) || facts.isTrait(actual)) && (facts.isClass(expected) || facts.isTrait(expected))) {
                if (facts.isSubtype(actual, expected)) {
                    return Fit.Coerce(Coercion.Upcast(actual, expected))
                }
                return Fit.No()
            }
            if (facts.isStruct(actual) && facts.isTrait(expected) && facts.isSubtype(actual, expected)) {
                return Fit.No(
                    "struct ${actual.display()} implements ${expected.display()}, but a struct is not boxed into a trait " +
                        "value (D43); take it through a generic parameter bounded by the trait",
                    "types.assign.struct-to-trait",
                )
            }
        }
        if (facts.isView(expected)) {
            val element = facts.elementOf(expected) ?: return Fit.No()
            if ((facts.isArr(actual) || facts.isList(actual) || facts.isMutView(actual)) && facts.elementOf(actual) == element) {
                // A temporary lives to the end of the full-expression (C++ [class.temporary]); where the view
                // may go is ViewPass's rule (views are second-class, decision 4b).
                return Fit.Coerce(Coercion.ToView(actual))
            }
            if (actual == KType.Str && element == KType.CHAR && e is StringLiteral) {
                return Fit.Coerce(Coercion.ToView(KType.Str))
            }
            if (actual == KType.Str && element == KType.CHAR) {
                return Fit.No("a Str becomes a View<Char> explicitly, with s.view()")
            }
        }
        return Fit.No()
    }

    /**
     * Fits [e] (of type [actual]) into [expected]: records the coercion, or reports a mismatch at
     * [e] ([what] says where: "the return value", "argument 'x'"). Returns true when it fits.
     */
    fun assign(e: Expr, actual: KType, expected: KType, what: String): Boolean {
        return when (val f = fit(e, actual, expected)) {
            Fit.Same -> true
            is Fit.Coerce -> {
                c.model.coercions[e] = f.coercion
                true
            }
            is Fit.No -> {
                val base = "$what expects ${expected.display()}, but this is ${actual.display()}"
                val reason = f.reason ?: CastPrecedence(c.program).hint(e)
                c.report(f.code, if (reason != null) "$base: $reason." else "$base.", e)
                false
            }
        }
    }
}
