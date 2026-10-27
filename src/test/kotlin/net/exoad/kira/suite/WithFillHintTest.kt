package net.exoad.kira.suite

import net.exoad.kira.compiler.analysis.types.Severity
import net.exoad.kira.compiler.analysis.types.TypedProgram
import net.exoad.kira.compiler.analysis.types.typer.TyperOptions
import net.exoad.kira.py.PyTestSupport
import net.exoad.kira.types.TyperTestSupport
import net.exoad.kira.types.TyperTestSupport.expectNoErrors
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** `rules.with.fill`: a local filled by two or more consecutive member statements is one `with`, unless that would mean something else. */
class WithFillHintTest {
    private val types = """
        Box: Mutable<Any> {
            pub n: Mutable<Int64> { 0 }
            pub label: Mutable<Str> { "" }

            pub bump: (by: Int64) Void {
                n += by
            }

            pub hold: (f: () Int64) Void {
                n += f()
            }

            pub total: () Int64 {
                n
            }
        }

        Inner: Mutable<Any> {
            pub n: Mutable<Int64> { 0 }
        }

        total: () Int64 {
            9
        }
    """.trimIndent()

    private fun typed(body: String, py: Boolean = true): TypedProgram {
        val p = TyperTestSupport.snippet("$types\n\n${body.trimIndent()}", options = TyperOptions(lowersWith = py))
        expectNoErrors(p)
        return p
    }

    private fun told(p: TypedProgram) = p.diagnostics.filter { it.code == "rules.with.fill" }

    // ---- the threshold: 1 is not a run, 2 and 3 are -------------------------------------------

    @Test
    fun oneStatementIsNotARun() {
        val p = typed("main: () Void {\n    b: Mutable<Box> { Box { } }\n    b.bump(1)\n}")
        assertEquals(emptyList(), told(p))
        assertEquals(0, p.withSites.size)
    }

    @Test
    fun twoStatementsAreARunAndThreeToo() {
        for (n in 2..3) {
            val calls = (1..n).joinToString("\n") { "    b.bump($it)" }
            val p = typed("main: () Void {\n    b: Mutable<Box> { Box { } }\n$calls\n}")
            val d = told(p).single()
            assertEquals(Severity.WARNING, d.severity)
            assertTrue(d.message.contains("`b` is declared from Box { } and then filled by $n consecutive statements"), d.message)
            assertEquals(n, p.withSites.single().calls)
            assertTrue(p.withSites.single().safe)
        }
    }

    @Test
    fun theMessageNamesTheLocalTheCountTheReceiverAndTheWithForm() {
        val p = typed("main: () Void {\n    b: Mutable<Box> { Box { } }\n    b.bump(1)\n    b.bump(2)\n}")
        val m = told(p).single().message
        assertEquals(
            "`b` is declared from Box { } and then filled by 2 consecutive statements; " +
                "build it in one expression with `with` instead, so no half built value is named:\n" +
                "    b: Mutable<Box> { Box { } with {\n        bump(1)\n        bump(2)\n    } }",
            m,
        )
        assertFalse(Regex("fast|speed|quick|perform", RegexOption.IGNORE_CASE).containsMatchIn(m), "no speed is claimed: $m")
        assertEquals("rules.with.fill", told(p).single().code)
    }

    // ---- the receivers ----------------------------------------------------------------------

    @Test
    fun aJsonObjectFilledByPutsAnArrayByAddsAListByAddsAndFieldSetsAllFire() {
        val p = typed(
            """
            main: () Void {
                o: Mutable<Json> { Json.obj() }
                o.put("w", Json.of(1 as Int64))
                o.put("h", Json.of(2 as Int64))
                a: Mutable<Json> { Json.arr() }
                a.add(Json.of(1 as Int64))
                a.add(Json.of(2 as Int64))
                xs: Mutable<List<Float64>> { List<Float64> { } }
                xs.add(1.0)
                xs.add(2.0)
                xs.add(3.0)
                b: Mutable<Box> { Box { } }
                b.n = 1
                b.label = "x"
                b.n += 2
            }
            """,
        )
        val s = p.withSites
        assertEquals(listOf("o", "a", "xs", "b"), s.map { it.local })
        assertEquals(listOf(2, 2, 3, 3), s.map { it.calls })
        assertTrue(s.all { it.safe }, s.map { it.reason }.toString())
        assertEquals(4, told(p).size)
        assertEquals("o: Mutable<Json> { Json.obj() with {\n    put(\"w\", Json.of(1 as Int64))\n    put(\"h\", Json.of(2 as Int64))\n} }", s[0].suggestion)
        assertEquals("b: Mutable<Box> { Box { } with {\n    n = 1\n    label = \"x\"\n    n += 2\n} }", s[3].suggestion)
    }

