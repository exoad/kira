package net.exoad.kira.lsp

import net.exoad.kira.compiler.FrontendService
import org.eclipse.lsp4j.CompletionOptions
import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.InitializeResult
import org.eclipse.lsp4j.ServerCapabilities
import org.eclipse.lsp4j.TextDocumentSyncKind
import org.eclipse.lsp4j.TextDocumentSyncOptions
import org.eclipse.lsp4j.services.LanguageClient
import org.eclipse.lsp4j.services.LanguageClientAware
import org.eclipse.lsp4j.services.LanguageServer
import org.eclipse.lsp4j.services.TextDocumentService
import org.eclipse.lsp4j.services.WorkspaceService
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

/**
 * Kira language server (LSP 3.x via lsp4j).
 *
 * Baseline surface:
 *  - full document sync for `kira` / `*.kira`
 *  - publishDiagnostics from the shared frontend pipeline, validator and typer alike
 *  - hover, go-to-definition, completion and a document outline over one cached typed
 *    analysis per workspace, so no request compiles
 */
class KiraLanguageServer : LanguageServer, LanguageClientAware {
    private val documents = ConcurrentHashMap<String, String>()
    private lateinit var client: LanguageClient
    private val textDocuments = KiraTextDocumentService(this)
    private val workspace = KiraWorkspaceService(this)
    @Volatile
    var workspaceRoot: String? = null
        private set

    /**
     * One typed analysis per project root, replaced on every edit and read by every
     * feature. The debounced diagnose computes it with [snapshotFor]'s `force`; the
     * request handlers read the cache, computing one only when a request beats the
     * first debounce.
     */
    private val snapshots = ConcurrentHashMap<Path, LspSnapshot>()

    fun clientOrNull(): LanguageClient? =
        if (this::client.isInitialized) client else null

    fun openDocuments(): Map<String, String> = documents.toMap()

    fun putDocument(uri: String, text: String) {
        documents[uri] = text
        snapshots.clear()
    }

    fun removeDocument(uri: String) {
        documents.remove(uri)
        snapshots.clear()
    }

    /**
     * The workspace's typed analysis for [projectRoot]: the cached one when fresh, a new
     * one otherwise. [force] re-analyzes (the debounced diagnose does; requests do not).
     */
    fun snapshotFor(projectRoot: Path, overlays: Map<String, String>, force: Boolean = false): LspSnapshot {
        if (!force) snapshots[projectRoot]?.let { return it }
        return synchronized(this) {
            if (!force) snapshots[projectRoot]?.let { return@synchronized it }
            LspAnalysis.analyze(FrontendService.compileProject(projectRoot, overlays))
                .also { snapshots[projectRoot] = it }
        }
    }

    override fun initialize(params: InitializeParams): CompletableFuture<InitializeResult> {
        workspaceRoot = params.workspaceFolders
            ?.firstOrNull()
            ?.uri
            ?.let { LspPaths.uriToPath(it).toString() }
            ?: params.rootUri?.let { LspPaths.uriToPath(it).toString() }
            ?: params.rootPath

        val sync = TextDocumentSyncOptions().apply {
            openClose = true
            change = TextDocumentSyncKind.Full
            save = org.eclipse.lsp4j.jsonrpc.messages.Either.forLeft(false)
        }
        val capabilities = ServerCapabilities().apply {
            textDocumentSync = eitherSync(sync)
            hoverProvider = org.eclipse.lsp4j.jsonrpc.messages.Either.forLeft(true)
            definitionProvider = org.eclipse.lsp4j.jsonrpc.messages.Either.forLeft(true)
            documentSymbolProvider = org.eclipse.lsp4j.jsonrpc.messages.Either.forLeft(true)
            completionProvider = CompletionOptions().apply {
                triggerCharacters = listOf(".")
            }
        }
        return CompletableFuture.completedFuture(InitializeResult(capabilities))
    }

    private fun eitherSync(sync: TextDocumentSyncOptions): org.eclipse.lsp4j.jsonrpc.messages.Either<TextDocumentSyncKind, TextDocumentSyncOptions> {
        return org.eclipse.lsp4j.jsonrpc.messages.Either.forRight(sync)
    }

    override fun initialized(params: org.eclipse.lsp4j.InitializedParams?) {
        // no-op; diagnostics fire on first didOpen/didChange
    }

    override fun shutdown(): CompletableFuture<Any> {
        return CompletableFuture.completedFuture(null)
    }

    override fun exit() {
        // launcher process exits when stdin closes / shutdown completes
    }

    override fun getTextDocumentService(): TextDocumentService = textDocuments

    override fun getWorkspaceService(): WorkspaceService = workspace

    override fun connect(client: LanguageClient) {
        this.client = client
    }
}
