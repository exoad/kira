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
 * The JS target's if-value: an if-expression whose branches hold statements lowers as an arrow
 * IIFE, the shape the C++ backend's ifExprLambda uses, so each branch runs its statements and
 * returns its value. A jump that would escape the IIFE (a `break` or `continue` no loop inside
 * the branch holds; the scan also refuses a `return`, though the parser removed the explicit
 * one) is refused, never silently swallowed, and an empty branch is refused for want of a value.
 * Arms that are one expression each stay `?:` ternaries.
 */
class JSIfValueTest {
    private val moduleUri = "test:ifvalue.main"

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
    fun aBranchWithStatementsAndALocalRuns() {
        assertEquals(
            listOf("taking", "15"),
            runOnNode(
                """
                main: () Void {
                    c: Bool { true }
                    v: Int32 { if c { trace("taking")
                        10 + 5
                    } else { 0 } }
                    println(v)
                }
                """.trimIndent()
            ),
        )
    }

    @Test
    fun aReturnedIfValueWithStatementBranchRuns() {
        assertEquals(
            listOf("yes", "1"),
            runOnNode(
                """
                f: (c: Bool) Int32 { if c { trace("yes")
                    1
                } else { 2 } }

                main: () Void {
                    println(f(true))
                }
                """.trimIndent()
            ),
        )
    }

    @Test
    fun anElseIfChainRuns() {
        assertEquals(
            listOf("mid", "mid"),
            runOnNode(
                """
                main: () Void {
                    n: Int32 { 60 }
                    s: Str { if n > 80 { "high" } else if n > 50 { trace("mid")
                        "mid"
                    } else { "low" } }
                    println(s)
                }
                """.trimIndent()
            ),
        )
    }

    @Test
    fun aThrowBranchPropagatesToACatch() {
        assertEquals(
            listOf("caught not ok"),
            runOnNode(
                """
                pick: (ok: Bool) Int32 {
                    if ok { 1 } else { throw "not ok" }
                }

                main: () Void {
                    try {
                        println(pick(false))
                    } on e: Str {
                        println("caught ${'$'}{e}")
                    }
                }
                """.trimIndent()
            ),
        )
    }

    @Test
    fun aLoopHeldInsideABranchIsNotAnEscapingJump() {
        assertEquals(
            listOf("3"),
            runOnNode(
                """
                main: () Void {
                    c: Bool { true }
                    v: Int32 { if c {
                        n: Mutable<Int32> { 0 }
                        while i: Int32 in 0..<3 { n += i }
                        n
                    } else { 0 } }
                    println(v)
                }
                """.trimIndent()
            ),
        )
    }

    @Test
    fun ternaryArmsStayTernaries() {
        val js = jsOf("f: (c: Bool) Int32 { x: Int32 { c ? 1 : 2 }\n x }")
        assertTrue(js.contains("(c ? 1 : 2)"), js)
    }

    @Test
    fun aBreakInsideABranchIsRefused() {
        refused(
            """
            f: (c: Bool) Int32 {
                while i: Int32 in 0..<2 {
                    v: Int32 { if c { break
                        1
                    } else { 2 } }
                    v
                }
                0
            }
            """.trimIndent(),
            "a break inside a branch of an if-expression",
        )
    }

    @Test
    fun aContinueInsideABranchIsRefused() {
        refused(
            """
            f: (c: Bool) Int32 {
                while i: Int32 in 0..<2 {
                    v: Int32 { if c { continue
                        1
                    } else { 2 } }
                    v
                }
                0
            }
            """.trimIndent(),
            "a continue inside a branch of an if-expression",
        )
    }

    @Test
    fun anEmptyBranchIsRefused() {
        refused(
            """
            f: (c: Bool) Int32 {
                v: Int32 { if c { } else { 2 } }
                v
            }
            """.trimIndent(),
            "an if-expression with an empty branch",
        )
    }
}