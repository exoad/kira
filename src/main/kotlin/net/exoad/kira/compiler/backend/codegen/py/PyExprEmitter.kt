package net.exoad.kira.compiler.backend.codegen.py

import net.exoad.kira.compiler.analysis.types.ArgBinding
import net.exoad.kira.compiler.frontend.parser.ast.AstTree
import net.exoad.kira.compiler.analysis.types.CallKind
import net.exoad.kira.compiler.analysis.types.Capture
import net.exoad.kira.compiler.analysis.types.ClassKind
import net.exoad.kira.compiler.analysis.types.ClassSymbol
import net.exoad.kira.compiler.analysis.types.Coercion
import net.exoad.kira.compiler.analysis.types.Conformance
import net.exoad.kira.compiler.analysis.types.ConstValue
import net.exoad.kira.compiler.analysis.types.ConversionKind
import net.exoad.kira.compiler.analysis.types.Effect
import net.exoad.kira.compiler.analysis.types.FieldInit
import net.exoad.kira.compiler.analysis.types.FieldSymbol
import net.exoad.kira.compiler.analysis.types.FnSymbol
import net.exoad.kira.compiler.analysis.types.Foreign
import net.exoad.kira.compiler.analysis.types.GlobalSymbol
import net.exoad.kira.compiler.analysis.types.KType
import net.exoad.kira.compiler.analysis.types.LocalSymbol
import net.exoad.kira.compiler.analysis.types.MemberRef
import net.exoad.kira.compiler.analysis.types.ParamSymbol
import net.exoad.kira.compiler.analysis.types.Prim
import net.exoad.kira.compiler.analysis.types.ResolvedCall
import net.exoad.kira.compiler.analysis.types.ResolvedInit
import net.exoad.kira.compiler.analysis.types.Symbol
import net.exoad.kira.compiler.analysis.types.display
import net.exoad.kira.compiler.analysis.types.prim
import net.exoad.kira.compiler.analysis.types.typeArgs
import net.exoad.kira.compiler.analysis.types.rules.CallReach
import net.exoad.kira.compiler.backend.codegen.cpp.CppBindingTable
import net.exoad.kira.compiler.frontend.parser.ast.ASTNode
import net.exoad.kira.compiler.frontend.parser.ast.declarations.Decl
import net.exoad.kira.compiler.frontend.parser.ast.elements.BinaryOp
import net.exoad.kira.compiler.frontend.parser.ast.elements.Identifier
import net.exoad.kira.compiler.frontend.parser.ast.elements.UnaryOp
import net.exoad.kira.compiler.frontend.parser.ast.expressions.ArrayIndexExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.AssignmentExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.BinaryExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.CompoundAssignmentExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.Expr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.FunctionCallExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.IfExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.IntrinsicExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.LambdaExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.MemberAccessExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.NoExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.ObjectInitExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.PrimInitExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.PlaceAssignmentExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.RangeExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.ThisExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.ThrowExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.TryExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.TypeCastExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.TypeCheckExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.UnaryExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.WithExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.Builder
import net.exoad.kira.compiler.frontend.parser.ast.expressions.BuilderExpr
import net.exoad.kira.compiler.frontend.parser.ast.literals.CharLiteral
import net.exoad.kira.compiler.frontend.parser.ast.literals.FloatLiteral
import net.exoad.kira.compiler.frontend.parser.ast.literals.IntegerLiteral
import net.exoad.kira.compiler.frontend.parser.ast.literals.InterpolatedStringLiteral
import net.exoad.kira.compiler.frontend.parser.ast.literals.InterpolationPart
import net.exoad.kira.compiler.frontend.parser.ast.literals.NullLiteral
import net.exoad.kira.compiler.frontend.parser.ast.literals.StringLiteral
import net.exoad.kira.compiler.frontend.parser.ast.statements.Statement
import java.math.BigInteger
import java.util.Collections
import java.util.IdentityHashMap

/**
 * The expression half of the py target: every expression form, its precedence and the
 * places it may occupy, as extension functions on [PyModuleEmitter].
 */
internal fun PyModuleEmitter.wrap(p: Py, need: Int): String = if (p.prec < need) "(${p.text})" else p.text

internal fun PyModuleEmitter.infix(l: Py, sym: String, r: Py, prec: Int): Py = Py("${wrap(l, prec)} $sym ${wrap(r, prec + 1)}", prec)

internal fun PyModuleEmitter.call(name: String, vararg args: String): Py {
    if (name.startsWith("_k_")) {
        helpers.add(name)
    }
    return Py("$name(${args.joinToString(", ")})", PyPrec.POSTFIX)
}

internal fun PyModuleEmitter.typeOf(e: Expr): KType? = model.typeOrNull(e) ?: run {
    refuse(e, "an untyped expression")
    null
}

/**
 * [e] with the implicit conversion the typer recorded applied. A List, Arr or MutView becomes
 * a View as itself: the view's reader indexes it, and from and slice make memoryviews of it.
 * A MutView of any element read only as a View (`sum(xs.from(1))` on a `mut` List) is one.
 */
internal fun PyModuleEmitter.expr(e: Expr, f: Frame): Py {
    val c = model.coercion(e)
    when (c) {
        is Coercion.WrapSome -> if (isMaybe(c.inner)) return refusePy(e, "a Maybe of a Maybe")
        is Coercion.NoneOf -> return Py("None", PyPrec.ATOM)
        is Coercion.ToView -> if (c.from == KType.Str) return refusePy(e, "a Str as a View<Char> (text is a Str on the py target)")
        is Coercion.FnRef -> return fnValue(c.fn, e)
        is Coercion.StrConstReceiver, null -> {}
        else -> return refusePy(e, "the conversion ${c.javaClass.simpleName}")
    }
    val t = model.typeOrNull(e)
    if (t != null) {
        val held = if (c is Coercion.ToView && magicName(t) == "MutView") (t as KType.Nominal).typeArgs().firstOrNull() ?: t else t
        unsupportedType(held)?.let { return decision(e) ?: refusePy(e, it) }
    }
    return raw(e, f)
}

/**
 * [e] as a value that goes on (D44: a List or a Map is a value). A Python list or dict is shared
 * by every name given it, so one is copied where a second name could see a write: stored from
 * any variable, and returned from anything but a local, which dies. An argument is copied
 * only when something may write it before the callee is done with it, as the C++ target's
 * copy policy decides: a field, a `mut` global or a `mut` parameter when the callee may write
 * what its caller sees ([calleeWrites]: not CONFINED, or handed a `mut` operand) or a
 * sibling in [later] is IMPURE; a local only when a sibling writes it by name (a `mut`
 * argument, a `mut fx` on it, a MutView of it), as nothing else reaches another function's
 * locals; a by-value parameter or a constant never, as nothing may write either. A
 * constant stored into a constant is shared. A call or a construction makes a List no one
 * else holds. A List given as a View is lent, never copied (ViewPass keeps any IMPURE call
 * away from a view of a shared place).
 */
internal fun PyModuleEmitter.asValue(e: Expr, f: Frame, use: Use, later: List<Expr> = emptyList(), calleeWrites: Boolean = true): Py {
    val v = expr(e, f)
    val t = model.typeOrNull(e) ?: return v
    if (!holdsValue(t) || model.coercion(e) is Coercion.ToView) {
        return v
    }
    val shared = calleeWrites || later.any { model.effect(it) == Effect.IMPURE }
    return if (copies(e, use, later, shared, f)) copyOf(v, t) else v
}

/**
 * Whether the call [rc] may write a field or global it is given while it runs (C++'s W3):
 * it is not CONFINED (`CallReach.confined`: it may write what its caller sees, or run code
 * the checker does not see), or it has a `mut` operand of its own, a `mut` argument or a
 * MutView it is handed, which may be that field.
 */
internal fun PyModuleEmitter.callWrites(rc: ResolvedCall): Boolean =
    !CallReach.confined(rc, model) || rc.args.any { a ->
        a is ArgBinding.Given && (a.byRef || (magicName(model.typeOrNull(a.expr)) == "MutView" && model.coercion(a.expr) !is Coercion.ToView))
    }

internal fun PyModuleEmitter.copies(e: Expr, use: Use, later: List<Expr>, sharedWritten: Boolean, f: Frame): Boolean = when (e) {
    // A capture is the closure's own: nothing writes it, and it outlives every call (D74).
    is Identifier -> if (model.symbolOf(e)?.let { it in f.captured } == true) use != Use.ARG else when (val sym = model.symbolOf(e)) {
        is LocalSymbol -> when (use) {
            Use.ARG -> later.any { writesByName(it, sym) }
            Use.RETURN -> sym in elementBound
            else -> true
        }
        is ParamSymbol -> if (sym.byRef) use != Use.ARG || sharedWritten else use != Use.ARG
        is GlobalSymbol -> when {
            sym.isMut -> use != Use.ARG || sharedWritten
            else -> use == Use.STORE || use == Use.RETURN
        }
        is FieldSymbol -> use != Use.ARG || sharedWritten
        else -> false
    }
    is MemberAccessExpr -> (model.member(e) is MemberRef.Field || borrows(e)) && (use != Use.ARG || sharedWritten)
    is ArrayIndexExpr, is ThisExpr -> use != Use.ARG || sharedWritten
    is FunctionCallExpr -> borrows(e) && (use != Use.ARG || sharedWritten)
    // A def's arms ([valueFn]) return copies already.
    is IfExpr -> !statementArms(e) && listOfNotNull(branchValue(e.thenBranch), branchValue(e.elseBranch)).any { copies(it, use, later, sharedWritten, f) }
    else -> false
}

