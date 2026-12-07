package net.exoad.kira.compiler.backend.codegen.py

import net.exoad.kira.compiler.frontend.parser.ast.AstTree
import net.exoad.kira.compiler.analysis.types.ConstValue
import net.exoad.kira.compiler.analysis.types.Effect
import net.exoad.kira.compiler.analysis.types.FieldSymbol
import net.exoad.kira.compiler.analysis.types.GlobalSymbol
import net.exoad.kira.compiler.analysis.types.KType
import net.exoad.kira.compiler.analysis.types.LocalSymbol
import net.exoad.kira.compiler.analysis.types.LoopKind
import net.exoad.kira.compiler.analysis.types.MemberRef
import net.exoad.kira.compiler.analysis.types.ParamSymbol
import net.exoad.kira.compiler.analysis.types.Symbol
import net.exoad.kira.compiler.analysis.types.display
import net.exoad.kira.compiler.frontend.parser.ast.ASTNode
import net.exoad.kira.compiler.frontend.parser.ast.declarations.Decl
import net.exoad.kira.compiler.frontend.parser.ast.declarations.VariableDecl
import net.exoad.kira.compiler.frontend.parser.ast.elements.BinaryOp
import net.exoad.kira.compiler.frontend.parser.ast.elements.Identifier
import net.exoad.kira.compiler.frontend.parser.ast.elements.Type
import net.exoad.kira.compiler.frontend.parser.ast.expressions.ArrayIndexExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.AssignmentExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.CompoundAssignmentExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.Expr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.FunctionCallExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.IfExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.LambdaExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.MemberAccessExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.NoExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.ObjectInitExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.PlaceAssignmentExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.RangeExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.ThisExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.ThrowExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.TryExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.WithExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.BuilderExpr
import net.exoad.kira.compiler.frontend.parser.ast.statements.BreakStatement
import net.exoad.kira.compiler.frontend.parser.ast.statements.ContinueStatement
import net.exoad.kira.compiler.frontend.parser.ast.statements.ElseBranchStatement
import net.exoad.kira.compiler.frontend.parser.ast.statements.ElseIfBranchStatement
import net.exoad.kira.compiler.frontend.parser.ast.statements.InIterationStatement
import net.exoad.kira.compiler.frontend.parser.ast.statements.IfSelectionStatement
import net.exoad.kira.compiler.frontend.parser.ast.statements.ReturnStatement
import net.exoad.kira.compiler.frontend.parser.ast.statements.Statement
import net.exoad.kira.compiler.frontend.parser.ast.statements.WhileIterationStatement
import java.math.BigInteger
import java.util.Collections
import java.util.IdentityHashMap

/**
 * The statement half of the py target: blocks, locals, assignments and control flow, as
 * extension functions on [PyModuleEmitter]. These write Python lines; expressions are in
 * PyExprEmitter.kt and value blocks in PyValueBlockEmitter.kt.
 */
internal fun PyModuleEmitter.block(statements: List<Statement>, f: Frame): List<String> {
    f.scopes.addLast(HashSet())
    val out = statements.flatMap { stmt(it, f) }
    f.scopes.removeLast()
    return out.ifEmpty { listOf("pass") }
}

internal fun PyModuleEmitter.indent(lines: List<String>): List<String> = lines.map { if (it.isEmpty()) it else "    $it" }

/** A statement, after the lines its `with`s run first. */
internal fun PyModuleEmitter.stmt(s: Statement, f: Frame): List<String> {
    val outer = f.pre
    val pre = mutableListOf<String>()
    f.pre = pre
    val out = try {
        statementLines(s, f)
    } finally {
        f.pre = outer
    }
    return if (pre.isEmpty()) out else pre + out
}

