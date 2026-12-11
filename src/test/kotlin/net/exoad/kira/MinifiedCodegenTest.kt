package net.exoad.kira

import net.exoad.kira.compiler.analysis.types.GeneratedTuples
import net.exoad.kira.compiler.backend.codegen.c.KiraCCodeGenerator
import net.exoad.kira.compiler.backend.codegen.js.KiraJSCodeGenerator
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `generate()` (the disk-writing path the CLI uses) must emit minified +
 * obfuscated output by default, while `emitToString()` (used by the other
 * tests) stays readable. These tests pin the minified shape and verify the
 * minified artifact still builds / runs.
 */
class MinifiedCodegenTest {
    companion object {
        private var node: String? = null
        private var cc: String? = null

        @JvmStatic
        @BeforeAll
        fun locateToolchains() {
            node = TestCompileSupport.findNode()
            cc = TestCompileSupport.findCCompiler()
        }
    }

    private fun compile(body: String, uri: String): TestCompileSupport.FrontendCompilationResult {
        return TestCompileSupport.compileSnippet(
            TestCompileSupport.wrapModule(uri, body),
            TestCompileSupport.logicalPathForModule(uri)
        )
    }

    private fun withMinify(block: () -> Unit) = block()

    @Test
    fun cGenerateWritesMinifiedObfuscatedOutput() {
        val c = cc ?: return
        withMinify {
            val result = compile(
                """
                add: (a: Int32, b: Int32) Int32 {
                    a + b
                }

                main: () Void {
                    trace(add(20, 10))
                }
                """,
                "test:min.c"
            )
            val file = File.createTempFile("kira-min-c", ".c")
            try {
                KiraCCodeGenerator(result.compilationUnit).generate(file.path)
                val text = file.readText()
                // The runtime prelude stays readable and byte-identical (its
                // end marker is where the user layer starts).
                assertTrue(text.contains("#endif /* KIRA_RUNTIME_H */"), text)
                val marker = "#endif /* KIRA_RUNTIME_H */"
                val user = text.substring(text.indexOf(marker) + marker.length)
                // The user layer is minified: no comments, no indentation, and
                // the user function name `add` is gone.
                assertFalse(user.contains("/* module"), user)
                assertFalse(user.contains("\n    "), user)
                assertFalse(user.contains("Int32 add(Int32"), user)
                assertTrue(user.contains("main"), user)
                // The minified unit still compiles and behaves identically.
                val ran = TestCompileSupport.compileAndRunC(text, c)
                assertEquals(0, ran.compileResult.exitCode, ran.compileResult.stderr)
                assertEquals("30\n", ran.runResult?.stdout, ran.runResult?.stderr)
            } finally {
                file.delete()
            }
        }
    }

    @Test
    fun jsGenerateWritesMinifiedObfuscatedOutput() {
        val n = node ?: return
        withMinify {
            val result = compile(
                """
                main: () Void {
                    trace("hello, kira")
                }
                """,
                "test:min.js"
            )
            val file = File.createTempFile("kira-min-js", ".js")
            try {
                KiraJSCodeGenerator(result.compilationUnit).generate(file.path)
                val text = file.readText()
                assertTrue(text.contains("__KIRA_JS_PRELUDE_END__"), text)
                val marker = "// __KIRA_JS_PRELUDE_END__"
                val user = text.substring(text.indexOf(marker) + marker.length)
                assertFalse(user.contains("// module"), user)
                assertFalse(user.contains("\n  "), user)
                assertTrue(user.contains("main"), user)
                val ran = TestCompileSupport.runJS(text, n)
                assertEquals(0, ran.exitCode, ran.stderr)
                assertEquals("hello, kira\n", ran.stdout, ran.stderr)
            } finally {
                file.delete()
            }
        }
    }

