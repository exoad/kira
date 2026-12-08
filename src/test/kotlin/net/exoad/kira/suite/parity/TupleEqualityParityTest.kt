package net.exoad.kira.suite.parity

import net.exoad.kira.TestCompileSupport
import net.exoad.kira.cpp.support.CppCompileSupport
import net.exoad.kira.cpp.support.CppProfile
import net.exoad.kira.cpp.support.CppToolchain
import net.exoad.kira.cpp.support.CppToolchains
import net.exoad.kira.py.PyTestSupport
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A tuple compares its elements by value at every depth: JS recurses through `kira_value_equals`,
 * py through Python's own tuple equality, and C++ through the tuples' defaulted `operator==`.
 * The T7 below also covers a generated tuple holding nested tuples and a struct. Booleans print
 * as true/false on C++, so each result is printed as 1/0.
 */
class TupleEqualityParityTest {
    private val source = """
        Point: Struct {
            pub x: Int32
            pub y: Int32
        }

        main: () Void {
            a: T2<T2<Int32, Int32>, T2<Point, Str>> {
                first = Pair<Int32, Int32> { first = 1, second = 2 },
                second = T2<Point, Str> { first = Point { 3, 4 }, second = "x" }
            }
            b: T2<T2<Int32, Int32>, T2<Point, Str>> {
                first = Pair<Int32, Int32> { first = 1, second = 2 },
                second = T2<Point, Str> { first = Point { 3, 4 }, second = "x" }
            }
            pairDiff: T2<T2<Int32, Int32>, T2<Point, Str>> {
                first = Pair<Int32, Int32> { first = 1, second = 9 },
                second = T2<Point, Str> { first = Point { 3, 4 }, second = "x" }
            }
            structDiff: T2<T2<Int32, Int32>, T2<Point, Str>> {
                first = Pair<Int32, Int32> { first = 1, second = 2 },
                second = T2<Point, Str> { first = Point { 3, 5 }, second = "x" }
            }
            textDiff: T2<T2<Int32, Int32>, T2<Point, Str>> {
                first = Pair<Int32, Int32> { first = 1, second = 2 },
                second = T2<Point, Str> { first = Point { 3, 4 }, second = "y" }
            }

            trace((a == b) ? 1 : 0)
            trace((a != b) ? 1 : 0)
            trace((a == pairDiff) ? 1 : 0)
            trace((a == structDiff) ? 1 : 0)
            trace((a == textDiff) ? 1 : 0)

            g1: T7<T2<Int32, Int32>, T2<Point, Str>, Int32, Int32, Int32, Int32, Int32> {
                first = Pair<Int32, Int32> { first = 1, second = 2 },
                second = T2<Point, Str> { first = Point { 3, 4 }, second = "x" },
                third = 3, fourth = 4, fifth = 5, sixth = 6, seventh = 7
            }
            g2: T7<T2<Int32, Int32>, T2<Point, Str>, Int32, Int32, Int32, Int32, Int32> {
                first = Pair<Int32, Int32> { first = 1, second = 2 },
                second = T2<Point, Str> { first = Point { 3, 4 }, second = "x" },
                third = 3, fourth = 4, fifth = 5, sixth = 6, seventh = 7
            }
            g3: T7<T2<Int32, Int32>, T2<Point, Str>, Int32, Int32, Int32, Int32, Int32> {
                first = Pair<Int32, Int32> { first = 1, second = 9 },
                second = T2<Point, Str> { first = Point { 3, 4 }, second = "x" },
                third = 3, fourth = 4, fifth = 5, sixth = 6, seventh = 7
            }

            trace((g1 == g2) ? 1 : 0)
            trace((g1 != g2) ? 1 : 0)
            trace((g1 == g3) ? 1 : 0)
        }
    """.trimIndent()

    private val expected = "1\n0\n0\n0\n0\n1\n0\n0\n"

    @Test
    fun jsComparesNestedTuplesByValue() {
        val out = emit(project(), "js")
        val script = out.walkTopDown().single { it.isFile && it.extension == "js" }
        val node = TestCompileSupport.findNode()
        assumeTrue(node != null, "No node on PATH (set NODE)")
        val ran = TestCompileSupport.runJS(script.readText(), node!!)
        assertEquals(0, ran.exitCode, "node failed:\n${ran.stderr}")
        assertEquals(expected, ran.stdout, "JS stdout")
    }

    @Test
    fun pyComparesNestedTuplesByValue() {
        val out = emit(project(), "py")
        val mains = out.walkTopDown()
            .filter { it.isFile && it.name.endsWith("_kira.py") && it.readText().contains("\nif __name__ == \"__main__\":\n") }
            .toList()
        assertEquals(1, mains.size, "modules with a main: ${mains.map { it.name }}")
        val python = PyTestSupport.python
        assumeTrue(python != null, "no Python on PATH (set KIRA_PYTHON)")
        val ran = PyTestSupport.run(listOf(python!!, mains.single().absolutePath), out)
        assertEquals(0, ran.exitCode, "Python failed:\n${ran.stderr}")
        assertEquals(expected, ran.stdout, "py stdout")
    }

    @Test
    fun cppComparesNestedTuplesByValue() {
        val out = emit(project(), "cpp")
        val sources = out.walkTopDown().filter { it.isFile && it.extension == "cxx" }.sortedBy { it.path }.toList()
        assertTrue(sources.isNotEmpty(), "no .cxx under $out")
        val gcc = CppToolchains.requireOrSkip(CppToolchain.GCC)
        val built = CppCompileSupport.compile(
            sources,
            listOf(File("kira/cpp"), out),
            emptyList(),
            gcc,
            CppProfile.forToolchain(CppToolchain.GCC),
            File(out.parentFile, "cpp-build"),
        )
        assertTrue(built.success, "g++ failed:\n${built.describe()}")
        val ran = CppCompileSupport.run(built.exe!!, extraPathDirs = listOfNotNull(gcc.binDir))
        assertEquals(0, ran.exitCode, "C++ binary failed:\n${ran.stderr}")
        assertEquals(expected, ran.stdout, "C++ stdout")
    }

    /** One project, emitted once per target, with the stdlib path relative to its build directory. */
    private fun project(): File {
        val dir = File("build/tmp/tuple-equality-parity").absoluteFile
        dir.deleteRecursively()
        val sourceFile = File(dir, "src/lang/main.kira")
        sourceFile.parentFile.mkdirs()
        sourceFile.writeText("$source\n")
        val stdlib = File(System.getProperty("user.dir"), "kira").toPath().toAbsolutePath().normalize()
        val relative = dir.toPath().toAbsolutePath().normalize().relativize(stdlib).toString().replace('\\', '/')
        File(dir, "project.kira").writeText(
            """
            PROJECT: Project { } with {
                name = "parity.tupleeq"
                srcDir = "src"
                target = "js"
                types = "strict"
                dependencies = @mapOf("kira_stdlib", "$relative")
            }
            """.trimIndent() + "\n"
        )
        return dir
    }

    private fun emit(dir: File, target: String): File {
        val out = File(dir, "out-$target").absoluteFile
        out.deleteRecursively()
        val result = PyTestSupport.cli(dir, "--target", target, "--out", out.path)
        assertEquals(0, result.exitCode, "kira --target $target failed:\n${result.all}")
        return out
    }
}
