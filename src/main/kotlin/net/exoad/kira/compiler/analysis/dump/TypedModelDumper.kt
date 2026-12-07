package net.exoad.kira.compiler.analysis.dump

import net.exoad.kira.compiler.frontend.parser.ast.KiraUnparser

import net.exoad.kira.compiler.analysis.types.*
import net.exoad.kira.compiler.frontend.parser.ast.AstTree


import net.exoad.kira.compiler.frontend.parser.ast.ASTNode
import net.exoad.kira.compiler.frontend.parser.ast.declarations.Decl
import net.exoad.kira.compiler.frontend.parser.ast.declarations.ModuleDecl
import net.exoad.kira.compiler.frontend.parser.ast.elements.AnonymousIdentifier
import net.exoad.kira.compiler.frontend.parser.ast.elements.BinaryOp
import net.exoad.kira.compiler.frontend.parser.ast.elements.ConstTypeArg
import net.exoad.kira.compiler.frontend.parser.ast.elements.Identifier
import net.exoad.kira.compiler.frontend.parser.ast.elements.Type
import net.exoad.kira.compiler.frontend.parser.ast.expressions.ArrayIndexExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.AssignmentExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.BinaryExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.CompoundAssignmentExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.Expr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.InIterationExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.FunctionCallExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.FunctionCallNamedParameterExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.FunctionCallPositionalParameterExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.FunctionDeclParameterExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.FunctionDefExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.IfExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.IntrinsicExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.LambdaExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.MemberAccessExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.NoExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.ObjectInitExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.PlaceAssignmentExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.RangeExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.ThisExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.ThrowExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.TryExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.TernaryExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.BuilderExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.TypeCastExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.TypeCheckExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.UnaryExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.WithExpr
import net.exoad.kira.compiler.frontend.parser.ast.literals.CharLiteral
import net.exoad.kira.compiler.frontend.parser.ast.literals.FloatLiteral
import net.exoad.kira.compiler.frontend.parser.ast.literals.IntegerLiteral
import net.exoad.kira.compiler.frontend.parser.ast.literals.InterpolatedStringLiteral
import net.exoad.kira.compiler.frontend.parser.ast.literals.InterpolationPart
import net.exoad.kira.compiler.frontend.parser.ast.literals.NullLiteral
import net.exoad.kira.compiler.frontend.parser.ast.literals.StringLiteral
import net.exoad.kira.compiler.frontend.parser.ast.statements.BreakStatement
import net.exoad.kira.compiler.frontend.parser.ast.statements.ContinueStatement
import net.exoad.kira.compiler.frontend.parser.ast.statements.InIterationStatement
import net.exoad.kira.compiler.frontend.parser.ast.statements.IfSelectionStatement
import net.exoad.kira.compiler.frontend.parser.ast.statements.ReturnStatement
import net.exoad.kira.compiler.frontend.parser.ast.statements.Statement
import net.exoad.kira.compiler.frontend.parser.ast.statements.UseStatement
import net.exoad.kira.compiler.frontend.parser.ast.statements.WhileIterationStatement
import net.exoad.kira.source.SourceContext
import net.exoad.kira.source.SourcePosition
import java.io.File
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap

/**
 * Text dumps of a [TypedProgram] for golden tests.
 *
 * [dump] prints one line per expression, in source order:
 *
 *     proto.kira:31:12  s.length()  Size  call=MAGIC(Str.length)
 *
 * The columns are separated by two spaces: `file:line:col`, the expression's text, its type
 * (`?` when none was recorded), then any of `call=`, `member=`, `coerce=`, `conv=`,
 * `const=`, `place=` and `sym=` that the model holds for it, in that order.
 *
 * [dumpSymbols] prints one line per symbol (kind, type and flags) and then the diagnostics.
 */
