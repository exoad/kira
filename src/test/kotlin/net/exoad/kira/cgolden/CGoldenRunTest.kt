package net.exoad.kira.cgolden

import net.exoad.kira.TestCompileSupport
import net.exoad.kira.py.PyTestSupport
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.DynamicNode
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Every directory under src/test/resources/c-golden with a project.kira is a case: the CLI emits
 * its C, the host C compiler builds it, and the program's stdout is the case's expected.txt.
 *
 * The corpus is the C target's run proof, the counterpart of cpp-golden and py-golden. It is
 * skipped, loudly, when no C compiler is found (CC); KIRA_REQUIRE_TOOLCHAINS=1 makes that a
 * failure, as the C++ goldens do.
 */
class CGoldenRunTest {
    private val root = File(System.getProperty("user.dir"), "src/test/resources/c-golden")

    @TestFactory
    fun goldens(): List<DynamicNode> {
        val cases = root.listFiles { file -> file.isDirectory && File(file, "project.kira").isFile }
            .orEmpty()
            .filterNot { it.name.startsWith("_") }
            .sortedBy { it.name }
        val nodes = cases.map { case -> DynamicTest.dynamicTest(case.name) { check(case) } }.toMutableList()
        nodes += DynamicTest.dynamicTest("the corpus holds the language cases") {
            val names = cases.map { it.name }
            assertTrue("basics" in names, "no basics case under $root")
            assertTrue("objects" in names, "no objects case under $root")
            assertTrue("structs" in names, "no structs case under $root")
            assertTrue("generics" in names, "no generics case under $root")
            assertTrue("genericstruct" in names, "no genericstruct case under $root")
            assertTrue("ranges" in names, "no ranges case under $root")
        }
        return nodes
    }

    private fun check(case: File) {
        val compiler = TestCompileSupport.findCCompiler() ?: run {
            val message = "no C compiler on PATH (set CC)"
            if (System.getenv("KIRA_REQUIRE_TOOLCHAINS")?.trim() == "1") fail(message)
            Assumptions.assumeTrue(false, message)
            return
        }
        val out = File(System.getProperty("user.dir"), "build/tmp/c-golden/${case.name}")
        out.deleteRecursively()
        val emitted = PyTestSupport.cli(case, "--target", "c", "--out", out.absolutePath)
        assertEquals(0, emitted.exitCode, "${case.name}: kira --target c failed:\n${emitted.all}")
        val sources = out.walkTopDown().filter { it.isFile && it.extension == "c" }.toList()
        assertEquals(1, sources.size, "${case.name}: expected one C file under $out, got ${sources.map { it.name }}")

        val exe = File(out, if (TestCompileSupport.isWindows) "case.exe" else "case")
        val build = PyTestSupport.run(
            listOf(compiler, "-std=c17", "-O0", sources.single().absolutePath, "-o", exe.absolutePath),
            out,
        )
        assertEquals(0, build.exitCode, "${case.name}: cc failed:\n${build.all}")

        val ran = PyTestSupport.run(listOf(exe.absolutePath), case)
        assertEquals(0, ran.exitCode, "${case.name}: program exited ${ran.exitCode}:\n${ran.all}")
        val expected = File(case, "expected.txt").readText().replace("\r", "")
        assertEquals(expected, ran.stdout, "${case.name}: stdout differs from expected.txt\n${ran.stderr}")
    }
}