/** A magic accessor gives what its receiver holds, not a value of its own (kira::unwrap's `const T&`). */
internal fun PyModuleEmitter.borrows(e: Expr): Boolean {
    val c = e as? FunctionCallExpr ?: (e as? MemberAccessExpr)?.member as? FunctionCallExpr ?: return false
    val rc = model.call(c) ?: return false
    return rc.kind == CallKind.MAGIC && rc.fn?.name in BORROWERS
}

/** Whether [e] writes the local [sym] by name, the only way a sibling argument can write a local (C++'s NAMED test). */
internal fun PyModuleEmitter.writesByName(e: ASTNode, sym: Symbol): Boolean {
    var writes = false
    AstTree.walk(e) { n ->
        if (writes || n !is Expr) {
            return@walk
        }
        val assigned = when (n) {
            is AssignmentExpr -> n.target
            is CompoundAssignmentExpr -> n.left
            is PlaceAssignmentExpr -> n.target
            else -> null
        }
        var place = assigned
        while (place is ArrayIndexExpr) {
            place = place.originExpr
        }
        if (place is Identifier && model.symbolOf(place) === sym) {
            writes = true
        }
        if (magicName(model.typeOrNull(n)) == "MutView" && rootedAt(n, sym)) {
            writes = true
        }
        val rc = (n as? FunctionCallExpr)?.let { model.call(it) } ?: return@walk
        if (rc.fn?.isMutMethod == true && rc.receiver?.let { rootedAt(it, sym) } == true) {
            writes = true
        }
        if (rc.args.any { it is ArgBinding.Given && it.byRef && rootedAt(it.expr, sym) }) {
            writes = true
        }
    }
    return writes
}

/** Whether [e] is the local [sym] or a view lent from it (`xs.from(1)`, `xs.view().slice(0, 2)`). */
internal fun PyModuleEmitter.rootedAt(e: Expr, sym: Symbol): Boolean = when (e) {
    is Identifier -> model.symbolOf(e) === sym
    is MemberAccessExpr -> (e.member as? FunctionCallExpr)?.let { rootedAt(it, sym) } ?: false
    is FunctionCallExpr -> model.call(e)?.let { rc -> rc.fn?.name in LENDERS && rc.receiver?.let { rootedAt(it, sym) } == true } ?: false
    else -> false
}

internal fun PyModuleEmitter.copyOf(v: Py, t: KType, depth: Int = 0): Py {
    val args = (t as? KType.Nominal)?.typeArgs().orEmpty()
    val d = depth
    return when {
        isMap(t) -> if (holdsValue(args[1])) {
            Py("{_k_k$d: ${copyOf(Py("_k_v$d", PyPrec.ATOM), args[1], d + 1).text} for _k_k$d, _k_v$d in ${wrap(v, PyPrec.POSTFIX)}.items()}", PyPrec.ATOM)
        } else {
            call("dict", v.text)
        }
        isBytes(t) -> call("bytearray", v.text)
        isSet(t) -> call("dict", v.text)
        isQueue(t) -> {
            val items = when {
                isStruct(args[0]) -> clones(v, args[0])
                holdsValue(args[0]) -> "[${copyOf(Py("_k_e$d", PyPrec.ATOM), args[0], d + 1).text} for _k_e$d in ${wrap(v, PyPrec.OR + 1)}]"
                else -> v.text
            }
            Py("${helper("_k_collections")}.deque($items)", PyPrec.POSTFIX)
        }
        (isList(t) || isStack(t)) && isStruct(args[0]) -> call("list", clones(v, args[0]))
        isList(t) || isStack(t) -> if (holdsValue(args[0])) {
            Py("[${copyOf(Py("_k_e$d", PyPrec.ATOM), args[0], d + 1).text} for _k_e$d in ${wrap(v, PyPrec.OR + 1)}]", PyPrec.ATOM)
        } else {
            call("list", v.text)
        }
        isStruct(t) -> Py("${wrap(v, PyPrec.POSTFIX)}._k_clone()", PyPrec.POSTFIX)
        isMaybe(t) -> call("_k_mcopy", v.text, "lambda _k_m$d: ${copyOf(Py("_k_m$d", PyPrec.ATOM), args[0], d + 1).text}")
        else -> v
    }
}

/** `_k_map(Pt._k_clone, xs)`: a comprehension is a frame of its own before 3.12, which halved how deep a tree of structs could be copied. */
internal fun PyModuleEmitter.clones(v: Py, element: KType): String {
    val s = (element as KType.Nominal).sym as ClassSymbol
    return "${helper("_k_map")}(${structClass(s, s.decl ?: module.source.ast) ?: "None"}._k_clone, ${v.text})"
}

internal fun PyModuleEmitter.raw(e: Expr, f: Frame): Py {
    literal(e)?.let { return it }
    return when (e) {
        is StringLiteral -> Py(pyString(e.value), PyPrec.ATOM)
        is CharLiteral -> Py(e.value.toString(), PyPrec.ATOM)
        is InterpolatedStringLiteral -> interpolation(e, f)
        is NullLiteral -> Py("None", PyPrec.ATOM)
        is IntrinsicExpr -> refusePy(e, "the intrinsic @${e.intrinsicKey.name}")
        is Identifier -> identifier(e, f)
        is ThisExpr -> if (f.cls != null) Py("self", PyPrec.ATOM) else refusePy(e, "this outside a method")
        is MemberAccessExpr -> member(e, f)
        is FunctionCallExpr -> callExpr(e, f)
        is PrimInitExpr -> expr(e.value, f)
        is ObjectInitExpr -> construction(e, f)
        is RangeExpr -> if (e.exclusive) {
            call("_k_Range", wrap(expr(e.begin, f), PyPrec.TERNARY), wrap(expr(e.end, f), PyPrec.TERNARY), "True")
        } else {
            call("_k_Range", wrap(expr(e.begin, f), PyPrec.TERNARY), wrap(expr(e.end, f), PyPrec.TERNARY))
        }
        is ArrayIndexExpr -> index(e, f)
        is BinaryExpr -> binary(e, f)
        is UnaryExpr -> unary(e, f)
        is TypeCastExpr -> cast(e, f)
        is TypeCheckExpr -> conformance(e, f)
        is IfExpr -> if (statementArms(e)) valueFn(e, f) else ternary(e, f)
        is TryExpr -> if (e.isValue) valueFn(e, f) else refusePy(e, "a try statement used as a value")
        is BuilderExpr -> builder(e, f)
        is LambdaExpr -> lambda(e, f)
        is WithExpr -> withExpr(e, f)
        is ThrowExpr -> call("_k_throw", wrap(expr(e.value, f), PyPrec.TERNARY))
        else -> refusePy(e, "the expression ${e.javaClass.simpleName.removeSuffix("Expr").removeSuffix("Literal")}")
    }
}

/**
 * A builder as the List, Arr, Set or Map the typer gave it: a list (a bytearray of UInt8), a
 * Set's dict of keys, a Map's dict; each value a copy, in Kira's order (a dict reads a key before its value).
 */
internal fun PyModuleEmitter.builder(e: BuilderExpr, f: Frame): Py {
    val t = typeOf(e) ?: return Py("None", PyPrec.ATOM)
    val stored = { x: Expr -> wrap(asValue(x, f, Use.STORE), PyPrec.TERNARY) }
    return when {
        isSet(t) -> if (e.elements.isEmpty()) Py("{}", PyPrec.ATOM) else Py("dict.fromkeys([${e.elements.joinToString(", ") { stored(it) }}])", PyPrec.POSTFIX)
        isMap(t) -> Py("{${e.elements.chunked(2).joinToString(", ") { (k, v) -> "${wrap(expr(k, f), PyPrec.TERNARY)}: ${stored(v)}" }}}", PyPrec.ATOM)
        !isList(t) -> refusePy(e, "a builder of ${article(t.display())}")
        else -> {
            val items = e.elements.joinToString(", ") { stored(it) }
            if (isBytes(t)) call("bytearray", "($items${if (e.elements.size == 1) "," else ""})") else Py("[$items]", PyPrec.ATOM)
        }
    }
}

/**
 * `receiver with { ... }`: the receiver (a copy when the typer says so) into a temporary, the
 * block, the copy's `initially` again, each a line before the statement; the value is the temporary.
 * A local or parameter edited in place is used by its own name, with no temporary.
 */
