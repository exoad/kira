package net.exoad.kira.compiler.backend.codegen

import net.exoad.kira.compiler.CompilationUnit
import net.exoad.kira.compiler.diagnostics.Diagnostics
import net.exoad.kira.compiler.frontend.parser.ast.KiraASTVisitor
import net.exoad.kira.compiler.frontend.parser.ast.RootASTNode
import net.exoad.kira.compiler.frontend.parser.ast.UnsupportedConstruct
import net.exoad.kira.compiler.frontend.parser.ast.declarations.ClassDecl
import net.exoad.kira.compiler.frontend.parser.ast.declarations.Decl
import net.exoad.kira.compiler.frontend.parser.ast.declarations.FunctionDecl
import net.exoad.kira.compiler.frontend.parser.ast.declarations.ModuleDecl
import net.exoad.kira.compiler.frontend.parser.ast.declarations.StructDecl
import net.exoad.kira.compiler.frontend.parser.ast.declarations.TraitDecl
import net.exoad.kira.compiler.frontend.parser.ast.declarations.TypeAliasDecl
import net.exoad.kira.compiler.frontend.parser.ast.declarations.VariableDecl
import net.exoad.kira.compiler.frontend.parser.ast.elements.BinaryOp
import net.exoad.kira.compiler.frontend.parser.ast.elements.ConstTypeArg
import net.exoad.kira.compiler.frontend.parser.ast.elements.Identifier
import net.exoad.kira.compiler.frontend.parser.ast.elements.Type
import net.exoad.kira.compiler.frontend.parser.ast.expressions.Expr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.FunctionCallExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.FunctionCallNamedParameterExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.FunctionCallPositionalParameterExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.FunctionDeclParameterExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.IfExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.InIterationExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.IntrinsicExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.MemberAccessExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.NoExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.TernaryExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.TryExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.UnaryExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.TypeCheckExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.WithExpr
import net.exoad.kira.compiler.frontend.parser.ast.literals.FloatLiteral
import net.exoad.kira.compiler.frontend.parser.ast.literals.NullLiteral
import net.exoad.kira.compiler.frontend.parser.ast.statements.BreakStatement
import net.exoad.kira.compiler.frontend.parser.ast.statements.ContinueStatement
import net.exoad.kira.compiler.frontend.parser.ast.statements.ElseBranchStatement
import net.exoad.kira.compiler.frontend.parser.ast.statements.ElseIfBranchStatement
import net.exoad.kira.compiler.frontend.parser.ast.statements.IfElseBranchStatementNode
import net.exoad.kira.compiler.frontend.parser.ast.statements.IfSelectionStatement
import net.exoad.kira.compiler.frontend.parser.ast.statements.ReturnStatement
import net.exoad.kira.compiler.frontend.parser.ast.statements.Statement
import net.exoad.kira.core.OperatorIntrinsics
import net.exoad.kira.core.intrinsics.MagicIntrinsic
import net.exoad.kira.source.SourceContext
import java.io.File

abstract class KiraCodeGenerator(compilationUnit: CompilationUnit) : KiraASTVisitor() {
    init {
        net.exoad.kira.compiler.UnitLink.link(compilationUnit)
    }

    open val compilationUnit: CompilationUnit = compilationUnit

    internal val buffer = StringBuilder()
    internal var indentLevel = 0

    fun visitRootASTNode(node: RootASTNode) {
        node.statements.forEach { it.accept(this) }
    }

    /**
     * A returned ternary, `c ? a : d ? b : e`, as the if/else-if chain of returns it reads as,
     * for a backend that lowers no if value (C, JS); null for an if value with statement arms.
     */
    internal fun returnsOf(e: IfExpr): IfSelectionStatement? {
        if (e !is TernaryExpr) return null
        val branches = mutableListOf<IfElseBranchStatementNode>()
        var rest = e.no
        while (rest is TernaryExpr) {
            branches += ElseIfBranchStatement(rest.condition, listOf(ReturnStatement(rest.yes)))
            rest = rest.no
        }
        branches += ElseBranchStatement(listOf(ReturnStatement(rest)))
        return IfSelectionStatement(e.condition, listOf(ReturnStatement(e.yes)), branches)
    }

    // --- one-shot emit, shared by every single-file backend -----------------

    /** The target's name in a diagnostic ("C", "JS", ...). */
    internal abstract val targetName: String

    /** The file [generate] writes when the caller names none. */
    internal abstract val defaultOutput: String