internal fun PyModuleEmitter.statementLines(s: Statement, f: Frame): List<String> = when (s) {
    // A body's last expression that is Never (a panic) is the statement it was written as.
    is ReturnStatement -> if (s.expr === NoExpr) listOf("return") else if (s.implicit && typeOf(s.expr) == KType.Never) {
        exprStatement(s, s.expr, f)
    } else {
        listOf("return ${asValue(s.expr, f, Use.RETURN).text}")
    }
    is IfSelectionStatement -> {
        val out = mutableListOf("if ${expr(s.expr, f).text}:")
        out += indent(block(s.thenStatements, f))
        s.elseBranches.forEach { b ->
            when (b) {
                is ElseIfBranchStatement -> {
                    out += "elif ${expr(b.condition, f).text}:"
                    out += indent(block(b.statements, f))
                }
                is ElseBranchStatement -> {
                    out += "else:"
                    out += indent(block(b.statements, f))
                }
            }
        }
        out
    }
    is WhileIterationStatement -> listOf("while ${expr(s.condition, f).text}:") + indent(block(s.statements, f))
    is InIterationStatement -> inLoop(s, f)
    is BreakStatement -> listOf("break")
    is ContinueStatement -> listOf("continue")
    else -> {
        if (s.javaClass != Statement::class.java) {
            val what = when (s.javaClass.simpleName) {
                "UseStatement" -> "a use statement inside a body"
                else -> "the statement ${s.javaClass.simpleName}"
            }
            refuse(s, what)
            emptyList()
        } else {
            exprStatement(s, s.expr, f)
        }
    }
}

internal fun PyModuleEmitter.inLoop(s: InIterationStatement, f: Frame): List<String> {
    val fe = s.inIterationExpr
    val plan = model.loop(s) ?: return refuse(fe, "a while-in loop the typer did not resolve").let { emptyList() }
    val v = plan.variable as? LocalSymbol ?: return refuse(fe, "a while-in loop without its variable").let { emptyList() }
    checkLocal(v.name, fe)
    checkType(v.type, fe, "the loop variable '${v.name}'")
    if (f.scopes.any { v.name in it }) {
        refuse(fe, "a loop variable '${v.name}' that shadows a local of its name (Python has one scope per function; rename it)")
    }
    val target = fe.target
    val over = when (plan.kind) {
        LoopKind.RANGE -> {
            // `a..b` holds b: Python's range stops before its second argument, so it is b + 1. `a..<b` is range(a, b).
            val r = target as? RangeExpr ?: return refuse(fe, "a range loop without a range").let { emptyList() }
            val last = if (r.exclusive) {
                wrap(expr(r.end, f), PyPrec.TERNARY)
            } else {
                (model.const(r.end) as? ConstValue.IntConst)?.let { (it.value + java.math.BigInteger.ONE).toString() }
                    ?: "${wrap(expr(r.end, f), PyPrec.ADD)} + 1"
            }
            call("range", wrap(expr(r.begin, f), PyPrec.TERNARY), last).text
        }
        LoopKind.LIST, LoopKind.ARR -> {
            val t = typeOf(target) ?: return emptyList()
            val it = wrap(expr(target, f), PyPrec.POSTFIX)
            if (walksUnwritten(target, s.body)) it else copyOf(Py(it, PyPrec.POSTFIX), t).text
        }
        LoopKind.RANGE_VALUE -> "${wrap(expr(target, f), PyPrec.POSTFIX)}._k_steps()"
        LoopKind.VIEW -> wrap(expr(target, f), PyPrec.TERNARY)
        LoopKind.MAP -> {
            val items = "${wrap(expr(target, f), PyPrec.POSTFIX)}.items()"
            if (walksUnwritten(target, s.body)) items else call("list", items).text
        }
        LoopKind.SET -> {
            val it = wrap(expr(target, f), PyPrec.POSTFIX)
            if (walksUnwritten(target, s.body)) it else call("list", it).text
        }
        else -> return refuse(target, "a while-in loop over a ${typeOf(target)?.display()}").let { emptyList() }
    }
    elementBound.add(v)
    f.scopes.addLast(hashSetOf(v.name))
    val body = block(s.body, f)
    f.scopes.removeLast()
    return listOf("for ${local(v.name)} in $over:") + indent(body)
}

/** C++ walks a copy of a List the body may write: so does Python, unless nothing but the body could write it. */
internal fun PyModuleEmitter.walksUnwritten(target: Expr, body: List<Statement>): Boolean = readsOnly(body) || when (target) {
    is Identifier -> when (val sym = model.symbolOf(target)) {
        is LocalSymbol -> body.none { writesByName(it, sym) }
        is ParamSymbol -> !sym.byRef && body.none { writesByName(it, sym) }
        is GlobalSymbol -> !sym.isMut
        else -> false
    }
    is FunctionCallExpr, is ObjectInitExpr, is BuilderExpr -> true
    is MemberAccessExpr -> target.member is FunctionCallExpr && model.member(target) !is MemberRef.Field
    else -> false
}