    @Test
    fun theLocalNeedNotBeMutable() {
        val p = typed("main: () Void {\n    o: Json { Json.obj() }\n    o.put(\"a\", Json.null())\n    o.put(\"b\", Json.null())\n}")
        assertEquals(1, told(p).size)
        assertTrue(told(p).single().message.contains("    o: Json { Json.obj() with {"))
    }

    // ---- where the rewrite would mean something else ----------------------------------------

    @Test
    fun anArgumentNamingAMemberOfTheReceiverIsNotTold() {
        val p = typed("main: () Void {\n    b: Mutable<Box> { Box { } }\n    b.bump(1)\n    b.bump(total())\n}")
        assertEquals(emptyList(), told(p))
        val reason = assertNotNull(p.withSites.single().reason)
        assertTrue(reason.contains("'total' is also a member of Box"), reason)
        assertFalse(p.withSites.single().safe)
    }

    @Test
    fun aMemberNameOnlyAsASelectorIsNoCollision() {
        val p = typed("main: () Void {\n    c: Mutable<Inner> { Inner { } }\n    c.n = 1\n    c.n = 2\n    b: Mutable<Box> { Box { } }\n    b.n = 1\n    b.n = c.n\n}")
        // n appears only after a dot (c.n, b.n), where it names the member either way.
        assertEquals(listOf("c", "b"), p.withSites.map { it.local })
        assertTrue(p.withSites.all { it.safe }, p.withSites.map { it.reason }.toString())
    }

    @Test
    fun anArgumentReadingTheLocalItselfIsNotTold() {
        val p = typed("main: () Void {\n    b: Mutable<Box> { Box { } }\n    b.bump(1)\n    b.bump(b.total())\n}")
        assertEquals(emptyList(), told(p))
        assertTrue(p.withSites.single().reason!!.contains("reads b itself"), p.withSites.single().reason)
    }

    @Test
    fun aLambdaCapturingTheLocalBeforeTheRunEndsIsNotTold() {
        val p = typed("main: () Void {\n    b: Mutable<Box> { Box { } }\n    b.bump(1)\n    b.hold(() Int64 { b.total() })\n}")
        assertEquals(emptyList(), told(p))
        assertTrue(p.withSites.single().reason!!.contains("reads b itself"), p.withSites.single().reason)
    }

    @Test
    fun aCallWhoseResultIsUsedEndsTheRun() {
        val p = typed("main: () Void {\n    b: Mutable<Box> { Box { } }\n    b.bump(1)\n    t: Int64 { b.total() }\n    b.bump(t)\n}")
        assertEquals(emptyList(), told(p))
        assertEquals(0, p.withSites.size)
    }

    @Test
    fun aStatementBetweenTheCallsEndsTheRun() {
        val p = typed("main: () Void {\n    b: Mutable<Box> { Box { } }\n    c: Mutable<Box> { Box { } }\n    b.bump(1)\n    c.bump(1)\n    b.bump(2)\n}")
        assertEquals(emptyList(), told(p))
        assertEquals(0, p.withSites.size)
    }

    @Test
    fun aStatementBetweenTheDeclarationAndTheCallsEndsTheRun() {
        val p = typed("main: () Void {\n    b: Mutable<Box> { Box { } }\n    k: Int64 { 3 }\n    b.bump(k)\n    b.bump(2)\n}")
        assertEquals(emptyList(), told(p))
        assertEquals(0, p.withSites.size)
    }

    @Test
    fun aRunInsideAWithWhoseReceiverSharesAMemberIsNotTold() {
        val p = typed(
            """
            main: () Void {
                outer: Mutable<Box> { Box { } }
                r: Box { outer with {
                    k: Mutable<Inner> { Inner { } }
                    k.n = 1
                    k.n = 2
                } }
            }
            """,
        )
        assertEquals(emptyList(), told(p))
        assertTrue(p.withSites.single().reason!!.contains("inside a `with` on Box"), p.withSites.single().reason)
    }

