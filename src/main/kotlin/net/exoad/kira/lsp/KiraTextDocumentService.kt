package net.exoad.kira.lsp

import net.exoad.kira.compiler.FrontendService
import net.exoad.kira.source.SourceContext
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionList
import org.eclipse.lsp4j.CompletionParams
import org.eclipse.lsp4j.DefinitionParams
import org.eclipse.lsp4j.DidChangeTextDocumentParams
import org.eclipse.lsp4j.DidCloseTextDocumentParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.DidSaveTextDocumentParams
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.DocumentSymbol
import org.eclipse.lsp4j.DocumentSymbolParams
import org.eclipse.lsp4j.Hover
import org.eclipse.lsp4j.HoverParams
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.LocationLink
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.PublishDiagnosticsParams
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.SymbolInformation
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.eclipse.lsp4j.services.TextDocumentService
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

class KiraTextDocumentService(
    private val server: KiraLanguageServer,
) : TextDocumentService {
    private val scheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "kira-lsp-diagnose").apply { isDaemon = true }
    }
    private val pending = ConcurrentHashMap<String, ScheduledFuture<*>>()
    private val debounceMs = 250L

    override fun didOpen(params: DidOpenTextDocumentParams) {
        val uri = params.textDocument.uri
        server.putDocument(uri, params.textDocument.text)
        scheduleDiagnose(uri)
    }

    override fun didChange(params: DidChangeTextDocumentParams) {
        val uri = params.textDocument.uri
        // Full sync: the client sends the entire buffer in changes[0].text
        val text = params.contentChanges.firstOrNull()?.text ?: return
        server.putDocument(uri, text)
        scheduleDiagnose(uri)
    }

    override fun didClose(params: DidCloseTextDocumentParams) {
        val uri = params.textDocument.uri
        pending.remove(uri)?.cancel(false)
        server.removeDocument(uri)
        // Clear diagnostics for the closed file
        server.clientOrNull()?.publishDiagnostics(
            PublishDiagnosticsParams(uri, emptyList())
        )
    }

    override fun didSave(params: DidSaveTextDocumentParams) {
        scheduleDiagnose(params.textDocument.uri)
    }

    private fun scheduleDiagnose(uri: String) {
        pending.remove(uri)?.cancel(false)
        pending[uri] = scheduler.schedule({
            try {
                diagnose(uri)
            } catch (_: Exception) {
                // never crash the server thread on a bad buffer
            }
        }, debounceMs, TimeUnit.MILLISECONDS)
    }

    internal fun diagnose(uri: String) {
        val client = server.clientOrNull() ?: return
        val path = LspPaths.uriToPath(uri)
        if (!path.toString().endsWith(".kira") && !uri.endsWith(".kira")) {
            return
        }

        val projectRoot = resolveProjectRoot(path)
        val overlays = server.openDocuments().mapKeys { (docUri, _) ->
            LspPaths.uriToPath(docUri).toString()
        }

        // The shared typed analysis, refreshed: the validator's findings plus the typer's.
        val snapshot = server.snapshotFor(projectRoot, overlays, force = true)
        val result = LspAnalysis.diagnostics(snapshot)

        // Group diagnostics by file URI and publish (including empty lists to clear).
        val byUri = linkedMapOf<String, MutableList<Diagnostic>>()
        // Always clear the triggering document first.
        byUri[uri] = mutableListOf()

        for (d in result) {
            val dUri = if (d.file.isBlank()) uri else LspPaths.pathToUri(d.file)
            val list = byUri.getOrPut(dUri) { mutableListOf() }
            list += toLspDiagnostic(d)
        }

        for ((docUri, diags) in byUri) {
            client.publishDiagnostics(PublishDiagnosticsParams(docUri, diags))
        }
    }

    // ---- hover, definition, completion and the outline ------------------------------------------

    override fun hover(params: HoverParams): CompletableFuture<Hover> =
        respond(params.textDocument.uri) { snapshot, source ->
            LspFeatures.hover(snapshot, source, params.position)
        }

    override fun definition(params: DefinitionParams): CompletableFuture<Either<List<Location>, List<LocationLink>>> =
        respond(params.textDocument.uri) { snapshot, source ->
            LspFeatures.definition(snapshot, source, params.position)?.let { Either.forLeft(it) }
        }

    override fun completion(
        params: CompletionParams,
    ): CompletableFuture<Either<List<CompletionItem>, CompletionList>> =
        respond(params.textDocument.uri) { snapshot, source ->
            Either.forRight<List<CompletionItem>, CompletionList>(LspCompletion.complete(snapshot, source, params.position))
        }

    override fun documentSymbol(
        params: DocumentSymbolParams,
    ): CompletableFuture<List<Either<SymbolInformation, DocumentSymbol>>> =
        respond(params.textDocument.uri) { snapshot, source ->
            LspFeatures.outline(snapshot, source).map { Either.forRight<SymbolInformation, DocumentSymbol>(it) }
        }

    /**
     * Runs [block] against the workspace's cached typed analysis. A request never
     * compiles: it reads the snapshot the debounced diagnose keeps current, or computes
     * one when none is cached yet (a request before the first debounce). Any failure
     * answers null, never a crash on the server thread.
     */
    @Suppress("UNCHECKED_CAST")
    private fun <T : Any> respond(
        uri: String,
        block: (LspSnapshot, SourceContext) -> T?,
    ): CompletableFuture<T> {
        val value: T? = try {
            val path = LspPaths.uriToPath(uri)
            val projectRoot = resolveProjectRoot(path)
            val overlays = server.openDocuments().mapKeys { (docUri, _) ->
                LspPaths.uriToPath(docUri).toString()
            }
            val snapshot = server.snapshotFor(projectRoot, overlays)
            val source = LspHitTest.sourceFor(snapshot, path)
            if (source != null) block(snapshot, source) else null
        } catch (_: Exception) {
            null
        }
        // lsp4j's service methods declare non-null results; a null answer is a valid
        // "no suggestion here" on the wire, so it goes through an unchecked cast: a
        // checked `as T` would reject null before the client ever sees it.
        return CompletableFuture.completedFuture(uncheckedCast(value))
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> uncheckedCast(value: Any?): T = value as T

    private fun resolveProjectRoot(filePath: Path): Path {
        server.workspaceRoot?.let { root ->
            val candidate = Path.of(root)
            // Prefer workspace root when the file lives under it.
            if (filePath.startsWith(candidate)) {
                return FrontendService.findProjectRoot(filePath)
            }
        }
        return FrontendService.findProjectRoot(filePath)
    }

    private fun toLspDiagnostic(d: FrontendService.Diagnostic): Diagnostic {
        // LSP positions are 0-based; Kira SourcePosition is 1-based.
        val startLine = (d.start.lineNumber - 1).coerceAtLeast(0)
        val startChar = (d.start.column - 1).coerceAtLeast(0)
        val endLine = (d.end.lineNumber - 1).coerceAtLeast(startLine)
        val endChar = (d.end.column - 1).coerceAtLeast(startChar + 1)
        return Diagnostic(
            Range(Position(startLine, startChar), Position(endLine, endChar)),
            d.message,
            when (d.severity) {
                FrontendService.Diagnostic.Severity.ERROR -> DiagnosticSeverity.Error
                FrontendService.Diagnostic.Severity.WARNING -> DiagnosticSeverity.Warning
                FrontendService.Diagnostic.Severity.INFORMATION -> DiagnosticSeverity.Information
                FrontendService.Diagnostic.Severity.HINT -> DiagnosticSeverity.Hint
            },
            "kira",
            d.tag,
        )
    }
}
