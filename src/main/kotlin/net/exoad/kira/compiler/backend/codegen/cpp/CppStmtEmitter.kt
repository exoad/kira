package net.exoad.kira.compiler.backend.codegen.cpp

import net.exoad.kira.compiler.analysis.types.ArgBinding
import net.exoad.kira.compiler.frontend.parser.ast.AstTree
import net.exoad.kira.compiler.analysis.types.CallKind
import net.exoad.kira.compiler.analysis.types.ClassKind
import net.exoad.kira.compiler.analysis.types.ClassSymbol
import net.exoad.kira.compiler.analysis.types.FnSymbol
import net.exoad.kira.compiler.analysis.types.KType
import net.exoad.kira.compiler.analysis.types.display
import net.exoad.kira.compiler.analysis.types.LocalSymbol
import net.exoad.kira.compiler.analysis.types.ConstValue
import net.exoad.kira.compiler.analysis.types.LoopKind
import net.exoad.kira.compiler.analysis.types.ParamSymbol
import net.exoad.kira.compiler.analysis.types.Symbol
import net.exoad.kira.compiler.analysis.types.TypeSymbol
import net.exoad.kira.compiler.frontend.parser.ast.ASTNode
import net.exoad.kira.compiler.frontend.parser.ast.declarations.Decl
import net.exoad.kira.compiler.frontend.parser.ast.declarations.VariableDecl
import net.exoad.kira.compiler.frontend.parser.ast.elements.Identifier
import net.exoad.kira.compiler.frontend.parser.ast.expressions.AssignmentExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.CompoundAssignmentExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.Expr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.FunctionCallExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.IfExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.IntrinsicExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.MemberAccessExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.NoExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.PlaceAssignmentExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.RangeExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.ThrowExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.TryExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.BuilderExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.WithExpr
import net.exoad.kira.compiler.frontend.parser.ast.literals.InterpolatedStringLiteral
import net.exoad.kira.compiler.frontend.parser.ast.statements.BreakStatement
import net.exoad.kira.compiler.frontend.parser.ast.statements.ContinueStatement
import net.exoad.kira.compiler.frontend.parser.ast.statements.ElseBranchStatement
import net.exoad.kira.compiler.frontend.parser.ast.statements.ElseIfBranchStatement
import net.exoad.kira.compiler.frontend.parser.ast.statements.InIterationStatement
import net.exoad.kira.compiler.frontend.parser.ast.statements.IfSelectionStatement
import net.exoad.kira.compiler.frontend.parser.ast.statements.ReturnStatement
import net.exoad.kira.compiler.frontend.parser.ast.statements.Statement
import net.exoad.kira.compiler.frontend.parser.ast.statements.UseStatement
import net.exoad.kira.compiler.frontend.parser.ast.statements.WhileIterationStatement
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Statements and function bodies (design 5.4).
 *
 * - A scalar local is brace-initialized (`const std::int32_t x{e};`), so a narrowing
 *   mistake is a hard error on every compiler [A-M5]; anything else is copy-initialized
 *   (`const Reply r = e;`), which avoids the `initializer_list` trap. A local without `mut` is
 *   `const`.
 * - `while i: T in a..b` evaluates its bound once (`i_end`), unless the bound is a literal or a
 *   constant; `for x: T in xs` is a range-for (by value for a scalar, by `const&` otherwise).
 * - A place assignment writes the lvalue (`kira::at(p, 30) = ...`); a discarded non-Void
 *   result is `static_cast<void>(...)` (R8: every non-Void function is `[[nodiscard]]`).
 * - `throw` is `throw kira::Error{...}` hosted and `kira::panic(...)` freestanding (D41);
 *   `try ... on e: Str` catches `kira::Error`, and is refused freestanding.
 * - Each statement is preceded by its `#line` when the options ask for them.
 *
 * Bodies are written as text with relative indentation, then handed to the writer line by
 * line, so a statement that holds a multi-line lambda indents it like any block.
 */
class CppStmtEmitter : CppStmtPart {
    override fun emit(ctx: CppEmitContextImpl, s: Statement, w: CppWriter) {
        w.lines(render(ctx, s).joinToString("\n"))
    }