internal fun PyModuleEmitter.withExpr(e: WithExpr, f: Frame): Py {
    val info = model.withs[e] ?: return refusePy(e, "a `with` the typer did not resolve")
    val pre = f.pre ?: return refusePy(e, "a `with` outside a statement")
    val t = typeOf(e) ?: return Py("None", PyPrec.ATOM)
    if (info.direct != null) {
        val receiver = expr(e.receiver, f)
        f.scopes.addLast(HashSet())
        e.body.forEach { pre += stmt(it, f) }
        f.scopes.removeLast()
        return receiver
    }
    val temp = local(info.temp.name)
    val receiver = if (info.declares) asValue(e.receiver, f, Use.STORE) else expr(e.receiver, f)
    pre += when {
        !info.copy || e.receiver is ObjectInitExpr || e.receiver is WithExpr -> "$temp = ${receiver.text}"
        isStruct(t) -> "$temp = ${copyOf(receiver, t).text}"
        else -> "$temp = ${wrap(receiver, PyPrec.POSTFIX)}._k_clone()"
    }
    f.scopes.addLast(HashSet())
    e.body.forEach { pre += stmt(it, f) }
    f.scopes.removeLast()
    if (info.reinit) {
        pre += "$temp._k_initially()"
    }
    return Py(temp, PyPrec.ATOM)
}

/** A field of a `with`'s receiver named bare in its block: through the receiver's temporary. */
internal fun PyModuleEmitter.withField(id: Identifier, field: FieldSymbol, f: Frame): String? =
    model.withMembers[id]?.let { model.withs[it] }?.let {
        if (it.direct != null) "${wrap(expr(it.self, f), PyPrec.POSTFIX)}.${pyName(field)}" else "${local(it.temp.name)}.${pyName(field)}"
    }

/** A field of a test block's identity named bare in it: through the block's subject. */
internal fun PyModuleEmitter.testField(id: Identifier, field: FieldSymbol, f: Frame): String? =
    model.testMembers[id]?.let { model.tests[it] }?.let { "${wrap(expr(it.self, f), PyPrec.POSTFIX)}.${pyName(field)}" }

/**
 * A lambda (D74): a module-level def, or a factory of its captures run where the lambda is, so
 * each closure holds the copies C++'s `[k]`, `[c_k = k]` and `[*this]` take.
 */
internal fun PyModuleEmitter.lambda(l: LambdaExpr, f: Frame): Py {
    val fnType = model.typeOrNull(l) as? KType.Fn ?: return refusePy(l, "a lambda the typer did not resolve")
    val captures = model.captures(l) ?: return refusePy(l, "a lambda without its captures")
    val owner = f.cls
    val receiver = captures.any { it is Capture.This }
    val copyThis = receiver && owner?.kind == ClassKind.STRUCT
    val inner = Frame(if (receiver) owner else null, null, lambda = true)
    val names = mutableListOf<String>()
    val values = mutableListOf<String>()
    captures.forEach { c ->
        when (c) {
            is Capture.Value -> {
                val sym = c.symbol
                val t = (sym as? LocalSymbol)?.type ?: (sym as? ParamSymbol)?.type ?: return refusePy(l, "a capture of '${sym.name}'")
                names += local(sym.name)
                values += if (sym in f.captured || !holdsValue(t)) local(sym.name) else copyOf(Py(local(sym.name), PyPrec.ATOM), t).text
                inner.captured += sym
                inner.scopes.first().add(sym.name)
            }
            is Capture.Field -> if (!copyThis) {
                val outer = f.fieldNames[c.field]
                val name = outer ?: "_k_c_${c.field.name}"
                names += name
                values += outer ?: (fieldOfThis(c.field, l, f) ?: "None").let { v ->
                    if (!f.lambda && holdsValue(c.field.type)) copyOf(Py(v, PyPrec.POSTFIX), c.field.type).text else v
                }
                inner.fieldNames[c.field] = name
            }
            is Capture.This -> {
                names += "self"
                values += if (copyThis && !f.lambda) "self._k_clone()" else "self"
            }
        }
    }
    val params = l.def.parameters.mapIndexed { i, p ->
        val name = p.name.value
        val sym = model.declSymbol(p) as? ParamSymbol
        val t = sym?.type ?: fnType.params.getOrNull(i)?.type ?: KType.Error
        checkLocal(name, p)
        checkType(t, p, "the parameter '$name'")
        if (sym?.byRef == true && !byReference(t)) {
            refuse(p, "the mut parameter '$name': ${t.display()} (only a List, a Map, a struct or a class is passed by reference)")
        }
        if (sym?.byRef == true && isClassRef(t) && rebinds(l.def.body.orEmpty(), sym)) {
            refuse(p, "a new ${t.display()} assigned to the mut parameter '$name' (Python cannot give the caller's variable another object)")
        }
        inner.scopes.first().add(name)
        local(name)
    }
    checkType(fnType.ret, l, "the return type of a lambda")
    val index = shared.lambdas.size
    val name = "_k_lam$index"
    shared.lambdas += emptyList<String>()
    val statement = statementCall
    statementCall = null
    val body = mutableListOf<String>()
    assignedGlobals(l.def.body.orEmpty()).takeIf { it.isNotEmpty() }?.let { body += "global ${it.joinToString(", ")}" }
    body += block(l.def.body.orEmpty(), inner)
    statementCall = statement
    if (names.isEmpty()) {
        shared.lambdas[index] = listOf("def $name(${params.joinToString(", ")}):") + indent(body)
        return Py(name, PyPrec.ATOM)
    }
    val fn = listOf("def _k_fn(${params.joinToString(", ")}):") + indent(body) + "return _k_fn"
    shared.lambdas[index] = listOf("def $name(${names.joinToString(", ")}):") + indent(fn)
    return Py("$name(${values.joinToString(", ")})", PyPrec.POSTFIX)
}

/** A numeric literal, with any sign before it, as its recorded type spells it; else null. */
internal fun PyModuleEmitter.literal(e: Expr): Py? {
    var negative = false
    var lit: Expr = e
    while (lit is UnaryExpr && (lit.operator == UnaryOp.NEG || lit.operator == UnaryOp.POS)) {
        negative = negative xor (lit.operator == UnaryOp.NEG)
        lit = lit.operand
    }
    if (lit !is IntegerLiteral && lit !is FloatLiteral) {
        return null
    }
    val t = model.typeOrNull(e)
    t?.let { unsupportedType(it) }?.let { return refusePy(e, it) }
    val float = t?.prim?.isFloat == true || lit is FloatLiteral
    val magnitude = when {
        lit is FloatLiteral -> floatText(lit.value)
        float -> floatText((lit as IntegerLiteral).value.toDouble())
        else -> ((model.const(lit) as? ConstValue.IntConst)?.value ?: BigInteger.valueOf((lit as IntegerLiteral).value)).toString()
    }
    val text = if (magnitude.startsWith("-")) magnitude.removePrefix("-").also { negative = !negative } else magnitude
    return if (negative) Py("-$text", PyPrec.UNARY) else Py(text, PyPrec.ATOM)
}

internal fun PyModuleEmitter.identifier(id: Identifier, f: Frame): Py = when (val sym = model.symbolOf(id)) {
    is LocalSymbol -> testSubjects[sym] ?: Py(local(sym.name), PyPrec.ATOM)
    is ParamSymbol -> Py(local(sym.name), PyPrec.ATOM)
    is FieldSymbol -> (withField(id, sym, f) ?: testField(id, sym, f) ?: fieldOfThis(sym, id, f))?.let { Py(it, PyPrec.POSTFIX) } ?: Py("None", PyPrec.ATOM)
    is GlobalSymbol -> globalRead(sym, id)
    is FnSymbol -> fnValue(sym, id)
    else -> refusePy(id, "the name '${id.value}'")
}

/** A function as a value is its Python function (D74). */
internal fun PyModuleEmitter.fnValue(fn: FnSymbol, at: Expr): Py {
    unsupportedType(fn.fnType)?.let { return refusePy(at, it) }
    return ref(fn, at)?.let { Py(it, if ('.' in it) PyPrec.POSTFIX else PyPrec.ATOM) } ?: Py("None", PyPrec.ATOM)
}

internal fun PyModuleEmitter.globalRead(sym: GlobalSymbol, at: Expr): Py = when {
    sym.module.isStdlib && sym.foreign is Foreign.Magic -> when (sym.name) {
        "true" -> Py("True", PyPrec.ATOM)
        "false" -> Py("False", PyPrec.ATOM)
        "null" -> Py("None", PyPrec.ATOM)
        else -> refusePy(at, "the magic value '${sym.name}'")
    }
    sym.module.isStdlib -> folded(sym)?.let { Py(it, if (it.startsWith("-")) PyPrec.UNARY else PyPrec.ATOM) }
        ?: refusePy(at, "the stdlib's global '${sym.name}'")
    else -> ref(sym, at)?.let { Py(it, if (sym.module === module) PyPrec.ATOM else PyPrec.POSTFIX) } ?: Py("None", PyPrec.ATOM)
}

/** `self.f` for a field of the class whose method or `initially` is being written. */
internal fun PyModuleEmitter.fieldOfThis(field: FieldSymbol, at: Expr, f: Frame): String? {
    f.fieldNames[field]?.let { return it }
    if (f.cls == null || field.owner !== f.cls) {
        return refuseText(at, "the field '${field.name}' outside its class")
    }
    return "self.${pyName(field)}"
}