    @Test
    fun jsGenerateRunsMinifiedStructContainers() {
        val n = node ?: return
        withMinify {
            val result = compile(
                """
                Pair: Struct {
                    pub a: Int32
                    pub b: Int32
                    pub sum: Int32 { 0 }

                    initially {
                        sum = a + b
                    }

                    pub bump: () Void {
                        a += 1
                        sum = a + b
                    }

                    pub total: () Int32 {
                        sum
                    }
                }

                main: () Void {
                    p: Pair { 1, 2 }
                    xs: List<Pair> { @listOf(p) }
                    p.bump()
                    println(xs.get(0).total())

                    m: Map<Str, Pair> { Map<Str, Pair> { } }
                    m.put("k", p)
                    p.bump()
                    println(m.get("k").unwrap().total())

                    mm: Maybe<Pair> { p }
                    p.bump()
                    println(mm.unwrap().total())

                    r: Result<Pair, Str> { Result.success(p) }
                    p.bump()
                    println(r.unwrap().total())

                    t: T2<Pair, Int32> { p, 9 }
                    p.bump()
                    println(t.first.total())

                    z: Pair { 5, 6 }
                    println(p == z)
                }
                """,
                "test:min.containers.js"
            )
            val file = File.createTempFile("kira-min-js-containers", ".js")
            try {
                KiraJSCodeGenerator(result.compilationUnit).generate(file.path)
                val text = file.readText()
                // The prelude keeps its copy and equality helpers; only the user layer is minified.
                assertTrue(text.contains("function kira_value_copy"), text)
                assertTrue(text.contains("function kira_value_equals"), text)
                val marker = "// __KIRA_JS_PRELUDE_END__"
                val user = text.substring(text.indexOf(marker) + marker.length)
                assertFalse(user.contains("// module"), user)
                assertFalse(user.contains("\n  "), user)
                val ran = TestCompileSupport.runJS(text, n)
                assertEquals(0, ran.exitCode, ran.stderr)
                assertEquals("3\n4\n5\n6\n7\n0\n", ran.stdout, ran.stderr)
            } finally {
                file.delete()
            }
        }
    }

    @Test
    fun jsGenerateRunsMinifiedNamedTuples() {
        val n = node ?: return
        withMinify {
            val result = compile(
                """
                Point: Struct {
                    pub a: Int32
                    pub b: Int32
                    pub sum: Int32 { 0 }

                    initially {
                        sum = a + b
                    }

                    pub bump: () Void {
                        a += 1
                        sum = a + b
                    }

                    pub total: () Int32 {
                        sum
                    }
                }

                main: () Void {
                    p: Point { 1, 2 }

                    seven: T7<Int32, Int32, Int32, Int32, Int32, Int32, Int32> {
                        seventh = 7, first = 1, second = 2, third = 3, fourth = 4, fifth = 5, sixth = 6
                    }
                    println(
                        seven.first + seven.second + seven.third + seven.fourth +
                            seven.fifth + seven.sixth + seven.seventh
                    )

                    eleven: T11<Int32, Int32, Int32, Int32, Int32, Int32, Int32, Int32, Int32, Int32, Int32> {
                        item11 = 11, first = 1, second = 2, third = 3, fourth = 4, fifth = 5,
                        sixth = 6, seventh = 7, eighth = 8, ninth = 9, tenth = 10
                    }
                    println(eleven.item11)

                    held: T2<Point, Int32> { second = 9, first = p }
                    p.bump()
                    println(held.first.total())

                    other: T7<Int32, Int32, Int32, Int32, Int32, Int32, Int32> {
                        first = 1, second = 2, third = 3, fourth = 4, fifth = 5, sixth = 6, seventh = 7
                    }
                    println(seven == other)
                    println(seven != other)
                }
                """,
                "test:min.namedtuples.js"
            )
            // This path skips the typer, which is what registers the classes for arities above T6.
            GeneratedTuples.ensure(result.compilationUnit)
            val file = File.createTempFile("kira-min-js-namedtuples", ".js")
            try {
                KiraJSCodeGenerator(result.compilationUnit).generate(file.path)
                val text = file.readText()
                // The generated tuple classes sit before the prelude marker, so minify keeps them whole.
                assertTrue(text.contains("class KiraT7 {"), text)
                assertTrue(text.contains("class KiraT11 {"), text)
                val marker = "// __KIRA_JS_PRELUDE_END__"
                val user = text.substring(text.indexOf(marker) + marker.length)
                assertFalse(user.contains("// module"), user)
                assertFalse(user.contains("\n  "), user)
                val ran = TestCompileSupport.runJS(text, n)
                assertEquals(0, ran.exitCode, ran.stderr)
                assertEquals("28\n11\n3\n1\n0\n", ran.stdout, ran.stderr)
            } finally {
                file.delete()
            }
        }
    }