/** No expression of [body] is IMPURE, so nothing writes the range while it is walked (C++'s W6 lends it then). */
internal fun PyModuleEmitter.readsOnly(body: List<Statement>): Boolean {
    val stack = ArrayDeque<ASTNode>(body)
    while (stack.isNotEmpty()) {
        when (val n = stack.removeLast()) {
            is Type -> {}
            is VariableDecl -> n.value?.let { stack.addLast(it) }
            is Expr -> if (model.effect(n) == Effect.IMPURE) return false
            else -> AstTree.children(n).forEach { stack.addLast(it) }
        }
    }
    return true
}

internal fun PyModuleEmitter.exprStatement(s: Statement, e: Expr, f: Frame): List<String> = when (e) {
    NoExpr -> emptyList()
    is VariableDecl -> local(e, f)
    is AssignmentExpr -> assign(e.target, null, e.value, f)
    is CompoundAssignmentExpr -> assign(e.left, e.operator, e.right, f)
    is PlaceAssignmentExpr -> assign(e.target, e.operator, e.value, f)
    is ThrowExpr -> listOf("raise ${helper("_k_Error")}(${wrap(expr(e.value, f), PyPrec.TERNARY)})")
    is TryExpr -> tryStatement(e, f)
    is Decl -> {
        refuse(s, "a declaration inside a body")
        emptyList()
    }
    // A `with` alone is its lines; its value is dropped.
    is WithExpr -> {
        expr(e, f)
        emptyList()
    }
    else -> {
        statementCall = e as? FunctionCallExpr ?: (e as? MemberAccessExpr)?.member as? FunctionCallExpr
        val text = expr(e, f).text
        statementCall = null
        listOf(text)
    }
}

/** `try { } on e: Str { }` (D41) catches only a throw: a panic is a RuntimeError, which C++ never catches either. */
internal fun PyModuleEmitter.tryStatement(e: TryExpr, f: Frame): List<String> {
    val err = helper("_k_Error")
    val out = mutableListOf("try:")
    out += indent(block(e.tryBlock, f))
    val name = e.exceptionName
    if (name == null) {
        out += "except $err:"
        out += indent(block(e.handlerBlock, f))
        return out
    }
    checkLocal(name.value, name)
    if (f.scopes.any { name.value in it }) {
        refuse(name, "an error '${name.value}' that shadows a local of its name (Python has one scope per function; rename it)")
    }
    // `except ... as x` unbinds x when the handler ends, so the Kira name is a copy of it.
    val caught = f.fresh()
    out += "except $err as $caught:"
    f.scopes.addLast(hashSetOf(name.value))
    out += indent(listOf("${local(name.value)} = $caught.args[0]") + block(e.handlerBlock, f))
    f.scopes.removeLast()
    return out
}

internal fun PyModuleEmitter.local(decl: VariableDecl, f: Frame): List<String> {
    val sym = model.declSymbol(decl) as? LocalSymbol
    if (sym == null) {
        refuse(decl, "the local '${decl.name.value}' (no symbol was recorded)")
        return emptyList()
    }
    checkLocal(sym.name, decl)
    checkType(sym.type, decl, "the local '${sym.name}'")
    if (f.scopes.any { sym.name in it }) {
        refuse(decl, "a local '${sym.name}' that shadows another of its name (Python has one scope per function; rename it)")
    }
    f.scopes.last().add(sym.name)
    // A `with` that builds in the local itself is the declaration: its lines assign the name and edit it.
    (decl.value as? WithExpr)?.takeIf { model.withs[it]?.declares == true }?.let {
        expr(it, f)
        return emptyList()
    }
    val init = decl.value?.let { asValue(it, f, Use.STORE).text } ?: zeroValue(sym.type, decl)
    return listOf("${local(sym.name)} = $init")
}