    override fun body(ctx: CppEmitContextImpl, fn: FnSymbol?, statements: List<Statement>, w: CppWriter) {
        val lower = CppLowering.of(ctx)
        val state = lower.state
        val owner: TypeSymbol? = fn?.owner ?: ctx.scope
        val frame = CppBodyState.Frame(fn, owner, null)
        state.placed(headerPlaced(ctx, fn, owner)) {
            state.inFrame(frame) {
                reads.getOrPut(ctx) { IdentityHashMap() }.putAll(readsIn(ctx, statements))
                fn?.params?.forEach { state.bind(it, ctx.paramName(it)) }
                statements.forEach { emit(ctx, it, w) }
            }
        }
    }

    /** Whether the definition of [fn] (a member of [owner], or a class block when [fn] is null) is written in the header. */
    private fun headerPlaced(ctx: CppEmitContextImpl, fn: FnSymbol?, owner: TypeSymbol?): Boolean {
        // A magic type's helper (CppDeclEmitter.magicHelpers) is written in the header, where every caller sees it.
        if (ctx.isHeaderOnly || (fn != null && (fn.owner as? ClassSymbol)?.kind == ClassKind.MAGIC)) {
            return true
        }
        val placement = ctx.placement
        val cls = owner as? ClassSymbol
        return when {
            fn == null -> owner == null || runCatching { placement.type(owner as Symbol).def != Home.SOURCE }.getOrDefault(true)
            owner == null -> placement.function(fn).def != Home.SOURCE
            cls != null && cls.isStruct -> placement.method(cls, fn).def != Home.SOURCE
            else -> fn.isConst || placement.isTemplate(fn, cls) ||
                runCatching { placement.type(owner as Symbol).def != Home.SOURCE }.getOrDefault(true)
        }
    }

    // ---- rendering -------------------------------------------------------------------------------

    /** The lines of [s] (relative indentation), its `#line` first when enabled. */
    fun render(ctx: CppEmitContextImpl, s: Statement): List<String> {
        val out = mutableListOf<String>()
        ctx.lineDirective(s)?.let { out += it }
        val (lines, withs) = collectingWiths(ctx) { renderBody(ctx, s) }
        return out + withs + lines
    }

    /** [body]'s result, with the lines of the `with`s it spelled (they run before what holds them). */
    private fun <T> collectingWiths(ctx: CppEmitContextImpl, body: () -> T): Pair<T, List<String>> {
        val state = CppLowering.of(ctx).state
        val before = state.withLines
        val mine = CppBodyState.WithLines()
        state.withLines = mine
        try {
            return body() to mine.lines
        } finally {
            state.withLines = before
        }
    }

    private fun renderBody(ctx: CppEmitContextImpl, s: Statement): List<String> {
        return when (s) {
            is ReturnStatement -> returnStatement(ctx, s)
            is IfSelectionStatement -> ifStatement(ctx, s)
            is WhileIterationStatement -> listOf(CppWriter.whileHead(cond(ctx, s.condition))) + block(ctx, s.statements)
            is InIterationStatement -> inStatement(ctx, s)
            is BreakStatement -> listOf("break;")
            is ContinueStatement -> listOf("continue;")
            is UseStatement -> {
                ctx.unsupported(s, "a use statement inside a body")
                emptyList()
            }
            else -> expressionStatement(ctx, s, s.expr)
        }
    }

    /** A braced block of [statements] in a nested scope: `{`, the body indented, `}`. */
    fun block(ctx: CppEmitContextImpl, statements: List<Statement>): List<String> {
        val state = CppLowering.of(ctx).state
        val inner = state.block { statements.flatMap { render(ctx, it) } }
        return listOf("{") + inner.flatMap { it.split('\n') }.map { if (it.isEmpty()) it else "    $it" } + "}"
    }

    /** The lines of a lambda's (or an IIFE's) body, not braced: the closure emitter braces them. */
    fun bodyLines(ctx: CppEmitContextImpl, statements: List<Statement>): List<String> = statements.flatMap { render(ctx, it) }

    private fun cond(ctx: CppEmitContextImpl, e: Expr): String = CppLowering.of(ctx).emit(e, CppPrec.NONE)