object TypedModelDumper {
    /**
     * One line per expression of [source]. With [includeUntyped] false (the default) an
     * expression the model says nothing about is skipped.
     */
    fun dump(program: TypedProgram, source: SourceContext, includeUntyped: Boolean = false): String {
        val model = program.model
        val file = File(source.file).name
        val names = declarationNames(source.ast)
        val positions = PositionIndex(source)
        data class Line(val pos: SourcePosition, val order: Int, val text: String)
        val lines = mutableListOf<Line>()
        var order = 0
        AstTree.walk(source.ast) { node ->
            if (node !is Expr || !isDumpable(node) || names.containsKey(node)) {
                return@walk
            }
            val facts = facts(model, node)
            val type = model.types[node]
            if (!includeUntyped && type == null && facts.isEmpty()) {
                return@walk
            }
            val pos = positions.of(node) ?: SourcePosition.UNKNOWN
            val cols = mutableListOf("$file:${pos.lineNumber}:${pos.column}", KiraUnparser.text(node), type?.display() ?: "?")
            cols.addAll(facts)
            lines.add(Line(pos, order++, cols.joinToString("  ")))
        }
        return lines.sortedWith(compareBy<Line>({ it.pos }, { it.order })).joinToString("\n") { it.text }
    }

    private fun isDumpable(node: Expr): Boolean = when (node) {
        is Decl, is Type, is FunctionDefExpr, is FunctionDeclParameterExpr, is ModuleDecl,
        is FunctionCallPositionalParameterExpr, is FunctionCallNamedParameterExpr,
        is InIterationExpr, is NoExpr -> false
        else -> true
    }

    private fun facts(model: TypedModel, node: Expr): List<String> {
        val out = mutableListOf<String>()
        val call = (node as? FunctionCallExpr)?.let { model.calls[it] } ?: model.opCalls[node]
        call?.let { out.add("call=${callText(it)}") }
        (node as? MemberAccessExpr)?.let { model.members[it] }?.let { out.add("member=${memberText(it)}") }
        model.coercions[node]?.let { out.add("coerce=${coercionText(it)}") }
        (node as? TypeCastExpr)?.let { model.conversions[it] }?.let { out.add("conv=$it") }
        model.consts[node]?.let { out.add("const=$it") }
        model.places[node]?.let { out.add("place=${placeText(it)}") }
        (node as? Identifier)?.let { model.refs[it] }?.let { out.add("sym=${it.qualifiedName}") }
        return out
    }

    fun callText(call: ResolvedCall): String {
        val fn = call.fn ?: return call.kind.name
        return "${call.kind.name}(${fn.qualifiedNameShort()})"
    }

    private fun FnSymbol.qualifiedNameShort(): String = if (owner != null) "${owner.name}.$name" else name

    fun memberText(ref: MemberRef): String = when (ref) {
        is MemberRef.Field -> "Field(${ref.field.qualifiedName}: ${ref.type.display()})"
        is MemberRef.Method -> "Method(${ref.fn.qualifiedName})"
        is MemberRef.ModuleMember -> "Module(${ref.module.uri}.${ref.symbol.name})"
    }

    fun coercionText(c: Coercion): String = when (c) {
        is Coercion.WrapSome -> "WrapSome(${c.inner.display()})"
        is Coercion.NoneOf -> "NoneOf(${c.inner.display()})"
        is Coercion.Upcast -> "Upcast(${c.from.display()} -> ${c.to.display()})"
        is Coercion.FnRef -> "FnRef(${c.fn.qualifiedName})"
        is Coercion.ToView -> "ToView(${c.from.display()})"
        Coercion.StrConstReceiver -> "StrConstReceiver"
    }

    fun placeText(p: Place): String = when (p) {
        is Place.Local -> "Local(${p.sym.name})"
        is Place.Param -> "Param(${p.sym.name})"
        is Place.Global -> "Global(${p.sym.name})"
        is Place.This -> "This(${p.owner.name})"
        is Place.Field -> "Field(${p.receiver?.let { placeText(it) } ?: "_"}.${p.sym.name})"
        is Place.Index -> "Index(${placeText(p.container)}, ${p.kind})"
    }

