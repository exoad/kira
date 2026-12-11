package net.exoad.kira.lsp

import net.exoad.kira.compiler.analysis.types.AliasSymbol
import net.exoad.kira.compiler.analysis.types.ClassSymbol
import net.exoad.kira.compiler.analysis.types.FieldSymbol
import net.exoad.kira.compiler.analysis.types.FnSymbol
import net.exoad.kira.compiler.analysis.types.GlobalSymbol
import net.exoad.kira.compiler.analysis.types.KType
import net.exoad.kira.compiler.analysis.types.LocalSymbol
import net.exoad.kira.compiler.analysis.types.ModuleSymbol
import net.exoad.kira.compiler.analysis.types.ParamSymbol
import net.exoad.kira.compiler.analysis.types.Symbol
import net.exoad.kira.compiler.analysis.types.TraitSymbol
import net.exoad.kira.compiler.analysis.types.TypeParamSymbol
import net.exoad.kira.compiler.analysis.types.TypedProgram
import net.exoad.kira.compiler.analysis.types.display
import net.exoad.kira.compiler.frontend.parser.ast.declarations.FunctionDecl
import net.exoad.kira.compiler.frontend.parser.ast.AstTree
import net.exoad.kira.source.SourceContext
import net.exoad.kira.source.SourcePosition
import org.eclipse.lsp4j.DocumentSymbol
import org.eclipse.lsp4j.Hover
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.MarkedString
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.SymbolKind
import org.eclipse.lsp4j.jsonrpc.messages.Either
import java.io.File

/**
 * The language server's inspect-and-navigate features: hover, go-to-definition, and the
 * document outline. Every answer comes from the snapshot's typed model; nothing here
 * re-parses or re-types.
 */
object LspFeatures {

    // ---- hover ---------------------------------------------------------------------------------

    fun hover(snapshot: LspSnapshot, source: SourceContext, position: Position): Hover? {
        val program = snapshot.program ?: return null
        val hit = LspHitTest.hitAt(source, position)
        val contents = mutableListOf<Either<String, MarkedString>>()

        // A `use` URI string: the module it names.
        for (use in hit.useStatements) {
            val mod = program.modules.firstOrNull { it.uri == use.moduleUri } ?: continue
            contents += markdown("module `${mod.uri}`")
            contents += markdown("declared in `${shown(mod.source.file)}`")
            return Hover(contents)
        }

        // A member access: the field or method it resolves to.
        val memberCtx = LspHitTest.memberContextAt(source, position)
        if (memberCtx != null) {
            val sym = LspHitTest.symbolOfMember(program, source, memberCtx)
            if (sym != null) {
                renderSymbol(program, sym, contents)
                return if (contents.isEmpty()) null else Hover(contents)
            }
        }

        // A name the model refers to.
        val sym = LspHitTest.symbolOf(program, hit)
        if (sym != null) {
            renderSymbol(program, sym, contents)
            return if (contents.isEmpty()) null else Hover(contents)
        }

        // A type position with no name behind it: the resolved type.
        for (t in hit.typeNodes) {
            val type = program.model.typeOf(t) ?: continue
            contents += code(type.display())
            return Hover(contents)
        }
        return null
    }

