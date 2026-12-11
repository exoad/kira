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
 * The JS target's lambda literals (design 5.6, D74): a capture-free lambda lowers to a plain
 * block-bodied arrow; a capturing lambda lowers to an inline IIFE factory of its captures, the
 * JS reading of the C++ backend's explicit capture list and the py backend's D74 factory, so each
 * closure holds the copies C++'s `[k]`, `[c_k = k]` and `[*this]` take. Captures are by value and
 * immutable: a struct captured by a lambda is copied, so a later write to it is invisible to the
 * closure. A lambda the typer did not resolve (its type is not an `Fx`) is refused, never emitted.
 */
class JSLambdaTest {
    private val moduleUri = "test:lambda.main"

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
    fun aLambdaStoredInALocalIsCalled() {
        assertEquals(listOf("3"), runOnNode(
            """
            main: () Void {
                add: Fx<T2<Int32, Int32>, Int32> { (a: Int32, b: Int32) Int32 { a + b } }
                println(add(1, 2))
            }
            """.trimIndent()
        ))
    }

    @Test
    fun aCaptureFreeLambdaIsAPlainArrow() {
        val js = jsOf(
            """
            main: () Void {
                add: Fx<T2<Int32, Int32>, Int32> { (a: Int32, b: Int32) Int32 { a + b } }
                println(add(1, 2))
            }
            """.trimIndent()
        )
        assertTrue(js.contains("(a, b) =>"), js)
    }

    @Test
    fun aLambdaIsPassedToAFunctionThatCallsIt() {
        assertEquals(listOf("42"), runOnNode(
            """
            applyTo: (f: Fx<T1<Int32>, Int32>, x: Int32) Int32 { f(x) }

            main: () Void {
                inc: Fx<T1<Int32>, Int32> { (n: Int32) Int32 { n + 1 } }
                println(applyTo(inc, 41))
            }
            """.trimIndent()
        ))
    }

    @Test
    fun aCapturedStructIsCopiedNotShared() {
        // The lambda captures `c` by value; `c.bump()` after the capture is invisible to it.
        assertEquals(listOf("1"), runOnNode(
            """
            Counter: Struct {
                pub n: Int32 { 1 }

                pub bump: () Void {
                    n += 1
                }
            }

            main: () Void {
                c: Counter { Counter { 1 } }
                f: Fx<T0, Int32> { () Int32 { c.n } }
                c.bump()
                println(f())
            }
            """.trimIndent()
        ))
    }

    @Test
    fun aCapturedLocalIsCopiedAtTheCapture() {
        // The lambda captures `k` by value; `k` is reassigned after the capture, and the closure
        // still sees the value it captured.
        assertEquals(listOf("10", "99"), runOnNode(
            """
            main: () Void {
                k: Mutable<Int32> { 10 }
                f: Fx<T0, Int32> { () Int32 { k } }
                k = 99
                println(f())
                println(k)
            }
            """.trimIndent()
        ))
    }

    @Test
    fun nestedLambdasCaptureThroughFrames() {
        // The adder pattern of the typer's lambdas.kira: the inner lambda captures the outer
        // lambda's parameter and the enclosing function's parameter, through two capture frames.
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
                first: Fx<T1<Int32>, Fx<T1<Int32>, Int32>> { nested(10) }
                second: Fx<T1<Int32>, Int32> { first(2) }
                println(second(1))
            }
            """.trimIndent()
        ))
    }

    @Test
    fun aStructMethodLambdaCapturesACopyOfTheReceiver() {
        // The lambda in `twicer` captures the receiver by copy; `g.setK(100)` after the capture
        // is invisible to it, so it still multiplies by the old `k`.
        assertEquals(listOf("60"), runOnNode(
            """
            Gain: Struct {
                pub k: Int32 { 3 }

                pub twice: (x: Int32) Int32 {
                    x * k * 2
                }

                pub setK: (v: Int32) Void {
                    k = v
                }

                pub twicer: () Fx<T1<Int32>, Int32> {
                    (x: Int32) Int32 {
                        twice(x)
                    }
                }
            }

            main: () Void {
                g: Gain { Gain { 3 } }
                t: Fx<T1<Int32>, Int32> { g.twicer() }
                g.setK(100)
                println(t(10))
            }
            """.trimIndent()
        ))
    }

    @Test
    fun aLambdaParameterDefaultBecomesAJavascriptDefault() {
        assertEquals(listOf("10"), runOnNode(
            """
            main: () Void {
                greet: Fx<T1<Int32>, Int32> { (x: Int32 = 5) Int32 { x * 2 } }
                println(greet())
            }
            """.trimIndent()
        ))
    }

    @Test
    fun aLambdaTheTyperDidNotResolveIsRefused() {
        // `f` is declared `Fx<T0, Int32>` but the lambda takes an `Int32`: the lambda's type is an
        // error, and the JS backend refuses it rather than emit a closure of an unknown shape.
        refused(
            """
            main: () Void {
                f: Fx<T0, Int32> { (x: Int32) Int32 { x } }
                trace("x")
            }
            """.trimIndent(),
            "a lambda the typer did not resolve",
        )
    }
}