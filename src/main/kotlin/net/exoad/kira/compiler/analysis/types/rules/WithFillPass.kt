package net.exoad.kira.compiler.analysis.types.rules

import net.exoad.kira.compiler.analysis.types.ClassKind
import net.exoad.kira.compiler.analysis.types.ClassSymbol
import net.exoad.kira.compiler.analysis.types.KType
import net.exoad.kira.compiler.analysis.types.LocalSymbol
import net.exoad.kira.compiler.analysis.types.typer.RulePass
import net.exoad.kira.compiler.analysis.types.Severity
import net.exoad.kira.compiler.analysis.types.TraitSymbol
import net.exoad.kira.compiler.analysis.types.TypedProgram
import net.exoad.kira.compiler.analysis.types.display
import net.exoad.kira.compiler.frontend.parser.ast.ASTNode
import net.exoad.kira.compiler.frontend.parser.ast.AstTree
import net.exoad.kira.compiler.frontend.parser.ast.KiraUnparser
import net.exoad.kira.compiler.frontend.parser.ast.declarations.VariableDecl
import net.exoad.kira.compiler.frontend.parser.ast.elements.Identifier
import net.exoad.kira.compiler.frontend.parser.ast.elements.Type
import net.exoad.kira.compiler.frontend.parser.ast.expressions.Expr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.FunctionCallExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.FunctionCallNamedParameterExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.MemberAccessExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.ObjectInitExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.PlaceAssignmentExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.WithExpr
import net.exoad.kira.compiler.frontend.parser.ast.statements.Statement

/** One local filled right after its declaration: where, what, and whether `with` can say it unchanged ([reason] otherwise). */
internal class WithSite(
    val file: String,
    val line: Int,
    val local: String,
    val receiver: String,
    val receiverType: String,
    val calls: Int,
    val reason: String?,
    val suggestion: String,
) {
    val safe: Boolean get() = reason == null

    /** The site as the dump file writes it. */
    fun json(): Map<String, Any?> = linkedMapOf(
        "file" to file, "line" to line, "local" to local, "receiver" to receiver, "receiver_type" to receiverType,
        "calls" to calls, "safe" to safe, "unsafe_reason" to reason, "suggestion" to suggestion,
    )
}

/**
 * `rules.with.fill`: a local declared from an expression and then filled by two or more
 * consecutive `x.f(..)` or `x.field = ..` statements is one `recv with { .. }`. A run whose
 * rewrite would mean something else (a name that is also a member of the receiver, an
 * argument reading the local, a receiver `with` cannot build) is recorded in
 * [TypedProgram.withSites], and with KIRA_WITH_SITES=<file> every site is appended to that file as one JSON line.
 * Only a target that lowers `with` (py) is told; the others are not.
 */
internal class WithFillPass : RulePass {
    override val name: String = "with-fill"

    override fun run(program: TypedProgram) {
        val r = Rules(program)
        val scan = Scan(r)
        for (m in program.workspaceModules) {
            scan.visit(m.source.ast, emptyList())
        }
        val tell = program.options.lowersWith
        val dump = System.getenv("KIRA_WITH_SITES")?.takeIf { it.isNotBlank() }
        for ((site, at) in scan.found) {
            program.withSites.add(site)
            if (site.safe && tell) {
                r.report("rules.with.fill", message(site), at, Severity.WARNING)
            }
        }
        if (dump != null) {
            val gson = com.google.gson.Gson()
            java.io.File(dump).appendText(program.withSites.joinToString("") { gson.toJson(it.json()) + "\n" })
        }
    }

    private fun message(s: WithSite): String =
        "`${s.local}` is declared from ${s.receiver} and then filled by ${s.calls} consecutive statements; " +
            "build it in one expression with `with` instead, so no half built value is named:\n" +
            s.suggestion.prependIndent("    ")

    /** One statement of a run: its text inside the block, and the expressions it evaluates. */
    private class Fill(val text: String, val args: List<Expr>, val callNode: FunctionCallExpr?)

    private class Scan(val r: Rules) {
        val found = mutableListOf<Pair<WithSite, ASTNode>>()
        private val model get() = r.model

