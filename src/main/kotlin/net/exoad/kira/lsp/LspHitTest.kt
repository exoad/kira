package net.exoad.kira.lsp

import net.exoad.kira.compiler.analysis.types.ClassSymbol
import net.exoad.kira.compiler.analysis.types.FieldSymbol
import net.exoad.kira.compiler.analysis.types.FnSymbol
import net.exoad.kira.compiler.analysis.types.GlobalSymbol
import net.exoad.kira.compiler.analysis.types.KType
import net.exoad.kira.compiler.analysis.types.LocalSymbol
import net.exoad.kira.compiler.analysis.types.MemberRef
import net.exoad.kira.compiler.analysis.types.ModuleSymbol
import net.exoad.kira.compiler.analysis.types.ParamSymbol
import net.exoad.kira.compiler.analysis.types.ResolvedCall
import net.exoad.kira.compiler.analysis.types.Symbol
import net.exoad.kira.compiler.analysis.types.TypedProgram
import net.exoad.kira.compiler.analysis.types.TraitSymbol
import net.exoad.kira.compiler.analysis.types.display
import net.exoad.kira.compiler.frontend.parser.ast.ASTNode
import net.exoad.kira.compiler.frontend.parser.ast.AstTree
import net.exoad.kira.compiler.frontend.parser.ast.elements.Identifier
import net.exoad.kira.compiler.frontend.parser.ast.elements.Type
import net.exoad.kira.compiler.frontend.parser.ast.expressions.FunctionCallExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.MemberAccessExpr
import net.exoad.kira.compiler.frontend.parser.ast.statements.UseStatement
import net.exoad.kira.source.SourceContext
import net.exoad.kira.source.SourcePosition
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import java.nio.file.Path

/** What the cursor names in one source: the word under it and every AST node it could be. */
class CursorHit(
    val source: SourceContext,
    /** The identifier word under the cursor; "" when the cursor is on whitespace or punctuation. */
    val word: String,
    /** Where [word] starts, 1-based like every [SourcePosition]. */
    val wordStart: SourcePosition,
    /** Identifier nodes beginning at the word's position; the first one the model knows is the referent. */
    val identifiers: List<Identifier>,
    /** Type nodes whose name stands at the word's position. */
    val typeNodes: List<Type>,
    /** `use` statements whose URI string covers the position. */
    val useStatements: List<UseStatement>,
)

/** A member access around the cursor and the prefix typed after the dot, if any. */
class MemberContext(
    val access: MemberAccessExpr,
    /** The identifier word under the cursor when it is inside the member's name, else "". */
    val prefix: String,
)

/**
 * Cursor position resolution for the language server: which source a request is about,
 * what word and AST nodes sit under the cursor, and which member access surrounds it.
 * Everything here reads the snapshot's parsed unit and typed model; nothing compiles.
 */
object LspHitTest {

    /** The source of [path] in the snapshot's unit, matched the way [FrontendService] canonicalizes. */
    fun sourceFor(snapshot: LspSnapshot, path: Path): SourceContext? {
        val unit = snapshot.result.compilationUnit ?: return null
        val canonical = try {
            path.toFile().canonicalPath
        } catch (_: Exception) {
            path.toAbsolutePath().normalize().toString()
        }
        unit.getSource(canonical)?.let { return it }
        return unit.allSources().firstOrNull { it.file == canonical || it.file == path.toString() }
    }

    /** What [position] names in [source], or a hit with an empty word when nothing does. */
    fun hitAt(source: SourceContext, position: Position): CursorHit {
        val lines = source.content.lines()
        val lineIdx = position.line
        if (lineIdx < 0 || lineIdx >= lines.size) {
            return CursorHit(source, "", SourcePosition(-1, -1), emptyList(), emptyList(), emptyList())
        }
        val line = lines[lineIdx]
        val cursor = position.character.coerceIn(0, line.length)
        var start = cursor
        while (start > 0 && isWordChar(line[start - 1])) start--
        var end = cursor
        while (end < line.length && isWordChar(line[end])) end++
        val word = line.substring(start, end)
        val wordStart = SourcePosition(lineIdx + 1, start + 1)

        val identifiers = mutableListOf<Identifier>()
        val typeNodes = mutableListOf<Type>()
        val uses = mutableListOf<UseStatement>()
        runCatching {
            AstTree.walk(source.ast) { node ->
                val origin = source.astOrigins[node] ?: return@walk
                when (node) {
                    is Identifier -> {
                        if (origin == wordStart && (word.isEmpty() || node.value == word)) identifiers += node
                    }
                    is Type -> {
                        val nameId = node.identifier as? Identifier ?: return@walk
                        val nameOrigin = source.astOrigins[nameId] ?: origin
                        if (nameOrigin == wordStart && (word.isEmpty() || nameId.value == word)) typeNodes += node
                    }
                    is UseStatement -> {
                        val litOrigin = source.astOrigins[node.uri] ?: return@walk
                        if (litOrigin.lineNumber == wordStart.lineNumber &&
                            wordStart.column >= litOrigin.column &&
                            wordStart.column <= litOrigin.column + node.uri.value.length + 1
                        ) {
                            uses += node
                        }
                    }
                    else -> {}
                }
            }
        }
        return CursorHit(source, word, wordStart, identifiers, typeNodes, uses)
    }