    private fun renderSymbol(program: TypedProgram, sym: Symbol, contents: MutableList<Either<String, MarkedString>>) {
        val where = locationLine(program, sym)
        when (sym) {
            is FnSymbol -> {
                contents += code(LspHitTest.signatureOf(sym))
                val kind = when {
                    sym.owner != null -> "method of `${sym.owner.name}`" + if (sym.isMutMethod) " (mutable receiver)" else ""
                    sym.isFreeOperator -> "free operator"
                    else -> "free function"
                }
                contents += markdown(kind + qualifiers(sym))
                if (where != null) contents += markdown(where)
            }

            is ClassSymbol -> {
                contents += code(sym.name + typeParamsText(sym.typeParams.map { it.name }))
                val kind = when (sym.kind) {
                    net.exoad.kira.compiler.analysis.types.ClassKind.STRUCT -> "struct"
                    net.exoad.kira.compiler.analysis.types.ClassKind.MAGIC -> "type (supplied by the runtime)"
                    net.exoad.kira.compiler.analysis.types.ClassKind.OPAQUE -> "opaque foreign class"
                    else -> "class"
                }
                val parents = buildList {
                    sym.superclass?.let { add("extends `${it.display()}`") }
                    sym.traits.forEach { add("implements `${it.display()}`") }
                }
                contents += markdown((listOf(kind) + parents).joinToString("; "))
                val members = (sym.fields.map { "${it.name}: ${it.type.display()}" } +
                    sym.methods.map { LspHitTest.signatureOf(it) })
                if (members.isNotEmpty()) contents += markdown(members.joinToString("\n"))
                foreignOf(sym)?.let { contents += markdown(it) }
                if (where != null) contents += markdown(where)
            }

            is TraitSymbol -> {
                contents += code(sym.name + typeParamsText(sym.typeParams.map { it.name }))
                val parents = sym.parents.map { it.display() }
                contents += markdown(listOf("trait", parents.joinToString(", ")).let { list ->
                    list.filter { it.isNotBlank() }.joinToString("; ")
                })
                if (sym.flatMethods.isNotEmpty()) {
                    contents += markdown(sym.flatMethods.joinToString("\n") { LspHitTest.signatureOf(it) })
                }
                foreignOf(sym)?.let { contents += markdown(it) }
                if (where != null) contents += markdown(where)
            }

            is FieldSymbol -> {
                contents += code("${sym.name}: ${sym.type.display()}")
                val marks = buildList {
                    if (sym.isMut) add("mutable")
                    if (sym.isRequired) add("required at construction")
                }
                contents += markdown(buildString {
                    append("field of `${sym.owner.name}`")
                    if (marks.isNotEmpty()) append("; ").append(marks.joinToString("; "))
                })
                if (where != null) contents += markdown(where)
            }

            is LocalSymbol -> {
                contents += code("${sym.name}: ${sym.type.display()}")
                contents += markdown("local" + (if (sym.isMut) " (mutable)" else "") + " in `${sym.fn?.name ?: sym.module.uri}`")
                if (where != null) contents += markdown(where)
            }

            is ParamSymbol -> {
                contents += code("${sym.name}: ${sym.type.display()}")
                contents += markdown("parameter of `${sym.fn?.qualifiedName ?: "<lambda>"}`")
                if (where != null) contents += markdown(where)
            }

            is GlobalSymbol -> {
                contents += code("${sym.name}: ${sym.type.display()}")
                val kind = if (sym.isConstant) "global constant" else "global"
                contents += markdown(kind + if (sym.isMut) " (mutable)" else "")
                foreignOf(sym)?.let { contents += markdown(it) }
                if (where != null) contents += markdown(where)
            }

            is TypeParamSymbol -> {
                contents += code(sym.name)
                val bounds = sym.bounds.joinToString(", ") { it.display() }
                contents += markdown("type parameter of `${sym.owner?.name ?: sym.module.uri}`" + if (bounds.isEmpty()) "" else ", bounded by $bounds")
            }

            is AliasSymbol -> {
                contents += code(sym.name)
                contents += markdown("alias of `${sym.target.display()}`")
                if (where != null) contents += markdown(where)
            }

            is ModuleSymbol -> {
                contents += code("module `${sym.uri}`")
                if (where != null) contents += markdown(where)
            }

            else -> {
                contents += code(sym.name)
                contents += markdown(sym.qualifiedName)
                if (where != null) contents += markdown(where)
            }
        }
    }

    private fun qualifiers(sym: FnSymbol): String = buildList {
        if (sym.isConst) add("@_const")
        if (sym.isVirtual) add("virtual")
        foreignOf(sym)?.let { add(it) }
    }.joinToString("; ").ifEmpty { "" }.let { if (it.isEmpty()) "" else "; $it" }

    private fun foreignOf(sym: Symbol): String? = when (sym) {
        is FnSymbol -> foreignText(sym.foreign)
        is ClassSymbol -> foreignText(sym.foreign)
        is TraitSymbol -> foreignText(sym.foreign)
        is GlobalSymbol -> foreignText(sym.foreign)
        else -> null
    }

