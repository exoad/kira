package net.exoad.kira.lsp

import org.eclipse.lsp4j.DefinitionParams
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Go-to-definition follows the typed model: same file, other modules, and the stdlib. */
class LspDefinitionTest {
    @Test
    fun definitionOnACallJumpsToItsDeclaration() {
        val session = open()
        val text = LspFixtures.mainText()
        val pos = LspFixtures.wordAt(text, LspFixtures.lineOf(text, "helper(p)"), "helper")
        val locations = definition(session, LspFixtures.mainUri, pos)
        assertEquals(1, locations.size, "expected one location, got ${locations.size}")
        assertEquals(LspFixtures.mainUri, locations[0].uri)
        assertEquals(LspFixtures.lineOf(text, "helper: (p: Point)"), locations[0].range.start.line)
    }

    @Test
    fun definitionOnATypeJumpsToItsClassInAnotherModule() {
        val session = open()
        val text = LspFixtures.mainText()
        val pos = LspFixtures.wordAt(text, LspFixtures.lineOf(text, "p: Point { 3, 4 }"), "Point")
        val locations = definition(session, LspFixtures.mainUri, pos)
        assertEquals(1, locations.size)
        assertEquals(LspFixtures.modelUri, locations[0].uri)
        assertEquals(LspFixtures.lineOf(LspFixtures.modelText(), "pub Point"), locations[0].range.start.line)
    }

    @Test
    fun definitionOnAMemberJumpsToItsField() {
        val session = open()
        val text = LspFixtures.mainText()
        val pos = LspFixtures.wordAt(text, LspFixtures.lineOf(text, "r: Int32 { p.x }"), "x")
        val locations = definition(session, LspFixtures.mainUri, pos)
        assertEquals(1, locations.size)
        assertEquals(LspFixtures.modelUri, locations[0].uri)
        assertEquals(LspFixtures.lineOf(LspFixtures.modelText(), "pub x: Int32"), locations[0].range.start.line)
    }

    @Test
    fun definitionOnAStdlibTypeJumpsIntoTheStdlib() {
        val session = open()
        val text = LspFixtures.mainText()
        val pos = LspFixtures.wordAt(text, LspFixtures.lineOf(text, "xs: Mutable<List<Int32>>"), "List")
        val locations = definition(session, LspFixtures.mainUri, pos)
        assertEquals(1, locations.size)
        assertTrue(locations[0].uri.endsWith("collections.kira"), locations[0].uri)
    }

    @Test
    fun definitionOnAUseStringJumpsToTheModuleFile() {
        val session = open()
        // Line 1 is `lspfix.app.model as model`; the cursor sits inside the URI string.
        val pos = org.eclipse.lsp4j.Position(0, 5)
        val locations = definition(session, LspFixtures.mainUri, pos)
        assertEquals(1, locations.size)
        assertEquals(LspFixtures.modelUri, locations[0].uri)
    }

    private fun open(): Session = LspFixtures.open().also { it.openMain() }

    private fun definition(session: Session, uri: String, pos: org.eclipse.lsp4j.Position): List<Location> {
        val result: Either<List<out Location>, List<out org.eclipse.lsp4j.LocationLink>>? =
            session.svc.definition(DefinitionParams(TextDocumentIdentifier(uri), pos)).get()
        assertNotNull(result, "no definition result at $pos")
        val locations = result.left ?: result.right?.map { it.targetUri to it.targetRange }?.let { pairs ->
            pairs.map { (u, r) -> Location(u, r) }
        }
        assertNotNull(locations, "definition resolved to nothing at $pos")
        return locations
    }
}