internal fun PyModuleEmitter.member(e: MemberAccessExpr, f: Frame): Py {
    (e.member as? FunctionCallExpr)?.let { c -> if (model.call(c) != null) return callExpr(c, f) }
    return when (val m = model.member(e)) {
        is MemberRef.ModuleMember -> when (val sym = m.symbol) {
            is GlobalSymbol -> globalRead(sym, e)
            is FnSymbol -> fnValue(sym, e)
            else -> refusePy(e, "the name '${sym.name}'")
        }
        is MemberRef.Field -> {
            val ot = typeOf(e.origin) ?: return Py("None", PyPrec.ATOM)
            when {
                magicName(ot) == "Maybe" && m.field.name == "value" -> {
                    val b = bindings.lookup("Maybe.unwrap") ?: return refusePy(e, "Maybe.value (no py binding)")
                    bound(b, { prec -> wrap(expr(e.origin, f), prec) }, emptyList(), f)
                }
                magicName(ot) == "Result" && (m.field.name == "value" || m.field.name == "error") -> {
                    val key = if (m.field.name == "value") "Result.unwrap" else "Result.unwrapErr"
                    val b = bindings.lookup(key) ?: return refusePy(e, "Result.${m.field.name} (no py binding)")
                    bound(b, { prec -> wrap(expr(e.origin, f), prec) }, emptyList(), f)
                }
                hasFields(m.field.owner) -> Py("${wrap(objectOf(e.origin, f), PyPrec.POSTFIX)}.${pyName(m.field)}", PyPrec.POSTFIX)
                isRefCell(m.field.owner) -> Py("${wrap(expr(e.origin, f), PyPrec.POSTFIX)}.value", PyPrec.POSTFIX)
                isTuple(ot) -> Py("${wrap(expr(e.origin, f), PyPrec.POSTFIX)}[${m.field.index}]", PyPrec.POSTFIX)
                else -> refusePy(e, "the field ${m.field.owner.name}.${m.field.name}")
            }
        }
        else -> refusePy(e, "this member access")
    }
}

/** The object a member is read through: `self` for `this`, else the value. */
internal fun PyModuleEmitter.objectOf(origin: Expr, f: Frame): Py =
    if (origin is ThisExpr && f.cls != null) Py("self", PyPrec.ATOM) else expr(origin, f)

/**
 * A List or Map as the receiver of its method, the container of an index or a `mut` argument:
 * the variable or field itself, never copied; any other expression (a call) is its own.
 */
internal fun PyModuleEmitter.listPlace(e: Expr, f: Frame): String? = when (e) {
    is Identifier -> when (val sym = model.symbolOf(e)) {
        is LocalSymbol, is ParamSymbol -> local(sym.name)
        is FieldSymbol -> withField(e, sym, f) ?: testField(e, sym, f) ?: fieldOfThis(sym, e, f)
        is GlobalSymbol -> ref(sym, e)
        else -> refuseText(e, "this List")
    }
    is MemberAccessExpr -> when (val m = model.member(e)) {
        is MemberRef.ModuleMember -> (m.symbol as? GlobalSymbol)?.let { ref(it, e) } ?: refuseText(e, "this List")
        is MemberRef.Field -> when {
            hasFields(m.field.owner) -> "${wrap(objectOf(e.origin, f), PyPrec.POSTFIX)}.${pyName(m.field)}"
            isRefCell(m.field.owner) -> "${wrap(expr(e.origin, f), PyPrec.POSTFIX)}.value"
            // A Maybe is its value itself, so readFile(p).value.size() reads the List it holds.
            magicName(model.typeOrNull(e.origin)) == "Maybe" -> wrap(expr(e, f), PyPrec.POSTFIX)
            else -> refuseText(e, "this List")
        }
        else -> wrap(expr(e, f), PyPrec.POSTFIX)
    }
    else -> wrap(expr(e, f), PyPrec.POSTFIX)
}

internal fun PyModuleEmitter.callExpr(c: FunctionCallExpr, f: Frame): Py {
    val rc = model.call(c) ?: return refusePy(c, "a call the typer did not resolve")
    val fn = rc.fn
    val userCall = (rc.kind == CallKind.FREE || rc.kind == CallKind.METHOD) && fn != null && fn.foreign == null && fn.body != null
    val paramType = { i: Int -> if (rc.kind == CallKind.FN_VALUE) (rc.args[i] as? ArgBinding.Given)?.expr?.let { model.typeOrNull(it) } else fn?.params?.getOrNull(i)?.type }
    rc.args.forEachIndexed { i, a ->
        if (a is ArgBinding.Given && a.byRef && !((userCall || rc.kind == CallKind.FN_VALUE) && paramType(i)?.let { byReference(it) } == true)) {
            return refusePy(c, "a mut argument to '${fn?.name ?: c.name}' (only a List, a Map, a struct or a class given to a Kira function is passed by reference)")
        }
    }
    return when (rc.kind) {
        CallKind.PRINT -> trace(c, rc, f)
        CallKind.FREE -> when {
            fn == null || !userCall -> refusePy(c, "a call of '${fn?.name ?: c.name}'")
            else -> ref(fn, c)?.let { Py("$it(${userArgs(c, rc, f)})", PyPrec.POSTFIX) } ?: Py("None", PyPrec.ATOM)
        }
        CallKind.METHOD -> {
            if (fn != null && isRuntimeStruct(fn.owner) && fn.body != null && rc.receiver != null) {
                // A Kira-bodied method of a runtime struct (Range.contains) is the runtime class's own.
                return Py("${wrap(objectOf(rc.receiver, f), PyPrec.POSTFIX)}.${fn.name}(${userArgs(c, rc, f)})", PyPrec.POSTFIX)
            }
            if (fn == null || !isUserClass(fn.owner)) {
                return refusePy(c, "this method call")
            }
            val receiver = rc.receiver
            val obj = when {
                rc.implicitThis || receiver == null || receiver is ThisExpr -> if (f.cls != null) "self" else return refusePy(c, "a method call outside a method")
                else -> wrap(objectOf(receiver, f), PyPrec.POSTFIX)
            }
            Py("$obj.${pyName(fn)}(${userArgs(c, rc, f)})", PyPrec.POSTFIX)
        }
        CallKind.MAGIC -> magicCall(c, rc, f)
        CallKind.EXTERN -> externCall(c, rc, f)
        CallKind.FN_VALUE -> fnValueCall(c, rc, f)
        else -> refusePy(c, "a ${rc.kind.name.lowercase().replace('_', ' ')} call")
    }
}

/** An extern's wrapper (D67), or the declaring module's wrapper of an opaque handle's method with the handle first (D70). */
internal fun PyModuleEmitter.externCall(c: FunctionCallExpr, rc: ResolvedCall, f: Frame): Py {
    val fn = rc.fn ?: return refusePy(c, "this extern call")
    val owner = fn.owner as? ClassSymbol
    val receiver = rc.receiver
    val name = when {
        owner == null && fn.foreign is Foreign.Extern -> ref(fn, c)
        owner?.kind == ClassKind.OPAQUE && receiver != null ->
            if (owner.module === module) opaqueWrapper(owner, fn) else alias(owner.module, c)?.let { "$it.${opaqueWrapper(owner, fn)}" }
        else -> return refusePy(c, "a call of '${fn.name}', whose body C++ supplies")
    } ?: return Py("None", PyPrec.ATOM)
    val args = listOfNotNull(receiver?.let { wrap(expr(it, f), PyPrec.TERNARY) }, userArgs(c, rc, f).ifEmpty { null })
    return Py("$name(${args.joinToString(", ")})", PyPrec.POSTFIX)
}

/** A call through an Fx value (D74): the callee first (D33), its arguments copied as for a callee that may write anything. */
internal fun PyModuleEmitter.fnValueCall(c: FunctionCallExpr, rc: ResolvedCall, f: Frame): Py {
    val callee = wrap(expr(c.name, f), PyPrec.POSTFIX)
    val given = rc.args.map { it as? ArgBinding.Given ?: return refusePy(c, "an Fx call without its arguments") }
    val args = given.mapIndexed { at, b ->
        if (b.byRef) listPlace(b.expr, f) ?: "None" else wrap(asValue(b.expr, f, Use.ARG, given.drop(at + 1).map { it.expr }), PyPrec.TERNARY)
    }
    return Py("$callee(${args.joinToString(", ")})", PyPrec.POSTFIX)
}

/** A user function's arguments as written: positionally, then by name, in source order (D33). */
internal fun PyModuleEmitter.userArgs(c: FunctionCallExpr, rc: ResolvedCall, f: Frame): String {
    val fn = rc.fn ?: return ""
    val named: Set<Expr> = Collections.newSetFromMap(IdentityHashMap<Expr, Boolean>()).apply { c.namedParameters.forEach { add(it.value) } }
    val parts = mutableListOf<String>()
    var sawNamed = false
    val given = rc.sourceOrder.mapNotNull { k -> (rc.args[k] as? ArgBinding.Given)?.let { k to it } }
    val writes = callWrites(rc)
    given.forEachIndexed { at, (k, b) ->
        val text = if (b.byRef) {
            listPlace(b.expr, f) ?: "None"
        } else {
            wrap(asValue(b.expr, f, Use.ARG, given.drop(at + 1).map { it.second.expr }, writes), PyPrec.TERNARY)
        }
        if (b.expr in named) {
            sawNamed = true
            parts += "${pyParam(fn.params[k].name)}=$text"
        } else {
            if (sawNamed) {
                refuse(b.expr, "a positional argument after a named one")
            }
            parts += text
        }
    }
    rc.args.filterIsInstance<ArgBinding.Default>().forEach { d ->
        val value = d.param.default
        if (value != null && pyDefault(d.param) == null) {
            parts += "${pyParam(d.param.name)}=${wrap(asValue(value, f, Use.ARG, emptyList(), false), PyPrec.TERNARY)}"
        }
    }
    return parts.joinToString(", ")
}