    private fun foreignText(foreign: net.exoad.kira.compiler.analysis.types.Foreign?): String? = when (foreign) {
        is net.exoad.kira.compiler.analysis.types.Foreign.Magic -> "supplied by the runtime (@_magic)"
        is net.exoad.kira.compiler.analysis.types.Foreign.Extern -> "foreign: @_extern"
        null -> null
    }

    private fun typeParamsText(names: List<String>): String =
        if (names.isEmpty()) "" else "<${names.joinToString(", ")}>"

    /** `at model.kira:1:5`, from the typed model's own locate. */
    private fun locationLine(program: TypedProgram, sym: Symbol): String? {
        val node = LspHitTest.nameNodeOf(sym) ?: sym.decl ?: return null
        val located = program.locate(node) ?: return null
        val (source, pos) = located
        if (pos.lineNumber < 0) return null
        return "in `${shown(source.file)}`:${pos.lineNumber}:${pos.column}"
    }

    private fun shown(file: String): String = File(file).name

    private fun code(value: String): Either<String, MarkedString> =
        Either.forRight(MarkedString("kira", value))

    private fun markdown(value: String): Either<String, MarkedString> = Either.forLeft(value)

    // ---- go-to-definition ------------------------------------------------------------------------

    fun definition(snapshot: LspSnapshot, source: SourceContext, position: Position): List<Location>? {
        val program = snapshot.program ?: return null
        val hit = LspHitTest.hitAt(source, position)

        // A `use` string jumps to the module file it names.
        for (use in hit.useStatements) {
            LspHitTest.locationOfModule(program, use)?.let { return listOf(it) }
        }

        // A member access jumps to the field or method it resolves to.
        val memberCtx = LspHitTest.memberContextAt(source, position)
        if (memberCtx != null) {
            val sym = LspHitTest.symbolOfMember(program, source, memberCtx)
            if (sym != null) LspHitTest.locationOf(program, sym)?.let { return listOf(it) }
        }

        // A name the model refers to.
        val sym = LspHitTest.symbolOf(program, hit)
        if (sym != null) LspHitTest.locationOf(program, sym)?.let { return listOf(it) }

        // A type position: its alias, else the type's own declaration.
        for (t in hit.typeNodes) {
            program.model.aliasRefs[t]?.let { alias ->
                LspHitTest.locationOf(program, alias)?.let { return listOf(it) }
            }
        }
        val typeDecl = LspHitTest.typeDeclOf(program, hit)
        if (typeDecl != null) {
            LspHitTest.locationOf(program, typeDecl.first, typeDecl.second)?.let { return listOf(it) }
        }
        return null
    }

    // ---- document outline ------------------------------------------------------------------------

    fun outline(snapshot: LspSnapshot, source: SourceContext): List<DocumentSymbol> {
        val program = snapshot.program ?: return emptyList()
        val module = program.moduleOf(source) ?: return emptyList()
        return module.declarations.mapNotNull { outlineSymbol(program, it) }
    }

    private fun outlineSymbol(program: TypedProgram, sym: Symbol): DocumentSymbol? {
        val decl = sym.decl ?: return null
        val node = LspHitTest.nameNodeOf(sym) ?: decl
        val located = program.locate(node) ?: return null
        val (_, pos) = located
        if (pos.lineNumber < 0) return null
        val len = ((node as? net.exoad.kira.compiler.frontend.parser.ast.elements.Identifier)?.value?.length
            ?: sym.name.length).coerceAtLeast(1)
        val start = Position((pos.lineNumber - 1).coerceAtLeast(0), (pos.column - 1).coerceAtLeast(0))
        val range = Range(start, Position(start.line, start.character + len))
        val symbol = DocumentSymbol(sym.name, LspDisplay.symbolKindOf(sym), range, range)
        LspDisplay.detailOf(sym)?.let { symbol.detail = it }
        val children = when (sym) {
            is ClassSymbol -> (sym.methods.map { outlineSymbol(program, it) } + sym.fields.map { outlineSymbol(program, it) })
            is TraitSymbol -> sym.flatMethods.map { outlineSymbol(program, it) }
            else -> emptyList()
        }.filterNotNull()
            // Source order, the order a reader meets them in.
            .sortedWith(compareBy({ it.range.start.line }, { it.range.start.character }))
        if (children.isNotEmpty()) symbol.children = children
        return symbol
    }
}
