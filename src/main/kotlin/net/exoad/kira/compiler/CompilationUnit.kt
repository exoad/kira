package net.exoad.kira.compiler

import net.exoad.kira.compiler.analysis.symbols.KiraSymbolTable
import net.exoad.kira.compiler.analysis.types.GeneratedTuples
import net.exoad.kira.compiler.frontend.parser.ast.ASTNode
import net.exoad.kira.compiler.frontend.parser.ast.declarations.ClassDecl
import net.exoad.kira.compiler.frontend.parser.ast.declarations.FunctionDecl
import net.exoad.kira.compiler.frontend.parser.ast.declarations.TraitDecl
import net.exoad.kira.compiler.frontend.parser.ast.declarations.TypeAliasDecl
import net.exoad.kira.compiler.frontend.parser.ast.elements.Identifier
import net.exoad.kira.compiler.frontend.lexer.KiraLexer
import net.exoad.kira.compiler.frontend.lexer.Token
import net.exoad.kira.compiler.frontend.parser.KiraParser
import net.exoad.kira.compiler.frontend.preprocessor.KiraPreprocessor
import net.exoad.kira.source.SourceContext
import java.io.File

/** [bootstrap]: read the stdlib under `kira/` in the working directory first, as the CLI does. */
class CompilationUnit(
    bootstrap: Boolean = true,
    /** This run's target and output choices; no compiler state is process-wide. */
    var options: CompilerOptions = CompilerOptions(),
) {
    private val sources = mutableMapOf<String, SourceContext>()
    private val magicTypeNames = mutableSetOf<String>()
    /** Foreign opaque class names → C pointer handles (no Kira ARC). */
    private val opaqueTypeNames = mutableSetOf<String>()
    /** Kira function name → C symbol for @_extern stubs. */
    private val externFunctions = linkedMapOf<String, String>()
    val symbolTable = KiraSymbolTable()

    /** The tuples of arity above the hand-written ones this unit names, set once by [GeneratedTuples.ensure]. */
    var generatedTuples: GeneratedTuples.Generated? = null

    /** [UnitLink]'s cache for this unit: what it last linked, and each source's parsed tree. */
    internal val linkState = UnitLink.State()

    init {
        try {
            val kiraRoot = File("kira")
            if (bootstrap && kiraRoot.exists() && kiraRoot.isDirectory) {
                kiraRoot.walkTopDown()
                    .filter { it.isFile && it.extension == "kira" }
                    .forEach { sourceFile ->
                        val pre = KiraPreprocessor(sourceFile.readText())
                        val processed = pre.process()
                        val ctx = addSource(sourceFile.canonicalPath, processed.processedContent, emptyList(), ModuleNames.stdlib(sourceFile.path))
                        val lexer = KiraLexer(ctx)
                        val tokens = lexer.tokenize()
                        addSource(sourceFile.canonicalPath, ctx.content, tokens)
                        KiraParser.parse(getSource(sourceFile.canonicalPath)!!)
                    }
            }
        } catch (_: Exception) {
            // silently ignore any bootstrap errors here
        }
    }

    /** A source of [file]; a [moduleName] given once is kept when the file is added again with its tokens. */
    fun addSource(file: String, content: String, tokens: List<Token>, moduleName: String? = null): SourceContext {
        val ctx = SourceContext(content, file, tokens)
        ctx.moduleName = moduleName ?: sources[file]?.moduleName
        sources[file] = ctx
        return ctx
    }

    /** Drops [file]: a source the caller could not parse. */
    fun removeSource(file: String) {
        sources.remove(file)
    }

    fun getSource(file: String): SourceContext? {
        return sources[file]
    }

    fun getSourcesLength(): Int {
        return sources.size
    }

    fun allSources(): Collection<SourceContext> {
        return sources.values
    }

    fun registerMagicType(name: String) {
        if (name.isNotBlank()) {
            magicTypeNames.add(name)
        }
    }

    fun allMagicTypes(): Set<String> {
        return magicTypeNames.toSet()
    }

    /**
     * A member with a body of a magic class. The runtime has no lowering for it, so a backend
     * that has no binding for a call to it emits [decl]'s body as a function of its own.
     * [stdlib] says the owner is a stdlib magic type, which a runtime backs; a program's own
     * magic type has no runtime behind it on any backend.
     */
    class BodiedMagicMember(val owner: String, val name: String, val decl: FunctionDecl, val stdlib: Boolean)

    private val bodiedMagicMembers = mutableMapOf<String, MutableMap<String, BodiedMagicMember>>()

    fun registerBodiedMagicMember(member: BodiedMagicMember) {
        bodiedMagicMembers.getOrPut(member.owner) { mutableMapOf() }[member.name] = member
    }

    fun bodiedMagicMember(typeName: String, member: String): BodiedMagicMember? {
        return bodiedMagicMembers[typeName]?.get(member)
    }

    fun isBodiedMagicMember(typeName: String, member: String): Boolean {
        return bodiedMagicMember(typeName, member) != null
    }

    /** Every member of a magic class, bodied or not: a bare call of one in a magic type's body is a call on `self`. */
    private val magicMemberNames = mutableMapOf<String, MutableSet<String>>()

    fun registerMagicMemberName(typeName: String, member: String) {
        magicMemberNames.getOrPut(typeName) { mutableSetOf() }.add(member)
    }

    fun isMagicMemberName(typeName: String, member: String): Boolean {
        return magicMemberNames[typeName]?.contains(member) == true
    }

    fun registerOpaqueType(name: String) {
        if (name.isNotBlank()) {
            opaqueTypeNames.add(name)
        }
    }

    fun allOpaqueTypes(): Set<String> {
        return opaqueTypeNames.toSet()
    }

    fun registerExternFunction(kiraName: String, cName: String) {
        if (kiraName.isNotBlank() && cName.isNotBlank()) {
            externFunctions[kiraName] = cName
        }
    }

    fun externCNameOrNull(kiraName: String): String? {
        return externFunctions[kiraName]
    }

    fun allExternFunctions(): Map<String, String> {
        return externFunctions.toMap()
    }

    /**
     * Type names carrying [intrinsicName], across every loaded source.
     *
     * [sourceFilter] narrows the scan to a subset of sources, useful when a
     * caller needs to know which *file* a magic type came from, since the
     * `kira/` bootstrap in [CompilationUnit.init] means the stdlib is always
     * present in a unit whether or not the caller asked for it.
     */
    fun collectIntrinsicMarkedTypeNames(
        intrinsicName: String,
        sourceFilter: (SourceContext) -> Boolean = { true }
    ): Set<String> {
        val collected = mutableSetOf<String>()
        allSources().filter(sourceFilter).forEach { source ->
            val marks = runCatching { source.astIntrinsicMarked }.getOrNull() ?: return@forEach
            marks.forEach { (node, intrinsics) ->
                if (intrinsics.none { it.name == intrinsicName }) {
                    return@forEach
                }
                node.declaredTypeNameOrNull()?.let { collected.add(it) }
            }
        }
        return collected
    }

    private fun ASTNode.declaredTypeNameOrNull(): String? {
        return when (this) {
            is ClassDecl -> (name.identifier as? Identifier)?.value
            is TraitDecl -> (name.identifier as? Identifier)?.value
            is TypeAliasDecl -> (alias.identifier as? Identifier)?.value
            else -> null
        }
    }
}