    private fun returnStatement(ctx: CppEmitContextImpl, s: ReturnStatement): List<String> {
        val e = s.expr
        if (e === NoExpr) {
            return listOf("return;")
        }
        // A body's last expression that is Never (a panic) is the statement it was written as.
        if (s.implicit && ctx.model.typeOrNull(e) == KType.Never) {
            return expressionStatement(ctx, s, e)
        }
        val lower = CppLowering.of(ctx)
        if (CppHoister.isSecondClass(ctx.model.typeOrNull(e))) {
            // The return rule (design 30, 2.2): a returned view comes from a view parameter, the receiver or a literal.
            when {
                lower.hoister.viewsTemporary(e) ->
                    lower.hoister.internalView(e, "this return is a view into a temporary, which C++ destroys as the function returns", "return")
                lower.hoister.viewsForeignStorage(e) ->
                    lower.hoister.internalView(e, "this return is a view of a local or of a parameter that is no view, which may be gone once the function returns", "return")
            }
        }
        return listOf("return ${lower.emit(e, CppPrec.NONE)};")
    }

    private fun ifStatement(ctx: CppEmitContextImpl, s: IfSelectionStatement): List<String> {
        val out = mutableListOf<String>()
        out += CppWriter.ifHead(cond(ctx, s.expr))
        out += block(ctx, s.thenStatements)
        for (b in s.elseBranches) {
            when (b) {
                is ElseIfBranchStatement -> {
                    out += "else ${CppWriter.ifHead(cond(ctx, b.condition))}"
                    out += block(ctx, b.statements)
                }
                is ElseBranchStatement -> {
                    out += "else"
                    out += block(ctx, b.statements)
                }
            }
        }
        return out
    }