    /** The whole translation unit, prelude and user layer, before minification. */
    internal abstract fun buildTranslationUnit(): String

    /** Minify + obfuscate the user layer of [source], keeping the prelude untouched. */
    internal abstract fun minifyWritten(source: String): String

    /** Reset every buffer and table before a one-shot emit. */
    internal abstract fun clean()

    /**
     * One-shot emit of the whole compilation unit into [outputPath].
     * Returns the generated source (also written to disk).
     *
     * By default the user layer (everything after the runtime prelude) is
     * minified and obfuscated via [OutputMinifier]. The prelude itself stays
     * byte-identical and readable. `CompilerOptions.minify = false` (the
     * `--readable` CLI flag, or `minify = false`) restores the pretty
     * formatting.
     */
    fun generate(outputPath: String = defaultOutput): String {
        clean()
        val source = try {
            buildTranslationUnitOrFail()
        } catch (e: UnsupportedConstruct) {
            reportUnsupported(e)
        }
        val written = if (compilationUnit.options.minify) minifyWritten(source) else source
        File(outputPath).writeText(written)
        return written
    }

    /** Build the translation unit without writing a file, used by tests. */
    fun emitToString(): String {
        clean()
        return buildTranslationUnitOrFail()
    }

    // --- the AST contract (design 2.4): this backend fails loudly -----------

    /** [buildTranslationUnit], with every [UnsupportedConstruct] naming this target. */
    internal fun buildTranslationUnitOrFail(): String {
        try {
            return buildTranslationUnit()
        } catch (e: UnsupportedConstruct) {
            throw e.withTarget(targetName)
        }
    }

    /**
     * A construct this backend cannot lower surfaces as a compiler diagnostic
     * that names the construct and the target, and the compiler exits 1. The
     * CLI does not catch backend exceptions, and a stack trace is not a
     * diagnostic; tests use [emitToString], which lets the exception through.
     */
    internal fun reportUnsupported(e: UnsupportedConstruct): Nothing {
        val where = compilationUnit.allSources().firstNotNullOfOrNull { source ->
            runCatching { source.astOrigins[e.node] }.getOrNull()
                ?.let { "${source.file}:${it.lineNumber}:${it.column}" }
        }
        Diagnostics.Logging.warn(
            "Kira",
            "\n-- Diagnostic Report: ${e.message}${where?.let { " (at $it)" } ?: ""}\n" +
                "   Compile this program with --target cpp, or rewrite the construct for the $targetName backend."
        )
        kotlin.system.exitProcess(1)
    }

    // --- call-site and type forms no single-file backend lowers -------------

    /**
     * Every function or method that declares a default parameter value, by
     * simple name (the resolution named arguments use), with its parameter
     * list. These backends have no default lowering, so a call that leaves
     * such a parameter out cannot be emitted.
     */
    private val defaultedSignatures: Map<String, List<List<FunctionDeclParameterExpr>>> by lazy {
        val out = mutableMapOf<String, MutableList<List<FunctionDeclParameterExpr>>>()
        fun record(decl: FunctionDecl) {
            if (decl.def.parameters.none { it.defaultValue != null }) return
            out.getOrPut(functionLikeName(decl.name)) { mutableListOf() }
                .add(decl.def.parameters)
        }
        compilationUnit.allSources().forEach { source ->
            source.ast.statements.forEach { stmt ->
                when (val expr = (stmt as? Statement)?.expr ?: stmt) {
                    is FunctionDecl -> record(expr)
                    is ClassDecl -> expr.members.filterIsInstance<FunctionDecl>().forEach(::record)
                    is StructDecl -> expr.members.filterIsInstance<FunctionDecl>().forEach(::record)
                    is TraitDecl -> expr.members.forEach(::record)
                    else -> {}
                }
            }
        }
        out
    }

    /**
     * Whether this backend lowers a call that omits a default-valued parameter. The single-file
     * backends default to refusing, so the parameter never disappears silently; C appends the
     * declared value at the call site.
     */
    internal open val lowersOmittedDefaults: Boolean get() = false

    /** The call-site forms of design 2.4 these backends refuse: `mut` arguments and omitted defaults. */
    internal fun guardNewCallForms(call: FunctionCallExpr) {
        if (call.positionalParameters.any { it.isMut } || call.namedParameters.any { it.isMut }) {
            throw UnsupportedConstruct(call, "a call-site 'mut' argument", targetName)
        }
        if (lowersOmittedDefaults) return
        val callee = when (val name = call.name) {
            is MemberAccessExpr -> (name.member as? Identifier)?.value ?: return
            else -> functionLikeName(name)
        }
        val signatures = defaultedSignatures[callee] ?: return
        val omitted = signatures.firstNotNullOfOrNull { params -> omittedDefault(call, params) } ?: return
        throw UnsupportedConstruct(
            call,
            "a call to '$callee' that omits a default-valued parameter ('$omitted')",
            targetName
        )
    }