    /**
     * The member access whose receiver and member surround [position], and the prefix
     * typed after the dot. Null when the cursor is not inside any `recv.member` access.
     */
    fun memberContextAt(source: SourceContext, position: Position): MemberContext? {
        val lines = source.content.lines()
        val lineIdx = position.line
        if (lineIdx < 0 || lineIdx >= lines.size) return null
        val line = lines[lineIdx]
        val cursor = position.character.coerceIn(0, line.length)
        var best: MemberContext? = null
        var bestCol = -1
        runCatching {
            AstTree.walk(source.ast) { node ->
                if (node !is MemberAccessExpr) return@walk
                val member = node.member as? Identifier ?: return@walk
                val memOrigin = source.astOrigins[member] ?: return@walk
                if (memOrigin.lineNumber != lineIdx + 1) return@walk
                val recvOrigin = (node.origin as? Identifier)?.let { source.astOrigins[it] } ?: return@walk
                if (recvOrigin.lineNumber != lineIdx + 1) return@walk
                // The cursor sits between the receiver's start and the member's end.
                val memEnd = memOrigin.column + member.value.length
                if (recvOrigin.column >= cursor + 1 || cursor + 1 > memEnd) return@walk
                // A dot must sit between the receiver and the member on this line.
                val from = (recvOrigin.column - 1).coerceIn(0, line.length)
                val to = (memOrigin.column - 1).coerceIn(from, line.length)
                if ('.' !in line.substring(from, to)) return@walk
                val prefix = if (cursor + 1 > memOrigin.column) wordLeftOf(line, cursor) else ""
                if (memOrigin.column > bestCol) {
                    bestCol = memOrigin.column
                    best = MemberContext(node, prefix)
                }
            }
        }
        return best
    }

    private fun wordLeftOf(line: String, cursor: Int): String {
        var start = cursor
        while (start > 0 && isWordChar(line[start - 1])) start--
        return line.substring(start, cursor)
    }

    /** The identifier word under the cursor, for filtering completion. "" when none is. */
    fun prefixAt(source: SourceContext, position: Position): String {
        val lines = source.content.lines()
        val lineIdx = position.line
        if (lineIdx < 0 || lineIdx >= lines.size) return ""
        val line = lines[lineIdx]
        return wordLeftOf(line, position.character.coerceIn(0, line.length))
    }

    private fun isWordChar(c: Char): Boolean = c.isLetterOrDigit() || c == '_'

    // ---- what the cursor refers to, through the typed model ------------------------------------

    /** The symbol the identifier or type under the cursor refers to, or null. */
    fun symbolOf(program: TypedProgram, hit: CursorHit): Symbol? {
        for (id in hit.identifiers) program.model.refs[id]?.let { return it }
        return null
    }

    /**
     * The type under the cursor at a type position: its name and declaration, for jumping
     * and hover when the name is no [Symbol] the model refers to. Null when there is none.
     */
    fun typeDeclOf(program: TypedProgram, hit: CursorHit): Pair<String, net.exoad.kira.compiler.frontend.parser.ast.ASTNode?>? {
        for (t in hit.typeNodes) {
            val nominal = program.model.typeOf(t) as? KType.Nominal ?: continue
            // A TypeSymbol's declaration lives on its Symbol half (every TypeSymbol is one).
            return nominal.sym.name to (nominal.sym as? Symbol)?.decl
        }
        return null
    }

    /** What a member access resolves to, or null. */
    fun memberRef(program: TypedProgram, ctx: MemberContext): MemberRef? = program.model.member(ctx.access)

    /**
     * The symbol a member access names: the field or module member of [TypedModel.members],
     * or, for `recv.method(...)` calls, the callee the typer resolved for the enclosing call.
     * The typer records method calls in [TypedModel.calls] keyed by the [FunctionCallExpr],
     * never as a [MemberRef.Method], so a method name has no entry in `members`.
     */
    fun symbolOfMember(program: TypedProgram, source: SourceContext, ctx: MemberContext): Symbol? {
        when (val ref = memberRef(program, ctx)) {
            is MemberRef.Field -> return ref.field
            is MemberRef.Method -> return ref.fn
            is MemberRef.ModuleMember -> return ref.symbol
            null -> {}
        }
        return callOfMember(program, source, ctx.access)?.fn
    }