    private fun inStatement(ctx: CppEmitContextImpl, s: InIterationStatement): List<String> {
        val lower = CppLowering.of(ctx)
        val state = lower.state
        val model = ctx.model
        val plan = model.loop(s) ?: return listOf(lower.internal(s.inIterationExpr, "no loop plan was recorded").text + ";")
        val fe = s.inIterationExpr
        val variable = plan.variable ?: return listOf(lower.internal(fe, "a loop without its variable").text + ";")
        val declared = fe.declaredType?.takeIf { model.typeOf(it) != null }
        val typeText = if (declared != null) ctx.spell(declared, Pos.VALUE) else ctx.spell(plan.element, Pos.VALUE, fe)
        return state.block {
            val name = state.declare(variable, ctx.names.escape(fe.initializer.value)) { taken(ctx, it) }
            if (plan.kind == LoopKind.RANGE_VALUE) {
                // The Range is read once. A range that holds its end steps to it and stops there before `++` could pass
                // the type's last value; one that leaves its end out (`a..<b`) stops below it, so it never wraps.
                // `continue` in the body takes the step too.
                val r = state.fresh("${name.lowercase()}_r")
                val more = state.fresh("${name.lowercase()}_more")
                val rangeType = ctx.spell(model.require(fe.target), Pos.VALUE, fe.target)
                val head = "$typeText $name = $r.begin; $more; $more = $r.exclusive ? ++$name < $r.end : $name != $r.end && (++$name, true)"
                val inner = listOf(
                    "const $rangeType $r = ${lower.emit(fe.target, CppPrec.ASSIGN)};",
                    "bool $more = $r.exclusive ? $r.begin < $r.end : $r.begin <= $r.end;",
                    CppWriter.forHead(head),
                ) + block(ctx, s.body)
                return@block listOf("{") + inner.map { if (it.isEmpty()) it else "    $it" } + "}"
            }
            val range = fe.target as? RangeExpr
            if (plan.kind == LoopKind.RANGE && range != null) {
                val start = lower.emit(range.begin, CppPrec.ASSIGN)
                val last = model.const(range.end) as? ConstValue.IntConst
                if (range.exclusive) {
                    // `a..<b`: below b, so the step never passes it. A constant end needs no temporary, unless it is the type's
                    // least value (`i < 0u` is a warning), when it is read into a local like any other end.
                    val head = if (last != null && last.value != last.prim.minValue) {
                        "$typeText $name = $start; $name < ${lower.emit(range.end, CppPrec.REL + 1, CppLitRole.OPERAND)}; ++$name"
                    } else {
                        val end = state.fresh("${name.lowercase()}_end")
                        "$typeText $name = $start, $end = ${lower.emit(range.end, CppPrec.ASSIGN)}; $name < $end; ++$name"
                    }
                    return@block listOf(CppWriter.forHead(head)) + block(ctx, s.body)
                }
                if (last == null || last.value == last.prim.maxValue) {
                    // Both ends included: the end is read once, and the step stops there before `++`
                    // could pass the type's last value. `continue` in the body takes the step too.
                    val end = state.fresh("${name.lowercase()}_last")
                    val more = state.fresh("${name.lowercase()}_more")
                    val head = "$typeText $name = $start, $end = ${lower.emit(range.end, CppPrec.ASSIGN)}; $more && $name <= $end; " +
                        "$more = $name != $end && (++$name, true)"
                    val inner = listOf("bool $more = true;", CppWriter.forHead(head)) + block(ctx, s.body)
                    return@block listOf("{") + inner.map { if (it.isEmpty()) it else "    $it" } + "}"
                }
            }
            val head = when (plan.kind) {
                LoopKind.RANGE -> {
                    range ?: return@block listOf(lower.internal(fe, "a range loop without a range").text + ";")
                    // A constant end below the type's last value: `<=` it, with no temporary.
                    "$typeText $name = ${lower.emit(range.begin, CppPrec.ASSIGN)}; $name <= ${lower.emit(range.end, CppPrec.REL + 1, CppLitRole.OPERAND)}; ++$name"
                }
                else -> {
                    // `for(x : range)` binds the range to a reference, which keeps the outermost
                    // temporary alive and no other: a view into one dies before the first step
                    // (design 30, E5: a view range is a view parameter's or a literal's).
                    if (CppHoister.isSecondClass(model.typeOrNull(fe.target)) && lower.hoister.viewsTemporary(fe.target)) {
                        lower.hoister.internalView(fe.target, "this loop ranges over a view into a temporary, which C++ destroys before the first step", "position")
                    }
                    val unused = if (isRead(ctx, variable)) "" else "[[maybe_unused]] "
                    val decl = when {
                        (variable as? LocalSymbol)?.isMut == true -> "$typeText $name"
                        ctx.speller.byValue(plan.element) -> "const $typeText $name"
                        else -> "const $typeText& $name"
                    }
                    val range = lower.coerced(fe.target)
                    val rangeType = model.typeOrNull(fe.target)
                    // Copy by default (50-round4 L5): the range-for keeps `begin`/`end` into its range
                    // for the whole loop, so a range W6 does not keep still (a range the body may
                    // write, move or free, a place rooted at a temporary, anything that is no
                    // prvalue) is iterated as a copy, `T(r)`, which the loop's reference keeps alive.
                    // A view is lent (W4: a view parameter's or a literal's storage, design 30 E5),
                    // and so is a converted range (ToView).
                    val lends = rangeType == null || model.coercion(fe.target) != null || CppHoister.isSecondClass(rangeType) ||
                        lower.policy.rangeLends(fe.target, s.body, plan.element)
                    val text = if (lends || rangeType == null) lower.wrap(range, CppPrec.NONE) else lower.policy.copy(range, rangeType, fe.target).text
                    "$unused$decl : $text"
                }
            }
            listOf(CppWriter.forHead(head)) + block(ctx, s.body)
        }
    }

    private fun expressionStatement(ctx: CppEmitContextImpl, s: Statement, e: Expr): List<String> {
        val lower = CppLowering.of(ctx)
        return when (e) {
            is VariableDecl -> local(ctx, e)
            is Decl -> {
                ctx.unsupported(s, "a declaration inside a body")
                emptyList()
            }
            NoExpr -> emptyList()
            is AssignmentExpr, is CompoundAssignmentExpr, is PlaceAssignmentExpr, is ThrowExpr -> listOf("${lower.emit(e, CppPrec.NONE)};")
            is TryExpr -> tryStatement(ctx, e)
            // A `with` alone is its lines; its value is dropped.
            is WithExpr -> {
                lower.emit(e, CppPrec.NONE)
                emptyList()
            }
            else -> {
                strBufStatement(ctx, e)?.let { return it }
                val t = ctx.model.require(e)
                val text = lower.emit(e, CppPrec.NONE)
                if (t == KType.Void || t == KType.Never || e is IntrinsicExpr) {
                    listOf("$text;")
                } else {
                    // R8: every non-Void function is [[nodiscard]].
                    listOf("static_cast<void>($text);")
                }
            }
        }
    }