    /**
     * The first default-valued parameter of [params] that [call] leaves
     * without an argument, or null. Slots fill the way [NamedArguments.bind]
     * fills them: positional arguments take the leading parameters and a
     * named argument takes the one it names, so a skipped middle default
     * (`g(1, c = 3)` against `(a, b = 2, c = 3)`) is found as well as a
     * trailing one. Measured before: only the trailing positions were
     * inspected. A slot the call cannot bind at all (an unknown name, a
     * missing required parameter) is the analyzer's diagnostic, not this one.
     */
    private fun omittedDefault(call: FunctionCallExpr, params: List<FunctionDeclParameterExpr>): String? {
        val filled = BooleanArray(params.size)
        for (index in call.positionalParameters.indices) {
            if (index < params.size) filled[index] = true
        }
        for (named in call.namedParameters) {
            val index = params.indexOfFirst { it.name.value == named.name.value }
            if (index >= 0) filled[index] = true
        }
        return params.withIndex()
            .firstOrNull { (index, param) -> !filled[index] && param.defaultValue != null }
            ?.value?.name?.value
    }

    /**
     * The type forms of design 2.4 these backends cannot lower: a const type
     * argument (`Arr<UInt8, 32>`, D6) and `mut T` inside a Tuple's arguments
     * (`Fx<T1<mut T>, Void>`, D24). Both used to lower silently to the
     * erased base type, dropping the size and the mutability.
     */
    internal fun guardNewTypeForms(type: Type) {
        if (type is ConstTypeArg) {
            throw UnsupportedConstruct(type, "a const type argument 'T<..., ${type.value.value}>'", targetName)
        }
        if (type.isMutParam) {
            throw UnsupportedConstruct(type, "'mut' in an Fx parameter type 'Tuple<mut T>'", targetName)
        }
        type.children.forEach(::guardNewTypeForms)
    }

    internal fun functionLikeName(expr: Expr): String {
        return when (expr) {
            is Identifier -> expr.value
            is IntrinsicExpr -> expr.intrinsicKey.name
            else -> "_anon"
        }
    }

    internal fun appendIndented(value: String) {
        repeat(indentLevel) { buffer.append("    ") }
        buffer.append(value)
    }

    internal fun appendIndentedLine(value: String = "") {
        appendIndented(value)
        buffer.appendLine()
    }

    internal fun binaryOpSymbol(op: BinaryOp): String {
        return op.symbol.joinToString(separator = "") { it.rep.toString() }
    }

    internal fun isPrintLike(rawName: String): Boolean {
        val canonical = rawName.removePrefix("@").trim('_').lowercase()
        return canonical in setOf("trace", "print", "println", "_trace_", "eprint")
    }

    private val primitiveTypeNames = setOf(
        "Int8", "Int16", "Int32", "Int64",
        "Float32", "Float64", "Bool", "Char",
        "Str", "Num", "Any"
    )

    internal abstract fun receiverTypeOf(expr: Expr): String?

    internal abstract fun emitOperatorCall(opName: String, args: List<Expr>)

    internal fun isKnownNonPrimitive(expr: Expr): Boolean {
        val t = receiverTypeOf(expr) ?: return false
        return t !in primitiveTypeNames
    }

    override fun visitUnaryExpr(unaryExpr: UnaryExpr) {
        val opName = OperatorIntrinsics.unaryName(unaryExpr.operator)
        if (opName != null && isKnownNonPrimitive(unaryExpr.operand)) {
            emitOperatorCall(opName, listOf(unaryExpr.operand))
            return
        }
        buffer.append(unaryExpr.operator.symbol.rep)
        unaryExpr.operand.accept(this)
    }

    override fun visitStatement(statement: Statement) {
        // Control-flow subclasses Statement and override accept(); they never
        // arrive here. Only Expr-shaped statement payloads do.
        when (val expr = statement.expr) {
            is NoExpr -> return
            // Decls and try manage their own terminators / newlines.
            is ClassDecl, is FunctionDecl, is ModuleDecl,
            is TraitDecl, is TypeAliasDecl, is VariableDecl,
            is TryExpr -> {
                expr.accept(this)
                if (buffer.isNotEmpty() && buffer.last() != '\n') {
                    buffer.appendLine()
                }
            }
            else -> {
                appendIndented("")
                expr.accept(this)
                buffer.appendLine(";")
            }
        }
    }