/** A magic call's py binding and the key it is under, the nearest of [CppBindingTable.keysFor]'s. */
internal fun PyModuleEmitter.bindingOf(fn: FnSymbol, receiver: Expr?): Pair<String, PyBinding>? =
    CppBindingTable.keysFor(fn, receiver?.let { model.typeOrNull(it) }, program).firstNotNullOfOrNull { k -> bindings.lookup(k)?.let { k to it } }

/** A manifest's refusal of the magic call [e] (D83), which names its reason before the type it returns is refused. */
internal fun PyModuleEmitter.decision(e: Expr): Py? {
    val c = e as? FunctionCallExpr ?: (e as? MemberAccessExpr)?.member as? FunctionCallExpr ?: return null
    val rc = model.call(c)?.takeIf { it.kind == CallKind.MAGIC } ?: return null
    val (key, b) = rc.fn?.let { bindingOf(it, rc.receiver) } ?: return null
    return b.unsupported?.let { refusedFor(c, "'$key'", it) }
}

internal fun PyModuleEmitter.magicCall(c: FunctionCallExpr, rc: ResolvedCall, f: Frame): Py {
    val fn = rc.fn ?: return refusePy(c, "this call")
    val key = (fn.foreign as? Foreign.Magic)?.key
    if (key == "Result.success" || key == "Result.error") {
        // D39: compiler-known, as C++'s static factories are; a Result is (True, value) or (False, error).
        val v = (rc.args.singleOrNull() as? ArgBinding.Given)?.expr ?: return refusePy(c, "$key without its value")
        return Py("(${if (key == "Result.success") "True" else "False"}, ${wrap(asValue(v, f, Use.STORE), PyPrec.TERNARY)})", PyPrec.ATOM)
    }
    val receiver = rc.receiver
    if (fn.name == "add" && syncClass(receiver?.let { model.typeOrNull(it) }) == "Atomic" && (model.typeOrNull(receiver!!) as KType.Nominal).typeArgs().first().prim == Prim.BOOL) {
        return refusePy(c, "Atomic<Bool>.add (C++'s Atomic has none)")
    }
    val compared = receiver?.let { model.typeOrNull(it) }?.let { if (fn.name == "containsValue") elementOf(it) else (it as? KType.Nominal)?.typeArgs()?.firstOrNull() }
    if ((fn.name == "contains" || fn.name == "containsValue") && compared != null && holdsHandle(compared)) {
        return refusePy(c, "'${fn.name}' on ${article(model.typeOrNull(receiver)!!.display())}, which compares an opaque handle")
    }
    val (bindingKey, found) = bindingOf(fn, receiver) ?: return bodiedMagicCall(c, rc, f)
    found.unsupported?.let { return refusedFor(c, "'$bindingKey'", it) }
    val binding = found.float?.takeIf { receiver?.let { model.typeOrNull(it) }?.prim?.isFloat == true }?.let { PyBinding(it) } ?: found
    // Python evaluates a binding's arguments in parameter order: named ones are taken only
    // where that is the order they were written in (D33).
    if (rc.args.any { it !is ArgBinding.Given } || rc.sourceOrder != rc.args.indices.toList()) {
        return refusePy(c, "a call of '$bindingKey' with defaulted arguments, or named ones out of its parameters' order")
    }
    val self: ((Int) -> String)? = receiver?.let { r ->
        { prec ->
            val t = model.typeOrNull(r)
            if (t != null && isValue(t)) listPlace(r, f) ?: "None" else wrap(expr(r, f), prec)
        }
    } ?: implicitSelf(rc)
    val args = rc.args.map { (it as ArgBinding.Given).expr }
    // In any order these run the same: nothing writes, and at most one may stop the program.
    val plain = receiver != null && isPlace(receiver) && args.none { model.effect(it) == Effect.IMPURE } &&
        args.count { model.const(it) == null && !isPlace(it) } <= 1
    val text = when {
        plain && binding.statement != null && statementCall === c -> binding.statement
        plain && binding.place != null -> binding.place
        else -> binding.expr
    }
    // addAll copies the elements it takes, so its List is copied only when they hold values.
    val stores = fn.isMutMethod && (fn.name != "addAll" || args.any { a -> holdsValue(model.typeOrNull(a)?.let { elementOf(it) }) })
    // `{list}`: list, or bytearray when the call returns a List<UInt8>.
    val list = if (isBytes(model.typeOrNull(c) ?: KType.Error)) "bytearray" else "list"
    val element = (receiver?.let { model.typeOrNull(it) } as? KType.Nominal)?.typeArgs()?.firstOrNull()?.display().orEmpty()
    val result = bound(PyBinding(text.replace("{list}", list).replace("{T0}", element)), self, args, f, store = stores)
    // These make a new List of the elements they hold, which hold values a write would share.
    val t = model.typeOrNull(c)
    return if (fn.name in SHALLOW && t != null && holdsValue(elementOf(t))) copyOf(result, t) else result
}

/** A variable, `this` or a field of one: reading it runs nothing and stops nothing. */
/** A bare call of a magic type's member inside its body: the receiver is `self`, the def's first parameter. */
internal fun PyModuleEmitter.implicitSelf(rc: ResolvedCall): ((Int) -> String)? =
    if (rc.receiver == null && rc.implicitThis) { _: Int -> "self" } else null

/**
 * A call of a member with a body on a magic type that has no binding: the body is a def of its
 * own, `_k_<module>_<Owner>_<member>(receiver, args)`. Only a stdlib magic type has a runtime
 * behind it; a type the program declares has none, on any target.
 */
internal fun PyModuleEmitter.bodiedMagicCall(c: FunctionCallExpr, rc: ResolvedCall, f: Frame): Py {
    val fn = rc.fn ?: return refusePy(c, "this call")
    val owner = fn.owner as? ClassSymbol
    if (fn.body == null || owner == null || owner.kind != ClassKind.MAGIC) {
        return refusePy(c, "'${CppBindingTable.keysFor(fn, rc.receiver?.let { model.typeOrNull(it) }, program).firstOrNull() ?: fn.name}' (it has no py binding)")
    }
    if (!fn.module.isStdlib) {
        return refusePy(c, "a method written in Kira on the magic type '${owner.name}' ('${fn.name}'), a type the program declares, which no runtime backs")
    }
    if (shared.bundled.add(fn)) {
        shared.pending.addLast(fn)
    }
    val receiver = rc.receiver?.let { wrap(asValue(it, f, Use.ARG), PyPrec.TERNARY) }
        ?: if (rc.implicitThis) "self" else return refusePy(c, "a call of '${fn.name}' with no receiver")
    val args = userArgs(c, rc, f)
    return Py("${magicHelperName(fn)}($receiver${if (args.isEmpty()) "" else ", $args"})", PyPrec.POSTFIX)
}

internal fun PyModuleEmitter.magicHelperName(fn: FnSymbol): String = "_k_${sanitized(fn.module.uri)}_${fn.owner!!.name}_${fn.name}"

internal fun PyModuleEmitter.isPlace(e: Expr): Boolean = when (e) {
    is ThisExpr -> true
    is Identifier -> model.symbolOf(e).let { it is LocalSymbol || it is ParamSymbol || it is FieldSymbol || (it is GlobalSymbol && it.module === module) }
    is MemberAccessExpr -> (model.member(e) as? MemberRef.Field)?.field?.owner.let { hasFields(it) || isRefCell(it) } && isPlace(e.origin)
    else -> false
}

/** A value a mutating method stores ([store]: `xs.add(v)`, `m.put(k, v)`) is a copy, as C++ copies it in. */
internal fun PyModuleEmitter.bound(binding: PyBinding, self: ((Int) -> String)?, args: List<Expr>, f: Frame, store: Boolean = false): Py {
    val text = PyBindingTable.expand(binding, self) { i, prec ->
        args.getOrNull(i)?.let { wrap(if (store) asValue(it, f, Use.STORE) else expr(it, f), prec) } ?: "None"
    }
    PyRuntime.HELPER.findAll(binding.expr).forEach { helpers.add(it.value) }
    return Py(text, binding.prec)
}

/** eprint flushes, as C++'s stderr is unbuffered. */
internal fun PyModuleEmitter.trace(c: FunctionCallExpr, rc: ResolvedCall, f: Frame): Py {
    val tail = when (rc.fn?.name) {
        null, "println" -> ""
        "print" -> ", end=\"\""
        "eprint" -> ", end=\"\", file=${helper("_k_sys")}.stderr, flush=True"
        else -> return refusePy(c, "'${rc.fn.name}'")
    }
    val arg = (rc.args.singleOrNull() as? ArgBinding.Given)?.expr ?: return Py("print()", PyPrec.POSTFIX)
    val t = typeOf(arg) ?: return Py("None", PyPrec.ATOM)
    val v = expr(arg, f)
    val prim = t.prim
    val text = when {
        t == KType.Str || prim?.isInteger == true -> v.text
        prim == Prim.CHAR -> call("chr", v.text).text
        prim == Prim.BOOL -> "1 if ${wrap(v, PyPrec.OR)} else 0"
        prim == Prim.FLOAT64 -> call("_k_gtext", v.text).text
        else -> return refusePy(arg, "${rc.fn?.name ?: "trace"} of ${article(t.display())}")
    }
    return Py("print($text$tail)", PyPrec.POSTFIX)
}

