package net.exoad.kira.cli

import net.exoad.kira.compiler.analysis.diagnostics.Diagnostics
import net.exoad.kira.compiler.backend.targets.GeneratedProvider

internal const val TARGET_CHOICES = "c, cpp, js, py, none"

/** One compile run's command line: what the user chose before any project file is read. */
internal data class CliOptions(
    val targetOverride: String? = null,
    val readable: Boolean = false,
    val check: Boolean = false,
    val outDir: String? = null,
    val dumps: List<DumpFlag> = emptyList(),
)

internal fun targetFromName(target: String): GeneratedProvider.OutputTarget? {
    return when (target.lowercase()) {
        "c", "native" -> GeneratedProvider.OutputTarget.C
        "cpp", "c++" -> GeneratedProvider.OutputTarget.CPP
        "js", "javascript" -> GeneratedProvider.OutputTarget.JS
        "py", "python" -> GeneratedProvider.OutputTarget.PY
        "none" -> GeneratedProvider.OutputTarget.NONE
        else -> null
    }
}

/** A `--target` this compiler does not know is a usage error: say so and exit 1, with no stack trace. */
internal fun unknownTarget(target: String): Nothing {
    Diagnostics.Logging.warn("Kira", "Unknown target '$target' (expected $TARGET_CHOICES)")
    kotlin.system.exitProcess(1)
}

internal fun applyTargetOverride(target: String) {
    GeneratedProvider.outputMode = targetFromName(target) ?: unknownTarget(target)
}

/**
 * Parse the compile command's flags. The fix commands are dispatched before this is
 * called; `--help` prints and exits 0, and a malformed flag panics with a usage line.
 */
internal fun parseCliOptions(args: Array<String>): CliOptions {
    var targetOverride: String? = null
    var readable = false
    var check = false
    var outDir: String? = null
    val requestedDumps = mutableListOf<DumpFlag>()
    var i = 0
    while (i < args.size) {
        when (args[i]) {
            "--target", "-t" -> {
                if (i + 1 >= args.size) {
                    Diagnostics.panic("--target requires a value ($TARGET_CHOICES)")
                }
                val value = args[i + 1].lowercase()
                if (targetFromName(value) == null) {
                    unknownTarget(value)
                }
                targetOverride = value
                i += 2
            }
            "--readable" -> {
                readable = true
                i += 1
            }
            "--check" -> {
                check = true
                i += 1
            }
            "--out", "-o" -> {
                if (i + 1 >= args.size) {
                    Diagnostics.panic("--out requires a directory")
                }
                outDir = args[i + 1]
                i += 2
            }
            "--help", "-h" -> printUsage()
            else -> {
                val dump = Dumps.named(args[i]) ?: Diagnostics.panic("Unknown argument '${args[i]}' (try --help)")
                if (dump !in requestedDumps) {
                    requestedDumps.add(dump)
                }
                i += 1
            }
        }
    }
    return CliOptions(targetOverride, readable, check, outDir, requestedDumps)
}

private fun printUsage(): Nothing {
    println("Usage: kira [--target c|cpp|js|py|none] [--out <dir>] [--check] [--readable] ${Dumps.all.joinToString(" ") { "[${it.flag}]" }}")
    println("  --out <dir>  where generated files go (cpp: everything under <dir> in the tree layout, runtime and")
    println("               kira.gen.manifest included; py: each x_kira.py at its path under <dir>; c/js: the")
    println("               directory of out.kira.*)")
    println("  --check      cpp and py: regenerate in memory, name each file on disk that differs, is missing or")
    println("               (cpp) is stale, exit 1 on drift")
    Dumps.helpLines().forEach { println(it) }
    kotlin.system.exitProcess(0)
}