    /** `buf.set("...${x}")` as one statement per append (design 10), or null for any other statement. */
    private fun strBufStatement(ctx: CppEmitContextImpl, e: Expr): List<String>? {
        val call = when (e) {
            is FunctionCallExpr -> e
            is MemberAccessExpr -> e.member as? FunctionCallExpr
            else -> null
        } ?: return null
        val rc = ctx.model.call(call) ?: return null
        val fn = rc.fn ?: return null
        val receiver = rc.receiver ?: return null
        if (rc.kind != CallKind.MAGIC) {
            return null
        }
        val lower = CppLowering.of(ctx)
        if (!lower.isStrBufText(fn, ctx.model.typeOrNull(receiver))) {
            return null
        }
        val text = (rc.args.firstOrNull() as? ArgBinding.Given)?.expr as? InterpolatedStringLiteral ?: return null
        return lower.strBufPieces(receiver, fn, text).map { "$it;" }
    }

    /**
     * A local (5.4): brace-init for a scalar, copy-init otherwise, `const` without
     * `mut`, `[[maybe_unused]]` when nothing reads it.
     */
    private fun local(ctx: CppEmitContextImpl, decl: VariableDecl): List<String> {
        val lower = CppLowering.of(ctx)
        val state = lower.state
        val sym = ctx.model.declSymbol(decl) as? LocalSymbol ?: return listOf(lower.internal(decl, "no local was recorded for '${decl.name.value}'").text + ";")
        val t = sym.type
        val pos = if (sym.isMut) Pos.MUT_VALUE else Pos.VALUE
        val spelled = if (ctx.model.typeOf(decl.type) != null) ctx.spell(decl.type, pos) else ctx.spell(t, pos, decl)
        val name = state.declare(sym, ctx.names.escape(decl.name.value)) { taken(ctx, it) }
        val unused = if (isRead(ctx, sym)) "" else "[[maybe_unused]] "
        val declarator = when {
            sym.isMut -> "$spelled $name"
            spelled.endsWith("*") -> "$spelled const $name"
            else -> "const $spelled $name"
        }
        if (CppHoister.isSecondClass(t) || CppHoister.holdsSecondClass(t)) {
            // Design 30, 2.1: a view is never kept in a local, nor is anything that holds one (1.2).
            lower.hoister.internalView(decl, "the local '${decl.name.value}' holds a view, a ${t.display()}", if (CppHoister.isSecondClass(t)) "local" else "type")
        }
        val init = decl.value ?: return listOf("$unused$declarator{};")
        val scalar = t is KType.Scalar
        // A `with` that builds in the local itself: the local from the receiver, then the block's lines on it.
        (init as? WithExpr)?.let { w -> ctx.model.withs[w]?.takeIf { it.declares }?.let { info ->
            val first = "$unused$declarator = ${lower.emit(w.receiver, CppPrec.ASSIGN)};"
            state.bind(info.temp, name)
            return listOf(first) + if (w.body.isEmpty()) emptyList() else block(ctx, w.body)
        } }
        return listOf(when {
            scalar -> "$unused$declarator{${lower.emit(init, CppPrec.ASSIGN)}};"
            init is BuilderExpr && lower.isSequence(init) && ctx.model.coercion(init) == null -> "$unused$declarator = ${lower.bracedElements(init)};"
            else -> "$unused$declarator = ${lower.emit(init, CppPrec.ASSIGN)};"
        })
    }

    private fun tryStatement(ctx: CppEmitContextImpl, e: TryExpr): List<String> {
        val lower = CppLowering.of(ctx)
        val state = lower.state
        if (lower.freestanding) {
            ctx.unsupported(e, "try in a freestanding module (D41: throw is kira::panic there, so nothing is caught)")
            return emptyList()
        }
        val out = mutableListOf("try")
        out += block(ctx, e.tryBlock)
        val name = e.exceptionName
        if (name == null) {
            out += "catch(const kira::Error&)"
            out += block(ctx, e.handlerBlock)
            return out
        }
        state.block {
            val ex = state.fresh("ex_")
            out += "catch(const kira::Error& $ex)"
            val local = ctx.model.declSymbol(name) as? LocalSymbol
            val handler = state.block {
                val bound = if (local != null) {
                    val n = state.declare(local, ctx.names.escape(name.value)) { taken(ctx, it) }
                    val unused = if (isRead(ctx, local)) "" else "[[maybe_unused]] "
                    listOf("${unused}const kira::Str& $n = $ex.message;")
                } else {
                    emptyList()
                }
                bound + e.handlerBlock.flatMap { render(ctx, it) }
            }
            out += "{"
            out += handler.flatMap { it.split('\n') }.map { if (it.isEmpty()) it else "    $it" }
            out += "}"
        }
        return out
    }