internal fun PyModuleEmitter.helper(name: String): String {
    helpers.add(name)
    return name
}

/** A Tuple is a Python tuple, its values copies in field order. */
internal fun PyModuleEmitter.tuple(o: ObjectInitExpr, init: ResolvedInit, f: Frame): Py {
    val items = inFieldOrder(o, init, f, "a Tuple") ?: return Py("None", PyPrec.ATOM)
    return Py("(${items.joinToString(", ")}${if (items.size == 1) "," else ""})", PyPrec.ATOM)
}

/** Every field's value, copied, in field order, which must be the written order unless each is PURE (D33); null when refused. */
internal fun PyModuleEmitter.inFieldOrder(o: ObjectInitExpr, init: ResolvedInit, f: Frame, what: String): List<String>? {
    init.fields.firstOrNull { it !is FieldInit.Given }?.let {
        refuse(o, "$what without its ${it.field.name}")
        return null
    }
    val given = init.fields.filterIsInstance<FieldInit.Given>()
    if (init.sourceOrder != init.sourceOrder.sorted() && given.any { model.effect(it.expr) != Effect.PURE }) {
        refuse(o, "$what whose values, written out of their order, have effects")
        return null
    }
    return given.map { wrap(asValue(it.expr, f, Use.STORE), PyPrec.TERNARY) }
}

internal fun PyModuleEmitter.construction(o: ObjectInitExpr, f: Frame): Py {
    val init = model.init(o) ?: return refusePy(o, "a construction the typer did not resolve")
    val cls = init.cls ?: return refusePy(o, "this construction")
    if (cls.kind == ClassKind.MAGIC) {
        // kira:sync keeps its own construction: its refusals and an Atomic's integer width (D77).
        syncClass(typeOf(o))?.let { return syncConstruction(o, init, it, typeOf(o) as KType.Nominal, f) }
        val t = typeOf(o) ?: return Py("None", PyPrec.ATOM)
        if (isRef(t)) {
            val v = init.fields.filterIsInstance<FieldInit.Given>().singleOrNull()?.expr
            return call("_k_Ref", v?.let { asValue(it, f, Use.STORE).text } ?: zeroValue((t as KType.Nominal).typeArgs()[0], o))
        }
        // Built as C++'s make_shared builds it, from every field in declaration order (D80); one that is Python's
        // own (re.Pattern) or whose __init__ needs more (kira:args' prog) is made only by its module's calls.
        runtimeClass(cls)?.let { name ->
            runtime.aliasOf(name)?.let { return refusedFor(o, "a construction of ${cls.name}", "${cls.name} is Python's $it, which only its module's calls make") }
            if (runtime.requiredArgs(name) > init.fields.size) {
                return refusedFor(o, "a construction of ${cls.name}", "${cls.name} is made only by its module's calls")
            }
            return inFieldOrder(o, init, f, article(cls.name))?.let { call(name, *it.toTypedArray()) } ?: Py("None", PyPrec.ATOM)
        }
        if (isTuple(t)) {
            return tuple(o, init, f)
        }
        if (!isValue(t)) {
            return refusePy(o, "a construction of ${t.display()}")
        }
        val given = init.fields.filterIsInstance<FieldInit.Given>()
        return when {
            given.isEmpty() -> zeroValue(t, o).let { Py(it, if (it.contains(" * ")) PyPrec.MUL else if (it == "{}") PyPrec.ATOM else PyPrec.POSTFIX) }
            given.size == 1 && cls.name == "List" -> asValue(given[0].expr, f, Use.STORE)
            // A Set's or Map's elements, made a builder of its own kind by the typer, are the builder's own text.
            given.size == 1 && cls.name == "Map" && (given[0].expr as? BuilderExpr)?.kind == Builder.MAP -> builder(given[0].expr as BuilderExpr, f)
            given.size == 1 && cls.name == "Set" && (given[0].expr as? BuilderExpr)?.kind == Builder.SET -> builder(given[0].expr as BuilderExpr, f)
            given.size == 1 && cls.name == "Map" -> call("dict", asValue(given[0].expr, f, Use.STORE).text)
            given.size == 1 && cls.name == "Set" -> Py("dict.fromkeys(${expr(given[0].expr, f).text})", PyPrec.POSTFIX)
            else -> refusePy(o, "${article(cls.name)} construction with these values")
        }
    }
    if (isRuntimeStruct(cls)) {
        return runtimeStruct(o, init, cls, f)
    }
    if (!isUserClass(cls)) {
        return refusePy(o, "a construction of ${cls.name}")
    }
    val clsName = ref(cls, o) ?: return Py("None", PyPrec.ATOM)
    val parts = mutableListOf<String>()
    var sawNamed = false
    val given = init.sourceOrder.mapNotNull { k -> init.fields[k] as? FieldInit.Given }
    // The construction's defaults and `initially` run before __init__ copies a List.
    val writes = !CallReach.construction(cls, given.associate { it.field to it.expr }, model)
    // A value for a field __init__ takes by name makes every value one by name, in source order.
    val byName = given.any { isKeyword(it.field) }
    given.forEachIndexed { at, fi ->
        if (!isPositional(fi.field) && !isKeyword(fi.field)) {
            refuse(fi.expr, "a value given to the private field '${fi.field.name}' at a construction (__init__ takes a pub one by name)")
        }
        // __init__ copies a List it stores, after the defaults before it ran: a List is
        // copied here, as an argument is, when they or a later value may write it.
        val text = wrap(asValue(fi.expr, f, Use.ARG, given.drop(at + 1).map { it.expr }, writes), PyPrec.TERNARY)
        if (fi.named || byName) {
            sawNamed = true
            parts += "${fi.field.name}=$text"
        } else {
            if (sawNamed) {
                refuse(fi.expr, "a positional value after a named one")
            }
            parts += text
        }
    }
    return Py("$clsName(${parts.joinToString(", ")})", PyPrec.POSTFIX)
}

/** A stdlib struct (D84): the runtime's class given every field in declaration order, a left-out one its declared default. */
internal fun PyModuleEmitter.runtimeStruct(o: ObjectInitExpr, init: ResolvedInit, cls: ClassSymbol, f: Frame): Py {
    if (init.sourceOrder != init.sourceOrder.sorted() && init.fields.any { it is FieldInit.Given && model.effect(it.expr) != Effect.PURE }) {
        return refusePy(o, "${article(cls.name)} whose values, written out of their order, have effects")
    }
    val values = init.fields.map { fi ->
        when (fi) {
            is FieldInit.Given -> wrap(asValue(fi.expr, f, Use.STORE), PyPrec.TERNARY)
            is FieldInit.Default -> declaredDefault(fi.field, o)
        }
    }
    return call("_k_${cls.name}", *values.toTypedArray())
}

/** A stdlib struct field's declared default, a new value at each construction, else its zero value (D38). */
internal fun PyModuleEmitter.declaredDefault(field: FieldSymbol, at: ASTNode): String = field.default?.let { d ->
    model.const(d)?.let { constText(it) } ?: wrap(asValue(d, Frame(null, null), Use.STORE), PyPrec.TERNARY)
} ?: zeroValue(field.type, at)

/** The runtime's class of the Kira name (D77): `Thread { name, body }` starts it, an Atomic's integer add wraps as C++'s does. */
internal fun PyModuleEmitter.syncConstruction(o: ObjectInitExpr, init: ResolvedInit, name: String, t: KType.Nominal, f: Frame): Py {
    val given = init.fields.map { it as? FieldInit.Given ?: return refusePy(o, "${article(t.display())} without its ${it.field.name}") }
    if (init.sourceOrder != init.sourceOrder.sorted() && given.any { model.effect(it.expr) != Effect.PURE }) {
        return refusePy(o, "${article(t.display())} whose values, written out of their order, have effects")
    }
    val values = given.map { wrap(asValue(it.expr, f, Use.STORE), PyPrec.TERNARY) }
    if (name == "Atomic") {
        return call("_k_Atomic", values.first(), t.typeArgs().first().prim?.takeIf { it.isInteger }?.let { helper(AS_HELPERS.getValue(it)) } ?: "None")
    }
    return call("_k_$name", *values.toTypedArray())
}

internal fun PyModuleEmitter.index(e: ArrayIndexExpr, f: Frame): Py {
    val ct = typeOf(e.originExpr) ?: return Py("None", PyPrec.ATOM)
    if (ct == KType.Str) {
        // s[i] is the Char at code point i: its code, as Str.at binds it.
        return call("ord", "${wrap(expr(e.originExpr, f), PyPrec.POSTFIX)}[${indexText(e.indexExpr, f)}]")
    }
    if (!isList(ct) && !isView(ct)) {
        return refusePy(e, "an index into ${article(ct.display())}")
    }
    val container = listPlace(e.originExpr, f) ?: return Py("None", PyPrec.ATOM)
    return Py("$container[${indexText(e.indexExpr, f)}]", PyPrec.POSTFIX)
}

