package net.exoad.kira.jsgolden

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
 * Every directory under src/test/resources/js-golden with a project.kira is a case: the CLI
 * emits its JavaScript, Node runs it, and the program's stdout is the case's expected.txt.
 *
 * The corpus is the JS target's run proof, the counterpart of cpp-golden and py-golden. It is
 * skipped, loudly, when Node is not found (NODE); KIRA_REQUIRE_TOOLCHAINS=1 makes that a failure.
 */
class JSGoldenRunTest {
    private val root = File(System.getProperty("user.dir"), "src/test/resources/js-golden")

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
            assertTrue("classes" in names, "no classes case under $root")
            assertTrue("collections" in names, "no collections case under $root")
            assertTrue("structs" in names, "no structs case under $root")
            assertTrue("generics" in names, "no generics case under $root")
            assertTrue("ranges" in names, "no ranges case under $root")
            assertTrue("defaults" in names, "no defaults case under $root")
            assertTrue("syntax" in names, "no syntax case under $root")
            assertTrue("with" in names, "no with case under $root")
        }
        return nodes
    }

    private fun check(case: File) {
        val node = TestCompileSupport.findNode() ?: run {
            val message = "no Node on PATH (set NODE)"
            if (System.getenv("KIRA_REQUIRE_TOOLCHAINS")?.trim() == "1") fail(message)
            Assumptions.assumeTrue(false, message)
            return
        }
        val out = File(System.getProperty("user.dir"), "build/tmp/js-golden/${case.name}")
        out.deleteRecursively()
        val emitted = PyTestSupport.cli(case, "--target", "js", "--out", out.absolutePath)
        assertEquals(0, emitted.exitCode, "${case.name}: kira --target js failed:\n${emitted.all}")
        val scripts = out.walkTopDown().filter { it.isFile && it.extension == "js" }.toList()
        assertEquals(1, scripts.size, "${case.name}: expected one JS file under $out, got ${scripts.map { it.name }}")

        val ran = PyTestSupport.run(listOf(node, scripts.single().absolutePath), case)
        assertEquals(0, ran.exitCode, "${case.name}: node exited ${ran.exitCode}:\n${ran.all}")
        val expected = File(case, "expected.txt").readText().replace("\r", "")
        assertEquals(expected, ran.stdout, "${case.name}: stdout differs from expected.txt\n${ran.stderr}")
    }
}
