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
import net.exoad.kira.compiler.frontend.parser.ast.AstTree
import net.exoad.kira.compiler.frontend.parser.ast.declarations.FunctionDecl
import net.exoad.kira.compiler.frontend.parser.ast.elements.Identifier
import net.exoad.kira.core.Keywords
import net.exoad.kira.source.SourceContext
import net.exoad.kira.source.SourcePosition
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionItemKind
import org.eclipse.lsp4j.CompletionList
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.SymbolKind

/**
 * Completion: the names the typed model can reach from the cursor. After a dot, the
 * receiver's members (with ancestors' methods); anywhere else, the enclosing function's
 * parameters and locals, the current module's own names, every import's pub names, the
 * stdlib's ambient pub names, and the language's keywords. Everything is filtered by the
 * word already typed.
 */
object LspCompletion {

    fun complete(snapshot: LspSnapshot, source: SourceContext, position: Position): CompletionList {
        val program = snapshot.program ?: return CompletionList(false, emptyList())
        val module = program.moduleOf(source)
        val memberCtx = LspHitTest.memberContextAt(source, position)
        val candidates = if (memberCtx != null) {
            memberCandidates(program, module, memberCtx)
        } else {
            nameCandidates(program, module, source, position)
        }
        val prefix = memberCtx?.prefix ?: LspHitTest.prefixAt(source, position)
        val items = candidates
            .filter { prefix.isEmpty() || it.name.startsWith(prefix, ignoreCase = true) }
            .map { LspDisplay.itemFor(it) }
            .distinctBy { it.label }
            .toMutableList()
        // Keywords last, and only in name position: never after a dot.
        if (memberCtx == null) {
            items += keywordItems().filter { prefix.isEmpty() || it.label.startsWith(prefix, ignoreCase = true) }
        }
        return CompletionList(false, items)
    }

    // ---- which names --------------------------------------------------------------------------------

    private fun nameCandidates(
        program: TypedProgram,
        module: ModuleSymbol?,
        source: SourceContext,
        position: Position,
    ): List<Symbol> {
        val out = LinkedHashMap<String, Symbol>()
        fun put(sym: Symbol?) {
            if (sym != null && sym.name.isNotBlank()) out.putIfAbsent(sym.name, sym)
        }

        // The enclosing function's parameters and locals first: what is in reach right here.
        val fn = enclosingFunction(source, position)
        if (fn != null) {
            val fnSym = program.model.declSymbol(fn) as? FnSymbol
            if (fnSym != null) {
                fnSym.params.forEach { put(it) }
                for (sym in program.model.refs.values) {
                    if (sym is LocalSymbol && sym.fn === fnSym) put(sym)
                }
            }
        }

        // The current module's own names, then every import's pub names.
        if (module != null) {
            module.members.values.forEach { put(it) }
            module.reached.forEach { reached ->
                reached.members.values.filter { isPublic(it) }.forEach { put(it) }
            }
        }

        // The stdlib's pub names: ambient in every module once the dependency loads.
        for (mod in program.modules) {
            if (mod.isStdlib) mod.members.values.filter { isPublic(it) }.forEach { put(it) }
        }

        return out.values.toList()
    }

    private fun memberCandidates(program: TypedProgram, module: ModuleSymbol?, ctx: MemberContext): List<Symbol> {
        val origin = ctx.access.origin
        // `model.Point`: the receiver names an imported module.
        if (module != null && origin is Identifier) {
            module.importAliases[origin.value]?.let { return it.members.values.toList() }
        }
        val recvType = LspHitTest.receiverType(program, ctx) ?: return emptyList()
        val nominal = recvType as? KType.Nominal ?: return emptyList()
        return when (val sym = nominal.sym) {
            is ClassSymbol -> LspHitTest.membersWithAncestors(sym)
            is TraitSymbol -> sym.flatMethods
            else -> emptyList()
        }
    }

