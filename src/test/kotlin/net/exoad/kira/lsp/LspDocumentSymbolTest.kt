package net.exoad.kira.lsp

import org.eclipse.lsp4j.DocumentSymbol
import org.eclipse.lsp4j.DocumentSymbolParams
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The outline lists a file's declarations, with a class's fields and methods under it. */
class LspDocumentSymbolTest {
    @Test
    fun outlineListsAFilesDeclarations() {
        val session = open()
        val result = session.svc.documentSymbol(DocumentSymbolParams(TextDocumentIdentifier(LspFixtures.mainUri))).get()
        assertNotNull(result)
        val names = result.map { it.left?.name ?: it.right.name }
        assertTrue(names.contains("helper"), "helper missing from $names")
        assertTrue(names.contains("main"), "main missing from $names")
    }

    @Test
    fun outlineNestsFieldsAndMethodsUnderTheirClass() {
        val session = open()
        val result = session.svc.documentSymbol(DocumentSymbolParams(TextDocumentIdentifier(LspFixtures.modelUri))).get()
        assertNotNull(result)
        val symbols = result.map { it.left?.let { si -> null } ?: it.right }
        val point = symbols.firstOrNull { it?.name == "Point" }
        assertNotNull(point, "Point missing from the outline")
        val children = point.children.map { it.name }
        assertEquals(listOf("x", "y", "dist"), children)
    }

    private fun open(): Session = LspFixtures.open().also { it.openMain() }
}