/** An index: an unsigned integer, which Python never reads from the end as it does a negative one. */
internal fun PyModuleEmitter.indexText(i: Expr, f: Frame): String {
    val prim = model.typeOrNull(i)?.prim
    if (prim == null || !prim.isInteger || prim.signed) {
        return refuseText(i, "an index that is not an unsigned integer") ?: "0"
    }
    return wrap(expr(i, f), PyPrec.TERNARY)
}

internal fun PyModuleEmitter.binary(e: BinaryExpr, f: Frame): Py {
    if (e.operator == BinaryOp.IN) {
        return membership(e, f)
    }
    if (model.opCall(e) != null) {
        return refusePy(e, "an operator overload")
    }
    val op = e.operator
    return when (op) {
        BinaryOp.AND -> infix(expr(e.leftExpr, f), "and", expr(e.rightExpr, f), PyPrec.AND)
        BinaryOp.OR -> infix(expr(e.leftExpr, f), "or", expr(e.rightExpr, f), PyPrec.OR)
        in COMPARISONS -> comparison(e, f)
        BinaryOp.ADD, BinaryOp.SUB, BinaryOp.MUL, BinaryOp.DIV, BinaryOp.MOD, in BITS -> {
            val t = typeOf(e) ?: return Py("None", PyPrec.ATOM)
            arith(op, t, expr(e.leftExpr, f), expr(e.rightExpr, f), e.rightExpr, e)
        }
        else -> refusePy(e, "the operator ${spelled(op)}")
    }
}

/**
 * `x in a..b` is Python's chained `a <= x <= b` (x runs once) when both ends are PURE, else
 * `_k_within(x, a, b)`, which runs the three in Kira's order (D33). `x in r` for a Range r is
 * `r._op_in_(x)`, or `_k_inop(x, r)` when both sides have effects.
 */
internal fun PyModuleEmitter.membership(e: BinaryExpr, f: Frame): Py {
    val xp = expr(e.leftExpr, f)
    val x = wrap(xp, PyPrec.TERNARY)
    val range = e.rightExpr as? RangeExpr
    if (range != null) {
        val a = expr(range.begin, f)
        val b = expr(range.end, f)
        if (model.effect(range.begin) == Effect.PURE && model.effect(range.end) == Effect.PURE) {
            return Py("${wrap(a, PyPrec.CMP + 1)} <= ${wrap(xp, PyPrec.CMP + 1)} ${if (range.exclusive) "<" else "<="} ${wrap(b, PyPrec.CMP + 1)}", PyPrec.CMP)
        }
        return call(if (range.exclusive) "_k_within_open" else "_k_within", x, wrap(a, PyPrec.TERNARY), wrap(b, PyPrec.TERNARY))
    }
    val fn = model.opCall(e)?.fn ?: return refusePy(e, "an `in` the typer did not resolve")
    if (!isRuntimeStruct(fn.owner)) {
        return refusePy(e, "`in` through ${fn.owner?.name}'s @_op_in_ (an operator overload)")
    }
    val r = expr(e.rightExpr, f)
    if (model.effect(e.leftExpr) == Effect.PURE || model.effect(e.rightExpr) == Effect.PURE) {
        return Py("${wrap(r, PyPrec.POSTFIX)}._op_in_($x)", PyPrec.POSTFIX)
    }
    return call("_k_inop", x, wrap(r, PyPrec.TERNARY))
}

/** `value == Identity` (stage 3): a constant the types decided, `isinstance`, or a Maybe's `is not None`. */
internal fun PyModuleEmitter.conformance(e: TypeCheckExpr, f: Frame): Py {
    val v = model.conformances[e] ?: return refusePy(e, "a conformance test the typer did not decide")
    if (e.checks != null) {
        return testBlock(e, v, f)
    }
    val value = expr(e.value, f)
    if (v.always) {
        // The value is still evaluated unless it is a name.
        val k = if (e.negated) "False" else "True"
        return if (e.value is Identifier || e.value is ThisExpr) Py(k, PyPrec.ATOM) else Py("(${wrap(value, PyPrec.TERNARY)}, $k)[1]", PyPrec.POSTFIX)
    }
    v.subtype?.let { sub ->
        val test = Py("isinstance(${wrap(value, PyPrec.TERNARY)}, ${ref(sub, e) ?: "None"})", PyPrec.POSTFIX)
        return if (e.negated) Py("not ${wrap(test, PyPrec.NOT)}", PyPrec.NOT) else test
    }
    v.mutables?.let { types ->
        // `value == Mutable<P>` (stage 4): the object is one of the Mutable types that could be it.
        val test = Py("isinstance(${wrap(value, PyPrec.TERNARY)}, (${types.joinToString(", ") { ref(it, e) ?: "None" }},))", PyPrec.POSTFIX)
        return if (e.negated) Py("not ${wrap(test, PyPrec.NOT)}", PyPrec.NOT) else test
    }
    return Py("${wrap(value, PyPrec.CMP + 1)} ${if (e.negated) "is" else "is not"} None", PyPrec.CMP)
}

/**
 * `value == T { checks }` (stage 3b): the identity test the types leave, then each check, by `and`;
 * a subject that is no name or field is held once, the parameter of a lambda called on it.
 */
internal fun PyModuleEmitter.testBlock(e: TypeCheckExpr, v: Conformance, f: Frame): Py {
    val info = model.tests[e] ?: return refusePy(e, "a test block the typer did not resolve")
    val temp = info.temp
    val held = temp != null && !info.path
    val subject = if (held) Py(local(temp!!.name), PyPrec.ATOM) else expr(e.value, f)
    if (temp != null && !held) testSubjects[temp] = subject
    if (held) f.held += subject.text
    val parts = mutableListOf<Py>()
    when {
        v.always -> {}
        v.subtype != null -> parts += Py("isinstance(${wrap(subject, PyPrec.TERNARY)}, ${ref(v.subtype, e) ?: "None"})", PyPrec.POSTFIX)
        v.mutables != null -> parts += Py("isinstance(${wrap(subject, PyPrec.TERNARY)}, (${v.mutables.joinToString(", ") { ref(it, e) ?: "None" }},))", PyPrec.POSTFIX)
        else -> parts += Py("${wrap(subject, PyPrec.CMP + 1)} is not None", PyPrec.CMP)
    }
    e.checks.orEmpty().forEach { parts += expr(it, f) }
    if (held) f.held.removeLast()
    temp?.let { testSubjects.remove(it) }
    var test = if (parts.size == 1) parts[0] else Py(parts.joinToString(" and ") { wrap(it, PyPrec.AND) }, PyPrec.AND)
    if (held) {
        test = Py("(lambda ${local(temp!!.name)}: ${test.text})(${wrap(expr(e.value, f), PyPrec.TERNARY)})", PyPrec.POSTFIX)
    }
    return if (e.negated) Py("not ${wrap(test, PyPrec.NOT)}", PyPrec.NOT) else test
}

/**
 * A comparison of numbers, Bools or Strs; `==` and `!=` of two structs (their `__eq__`) or two
 * tuples (Python's element-wise tuple equality); both mirror C++'s defaulted operator==.
 */
internal fun PyModuleEmitter.comparison(e: BinaryExpr, f: Frame): Py {
    val lt = typeOf(e.leftExpr) ?: return Py("None", PyPrec.ATOM)
    val rt = typeOf(e.rightExpr) ?: return Py("None", PyPrec.ATOM)
    val equality = e.operator == BinaryOp.EQUALS || e.operator == BinaryOp.NOT_EQUAL
    val structs = isStruct(lt) && isStruct(rt) && equality
    val tuples = isTuple(lt) && isTuple(rt) && equality
    if (!structs && !tuples && ((lt != KType.Str && lt !is KType.Scalar) || (rt != KType.Str && rt !is KType.Scalar))) {
        return refusePy(e, "a comparison of ${lt.display()} and ${rt.display()}")
    }
    if ((structs || tuples) && holdsHandle(lt)) {
        return refusePy(e, "a comparison of ${lt.display()}, which holds an opaque handle")
    }
    val l = expr(e.leftExpr, f)
    val r = expr(e.rightExpr, f)
    return Py("${wrap(l, PyPrec.CMP + 1)} ${COMPARISONS.getValue(e.operator)} ${wrap(r, PyPrec.CMP + 1)}", PyPrec.CMP)
}