    @Test
    fun jsGenerateRunsMinifiedNestedNamedTuples() {
        val n = node ?: return
        withMinify {
            val result = compile(
                """
                Point: Struct {
                    pub a: Int32
                    pub b: Int32
                    pub sum: Int32 { 0 }

                    initially {
                        sum = a + b
                    }

                    pub bump: () Void {
                        a += 1
                        sum = a + b
                    }

                    pub total: () Int32 {
                        sum
                    }
                }

                main: () Void {
                    p: Point { 1, 2 }
                    inner: T2<Point, Int32> { second = 9, first = p }

                    outer: T2<T2<Point, Int32>, T3<Int32, Int32, Int32>> {
                        second = T3<Int32, Int32, Int32> { third = 30, first = 10, second = 20 },
                        first = inner
                    }
                    p.bump()
                    println(outer.first.first.total())
                    println(outer.second.first + outer.second.second + outer.second.third)

                    same: T2<T2<Point, Int32>, T3<Int32, Int32, Int32>> {
                        first = T2<Point, Int32> { first = Point { 1, 2 }, second = 9 },
                        second = T3<Int32, Int32, Int32> { 10, 20, 30 }
                    }
                    println(outer == same)
                    println(outer != same)

                    bag: T7<T3<Int32, Int32, Int32>, Pair<Str, Int32>, Int32, Int32, Int32, Int32, Int32> {
                        seventh = 7,
                        first = T3<Int32, Int32, Int32> { third = 3, first = 1, second = 2 },
                        second = Pair<Str, Int32> { second = 21, first = "n" },
                        third = 3, fourth = 4, fifth = 5, sixth = 6
                    }
                    println(bag.first.third + bag.second.second + bag.seventh)
                }
                """,
                "test:min.nestednamedtuples.js"
            )
            GeneratedTuples.ensure(result.compilationUnit)
            val file = File.createTempFile("kira-min-js-nestednamedtuples", ".js")
            try {
                KiraJSCodeGenerator(result.compilationUnit).generate(file.path)
                val text = file.readText()
                assertTrue(text.contains("class KiraT7 {"), text)
                val marker = "// __KIRA_JS_PRELUDE_END__"
                val user = text.substring(text.indexOf(marker) + marker.length)
                assertFalse(user.contains("// module"), user)
                assertFalse(user.contains("\n  "), user)
                val ran = TestCompileSupport.runJS(text, n)
                assertEquals(0, ran.exitCode, ran.stderr)
                assertEquals("3\n60\n1\n0\n31\n", ran.stdout, ran.stderr)
            } finally {
                file.delete()
            }
        }
    }

    @Test
    fun jsGenerateRunsMinifiedLambdas() {
        val n = node ?: return
        withMinify {
            val result = compile(
                """
                scaleBy: (k: Int32) Fx<T1<Int32>, Int32> {
                    (x: Int32) Int32 { x * k }
                }

                main: () Void {
                    s: Fx<T1<Int32>, Int32> { scaleBy(5) }
                    println(s(4))
                }
                """,
                "test:min.lambdas.js"
            )
            val file = File.createTempFile("kira-min-js-lambdas", ".js")
            try {
                KiraJSCodeGenerator(result.compilationUnit).generate(file.path)
                val text = file.readText()
                assertTrue(text.contains("__KIRA_JS_PRELUDE_END__"), text)
                val marker = "// __KIRA_JS_PRELUDE_END__"
                val user = text.substring(text.indexOf(marker) + marker.length)
                assertFalse(user.contains("// module"), user)
                assertFalse(user.contains("\n  "), user)
                val ran = TestCompileSupport.runJS(text, n)
                assertEquals(0, ran.exitCode, ran.stderr)
                assertEquals("20\n", ran.stdout, ran.stderr)
            } finally {
                file.delete()
            }
        }
    }

    @Test
    fun generateHonorsMinifyOff() {
        val result = compile(
                """
                main: () Void {
                    trace("hi")
                }
                """,
                "test:min.off"
            )
            result.compilationUnit.options = result.compilationUnit.options.copy(minify = false)
            val file = File.createTempFile("kira-readable-c", ".c")
            try {
                KiraCCodeGenerator(result.compilationUnit).generate(file.path)
                val text = file.readText()
                assertTrue(text.contains("/* module"), text)
            } finally {
                file.delete()
            }
    }
}
