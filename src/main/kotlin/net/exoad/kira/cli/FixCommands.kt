package net.exoad.kira.cli

import net.exoad.kira.compiler.fix.CounterFix
import net.exoad.kira.compiler.fix.DeclEqualsFix
import net.exoad.kira.compiler.fix.ForFix
import net.exoad.kira.compiler.fix.SemicolonFix
import net.exoad.kira.compiler.fix.WithFix
import java.io.File

/** `kira --fix-decl-equals <file.kira>...` rewrites each `x: T = v` to `x: T { v }` in place. */
internal fun runDeclEqualsFix(files: List<String>) {
    for (f in files) {
        // A file the parser refuses for another reason is named and left as it was.
        val n = try {
            DeclEqualsFix.rewriteFile(File(f)).toString()
        } catch (e: Throwable) {
            "refused (${e.message?.lineSequence()?.firstOrNull()})"
        }
        println("$f: $n")
    }
}

/**
 * `kira --fix-for <file.kira>...` rewrites each `for NAME: TYPE in EXPR {` to
 * `while NAME: TYPE in EXPR {`, and a head over `a.until(b)` or `xs.indices()` to
 * `a..<b` or `0..<xs.size()`, in place, and names any it left alone.
 */
internal fun runForFix(files: List<String>) {
    for (f in files) {
        try {
            val r = ForFix.rewriteFile(File(f))
            println("$f: fixed ${r.fixed}, left ${r.skipped.size}")
            r.skipped.forEach { println("  left: $it") }
        } catch (e: Throwable) {
            println("$f: refused (${e.message?.lineSequence()?.firstOrNull()})")
        }
    }
}

/** `kira --fix-semicolons <file.kira>...` drops each statement-ending `;` in place. */
internal fun runSemicolonFix(files: List<String>) {
    for (f in files) {
        val (r, why) = SemicolonFix.rewriteFile(File(f))
        if (r == null) {
            println("$f: $why")
            continue
        }
        println("$f: dropped ${r.dropped}, left ${r.left.size}")
        r.left.forEach { println("  left: $it") }
    }
}

/**
 * `kira --fix-with [--dry-run] [--at-declaration] <file.kira or directory>...` folds
 * each run of statements on one Mutable value into `x with { ... }`; `--at-declaration`
 * puts a run right under the declaration of `x` onto it. It lists every run it leaves,
 * with why.
 */
internal fun runFixWith(args: List<String>) {
    val flags = setOf("--dry-run", "--at-declaration")
    val dry = "--dry-run" in args
    val files = args.filter { it !in flags }.map { File(it) }
        .flatMap { if (it.isDirectory) it.walkTopDown().filter { f -> f.isFile && f.extension == "kira" }.sorted().toList() else listOf(it) }
        .filter { it.name != "project.kira" } // a project's own file is no module
    var folded = 0
    var stdlib = 0
    var declared = 0
    var joined = 0
    var statements = 0
    var changed = 0
    val reasons = java.util.TreeMap<String, IntArray>()
    val types = java.util.TreeMap<String, Int>()
    for ((f, o) in WithFix.foldFiles(files, "--at-declaration" in args)) {
        if (o.refused != null) {
            println("$f: ${o.refused}")
            continue
        }
        if (!dry && (o.folded != 0 || o.joined != 0)) o.text?.let { ForFix.writeFile(f, it) }
        if (o.folded != 0 || o.joined != 0) changed++
        folded += o.folded
        stdlib += o.stdlib
        declared += o.declared
        joined += o.joined
        statements += o.statements
        o.types.forEach { (t, n) -> types.merge(t, n, Int::plus) }
        println("$f: ${if (dry) "would fold" else "folded"} ${o.folded}${if (o.joined != 0) ", joined ${o.joined}" else ""}${if (o.left.isNotEmpty()) ", left ${o.left.size}" else ""}")
        for (l in o.left) {
            println("  ${f.name}:${l.line}: left ${l.statements} on `${l.receiver}`: ${l.why}")
            reasons.getOrPut(l.why) { IntArray(2) }.let { it[0]++; it[1] += l.statements }
        }
    }
    println(
        "${if (dry) "would fold" else "folded"} $folded runs ($statements statements) in $changed files: $stdlib on a stdlib value, " +
            "${folded - stdlib} on a class; $declared onto a declaration, $joined blocks joined to theirs",
    )
    if (types.isNotEmpty()) println("by receiver type: " + types.entries.joinToString(", ") { "${it.key} ${it.value}" })
    for ((why, n) in reasons) println("left ${n[0]} runs (${n[1]} statements): $why")
}

/**
 * `kira --fix-counters [--dry-run] <file.kira or directory>...` rewrites each hand-written
 * counter whose loop means the same over a range, and lists every counter loop it leaves
 * with why.
 */
internal fun runFixCounters(args: List<String>) {
    val dry = "--dry-run" in args
    val files = args.filter { it != "--dry-run" }.map { File(it) }
        .flatMap { if (it.isDirectory) it.walkTopDown().filter { f -> f.isFile && f.extension == "kira" }.sorted().toList() else listOf(it) }
        .filter { it.name != "project.kira" } // a project's own file is no module
    var fixed = 0
    var refused = 0
    val reasons = java.util.TreeMap<String, Int>()
    for ((f, o) in CounterFix.fixFiles(files)) {
        if (o.refused != null) {
            refused++
            println("$f: refused: ${o.refused}")
        } else {
            if (!dry && o.fixed != 0) o.text?.let { ForFix.writeFile(f, it) }
            fixed += o.fixed
            if (o.fixed != 0 || o.left.isNotEmpty()) println("$f: ${if (dry) "would fix" else "fixed"} ${o.fixed}, left ${o.left.size}")
        }
        o.left.forEach {
            println("  left: $it")
            reasons.merge(it.reason.code, 1, Int::plus)
        }
    }
    println("counters: ${if (dry) "would fix" else "fixed"} $fixed, left ${reasons.values.sum()}, in ${files.size} files ($refused refused)")
    reasons.forEach { (code, n) -> println("  left [$code]: $n") }
}
