package net.exoad.kira.suite.codegen

import net.exoad.kira.TestCompileSupport
import net.exoad.kira.compiler.diagnostics.DiagnosticsException
import net.exoad.kira.compiler.frontend.parser.ast.UnsupportedConstruct
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A C function value (`Fx<P, R>`): an `Fx` signature is a C function pointer,
 * so every use gets a typedef for the signature and the name is that typedef.
 * A call on a call (`f(1)(2)`) emits the inner call as the callee, the way the
 * JS backend lowers it from the typed model; C has no typer, so a call the
 * program cannot mean (on a non-function) is the C compiler's to reject, loudly,
 * never the old silent `_anon`. Named arguments on a chained call are refused:
 * an Fx value's parameters have no names. A `mut` parameter is refused at the
 * parse layer, the removed feature it is.
 */
class CFunctionValueTest {
    private val moduleUri = "test:cfnval.main"

    private fun cOf(body: String): String = TestCompileSupport.transpileSnippetToC(
        TestCompileSupport.wrapModule(moduleUri, body),
        TestCompileSupport.logicalPathForModule(moduleUri),
    )

    /** Emits [body], compiles it and runs the binary, returning its non-empty stdout lines. */
    private fun runOnC(body: String): List<String> {
        val cc = TestCompileSupport.findCCompiler()
        assumeTrue(cc != null, "No C compiler found on PATH")
        val run = TestCompileSupport.compileAndRunC(cOf(body), cc!!)
        assertEquals(0, run.compileResult.exitCode, run.compileResult.stderr)
        val result = assertNotNull(run.runResult)
        assertEquals(0, result.exitCode, result.stderr)
        return result.stdout.lines().map { it.trimEnd('\r') }.filter { it.isNotEmpty() }
    }

    @Test
    fun aNamedFunctionPassedAsAnFxArgumentIsCalledInsideTheCallee() {
        // `inc` is a function value: the parameter is a function pointer, the
        // argument is the function's C name, and `f(n)` calls through the pointer.
        assertEquals(listOf("22"), runOnC(
            """
            inc: (n: Int32) Int32 { n + 1 }

            apply: (f: Fx<T1<Int32>, Int32>, n: Int32) Int32 {
                f(n)
            }

            main: () Void {
                println(apply(inc, 21))
            }
            """.trimIndent()
        ))
    }

    @Test
    fun aChainedCallThroughAFunctionValueLowers() {
        // `pick()` is an Fx value; `pick()(3)` calls it. The inner call is the
        // callee, so it must be emitted, not dropped as the old `_anon` did.
        assertEquals(listOf("4"), runOnC(
            """
            inc: (n: Int32) Int32 { n + 1 }

            pick: () Fx<T1<Int32>, Int32> {
                inc
            }

            main: () Void {
                println(pick()(3))
            }
            """.trimIndent()
        ))
    }

    @Test
    fun aFunctionValueStoredInALocalIsCalled() {
        // The local's type is the signature's typedef; calling it is a call
        // through the pointer.
        assertEquals(listOf("4"), runOnC(
            """
            inc: (n: Int32) Int32 { n + 1 }

            pick: () Fx<T1<Int32>, Int32> {
                inc
            }

            main: () Void {
                f: Fx<T1<Int32>, Int32> { pick() }
                println(f(3))
            }
            """.trimIndent()
        ))
    }

    @Test
    fun aUserFunctionShadowingALibcNameIsPassedAsItsOwnSymbol() {
        // `floor` is a user function, so its C name is `floor_user` (the table
        // reserves `floor`); passing it as an Fx value must reach the program's
        // function, not libc's, or the call silently computes something else.
        assertEquals(listOf("30"), runOnC(
            """
            floor: (n: Int32) Int32 { n * 10 }

            applyF: (f: Fx<T1<Int32>, Int32>, n: Int32) Int32 {
                f(n)
            }

            main: () Void {
                println(applyF(floor, 3))
            }
            """.trimIndent()
        ))
    }

    @Test
    fun aCallOnANonFunctionIsTheCCompilerToReject() {
        // `twice(3)` is an Int32, so `twice(3)(4)` calls a non-function. C has
        // no typer here, so the backend emits the callee it was given and the C
        // compiler rejects the call, loudly; it is never the silent `_anon(4)`.
        val c = cOf(
            """
            twice: (n: Int32) Int32 { n * 2 }

            main: () Void {
                println(twice(3)(4))
            }
            """.trimIndent()
        )
        assertTrue(c.contains("(twice(3))(4)"), c)
        val cc = TestCompileSupport.findCCompiler()
        assumeTrue(cc != null, "No C compiler found on PATH")
        val run = TestCompileSupport.compileAndRunC(c, cc!!)
        assertNotEquals(0, run.compileResult.exitCode, "the C compiler should reject a call on a non-function:\n$c")
    }

    @Test
    fun aNamedArgumentOnAChainedCallIsRefused() {
        // An Fx value's parameters have no names, so `pick()(x = 3)` is
        // unbindable; the backend refuses it rather than guess an order.
        val e = assertThrows<UnsupportedConstruct> {
            cOf(
                """
                inc: (n: Int32) Int32 { n + 1 }

                pick: () Fx<T1<Int32>, Int32> {
                    inc
                }

                main: () Void {
                    println(pick()(x = 3))
                }
                """.trimIndent()
            )
        }
        val message = assertNotNull(e.message)
        assertTrue(message.contains("call-on-call"), "'$message' should name the call-on-call")
        assertTrue(message.contains("C backend"), "'$message' should name the C target")
    }

    @Test
    fun aMutParameterInAnFxTypeIsRefusedAtTheParseLayer() {
        // D24's `mut` was removed from the language: a type argument list that
        // writes it is refused by the parser, before any backend sees the type.
        // The Fx support must not have to handle a by-reference parameter; this
        // pins that the parse layer still owns the refusal.
        val e = assertThrows<DiagnosticsException> {
            cOf(
                """
                noop: (n: Int32) Void { }

                main: () Void {
                    f: Fx<T1<mut Int32>, Void> { noop }
                }
                """.trimIndent()
            )
        }
        assertTrue(assertNotNull(e.message).contains("mut"), e.message!!)
    }
}