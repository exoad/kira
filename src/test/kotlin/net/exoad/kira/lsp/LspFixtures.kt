package net.exoad.kira.lsp

import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.MessageActionItem
import org.eclipse.lsp4j.MessageParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.PublishDiagnosticsParams
import org.eclipse.lsp4j.ShowMessageRequestParams
import org.eclipse.lsp4j.TextDocumentItem
import org.eclipse.lsp4j.services.LanguageClient
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The shared fixture: the two-file project under src/test/resources/lsp-fixtures/editor.
 * Tests open its files through the real language server objects, no sockets.
 */
object LspFixtures {
    val editorRoot: Path = Paths.get("src/test/resources/lsp-fixtures/editor").toAbsolutePath().normalize()

    val mainPath: Path = editorRoot.resolve("src/app/main.kira")
    val modelPath: Path = editorRoot.resolve("src/app/model.kira")
    val mainUri: String = LspPaths.pathToUri(mainPath.toString())
    val modelUri: String = LspPaths.pathToUri(modelPath.toString())

    fun mainText(): String = mainPath.toFile().readText()
    fun modelText(): String = modelPath.toFile().readText()

    /** The 0-based LSP position of [word]'s first occurrence on 0-based line [line]. */
    fun wordAt(text: String, line: Int, word: String): Position {
        val lineText = text.lines()[line]
        val col = lineText.indexOf(word)
        check(col >= 0) { "'$word' is not on line ${line + 1} of the fixture: $lineText" }
        return Position(line, col)
    }

    /** The 0-based line of [word]'s first occurrence in [text]. */
    fun lineOf(text: String, word: String): Int {
        val idx = text.lines().indexOfFirst { it.contains(word) }
        check(idx >= 0) { "'$word' is not in the fixture" }
        return idx
    }

    fun open(): Session {
        val server = KiraLanguageServer()
        val client = RecordingClient()
        server.connect(client)
        return Session(server, client, server.textDocumentService as KiraTextDocumentService)
    }
}

/** A running server plus its recording client, with the fixture's main file open. */
class Session(
    val server: KiraLanguageServer,
    val client: RecordingClient,
    val svc: KiraTextDocumentService,
) {
    fun openMain() {
        svc.didOpen(
            DidOpenTextDocumentParams(TextDocumentItem(LspFixtures.mainUri, "kira", 1, LspFixtures.mainText()))
        )
    }

    fun diagnosticsFor(uri: String): List<Diagnostic> =
        client.published.firstOrNull { it.uri == uri }?.diagnostics ?: emptyList()
}

/** Records every publishDiagnostics; the other client methods are no-ops. */
class RecordingClient : LanguageClient {
    val published = CopyOnWriteArrayList<PublishDiagnosticsParams>()

    override fun telemetryEvent(obj: Any?) {}
    override fun publishDiagnostics(params: PublishDiagnosticsParams) {
        published.add(params)
    }

    override fun showMessage(params: MessageParams) {}
    override fun showMessageRequest(params: ShowMessageRequestParams): CompletableFuture<MessageActionItem> =
        CompletableFuture.completedFuture(null)

    override fun logMessage(params: MessageParams) {}
}