    /** The resolved call of the [FunctionCallExpr] whose name is [access], if the typer resolved one. */
    fun callOfMember(program: TypedProgram, source: SourceContext, access: MemberAccessExpr): ResolvedCall? {
        var found: ResolvedCall? = null
        runCatching {
            AstTree.walk(source.ast) { node ->
                if (found != null) return@walk
                if (node is FunctionCallExpr && node.name === access) found = program.model.calls[node]
            }
        }
        return found
    }

    /** The receiver's type through a member access, or null. */
    fun receiverType(program: TypedProgram, ctx: MemberContext): KType? {
        val origin = ctx.access.origin
        program.model.types[origin]?.let { return it }
        if (origin is Identifier) {
            when (val sym = program.model.refs[origin]) {
                is LocalSymbol -> return sym.type
                is ParamSymbol -> return sym.type
                is FieldSymbol -> return sym.type
                is GlobalSymbol -> return sym.type
                is ClassSymbol -> return sym.selfType
                else -> {}
            }
        }
        return null
    }

    /** A class's members and its ancestors' methods, each name once, own members first. */
    fun membersWithAncestors(cls: ClassSymbol): List<Symbol> {
        val out = LinkedHashMap<String, Symbol>()
        fun walkClass(c: ClassSymbol, depth: Int) {
            if (depth > 8) return
            c.methods.forEach { out.putIfAbsent(it.name, it) }
            c.fields.forEach { out.putIfAbsent(it.name, it) }
            val sup = c.superclass
            if (sup is KType.Nominal) (sup.sym as? ClassSymbol)?.let { walkClass(it, depth + 1) }
            c.traits.forEach { t ->
                if (t is KType.Nominal) {
                    (t.sym as? TraitSymbol)?.flatMethods?.forEach { out.putIfAbsent(it.name, it) }
                }
            }
        }
        walkClass(cls, 0)
        return out.values.toList()
    }

    // ---- locations and signatures, shared by hover, definition, completion and the outline -----

    /** The identifier node that names [symbol] inside its declaration, or null. */
    fun nameNodeOf(symbol: Symbol): ASTNode? = nameNodeIn(symbol.decl, symbol.name)

    /** The identifier node named [name] inside [decl]'s subtree, or null. */
    fun nameNodeIn(decl: ASTNode?, name: String): ASTNode? {
        if (decl == null) return null
        var found: ASTNode? = null
        AstTree.walk(decl) { n ->
            if (found == null && n is Identifier && n.value == name) found = n
        }
        return found
    }

    /** The LSP location of [symbol]'s declaration: its name's span when it can be found. */
    fun locationOf(program: TypedProgram, symbol: Symbol): Location? =
        locationOf(program, symbol.name, symbol.decl)

    /** The LSP location of the declaration named [name] by [decl]: its name's span. */
    fun locationOf(program: TypedProgram, name: String, decl: ASTNode?): Location? {
        val node = nameNodeIn(decl, name) ?: decl ?: return null
        val located = program.locate(node) ?: return null
        val (source, pos) = located
        if (pos.lineNumber < 0) return null
        val len = ((node as? Identifier)?.value?.length ?: 1).coerceAtLeast(1)
        val start = Position(pos.lineNumber - 1, (pos.column - 1).coerceAtLeast(0))
        return Location(LspPaths.pathToUri(source.file), Range(start, Position(start.line, start.character + len)))
    }

    /** The LSP location of [use]'s target module: its declaration, else the module's first line. */
    fun locationOfModule(program: TypedProgram, use: UseStatement): Location? {
        val mod = program.modules.firstOrNull { it.uri == use.moduleUri } ?: return null
        val decl = mod.decl
        if (decl != null) {
            val located = program.locate(decl)
            if (located != null && located.second.lineNumber >= 0) {
                val (source, pos) = located
                val start = Position(pos.lineNumber - 1, (pos.column - 1).coerceAtLeast(0))
                return Location(LspPaths.pathToUri(source.file), Range(start, start))
            }
        }
        val uri = LspPaths.pathToUri(mod.source.file)
        return Location(uri, Range(Position(0, 0), Position(0, 0)))
    }

    /** A function's signature in Kira's own spelling: `name: (p: Point) Int32`. */
    fun signatureOf(fn: FnSymbol): String {
        val generics = if (fn.typeParams.isEmpty()) "" else "<${fn.typeParams.joinToString(", ") { it.name }}>"
        val params = fn.params.joinToString(", ") { p ->
            (if (p.byRef) "mut " else "") + "${p.name}: ${p.type.display()}"
        }
        return "${fn.name}$generics: ($params) ${fn.ret.display()}"
    }
}
