package net.exoad.kira.lsp

import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The language server runs the typed frontend, not just the validator: a rule pass's
 * finding must reach the editor as a diagnostic.
 */
class LspAnalysisTest {
    @Test
    fun diagnosePublishesTheTyperRuleDiagnostics() {
        val session = LspFixtures.open().also { it.openMain() }
        session.svc.diagnose(LspFixtures.mainUri)

        val diags = session.diagnosticsFor(LspFixtures.mainUri)
        val clash = diags.filter { codeOf(it) == "types.with.clash" }
        assertEquals(
            1,
            clash.size,
            "expected exactly one with-clash; published: ${diags.joinToString("; ") { "${codeOf(it)}: ${it.message}" }}",
        )
        assertTrue(clash[0].message.contains("size"), clash[0].message)
        assertEquals(1, clash[0].severity?.value, "the clash is an error")
    }

    /** A diagnostic's code, whichever side of the Either the server put it on. */
    private fun codeOf(d: Diagnostic): String? = d.code?.let { it.left ?: it.right?.toString() }
}