    // ---- if-expressions that are no ternary (R18) -----------------------------------------------

    /**
     * `[&]() -> T { if(c) { ...; return a; } else { ...; return b; } }()`: an if-expression
     * whose branches hold statements, or end in a `throw`.
     */
    fun ifExprLambda(ctx: CppEmitContextImpl, e: IfExpr, t: KType): String {
        val lower = CppLowering.of(ctx)
        val state = lower.state
        escapingJump(e)?.let { jump ->
            // Inside the IIFE a return would leave the lambda, not the function, and a break or
            // continue would have no loop: refused rather than lowered to something else.
            ctx.unsupported(jump, "a ${jumpName(jump)} inside a branch of an if-expression that is not a ternary (its branches become a C++ lambda)")
        }
        val capture = if (state.inBody) "[&]" else "[]"
        val ret = ctx.spell(t, Pos.RETURN, e)
        val lines = state.block { ifChain(ctx, e) }
        return "$capture() -> $ret\n{\n${CppHoister.indent(lines)}\n}()"
    }

    /**
     * A `return` anywhere in [e]'s branches, or a `break` or `continue` outside a loop the
     * branches hold themselves: a jump out of the if-expression (not into a nested lambda, whose
     * own return is its own).
     */
    private fun escapingJump(e: IfExpr): Statement? {
        fun scan(statements: List<Statement>, inLoop: Boolean): Statement? {
            for (s in statements) {
                val found: Statement? = when (s) {
                    is ReturnStatement -> s
                    is BreakStatement, is ContinueStatement -> if (inLoop) null else s
                    is WhileIterationStatement -> scan(s.statements, true)
                    is InIterationStatement -> scan(s.body, true)
                    is IfSelectionStatement -> scan(s.thenStatements, inLoop) ?: s.elseBranches.firstNotNullOfOrNull { b ->
                        when (b) {
                            is ElseIfBranchStatement -> scan(b.statements, inLoop)
                            is ElseBranchStatement -> scan(b.statements, inLoop)
                        }
                    }
                    else -> (s.expr as? TryExpr)?.let { scan(it.tryBlock, inLoop) ?: scan(it.handlerBlock, inLoop) }
                        ?: (s.expr as? IfExpr)?.let { scan(it.thenBranch, inLoop) ?: scan(it.elseBranch, inLoop) }
                }
                if (found != null) {
                    return found
                }
            }
            return null
        }
        return scan(e.thenBranch, false) ?: scan(e.elseBranch, false)
    }

    private fun jumpName(s: Statement): String = when (s) {
        is ReturnStatement -> "return"
        is BreakStatement -> "break"
        else -> "continue"
    }

    private fun ifChain(ctx: CppEmitContextImpl, e: IfExpr): List<String> {
        val out = mutableListOf<String>()
        out += CppWriter.ifHead(cond(ctx, e.condition))
        out += branch(ctx, e.thenBranch)
        val nested = e.elseBranch.singleOrNull()?.takeIf { it.javaClass == Statement::class.java }?.expr as? IfExpr
        if (nested != null && ctx.model.ifShape(nested) != true) {
            val chain = ifChain(ctx, nested)
            out += "else ${chain.first()}"
            out += chain.drop(1)
        } else {
            out += "else"
            out += branch(ctx, e.elseBranch)
        }
        return out
    }