    /**
     * Identifiers that are not expressions: a declaration's own name, and the name inside a
     * Type node. The expression dump skips them.
     */
    private fun declarationNames(root: ASTNode): IdentityHashMap<ASTNode, Boolean> {
        val names = IdentityHashMap<ASTNode, Boolean>()
        AstTree.walk(root) { node ->
            when (node) {
                is Type -> names[node.identifier] = true
                is UseStatement -> names[node.uri] = true
                is Decl -> names[node.name] = true
                is FunctionDeclParameterExpr -> names[node.name] = true
                is InIterationExpr -> names[node.initializer] = true
                is FunctionCallNamedParameterExpr -> names[node.name] = true
                is TryExpr -> node.exceptionName?.let { names[it] = true }
                is ObjectInitExpr -> {}
                else -> {}
            }
        }
        return names
    }

    /**
     * One line per symbol of the modules [include] accepts (all but the stdlib by default),
     * in module-URI order, each module's declarations in source order, then the diagnostics
     * located in those modules. Stable across machines: files are shown by their module path.
     */
    fun dumpSymbols(program: TypedProgram, include: (ModuleSymbol) -> Boolean = { !it.isStdlib }): String {
        val out = StringBuilder()
        val shown = program.modules.filter(include).sortedBy { it.uri }
        for (m in shown) {
            SymbolLines(program, out).module(m)
        }
        val shownSources = shown.map { it.source }.toSet()
        val diags = program.diagnostics
            .filter { d -> d.source == null || d.source in shownSources }
            .sortedWith(compareBy<TypeDiagnostic>({ d -> d.source?.let { program.moduleOf(it)?.uri } ?: "" }, { it.position ?: SourcePosition.UNKNOWN }, { it.code }, { it.message }))
        for (d in diags) {
            val file = d.source?.let { program.moduleOf(it) }?.let { logicalPath(it) } ?: "<unknown>"
            out.append("diag ").append(d.severity.name.lowercase()).append(' ').append(d.code).append(' ')
                .append(d.render(file).substringBefore(": ")).append("  ").append(d.message).append('\n')
        }
        return out.toString()
    }

    /** `app/main.kira` for `app:main`: stable regardless of where the checkout lives. */
    fun logicalPath(m: ModuleSymbol): String = "${m.packageName}/${m.pathSegments.joinToString("/")}.kira"

    private class SymbolLines(val program: TypedProgram, val out: StringBuilder) {
        fun module(m: ModuleSymbol) {
            val flags = mutableListOf("profile=${m.profile}", "ns=${m.cppNamespace}")
            if (m.isHeaderOnly) flags.add("headerOnly")
            flags.add("imports=[${m.imports.joinToString(", ") { it.uri }}]")
            line(0, "module ${m.uri}", flags)
            for (s in m.declarations) {
                symbol(1, s)
            }
            for (st in m.statements) {
                line(1, "stmt ${KiraUnparser.text(st.expr)}", emptyList())
            }
        }

        fun symbol(indent: Int, s: Symbol) {
            when (s) {
                is ClassSymbol -> classLine(indent, s)
                is TraitSymbol -> traitLine(indent, s)
                is AliasSymbol -> line(indent, "alias ${s.name}${typeParams(s.typeParams)} = ${s.target.display()}", common(s.isPub, s.markers, null))
                is GlobalSymbol -> {
                    val flags = common(s.isPub, s.markers, s.foreign)
                    if (s.isMut) flags.add("mut")
                    if (s.isConstant) flags.add("const")
                    s.constValue?.let { flags.add("value=$it") }
                    if (s.init != null && s.constValue == null) flags.add("init=${KiraUnparser.text(s.init)}")
                    line(indent, "global ${s.name}: ${s.type.display()}", flags)
                }
                is FnSymbol -> fnLine(indent, s)
                else -> line(indent, "${s.javaClass.simpleName} ${s.name}", emptyList())
            }
        }

