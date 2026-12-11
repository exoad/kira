package net.exoad.kira.lsp

import org.eclipse.lsp4j.CompletionList
import org.eclipse.lsp4j.CompletionParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Completion offers the names the typed model can reach, filtered by what is typed. */
class LspCompletionTest {
    @Test
    fun nameCompletionOffersProjectAndStdlibNames() {
        val session = open()
        val text = LspFixtures.mainText()
        // The cursor right after `helper(` on the `t: Int32 { helper(p) }` line.
        val line = LspFixtures.lineOf(text, "helper(p)")
        val col = text.lines()[line].indexOf("helper(") + "helper(".length
        val items = complete(session, LspFixtures.mainUri, Position(line, col))
        val labels = items.map { it.label }
        assertTrue(labels.contains("helper"), "helper missing from $labels")
        assertTrue(labels.contains("p"), "local p missing from $labels")
        assertTrue(labels.contains("Point"), "Point missing from $labels")
        assertTrue(labels.contains("while"), "keyword while missing from $labels")
    }

    @Test
    fun memberCompletionListsTheReceiversMembers() {
        val session = open()
        val text = LspFixtures.mainText()
        // The cursor right after the dot in `d: Float64 { p.dist() }`.
        val line = LspFixtures.lineOf(text, "p.dist()")
        val col = text.lines()[line].indexOf("p.") + "p.".length
        val items = complete(session, LspFixtures.mainUri, Position(line, col))
        val labels = items.map { it.label }
        assertTrue(labels.contains("dist"), "dist missing from $labels")
        assertTrue(labels.contains("x"), "field x missing from $labels")
        assertTrue(labels.contains("y"), "field y missing from $labels")
        assertFalse(labels.contains("helper"), "a free function leaked into member completion: $labels")
    }

    @Test
    fun memberCompletionFiltersByTheTypedPrefix() {
        val session = open()
        val text = LspFixtures.mainText()
        // The cursor right after `dist` in `p.dist()`: the prefix filters the members.
        val line = LspFixtures.lineOf(text, "p.dist()")
        val col = text.lines()[line].indexOf("dist") + "dist".length
        val items = complete(session, LspFixtures.mainUri, Position(line, col))
        val labels = items.map { it.label }
        assertTrue(labels.contains("dist"), "dist missing from $labels")
        assertFalse(labels.contains("x"), "unfiltered member x leaked through the prefix: $labels")
    }

    private fun open(): Session = LspFixtures.open().also { it.openMain() }

    private fun complete(session: Session, uri: String, pos: Position): List<org.eclipse.lsp4j.CompletionItem> {
        val result = session.svc.completion(CompletionParams(TextDocumentIdentifier(uri), pos)).get()
        assertNotNull(result, "no completion at $pos")
        val list = if (result.isRight) result.right else CompletionList(false, result.left)
        return list.items
    }
}