/** `l op r` of type [t] in Kira's arithmetic ([PyModuleEmitter]'s semantics). */
internal fun PyModuleEmitter.arith(op: BinaryOp, t: KType, l: Py, r: Py, right: Expr, at: Expr): Py {
    if (op in BITS) {
        val prim = t.prim
        if (prim?.isInteger != true) {
            return refusePy(at, "a bitwise operator on ${article(t.display())}")
        }
        return when (op) {
            BinaryOp.CONJUNCTIVE_AND -> infix(l, "&", r, PyPrec.BAND)
            BinaryOp.CONJUNCTIVE_OR -> infix(l, "|", r, PyPrec.BOR)
            BinaryOp.XOR -> infix(l, "^", r, PyPrec.BXOR)
            else -> shift(op, prim, l, r, right)
        }
    }
    if (t == KType.Str) {
        return if (op == BinaryOp.ADD) infix(l, "+", r, PyPrec.ADD) else refusePy(at, "the operator ${spelled(op)} on Str")
    }
    val prim = t.prim ?: return refusePy(at, "arithmetic on ${article(t.display())}")
    val sym = when (op) {
        BinaryOp.ADD -> "+"
        BinaryOp.SUB -> "-"
        BinaryOp.MUL -> "*"
        else -> null
    }
    if (prim == Prim.FLOAT64) {
        return when {
            sym != null -> infix(l, sym, r, if (op == BinaryOp.MUL) PyPrec.MUL else PyPrec.ADD)
            op == BinaryOp.DIV -> {
                val divisor = (model.const(right) as? ConstValue.FloatConst)?.value
                if (divisor != null && divisor != 0.0 && !divisor.isNaN()) infix(l, "/", r, PyPrec.MUL) else call("_k_fdiv", l.text, r.text)
            }
            else -> refusePy(at, "the operator ${spelled(op)} on Float64")
        }
    }
    if (!prim.isInteger) {
        return refusePy(at, "arithmetic on ${article(t.display())}")
    }
    return when (op) {
        BinaryOp.DIV -> if (prim.signed) call("_k_divs", l.text, r.text, prim.bits.toString()) else call("_k_divu", l.text, r.text)
        BinaryOp.MOD -> if (prim.signed) call("_k_mods", l.text, r.text) else call("_k_modu", l.text, r.text)
        else -> intResult(prim, infix(l, sym ?: return refusePy(at, "the operator ${spelled(op)}"), r, if (op == BinaryOp.MUL) PyPrec.MUL else PyPrec.ADD))
    }
}

/**
 * `v << n`, `v >> n` and `v >>> n` in [prim], as the C++ target's (R12): a count outside
 * `0 until` the width, of whatever integer type, stops the program (`_k_count`, as
 * kira::shl and kira::shr do), checked unless it is a constant inside; `<<` wraps into the
 * type, signed ones included, as C++20 defines it; `>>` is Python's, arithmetic on a negative
 * value as C++20's; `>>>` shifts a signed value's bits as its unsigned counterpart's and
 * reads the result back as signed.
 */
internal fun PyModuleEmitter.shift(op: BinaryOp, prim: Prim, v: Py, n: Py, count: Expr): Py {
    val c = (model.const(count) as? ConstValue.IntConst)?.value
    val inside = c != null && c.signum() >= 0 && c < BigInteger.valueOf(prim.bits.toLong())
    val k = if (inside) n else call("_k_count", n.text, prim.bits.toString())
    return when {
        op == BinaryOp.SHL -> call(AS_HELPERS.getValue(prim), infix(v, "<<", k, PyPrec.SHIFT).text)
        op == BinaryOp.USHR && prim.signed -> {
            val bits = infix(v, "&", Py(MASKS.getValue(prim.bits), PyPrec.ATOM), PyPrec.BAND)
            call(AS_HELPERS.getValue(prim), infix(bits, ">>", k, PyPrec.SHIFT).text)
        }
        else -> infix(v, ">>", k, PyPrec.SHIFT)
    }
}

/** An integer result in its type: checked for Int32 and Int64 (D8), wrapped for the rest. */
internal fun PyModuleEmitter.intResult(prim: Prim, p: Py): Py = call(INT_HELPERS.getValue(prim), p.text)

internal fun PyModuleEmitter.unary(e: UnaryExpr, f: Frame): Py {
    val t = typeOf(e) ?: return Py("None", PyPrec.ATOM)
    val operand = expr(e.operand, f)
    val prim = t.prim
    return when (e.operator) {
        UnaryOp.NOT -> Py("not ${wrap(operand, PyPrec.NOT)}", PyPrec.NOT)
        UnaryOp.POS -> operand
        UnaryOp.NEG -> when {
            prim == Prim.FLOAT64 -> Py("-${wrap(operand, PyPrec.UNARY)}", PyPrec.UNARY)
            prim?.isInteger == true -> intResult(prim, Py("-${wrap(operand, PyPrec.UNARY)}", PyPrec.UNARY))
            else -> refusePy(e, "a minus on ${article(t.display())}")
        }
        UnaryOp.BIT_NOT -> when {
            prim?.isInteger == true && prim.signed -> Py("~${wrap(operand, PyPrec.UNARY)}", PyPrec.UNARY)
            prim?.isInteger == true -> intResult(prim, Py("~${wrap(operand, PyPrec.UNARY)}", PyPrec.UNARY))
            else -> refusePy(e, "a ~ on ${article(t.display())}")
        }
    }
}

/**
 * `x as T` (R13): integers wrap, a float saturates into an integer, an integer widens to
 * Float64. A Char is its code point: `as` an integer type that holds every code point is the
 * identity, and a narrower one wraps it, the identity for ASCII; an integer as a Char is its
 * low 8 bits, as C++'s static_cast<char>.
 */
internal fun PyModuleEmitter.cast(e: TypeCastExpr, f: Frame): Py {
    val kind = model.conversion(e) ?: return refusePy(e, "an `as` the typer did not resolve")
    val from = typeOf(e.value) ?: return Py("None", PyPrec.ATOM)
    val to = typeOf(e) ?: return Py("None", PyPrec.ATOM)
    // A Char literal and the integer it converts to (`'0' as UInt8`) are written as their codes.
    when (val k = model.const(e)) {
        is ConstValue.CharConst -> return Py(k.value.toString(), PyPrec.ATOM)
        is ConstValue.IntConst -> if (kind == ConversionKind.CHAR_TO_INT) return Py(k.value.toString(), PyPrec.ATOM)
        else -> {}
    }
    val v = expr(e.value, f)
    val fp = from.prim
    val tp = to.prim
    return when (kind) {
        ConversionKind.INT_WRAP -> if (fp != null && tp != null && fits(fp, tp)) v else call(AS_HELPERS.getValue(tp!!), v.text)
        ConversionKind.INT_TO_FLOAT -> call("float", v.text)
        ConversionKind.FLOAT_TO_INT_SAT -> call("_k_f2i", v.text, tp!!.bits.toString(), if (tp.signed) "True" else "False")
        ConversionKind.CHAR_TO_INT -> if (tp!!.bits >= 32) v else call(AS_HELPERS.getValue(tp), v.text)
        ConversionKind.INT_TO_CHAR -> if (fp != null && fits(fp, Prim.UINT8)) v else call("_k_u8", v.text)
        ConversionKind.TO_STR -> text(e.value, from, v) ?: Py("None", PyPrec.ATOM)
        else -> refusePy(e, "the conversion ${from.display()} as ${to.display()}")
    }
}

/** Whether every value of [from] is a value of [to], so `as` changes nothing. */
internal fun PyModuleEmitter.fits(from: Prim, to: Prim): Boolean = when {
    from.signed -> to.signed && to.bits >= from.bits
    else -> if (to.signed) to.bits > from.bits else to.bits >= from.bits
}

/**
 * [v], the Python of [e] of type [t], as Kira's text (kira::text): a Bool is true or false,
 * a Char its character, a Float64 the shortest text std::to_chars writes (D50).
 */
internal fun PyModuleEmitter.text(e: Expr, t: KType, v: Py): Py? {
    val prim = t.prim
    return when {
        t == KType.Str -> v
        prim?.isInteger == true -> call("str", v.text)
        prim == Prim.CHAR -> call("chr", v.text)
        prim == Prim.BOOL -> call("_k_btext", v.text)
        prim == Prim.FLOAT64 -> call("_k_ftext", v.text)
        else -> {
            refuse(e, "${article(t.display())} as text")
            null
        }
    }
}

internal fun PyModuleEmitter.interpolation(e: InterpolatedStringLiteral, f: Frame): Py {
    val parts = e.parts.mapNotNull { part ->
        when (part) {
            is InterpolationPart.Text -> if (part.text.isEmpty()) null else Py(pyString(part.text), PyPrec.ATOM)
            is InterpolationPart.Hole -> {
                val t = typeOf(part.expr) ?: return Py("None", PyPrec.ATOM)
                text(part.expr, t, expr(part.expr, f)) ?: return Py("None", PyPrec.ATOM)
            }
        }
    }
    return when (parts.size) {
        0 -> Py("\"\"", PyPrec.ATOM)
        1 -> parts[0]
        else -> parts.drop(1).fold(parts[0]) { acc, p -> infix(acc, "+", p, PyPrec.ADD) }
    }
}

internal fun PyModuleEmitter.ternary(e: IfExpr, f: Frame): Py {
    val yes = branchValue(e.thenBranch) ?: return refusePy(e, "an if-expression whose branch is not one value")
    val no = branchValue(e.elseBranch) ?: return refusePy(e, "an if-expression whose branch is not one value")
    val c = expr(e.condition, f)
    return Py("${wrap(expr(yes, f), PyPrec.OR)} if ${wrap(c, PyPrec.OR)} else ${wrap(expr(no, f), PyPrec.TERNARY)}", PyPrec.TERNARY)
}

internal fun PyModuleEmitter.branchValue(statements: List<Statement>): Expr? {
    val s = statements.singleOrNull() ?: return null
    if (s.javaClass != Statement::class.java) {
        return null
    }
    return s.expr.takeIf { it !is Decl && it !is AssignmentExpr && it !is CompoundAssignmentExpr && it !is PlaceAssignmentExpr && it !== NoExpr }
}