        fun visit(n: ASTNode, withs: List<WithExpr>) {
            val inner = if (n is WithExpr) withs + n else withs
            blocksOf(n).forEach { block(it, inner) }
            AstTree.children(n).forEach { visit(it, inner) }
        }

        /** The statement lists [n] holds directly (a function body, a branch, a loop body, a `with` body). */
        private fun blocksOf(n: ASTNode): List<List<Statement>> {
            val out = mutableListOf<List<Statement>>()
            var c: Class<*>? = n.javaClass
            while (c != null && c != Any::class.java) {
                for (f in c.declaredFields) {
                    if (java.lang.reflect.Modifier.isStatic(f.modifiers) || !List::class.java.isAssignableFrom(f.type)) {
                        continue
                    }
                    f.isAccessible = true
                    val v = f.get(n) as? List<*> ?: continue
                    if (v.isNotEmpty() && v.all { it is Statement }) {
                        @Suppress("UNCHECKED_CAST")
                        out.add(v as List<Statement>)
                    }
                }
                c = c.superclass
            }
            return out
        }

        private fun block(stmts: List<Statement>, withs: List<WithExpr>) {
            var i = 0
            while (i < stmts.size) {
                val d = stmts[i].takeIf { it.javaClass == Statement::class.java }?.expr as? VariableDecl
                val sym = d?.let { model.declSyms[it] as? LocalSymbol }
                if (d == null || sym == null || d.value == null) {
                    i++
                    continue
                }
                val fills = mutableListOf<Fill>()
                var j = i + 1
                while (j < stmts.size) {
                    fills.add(fill(stmts[j], sym) ?: break)
                    j++
                }
                if (fills.size >= 2) {
                    site(d, sym, fills, withs)
                    i = j
                } else {
                    i++
                }
            }
        }

        private fun isLocal(e: Expr, sym: LocalSymbol): Boolean = e is Identifier && model.refs[e] === sym

        /** [s] as a statement of a run on [sym]: a method call on it, or an assignment to one of its fields. */
        private fun fill(s: Statement, sym: LocalSymbol): Fill? {
            if (s.javaClass != Statement::class.java) {
                return null
            }
            when (val e = s.expr) {
                is MemberAccessExpr -> {
                    val call = e.member as? FunctionCallExpr ?: return null
                    if (!isLocal(e.origin, sym) || !method(call)) {
                        return null
                    }
                    return Fill(KiraUnparser.text(call), params(call), call)
                }
                is FunctionCallExpr -> {
                    val ma = e.name as? MemberAccessExpr ?: return null
                    val name = ma.member as? Identifier ?: return null
                    if (!isLocal(ma.origin, sym) || !method(e)) {
                        return null
                    }
                    return Fill(KiraUnparser.text(FunctionCallExpr(name, e.positionalParameters, e.namedParameters, e.typeArguments)), params(e), e)
                }
                is PlaceAssignmentExpr -> {
                    val t = e.target as? MemberAccessExpr ?: return null
                    val field = t.member as? Identifier ?: return null
                    if (!isLocal(t.origin, sym)) {
                        return null
                    }
                    val op = e.operator?.symbol?.joinToString("") { it.rep.toString() } ?: ""
                    return Fill("${field.value} $op= ${KiraUnparser.text(e.value)}", listOf(e.value), null)
                }
                else -> return null
            }
        }

        private fun method(call: FunctionCallExpr): Boolean = model.calls[call]?.let { it.fn != null && !it.implicitThis } == true

        private fun params(c: FunctionCallExpr): List<Expr> = c.positionalParameters.map { it.value } + c.namedParameters.map { it.value }

        private fun site(d: VariableDecl, sym: LocalSymbol, fills: List<Fill>, withs: List<WithExpr>) {
            val value = d.value ?: return
            val rt = model.types[value] as? KType.Nominal ?: return
            val where = r.program.locate(d) ?: return
            val members = membersOf(rt)
            val reason = why(d, sym, rt, members, fills, withs)
            val recv = KiraUnparser.text(value)
            val type = KiraUnparser.type(d.type).let { if (sym.isMut) "Mutable<$it>" else it }
            val head = "${sym.name}: $type"
            val body = fills.joinToString("\n") { "    ${it.text}" }
            val suggestion = "$head { $recv with {\n$body\n} }"
            found.add(WithSite(where.first.file, where.second.lineNumber, sym.name, recv, rt.display(), fills.size, reason, suggestion) to d)
        }

