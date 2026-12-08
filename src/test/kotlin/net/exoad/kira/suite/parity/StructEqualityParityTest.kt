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
 * A struct whose field is a class handle compares that field by identity everywhere: C++'s
 * defaulted operator== compares its shared_ptr, py's __eq__ compares the objects, and JS's
 * __kira_eq compares class handles with ===. A List's contains uses the same equality.
 * Booleans print as true/false on C++, so each result is printed as 1/0.
 */
class StructEqualityParityTest {
    private val source = """
        Box: Any {
            pub n: Int32
        }

        Held: Struct {
            pub box: Box
            pub tag: Int32
        }

        main: () Void {
            a: Box { n = 7 }
            b: Box { n = 7 }
            same: Held { a, 1 }
            also: Held { a, 1 }
            other: Held { b, 1 }
            tagged: Held { a, 2 }

            trace((same == also) ? 1 : 0)
            trace((same == other) ? 1 : 0)
            trace((same != other) ? 1 : 0)
            trace((same == tagged) ? 1 : 0)
            trace((same != tagged) ? 1 : 0)

            held: List<Held> { @listOf(same) }
            trace(held.contains(also) ? 1 : 0)
            trace(held.contains(other) ? 1 : 0)
        }
    """.trimIndent()

    private val expected = "1\n0\n1\n0\n1\n1\n0\n"

    @Test
    fun jsComparesClassFieldsByIdentity() {
        val out = emit(project(), "js")
        val script = out.walkTopDown().single { it.isFile && it.extension == "js" }
        val node = TestCompileSupport.findNode()
        assumeTrue(node != null, "No node on PATH (set NODE)")
        val ran = TestCompileSupport.runJS(script.readText(), node!!)
        assertEquals(0, ran.exitCode, "node failed:\n${ran.stderr}")
        assertEquals(expected, ran.stdout, "JS stdout")
    }

    @Test
    fun pyComparesClassFieldsByIdentity() {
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
    fun cppComparesClassFieldsByIdentity() {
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
        val dir = File("build/tmp/struct-equality-parity").absoluteFile
        dir.deleteRecursively()
        val sourceFile = File(dir, "src/lang/main.kira")
        sourceFile.parentFile.mkdirs()
        sourceFile.writeText("$source\n")
        val stdlib = File(System.getProperty("user.dir"), "kira").toPath().toAbsolutePath().normalize()
        val relative = dir.toPath().toAbsolutePath().normalize().relativize(stdlib).toString().replace('\\', '/')
        File(dir, "project.kira").writeText(
            """
            PROJECT: Project { } with {
                name = "parity.structeq"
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