        private fun classLine(indent: Int, c: ClassSymbol) {
            val parents = listOfNotNull(c.superclass?.display()) + c.traits.map { it.display() }
            val head = "${c.kind.name.lowercase()} ${c.name}${typeParams(c.typeParams)}${if (parents.isEmpty()) "" else " : ${parents.joinToString(", ")}"}"
            val flags = common(c.isPub, c.markers, c.foreign)
            if (c.isSubclassed) flags.add("subclassed")
            if (c.initially != null) flags.add("initially")
            line(indent, head, flags)
            c.fields.forEach { f ->
                val ff = mutableListOf<String>()
                if (f.isPub) ff.add("pub")
                if (f.isMut) ff.add("mut")
                if (f.isRequired) ff.add("require")
                f.default?.let { ff.add("default=${KiraUnparser.text(it)}") }
                if (f.markers.isNotEmpty()) ff.add(f.markers.joinToString(" "))
                ff.add("#${f.index}")
                line(indent + 1, "field ${f.name}: ${f.type.display()}", ff)
            }
            c.methods.forEach { fnLine(indent + 1, it) }
        }

        private fun traitLine(indent: Int, t: TraitSymbol) {
            val head = "trait ${t.name}${typeParams(t.typeParams)}${if (t.parents.isEmpty()) "" else " : ${t.parents.joinToString(", ") { it.display() }}"}"
            line(indent, head, common(t.isPub, t.markers, t.foreign))
            t.methods.forEach { fnLine(indent + 1, it) }
            line(indent + 1, "flat [${t.flatMethods.joinToString(", ") { it.qualifiedName }}]", emptyList())
        }

        private fun fnLine(indent: Int, f: FnSymbol) {
            val params = f.params.joinToString(", ") { p ->
                (if (p.byRef) "mut " else "") + "${p.name}: ${p.type.display()}" + (p.default?.let { " = ${KiraUnparser.text(it)}" } ?: "")
            }
            val kind = if (f.isOperator) "op" else "fn"
            val flags = common(f.isPub, f.markers, f.foreign)
            if (f.isMutMethod) flags.add("mut")
            if (f.isOverride) flags.add("override")
            if (f.isVirtual) flags.add("virtual")
            if (f.isConst) flags.add("const")
            if (f.hasBody) flags.add("body")
            f.overrides?.let { flags.add("overrides=${it.qualifiedName}") }
            line(indent, "$kind ${f.name}${typeParams(f.typeParams)}: ($params) ${f.ret.display()}", flags)
        }

        private fun typeParams(tps: List<TypeParamSymbol>): String {
            if (tps.isEmpty()) return ""
            return tps.joinToString(", ", "<", ">") { tp ->
                if (tp.bounds.isEmpty()) tp.name else "${tp.name}: ${tp.bounds.joinToString(" + ") { it.display() }}"
            }
        }

        private fun common(isPub: Boolean, markers: List<Marker>, foreign: Foreign?): MutableList<String> {
            val flags = mutableListOf<String>()
            if (isPub) flags.add("pub")
            when (foreign) {
                is Foreign.Magic -> flags.add("magic=${foreign.key}")
                is Foreign.Extern -> flags.add("extern=${foreign.params.entries.joinToString(",", "{", "}") { "${it.key}=${it.value}" }}")
                null -> {}
            }
            markers.filter { it.name != "_magic" && it.name != "_extern" && it.name != "magic" }.forEach { flags.add(it.toString()) }
            return flags
        }

        private fun line(indent: Int, head: String, flags: List<String>) {
            out.append("  ".repeat(indent)).append(head)
            if (flags.isNotEmpty()) {
                out.append("  ").append(flags.joinToString(" "))
            }
            out.append('\n')
        }
    }

    /** The start of each node: its own origin or its subtree's earliest one, memoized. */
    private class PositionIndex(val source: SourceContext) {
        private val memo = IdentityHashMap<ASTNode, SourcePosition?>()

        fun of(node: ASTNode): SourcePosition? {
            if (memo.containsKey(node)) {
                return memo[node]
            }
            var best: SourcePosition? = source.astOrigins[node]?.takeIf { it.lineNumber >= 0 }
            for (child in AstTree.children(node)) {
                val p = of(child) ?: continue
                if (best == null || p < best) {
                    best = p
                }
            }
            memo[node] = best
            return best
        }
    }
}