/**
 * `target = value`, or `target op= value` when [op] is set. A compound assignment reads its
 * target before the value runs (OQ-1) because Python evaluates `t = t + v` from the left.
 * Python computes an assignment's target after its value, where Kira locates it first (D33),
 * so the object a field or container is read through and an index that is not a constant or
 * a local are computed into temporaries first whenever the value has an effect, and always
 * in a compound assignment, which names its target twice.
 */
internal fun PyModuleEmitter.assign(target: Expr, op: BinaryOp?, value: Expr, f: Frame): List<String> {
    val pre = mutableListOf<String>()
    val spill = op != null || model.effect(value) != Effect.PURE
    val lhs = placeText(target, f, spill, pre) ?: return emptyList()
    if (op == null) {
        // Stage 4 binds the name to the value: a shared value is never written over in place.
        return pre + "$lhs = ${asValue(value, f, Use.STORE).text}"
    }
    val t = typeOf(target) ?: return emptyList()
    val combined = arith(op, t, Py(lhs, PyPrec.POSTFIX), expr(value, f), value, target)
    return pre + "$lhs = ${combined.text}"
}

/** The Python place an assignment writes, its parts computed into [pre] when [spill] says so. */
internal fun PyModuleEmitter.placeText(target: Expr, f: Frame, spill: Boolean, pre: MutableList<String>): String? {
    return when (target) {
        is Identifier -> when (val sym = model.symbolOf(target)) {
            is LocalSymbol, is ParamSymbol -> local(sym.name)
            is FieldSymbol -> withField(target, sym, f) ?: fieldOfThis(sym, target, f)
            is GlobalSymbol -> ref(sym, target)
            else -> refuseText(target, "an assignment to '${target.value}'")
        }
        is MemberAccessExpr -> {
            (model.member(target) as? MemberRef.ModuleMember)?.let { mm ->
                return if (mm.symbol is GlobalSymbol) ref(mm.symbol, target) else refuseText(target, "an assignment to this member")
            }
            val m = model.member(target) as? MemberRef.Field ?: return refuseText(target, "an assignment to this member")
            if (!hasFields(m.field.owner) && !isRefCell(m.field.owner)) {
                return refuseText(target, "an assignment to a field of ${m.field.owner.name}")
            }
            "${objectPlace(target.origin, f, spill, pre)}.${if (isRefCell(m.field.owner)) "value" else pyName(m.field)}"
        }
        is ArrayIndexExpr -> {
            val key = isMap(model.typeOrNull(target.originExpr))
            val container = containerPlace(target.originExpr, f, spill, pre) ?: return null
            val index = target.indexExpr
            val stays = model.const(index) != null ||
                (index is Identifier && model.symbolOf(index).let { it is LocalSymbol || it is ParamSymbol })
            val text = { if (key) wrap(expr(index, f), PyPrec.TERNARY) else indexText(index, f) }
            val i = if (spill && !stays) {
                val t = f.fresh()
                pre += "$t = ${text()}"
                t
            } else {
                text()
            }
            "$container[$i]"
        }
        else -> refuseText(target, "an assignment to this place")
    }
}

/** A handle C++ reads before the value runs (D33). */
internal fun PyModuleEmitter.objectPlace(origin: Expr, f: Frame, spill: Boolean, pre: MutableList<String>): String = when {
    origin is ThisExpr -> "self"
    origin is Identifier && model.symbolOf(origin).let { it is LocalSymbol || it is ParamSymbol } -> local(origin.value)
    spill -> {
        val t = f.fresh()
        pre += "$t = ${expr(origin, f).text}"
        t
    }
    else -> wrap(expr(origin, f), PyPrec.POSTFIX)
}

internal fun PyModuleEmitter.containerPlace(e: Expr, f: Frame, spill: Boolean, pre: MutableList<String>): String? {
    val field = (e as? MemberAccessExpr)?.let { model.member(it) as? MemberRef.Field }?.field
    return when {
        e is MemberAccessExpr && field != null -> when {
            hasFields(field.owner) -> "${objectPlace(e.origin, f, spill, pre)}.${pyName(field)}"
            isRefCell(field.owner) -> "${objectPlace(e.origin, f, spill, pre)}.value"
            else -> refuseText(e, "this List")
        }
        spill && e !is Identifier -> {
            val t = f.fresh()
            pre += "$t = ${listPlace(e, f) ?: return null}"
            t
        }
        else -> listPlace(e, f)
    }
}