    /**
     * The function whose body the cursor sits in: the one with the latest declaration
     * start that is not after the cursor. Only origin positions are compared, so this is
     * a heuristic, and a wrong guess costs over-completion, never a wrong name.
     */
    private fun enclosingFunction(source: SourceContext, position: Position): FunctionDecl? {
        val cursor = SourcePosition(position.line + 1, position.character + 1)
        var best: FunctionDecl? = null
        var bestAt: SourcePosition? = null
        runCatching {
            AstTree.walk(source.ast) { node ->
                if (node !is FunctionDecl) return@walk
                val origin = source.astOrigins[node] ?: return@walk
                if (origin.lineNumber < 0 || origin > cursor) return@walk
                val current = bestAt
                if (current == null || origin > current) {
                    best = node
                    bestAt = origin
                }
            }
        }
        return best
    }

    private fun isPublic(sym: Symbol): Boolean = when (sym) {
        is FnSymbol -> sym.isPub
        is ClassSymbol -> sym.isPub
        is TraitSymbol -> sym.isPub
        is GlobalSymbol -> sym.isPub
        is FieldSymbol -> sym.isPub
        else -> true
    }

    /** The keyword items, appended last so real names keep the front of the list. */
    fun keywordItems(): List<CompletionItem> =
        Keywords.reserved.keys.map { CompletionItem(it).apply { kind = CompletionItemKind.Keyword } }
}

/** Display shared by completion items and the outline: kinds and detail lines. */
object LspDisplay {

    fun itemFor(sym: Symbol): CompletionItem {
        val item = CompletionItem(sym.name)
        item.kind = kindOfCompletion(sym)
        detailOf(sym)?.let { item.detail = it }
        return item
    }

    private fun kindOfCompletion(sym: Symbol): CompletionItemKind = when (sym) {
        is FnSymbol -> if (sym.owner != null) CompletionItemKind.Method else CompletionItemKind.Function
        is ClassSymbol -> if (sym.isStruct) CompletionItemKind.Struct else CompletionItemKind.Class
        is TraitSymbol -> CompletionItemKind.Interface
        is FieldSymbol -> CompletionItemKind.Field
        is LocalSymbol, is ParamSymbol -> CompletionItemKind.Variable
        is GlobalSymbol -> if (sym.isConstant) CompletionItemKind.Constant else CompletionItemKind.Variable
        is TypeParamSymbol -> CompletionItemKind.TypeParameter
        is ModuleSymbol -> CompletionItemKind.Module
        is AliasSymbol -> CompletionItemKind.Text
        else -> CompletionItemKind.Text
    }

    fun symbolKindOf(sym: Symbol): SymbolKind = when (sym) {
        is FnSymbol -> if (sym.owner != null) SymbolKind.Method else SymbolKind.Function
        is ClassSymbol -> if (sym.isStruct) SymbolKind.Struct else SymbolKind.Class
        is TraitSymbol -> SymbolKind.Interface
        is FieldSymbol -> SymbolKind.Field
        is LocalSymbol, is ParamSymbol -> SymbolKind.Variable
        is GlobalSymbol -> if (sym.isConstant) SymbolKind.Constant else SymbolKind.Variable
        is TypeParamSymbol -> SymbolKind.TypeParameter
        is ModuleSymbol -> SymbolKind.Module
        else -> SymbolKind.Namespace
    }

    fun detailOf(sym: Symbol): String? = when (sym) {
        is FnSymbol -> LspHitTest.signatureOf(sym)
        is FieldSymbol -> sym.type.display()
        is LocalSymbol -> sym.type.display()
        is ParamSymbol -> sym.type.display()
        is GlobalSymbol -> sym.type.display()
        is ClassSymbol -> (if (sym.isStruct) "struct" else "class") + typeParamsText(sym)
        is TraitSymbol -> "trait" + typeParamsText(sym)
        is TypeParamSymbol -> {
            val bounds = sym.bounds.joinToString(", ") { it.display() }
            if (bounds.isEmpty()) "type parameter" else "type parameter bounded by $bounds"
        }
        is AliasSymbol -> "alias of ${sym.target.display()}"
        else -> null
    }

    private fun typeParamsText(sym: net.exoad.kira.compiler.analysis.types.TypeSymbol): String =
        if (sym.typeParams.isEmpty()) "" else "<${sym.typeParams.joinToString(", ") { it.name }}>"
}