    override fun visitBreakStatement(breakStatement: BreakStatement) {
        appendIndentedLine("break;")
    }

    override fun visitContinueStatement(continueStatement: ContinueStatement) {
        appendIndentedLine("continue;")
    }

    override fun visitFloatLiteral(floatLiteral: FloatLiteral) {
        buffer.append(floatLiteral.value)
    }

    override fun visitFunctionCallNamedParameterExpr(functionCallNamedParameterExpr: FunctionCallNamedParameterExpr) {
        functionCallNamedParameterExpr.value.accept(this)
    }

    override fun visitFunctionCallPositionalParameterExpr(
        functionCallPositionalParameterExpr: FunctionCallPositionalParameterExpr
    ) {
        functionCallPositionalParameterExpr.value.accept(this)
    }

    override fun visitInIterationExpr(inIterationExpr: InIterationExpr) {
        buffer.append("/* while ")
        buffer.append(inIterationExpr.initializer.value)
        buffer.append(" in ")
        inIterationExpr.target.accept(this)
        buffer.append(" */")
    }

    override fun visitNoExpr(noExpr: NoExpr) {
        // no-op
    }

    override fun visitNullLiteral(nullLiteral: NullLiteral) {
        buffer.append("null")
    }

    override fun visitTypeCheckExpr(typeCheckExpr: TypeCheckExpr) {
        throw UnsupportedConstruct(typeCheckExpr, "a conformance test 'x == T'", targetName)
    }

    override fun visitWithExpr(withExpr: WithExpr) {
        throw UnsupportedConstruct(withExpr, "a `with` builder", targetName)
    }

    // --- stdlib sources and magic declarations ------------------------------

    /**
     * Type names the stdlib declares `@_magic`, plus every name the loaded
     * unit marks magic. Their bodies live in the runtime prelude, not in the
     * emitted user layer.
     */
    internal val discoveredMagicTypes by lazy {
        compilationUnit.collectIntrinsicMarkedTypeNames(MagicIntrinsic.name) +
            compilationUnit.allMagicTypes()
    }

    /** True for a source of the `kira:*` stdlib, whose magic bodies the prelude owns. */
    internal fun shouldSkipSource(source: SourceContext): Boolean {
        val uri = runCatching { source.getModuleUri() }.getOrNull() ?: return true
        return uri == "kira:stl" || uri.startsWith("kira:")
    }

    /** True when [decl] is a top-level declaration of a `kira:*` stdlib source. */
    internal fun isStdlibDecl(decl: Decl): Boolean {
        return compilationUnit.allSources().any { source ->
            shouldSkipSource(source) && runCatching { source.ast.statements }.getOrNull()?.any { stmt ->
                stmt === decl || (stmt is Statement && stmt.expr === decl)
            } == true
        }
    }

    internal fun declHasIntrinsic(decl: Decl, intrinsicName: String): Boolean {
        compilationUnit.allSources().forEach { source ->
            val marks = runCatching { source.astIntrinsicMarked }.getOrNull() ?: return@forEach
            val arr = marks[decl] ?: return@forEach
            if (arr.any { it.name == intrinsicName }) {
                return true
            }
        }
        return false
    }

    /** True when a declaration belongs to the stdlib and carries a magic body. */
    internal abstract fun isMagicDecl(decl: Decl): Boolean

    /**
     * True when a stdlib source carries real Kira code that must be emitted.
     *
     * `@_magic` declarations are typechecker-only signatures (the runtime
     * prelude defines them), so a stdlib module full of magic stays skipped.
     * A module with non-magic function bodies (the stdlib written in Kira
     * itself) must be walked like user code: `visitFunctionDecl` emits the
     * body and skips the magic members.
     */
    private fun hasEmittableStdlibFunctions(source: SourceContext): Boolean {
        if (!shouldSkipSource(source)) return false
        return source.ast.statements.any { stmt ->
            val expr: Any? = when (stmt) {
                is FunctionDecl -> stmt
                is Statement -> stmt.expr
                else -> null
            }
            expr is FunctionDecl && !isMagicDecl(expr)
        }
    }

    /** Sources whose declarations may contribute to the emitted program. */
    internal fun emittableSources(): List<SourceContext> {
        return compilationUnit.allSources().filter { source ->
            !shouldSkipSource(source) || hasEmittableStdlibFunctions(source)
        }
    }
}