        /** Why `recv with { .. }` would not mean the run (null when it does). */
        private fun why(d: VariableDecl, sym: LocalSymbol, rt: KType.Nominal, members: Set<String>, fills: List<Fill>, withs: List<WithExpr>): String? {
            val cls = rt.sym as? ClassSymbol
            when {
                cls == null -> return "${rt.display()} is not a class"
                cls.kind == ClassKind.MAGIC && !cls.isMutableType -> return "${rt.display()} is a stdlib magic type that is not Mutable"
                (cls.kind == ClassKind.OPAQUE || cls.foreign != null) && !cls.isMutableType -> return "${rt.display()} is made by the host"
            }
            val declared = sym.type.display().removePrefix("Mutable<").removeSuffix(">")
            if (declared != rt.display() && sym.type.display() != rt.display()) {
                return "${sym.name} is declared as ${sym.type.display()}, not ${rt.display()}, so its calls resolve on another type"
            }
            for (w in withs) {
                val outer = model.types[w.receiver] as? KType.Nominal ?: continue
                val shared = membersOf(outer).intersect(members)
                if (shared.isNotEmpty()) {
                    return "it is inside a `with` on ${outer.display()}, which also has ${shared.joinToString(", ") { "'$it'" }}"
                }
            }
            for (f in fills) {
                for (a in f.args) {
                    scan(a, sym, rt, members)?.let { return it }
                }
            }
            return null
        }

        /** The first thing in [n] that would mean something else inside the `with`. */
        private fun scan(n: ASTNode, sym: LocalSymbol, rt: KType.Nominal, members: Set<String>): String? {
            fun again(k: ASTNode) = scan(k, sym, rt, members)
            fun call(c: FunctionCallExpr, selector: Boolean): String? {
                if (!selector) {
                    (c.name as? Identifier)?.let { id ->
                        if (id.value in members) return clash(id.value, rt)
                    }
                    if (c.name !is Identifier) again(c.name)?.let { return it }
                }
                return (c.positionalParameters.map { it.value } + c.namedParameters.map { it.value }).firstNotNullOfOrNull { again(it) }
            }
            return when (n) {
                is Type -> null
                is Identifier -> when {
                    model.refs[n] === sym -> "an argument reads ${sym.name} itself, which is half built there"
                    n.value in members -> clash(n.value, rt)
                    else -> null
                }
                is MemberAccessExpr -> again(n.origin) ?: (n.member as? FunctionCallExpr)?.let { call(it, true) }
                is FunctionCallExpr -> call(n, false)
                is FunctionCallNamedParameterExpr -> again(n.value)
                is ObjectInitExpr -> (n.positionalArgs + n.namedArgs.map { it.value }).firstNotNullOfOrNull { again(it) }
                else -> AstTree.children(n).firstNotNullOfOrNull { again(it) }
            }
        }

        private fun clash(name: String, rt: KType.Nominal) = "'$name' is also a member of ${rt.display()}, so inside `with` it would mean the receiver's"

        /** Every field and method name a value of [t] has, inherited ones included (the typer's member set). */
        private fun membersOf(t: KType.Nominal): Set<String> {
            val out = LinkedHashSet<String>()
            val seen = HashSet<KType>()
            val queue = ArrayDeque<KType.Nominal>()
            queue.add(t)
            while (queue.isNotEmpty()) {
                val n = queue.removeFirst()
                if (!seen.add(n)) {
                    continue
                }
                when (val s = n.sym) {
                    is ClassSymbol -> {
                        s.fields.forEach { out.add(it.name) }
                        s.methods.filter { !it.isOperator }.forEach { out.add(it.name) }
                    }
                    is TraitSymbol -> s.methods.filter { !it.isOperator }.forEach { out.add(it.name) }
                    else -> {}
                }
                queue.addAll(r.facts.parents(n))
            }
            return out
        }
    }
}
