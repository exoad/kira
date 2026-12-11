package net.exoad.kira.lsp

import org.eclipse.lsp4j.Hover
import org.eclipse.lsp4j.HoverParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.junit.jupiter.api.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Hover shows what the typed model knows: signatures, types, and where a name is declared. */
class LspHoverTest {
    @Test
    fun hoveringACallNamesTheFunctionAndItsSignature() {
        val session = open()
        val text = LspFixtures.mainText()
        val pos = LspFixtures.wordAt(text, LspFixtures.lineOf(text, "helper(p)"), "helper")
        val hover = hoverText(session, LspFixtures.mainUri, pos)
        assertTrue(hover.contains("helper"), hover)
        assertTrue(hover.contains("(p: Point)"), hover)
        assertTrue(hover.contains("Int32"), hover)
    }

    @Test
    fun hoveringALocalShowsItsType() {
        val session = open()
        val text = LspFixtures.mainText()
        val pos = LspFixtures.wordAt(text, LspFixtures.lineOf(text, "helper(p)"), "p")
        val hover = hoverText(session, LspFixtures.mainUri, pos)
        assertTrue(hover.contains("Point"), hover)
    }

    @Test
    fun hoveringAMemberShowsTheField() {
        val session = open()
        val text = LspFixtures.mainText()
        val pos = LspFixtures.wordAt(text, LspFixtures.lineOf(text, "r: Int32 { p.x }"), "x")
        val hover = hoverText(session, LspFixtures.mainUri, pos)
        assertTrue(hover.contains("x"), hover)
        assertTrue(hover.contains("Int32"), hover)
    }

    @Test
    fun hoveringATypeNameShowsTheClass() {
        val session = open()
        val text = LspFixtures.mainText()
        val pos = LspFixtures.wordAt(text, LspFixtures.lineOf(text, "p: Point { 3, 4 }"), "Point")
        val hover = hoverText(session, LspFixtures.mainUri, pos)
        assertTrue(hover.contains("Point"), hover)
        assertTrue(hover.contains("class"), hover)
    }

    @Test
    fun hoveringAMethodCallNamesTheMethod() {
        val session = open()
        val text = LspFixtures.mainText()
        val pos = LspFixtures.wordAt(text, LspFixtures.lineOf(text, "p.dist()"), "dist")
        val hover = hoverText(session, LspFixtures.mainUri, pos)
        assertTrue(hover.contains("dist"), hover)
        assertTrue(hover.contains("Float64"), hover)
    }

    private fun open(): Session = LspFixtures.open().also { it.openMain() }

    private fun hoverText(session: Session, uri: String, pos: Position): String {
        val hover: Hover? = session.svc.hover(HoverParams(TextDocumentIdentifier(uri), pos)).get()
        assertNotNull(hover, "no hover at $pos in $uri")
        return flatten(hover.contents)
    }

    private fun flatten(contents: Either<List<Either<String, org.eclipse.lsp4j.MarkedString>>, org.eclipse.lsp4j.MarkupContent>): String {
        val parts = contents.left ?: contents.right?.let { listOf(org.eclipse.lsp4j.jsonrpc.messages.Either.forLeft<String, org.eclipse.lsp4j.MarkedString>(it.value)) }.orEmpty()
        return parts.joinToString("\n") { it.left ?: it.right.value }
    }
}