    @Test
    fun aValueThatIsNotAClassIsNoSite() {
        val p = typed("main: () Void {\n    s: Str { \"ab\" }\n    s.trim()\n    s.trim()\n}")
        assertEquals(emptyList(), told(p))
        assertEquals(0, p.withSites.size)
    }

    @Test
    fun aTargetThatDoesNotLowerWithIsNotTold() {
        val p = typed("main: () Void {\n    b: Mutable<Box> { Box { } }\n    b.bump(1)\n    b.bump(2)\n}", py = false)
        assertEquals(emptyList(), told(p))
        assertTrue(p.withSites.single().safe, "the site is still recorded")
    }

    // ---- the rewrite is the same program on py -----------------------------------------------

    @Test
    fun theWithFormEmitsTheSamePythonAsTheFilledLocalAndGivesTheSameValues() {
        assumeTrue(PyTestSupport.python != null, "no Python on PATH (set KIRA_PYTHON)")
        val long = """
            floatsLong: (a: Float64, q: Float64, c: Float64) List<Float64> {
                out: Mutable<List<Float64>> { List<Float64> { } }
                out.add(a)
                out.add(q)
                out.add(c)
                out
            }

            sizeLong: (w: Int64, h: Int64) Json {
                size: Mutable<Json> { Json.arr() }
                size.add(Json.of(w))
                size.add(Json.of(h))
                size
            }

            objLong: (w: Int64) Json {
                o: Mutable<Json> { Json.obj() }
                o.put("w", Json.of(w))
                o.put("k", Json.of("x"))
                o
            }

            boxLong: (x: Int64) Box {
                b: Mutable<Box> { Box { } }
                b.n = x
                b.label = "l"
                b.bump(2)
                b
            }
        """
        val with = """
            floatsWith: (a: Float64, q: Float64, c: Float64) List<Float64> {
                List<Float64> { } with {
                    add(a)
                    add(q)
                    add(c)
                }
            }

            sizeWith: (w: Int64, h: Int64) Json {
                Json.arr() with {
                    add(Json.of(w))
                    add(Json.of(h))
                }
            }

            objWith: (w: Int64) Json {
                Json.obj() with {
                    put("w", Json.of(w))
                    put("k", Json.of("x"))
                }
            }

            boxWith: (x: Int64) Box {
                Box { } with {
                    n = x
                    label = "l"
                    bump(2)
                }
            }
        """
        val text = PyTestSupport.emit("$types\n\n${long.trimIndent()}\n\n${with.trimIndent()}").python()
        // The same lines: the with form names its temporary _k_wN where the long form names its local.
        for ((l, w) in listOf("floatsLong" to "floatsWith", "sizeLong" to "sizeWith", "objLong" to "objWith", "boxLong" to "boxWith")) {
            assertEquals(body(text, "_$l").replace(Regex("\\b(out|size|o|b)\\b"), "T"), body(text, "_$w").replace(Regex("_k_w\\d+"), "T"), l)
        }
        val script = File(PyTestSupport.repoRoot, "build/tmp/with-fill/run.py").apply { parentFile.mkdirs() }
        val driver = """
            print(_floatsLong(1.0, 2.0, 3.0) == _floatsWith(1.0, 2.0, 3.0), _floatsWith(1.0, 2.0, 3.0))
            print(_sizeLong(1, 2) == _sizeWith(1, 2), _sizeWith(1, 2))
            print(_objLong(5) == _objWith(5), _objWith(5))
            a, b = _boxLong(4), _boxWith(4)
            print((a.n, a.label) == (b.n, b.label), b.n, b.label)
        """.trimIndent()
        script.writeText(text + "\n\n" + driver + "\n")
        val ran = PyTestSupport.run(listOf(PyTestSupport.python!!, script.absolutePath), script.parentFile)
        assertEquals(0, ran.exitCode, ran.all)
        assertEquals("True [1.0, 2.0, 3.0]\nTrue [1, 2]\nTrue {'w': 5, 'k': 'x'}\nTrue 6 l\n", ran.stdout)
    }

    /** The statements of the module-level function [name] in [py]. */
    private fun body(py: String, name: String): String {
        val lines = py.lines()
        val at = lines.indexOfFirst { it.startsWith("def $name(") }
        assertTrue(at >= 0, "no def $name in\n$py")
        return lines.drop(at + 1).takeWhile { it.startsWith("    ") }.joinToString("\n")
    }
}