    /** A branch of an if-expression: its statements, then `return` of the value it ends in. */
    private fun branch(ctx: CppEmitContextImpl, statements: List<Statement>): List<String> {
        val lower = CppLowering.of(ctx)
        val state = lower.state
        val inner = state.block {
            val body = statements.dropLast(1).flatMap { render(ctx, it) }
            val last = statements.lastOrNull()
            val value = last?.let { lower.branchValue(listOf(it)) }
            val tail = when {
                last == null -> emptyList()
                value == null || value is ThrowExpr || ctx.model.typeOrNull(value) == KType.Never -> render(ctx, last)
                else -> {
                    // A `with` in the branch's value runs before the `return` that holds it.
                    val (ret, withs) = collectingWiths(ctx) { "return ${lower.emit(value, CppPrec.NONE)};" }
                    withs + ret
                }
            }
            body + tail
        }
        return listOf("{") + inner.flatMap { it.split('\n') }.map { if (it.isEmpty()) it else "    $it" } + "}"
    }

    // ---- names -----------------------------------------------------------------------------------

    /**
     * Whether [name], declared as a local, would hide a variable `-Wshadow` (gcc, clang) and
     * C4459 (MSVC) warn about: a module constant or state, or a field of the enclosing type.
     * A function of the same name is not one: none of the three warns when a variable hides a
     * function (measured by the numerics golden's local `scaled` beside its function `scaled`).
     */
    fun taken(ctx: CppEmitContextImpl, name: String): Boolean {
        if (ctx.symbol.members[name] is net.exoad.kira.compiler.analysis.types.GlobalSymbol) {
            return true
        }
        val owner = CppLowering.of(ctx).state.frame?.owner ?: ctx.scope ?: return false
        return fieldNames(owner).contains(name)
    }

    private fun fieldNames(owner: TypeSymbol): Set<String> {
        val out = HashSet<String>()
        var c: ClassSymbol? = owner as? ClassSymbol
        val seen = Collections.newSetFromMap(IdentityHashMap<ClassSymbol, Boolean>())
        while (c != null && seen.add(c)) {
            c.fields.forEach { out.add(it.name) }
            c = c.superclass?.sym as? ClassSymbol
        }
        return out
    }

    /**
     * Per module emission: every local and parameter declared in a body written so far, and
     * whether anything reads it (true) or only writes it (false).
     */
    private val reads = java.util.WeakHashMap<CppEmitContextImpl, IdentityHashMap<Symbol, Boolean>>()

    /** Whether [sym] is read in its body; true for a symbol of a body that was not scanned. */
    fun isRead(ctx: CppEmitContextImpl, sym: Symbol): Boolean = reads[ctx]?.get(sym) ?: true

    /**
     * The locals and parameters [statements] declare or use: true for one an identifier reads
     * (anything but the name that declares it or the whole target of `=` or `op=`), false for
     * one that is only declared or written (gcc's -Wunused-but-set-variable counts `x += 1` as a
     * write only). Writing a `mut` parameter writes the caller's variable (`T&`), which is a use.
     */
    fun readsIn(ctx: CppEmitContextImpl, statements: List<Statement>): Map<Symbol, Boolean> {
        val model = ctx.model
        val out = IdentityHashMap<Symbol, Boolean>()
        val declaring = Collections.newSetFromMap(IdentityHashMap<Identifier, Boolean>())
        val written = Collections.newSetFromMap(IdentityHashMap<Identifier, Boolean>())
        statements.forEach { st ->
            AstTree.walk(st) { node ->
                when (node) {
                    is AssignmentExpr -> written.add(node.target)
                    is CompoundAssignmentExpr -> (node.left as? Identifier)?.let { written.add(it) }
                    is VariableDecl -> declaring.add(node.name)
                    is net.exoad.kira.compiler.frontend.parser.ast.expressions.InIterationExpr -> declaring.add(node.initializer)
                    is net.exoad.kira.compiler.frontend.parser.ast.expressions.FunctionDeclParameterExpr -> declaring.add(node.name)
                    is TryExpr -> node.exceptionName?.let { declaring.add(it) }
                    else -> {}
                }
            }
        }
        statements.forEach { st ->
            AstTree.walk(st) { node: ASTNode ->
                if (node is Identifier && node !is IntrinsicExpr) {
                    val sym = model.symbolOf(node)
                    if (sym is LocalSymbol || sym is ParamSymbol) {
                        val use = node !in declaring && (node !in written || (sym is ParamSymbol && sym.byRef))
                        out[sym] = (out[sym] ?: false) || use
                    }
                }
            }
        }
        return out
    }
}
