package net.exoad.kira.suite.codegen

import net.exoad.kira.TestCompileSupport
import net.exoad.kira.compiler.frontend.parser.ast.UnsupportedConstruct
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A call on a call (`f(1)(2)`): the callee is the inner call's result, an `Fx` value. The typer
 * resolves such a call to a `CallKind.FN_VALUE` ResolvedCall (CallResolver), so the JS backend
 * lowers it from the typed model the way the py and cpp backends do — emit the callee expression,
 * then the bound arguments. A call-on-call the model did not resolve as an Fx call (a non-`Fn`
 * callee, or named arguments on an Fx value) is refused, never emitted as the old silent `_anon`.
 */
class JSChainedCallTest {
    private val moduleUri = "test:chained.main"

    private fun jsOf(body: String): String = TestCompileSupport.transpileSnippetToJS(
        TestCompileSupport.wrapModule(moduleUri, body),
        TestCompileSupport.logicalPathForModule(moduleUri),
    )

    /** Emits [body] and runs it under node, returning its non-empty stdout lines. */
    private fun runOnNode(body: String): List<String> {
        val node = TestCompileSupport.findNode()
        assumeTrue(node != null, "No node found on PATH")
        val run = TestCompileSupport.runJS(jsOf(body), node!!)
        assertEquals(0, run.exitCode, run.stderr)
        return run.stdout.lines().map { it.trimEnd('\r') }.filter { it.isNotEmpty() }
    }

    private fun refused(body: String, expected: String) {
        val e = assertThrows<UnsupportedConstruct>("the JS backend should refuse:\n$body") { jsOf(body) }
        val message = assertNotNull(e.message)
        assertTrue(message.contains(expected), "'$message' should name '$expected'")
        assertTrue(message.contains("JS backend"), "'$message' should name the JS target")
    }

    @Test
    fun aChainedCallOfAnFxValueLowers() {
        // `scaleBy(2)` is an Fx value; calling it with 3 yields 3 * 2. The inner call is the
        // callee, so it must be emitted, not dropped as the old `_anon` fallback did.
        assertEquals(listOf("6"), runOnNode(
            """
            scaleBy: (k: Int32) Fx<T1<Int32>, Int32> {
                (x: Int32) Int32 { x * k }
            }

            main: () Void {
                println(scaleBy(2)(3))
            }
            """.trimIndent()
        ))
    }

    @Test
    fun aDoublyChainedCallLowersThroughNestedFrames() {
        // `nested(10)(2)(1)` applies two chained calls; each callee is itself a call, so the
        // lowering recurses. The result is base + a + b = 10 + 2 + 1.
        assertEquals(listOf("13"), runOnNode(
            """
            nested: (base: Int32) Fx<T1<Int32>, Fx<T1<Int32>, Int32>> {
                (a: Int32) Fx<T1<Int32>, Int32> {
                    (b: Int32) Int32 {
                        base + a + b
                    }
                }
            }

            main: () Void {
                println(nested(10)(2)(1))
            }
            """.trimIndent()
        ))
    }

    @Test
    fun aCallOnANonFunctionIsRefused() {
        // `twice(3)` is an Int32, not an Fx, so `twice(3)(4)` calls a non-function: the typer
        // records no ResolvedCall, and the backend refuses rather than emit `_anon(4)`.
        refused(
            """
            twice: (n: Int32) Int32 { n * 2 }

            main: () Void {
                println(twice(3)(4))
            }
            """.trimIndent(),
            "a call-on-call the typer did not resolve",
        )
    }

    @Test
    fun aNamedArgumentOnAChainedCallIsRefused() {
        // An Fx value's parameters have no names, so `scaleBy(2)(x = 3)` is unresolvable; the
        // backend refuses it instead of dying in argument binding.
        refused(
            """
            scaleBy: (k: Int32) Fx<T1<Int32>, Int32> {
                (x: Int32) Int32 { x * k }
            }

            main: () Void {
                println(scaleBy(2)(x = 3))
            }
            """.trimIndent(),
            "a call-on-call the typer did not resolve",
        )
    }
}