package net.exoad.kira.suite.codegen

import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The C CLI reports the typer's findings for the program it emits: the C backend runs the
 * typer now, the way py, cpp and JS do, and the CLI renders every finding at every severity.
 * The C backend lowers a program that carries them, so the exit code stays 0, unlike py and
 * cpp, which fail on an ERROR finding. A clean program reports nothing. The finding program
 * is the ADR 0003 shape: a struct field written without `Mutable`, which the C value
 * semantics lower fine.
 */
class CTyperDiagnosticsTest {

    @Test
    fun aProgramWithATyperFindingIsReportedAndStillEmits() {
        val dir = project(
            """
            Point: Struct {
                pub x: Int32 { 0 }
                pub y: Int32 { 0 }

                pub bump: () Void {
                    x += 1
                }

                pub total: () Int32 {
                    x + y
                }
            }

            main: () Void {
                p: Point { 1, 2 }
                p.bump()
                println(p.total())
            }
            """
        )
        val (code, output) = cli(dir)
        assertEquals(0, code, output)
        assertTrue(output.contains("rules.mutability.field"), output)
        assertTrue(output.contains("main.kira"), output)
    }

    @Test
    fun aCleanProgramReportsNoTyperFinding() {
        val dir = project(
            """
            main: () Void {
                println(1 + 2)
            }
            """
        )
        val (code, output) = cli(dir)
        assertEquals(0, code, output)
        assertFalse(output.contains("rules.mutability.field"), output)
        assertFalse(output.contains("-- Diagnostic Report"), output)
    }

    private fun project(main: String): File {
        val dir = Files.createTempDirectory("kira-c-diagnostics").toFile()
        File(dir, "project.kira").writeText(
            """
            PROJECT: Project { } with {
                name = "c.diagnostics"
                srcDir = "src"
                target = "c"
                minify = false
                types = "strict"
                dependencies = @mapOf("kira_stdlib", "${File("kira").absolutePath.replace('\\', '/')}" )
            }
            """.trimIndent() + "\n",
        )
        File(dir, "src").mkdirs()
        File(dir, "src/main.kira").writeText(main)
        return dir
    }

    /** The CLI's exit code and its whole output for `--target c --out out`. */
    private fun cli(dir: File): Pair<Int, String> {
        val java = File(System.getProperty("java.home"), "bin/java").absolutePath
        val process = ProcessBuilder(
            java, "-cp", System.getProperty("java.class.path"), "net.exoad.kira.cli.MainKt",
            "--target", "c", "--out", File(dir, "out").absolutePath,
        ).directory(dir).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        return process.waitFor() to output
    }
}