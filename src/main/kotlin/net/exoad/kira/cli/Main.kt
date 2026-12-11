package net.exoad.kira.cli

import net.exoad.kira.compiler.CompilationUnit
import net.exoad.kira.compiler.CompilerOptions
import net.exoad.kira.compiler.CompilerTarget
import net.exoad.kira.compiler.ModuleNames
import net.exoad.kira.compiler.Project
import net.exoad.kira.compiler.ProjectFile
import net.exoad.kira.compiler.ProjectSources
import net.exoad.kira.compiler.diagnostics.Diagnostics
import net.exoad.kira.compiler.diagnostics.DiagnosticsException
import net.exoad.kira.compiler.analysis.validation.KiraAstValidator
import net.exoad.kira.compiler.analysis.types.GeneratedTuples
import net.exoad.kira.compiler.analysis.symbols.SymbolScope
import net.exoad.kira.compiler.backend.codegen.c.KiraCCodeGenerator
import net.exoad.kira.compiler.backend.codegen.cpp.KiraCppBackend
import net.exoad.kira.compiler.backend.codegen.js.KiraJSCodeGenerator
import net.exoad.kira.compiler.backend.codegen.py.KiraPyBackend
import net.exoad.kira.compiler.frontend.lexer.KiraLexer
import net.exoad.kira.compiler.frontend.parser.KiraParser
import net.exoad.kira.compiler.frontend.parser.ast.UnsupportedConstruct
import net.exoad.kira.compiler.dump.XMLASTVisitorKira
import net.exoad.kira.compiler.frontend.preprocessor.KiraPreprocessor
import net.exoad.kira.utils.Chronos
import net.exoad.kira.utils.EnglishUtils
import java.io.File
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.math.floor
import kotlin.math.log10
import kotlin.time.measureTimedValue

fun main(args: Array<String>) {
    when (args.firstOrNull()) {
        "--fix-decl-equals" -> {
            runDeclEqualsFix(args.drop(1))
            return
        }
        "--fix-for" -> {
            runForFix(args.drop(1))
            return
        }
        "--fix-semicolons" -> {
            runSemicolonFix(args.drop(1))
            return
        }
        "--fix-with" -> {
            runFixWith(args.drop(1))
            return
        }
        "--fix-counters" -> {
            runFixCounters(args.drop(1))
            return
        }
        else -> {}
    }
    val options = parseCliOptions(args)
    val targetOverride = options.targetOverride
    val readableOverride = options.readable
    val checkMode = options.check
    val outDir = options.outDir
    val requestedDumps = options.dumps

    val result = measureTimedValue {
        val projectRoot: Path = Paths.get(".").toAbsolutePath().normalize()
        var project: Project? = null
        val projectFile = ProjectFile.find(projectRoot)
        var target = CompilerTarget.NONE

        if (projectFile != null) {
            try {
                project = ProjectFile.load(projectFile)
                val issues = project.issues(projectRoot)
                if (issues.isNotEmpty()) {
                    issues.forEach { issue ->
                        Diagnostics.Logging.warn("Kira", "Project issue [${issue.field}]: ${issue.message}")
                    }
                    Diagnostics.panic("${ProjectFile.FILE} has issues. See warnings above.")
                }

                Diagnostics.Logging.info("Kira", "Loaded project config from $projectFile")

                target = targetFromName(project.target) ?: target
                // A --target flag beats the project's target.
                targetOverride?.let { target = targetFromName(it) ?: target }
            } catch (e: Exception) {
                Diagnostics.panic("Failed to load project config from $projectFile: ${e.message}")
            }
        } else if (targetOverride != null) {
            // No project file: the flag is the only target source.
            target = targetFromName(targetOverride) ?: target
        }
        if (checkMode && target != CompilerTarget.CPP && target != CompilerTarget.PY) {
            // A usage error, not a compiler failure: say so and stop, without a stack trace.
            Diagnostics.Logging.warn("Kira", "--check is only supported with --target cpp or --target py")
            kotlin.system.exitProcess(1)
        }

        // Minified + obfuscated output is the default; `minify = false`
        // in project.kira, or the --readable flag, restores pretty output.
        var minifyOutput = project?.minify ?: true
        if (readableOverride) {
            minifyOutput = false
        }

        ProjectSources.missingDependency(project)?.let {
            Diagnostics.Logging.warn("Kira", it)
            kotlin.system.exitProcess(1)
        }
        val stdlibSources = ProjectSources.dependencies(project, projectRoot).distinct().sorted()
        // project.kira is typed as any code is, against the stdlib it names.
        if (project != null && projectFile != null) {
            val findings = ProjectFile.check(projectFile, stdlibSources)
            if (findings.isNotEmpty()) {
                findings.forEach { Diagnostics.Logging.warn("Kira", it) }
                Diagnostics.panic("${ProjectFile.FILE} does not type: see above.")
            }
        }
        val dumpSB = if (project?.emitIr != null) StringBuilder() else null
        val workspaceSources: Array<String> = ProjectSources.workspace(project, projectRoot).toTypedArray()
        if (workspaceSources.isEmpty() && stdlibSources.isEmpty()) {
            Diagnostics.panic("No source files to compile. Add .kira files to 'src' or set srcDir in project.kira.")
        }
        val sources = arrayOf(*stdlibSources.toTypedArray(), *workspaceSources)
        // The file is the module: each one's name is its project's and its path's.
        val moduleNames = ModuleNames.assign(project, projectRoot, stdlibSources, workspaceSources.toList())
        Diagnostics.Logging.info("Kira", "Parser: kotlin-native (KiraLexer + KiraParser)")
        dumpSB?.appendLine(
            "----------- Kira Processed Symbols Dump File -----------\nGenerated: ${Chronos.formatTimestamp()}\nTotal Source Files: ${sources.size}\nSources List: \n${
                sources.joinToString(
                    "\n"
                ) { " $it" }
            }"
        )
        val dumpFile = project?.emitIr?.let { File(it) }
        if (dumpFile?.exists() ?: false) {
            dumpFile.delete()
        }
        dumpFile?.createNewFile()
        val compilationUnit = CompilationUnit(options = CompilerOptions(target, minifyOutput, stdlibSources))
        for (sourceFile in sources) {
            dumpSB?.appendLine("----------- '$sourceFile' / ${sources.size} -----------")
            val file = File(sourceFile)
            val preprocessor = KiraPreprocessor(file.readText())
            val preprocessingResult = preprocessor.process()
            var srcContext = compilationUnit.addSource(
                file.canonicalPath,
                preprocessingResult.processedContent,
                emptyList(),
                moduleNames[file.canonicalPath],
            )
            val (_, duration) = measureTimedValue {
                val lexer = KiraLexer(srcContext)
                val tokens = diagnosedOrExit { lexer.tokenize() }
                srcContext = compilationUnit.addSource(
                    file.canonicalPath,
                    srcContext.content,
                    tokens
                )
                if (dumpSB != null) {
                    var i = 0
                    dumpSB.appendLine("    ############### Lexer Tokens '$sourceFile' ###############")
                    dumpSB.appendLine(srcContext.tokens.joinToString("\n") { tk ->
                        "    ${
                            (++i).toString().padStart(
                                length = floor(log10(srcContext.tokens.size.toDouble())).toInt() + 1,
                                padChar = ' '
                            )
                        }: $tk"
                    })
                    dumpFile?.appendText(dumpSB.toString())
                    dumpSB.clear() // save on memory (so not everything is in dumpSB): problematic for large projects
                }
                diagnosedOrExit { KiraParser.parse(srcContext) }

            }
            Diagnostics.Logging.info("Kira", "Parsed ${file.name} in $duration")
            if (dumpSB != null) {
                dumpSB.appendLine("    ############### AST XML '$sourceFile' ###############")
                dumpSB.appendLine(
                    XMLASTVisitorKira.build(srcContext.ast).split("\n").joinToString("\n") { "    $it" })
                dumpFile?.appendText(dumpSB.toString())
                dumpSB.clear()
                dumpSB.appendLine("    ############### AST -> SRC MAP '$sourceFile' ###############")
                dumpSB.appendLine("\tTotal Sources: ${compilationUnit.getSourcesLength()}")
                compilationUnit.allSources().forEach {
                    it.astOrigins.entries.sortedBy { entry -> entry.value }.forEach { element ->
                        dumpSB.appendLine("        ${element.value.lineNumber}, ${element.value.column} : ${element.key}")
                    }
                }
                dumpFile?.appendText(dumpSB.toString())
                dumpSB.clear()
            }
        }

        // A dump flag prints its stage for the project's own files and stops: no analysis, no backend.
        if (requestedDumps.isNotEmpty()) {
            val workspace = workspaceSources.map { File(it).canonicalPath }
            return@measureTimedValue Dumps.run(requestedDumps, DumpInput(compilationUnit, workspace, project, projectRoot))
        }

        // Semantics before any backend emit so bad programs do not produce half-written C.
        val semanticAnalyzer = KiraAstValidator(compilationUnit)
        val semanticAnalyzerResults = semanticAnalyzer.validateAST()
        GeneratedTuples.warnings(compilationUnit).forEach { w ->
            Diagnostics.Logging.warn("Kira", "\n-- Diagnostic Report: [${w.code}] ${w.message} (${w.file}:${w.line}:${w.column})")
        }
        val diagnosticCount = semanticAnalyzerResults.diagnostics.size
        if (diagnosticCount > 0) {
            repeat(diagnosticCount) {
                Diagnostics.Logging.warn(
                    "Kira",
                    "\n-- Diagnostic Report #${it + 1} ${
                        Diagnostics.recordDiagnostics(
                            semanticAnalyzerResults.diagnostics[it]
                        )
                    }"
                )
            }
            Diagnostics.Logging.info(
                "Kira",
                "** Found $diagnosticCount issue${
                    EnglishUtils.getPluralSuffix(diagnosticCount)
                }. See the diagnostic${
                    EnglishUtils.getPluralSuffix(diagnosticCount)
                } above."
            )
        }

        if (dumpSB != null) {
            dumpSB.appendLine("############### CANON SYMBOL TABLE ###############")
            dumpSB.appendLine("Total Symbols: ${compilationUnit.symbolTable.totalSymbols()}")
            var scopeIdx = 0
            compilationUnit.symbolTable.forEach { frame ->
                scopeIdx += 1
                dumpSB.appendLine(
                    "\nScope #$scopeIdx: Kind=${
                        when (frame.kind) {
                            is SymbolScope.Global -> "Global"
                            is SymbolScope.Module -> "Module"
                            is SymbolScope.Class -> "Class"
                            is SymbolScope.Function -> "Function"
                            is SymbolScope.Trait -> "Trait"
                            else -> frame.kind.toString()
                        }
                    }, Name=${
                        when (frame.kind) {
                            is SymbolScope.Module -> frame.kind.name
                            is SymbolScope.Class -> frame.kind.name
                            is SymbolScope.Function -> frame.kind.name
                            is SymbolScope.Trait -> frame.kind.name
                            is SymbolScope.Global -> "(global)"
                            else -> "(unknown)"
                        }
                    }, Symbols=${frame.symbols.size}"
                )
                if (frame.symbols.isNotEmpty()) {
                    frame.symbols.values.forEach { v ->
                        dumpSB.appendLine("    $v")
                    }
                }
            }
            dumpSB.appendLine("----------- End Dump File -----------")
            dumpFile?.appendText(dumpSB.toString())
            dumpSB.clear()
            Diagnostics.Logging.info("Kira", "Dumped processed symbols to ${dumpFile?.path}.")
        }

        // Backend emit only after a clean semantic pass.
        var backendFailures = 0
        if (diagnosticCount == 0) {
            when (target) {
                CompilerTarget.C -> {
                    val out = outputPathIn(outDir, KiraCCodeGenerator.DEFAULT_OUTPUT)
                    Diagnostics.Logging.info("Kira", "Emitting C -> $out")
                    // The C backend types every program it emits, and lowers a program that
                    // carries the typer's findings, so they are reported here and the exit
                    // code stays 0 (ADR 0005), unlike py and cpp, which fail on an ERROR.
                    val generator = KiraCCodeGenerator(compilationUnit)
                    generator.generate(out)
                    val findings = generator.typerFindings()
                    findings.forEach { d ->
                        Diagnostics.Logging.warn("Kira", "\n-- Diagnostic Report: ${d.render()}")
                    }
                    if (findings.isNotEmpty()) {
                        Diagnostics.Logging.info(
                            "Kira",
                            "** The C typer reported ${findings.size} finding${
                                EnglishUtils.getPluralSuffix(findings.size)
                            }; the C backend does not fail emit on them."
                        )
                    }
                    val cSources = project?.cSources.orEmpty()
                    val linkFlags = project?.linkFlags.orEmpty()
                    val extras = buildString {
                        cSources.forEach { append(' ').append(it) }
                        linkFlags.forEach { append(' ').append(it) }
                    }
                    Diagnostics.Logging.info(
                        "Kira",
                        "Done. Compile with: cc -std=c17 -O2 -o app $out$extras && ./app"
                    )
                }

                CompilerTarget.JS -> {
                    val out = outputPathIn(outDir, KiraJSCodeGenerator.DEFAULT_OUTPUT)
                    Diagnostics.Logging.info("Kira", "Emitting JS -> $out")
                    // The JS backend types every program it emits (ADR 0002) and lowers a program
                    // that carries the typer's findings, so they are reported here and the exit
                    // code stays 0 (ADR 0003), unlike py and cpp, which fail on an ERROR.
                    val generator = KiraJSCodeGenerator(compilationUnit)
                    generator.generate(out)
                    val findings = generator.typerFindings()
                    findings.forEach { d ->
                        Diagnostics.Logging.warn("Kira", "\n-- Diagnostic Report: ${d.render()}")
                    }
                    if (findings.isNotEmpty()) {
                        Diagnostics.Logging.info(
                            "Kira",
                            "** The JS typer reported ${findings.size} finding${
                                EnglishUtils.getPluralSuffix(findings.size)
                            }; the JS backend does not fail emit on them."
                        )
                    }
                    Diagnostics.Logging.info(
                        "Kira",
                        "Done. Run with: node $out"
                    )
                }

                CompilerTarget.CPP -> {
                    Diagnostics.Logging.info("Kira", if (checkMode) "Checking C++" else "Emitting C++")
                    val result = try {
                        KiraCppBackend.run(
                            unit = compilationUnit,
                            project = project,
                            check = checkMode,
                            projectRoot = projectRoot,
                            outDirOverride = outDir,
                        )
                    } catch (e: UnsupportedConstruct) {
                        // A construct no part lowers yet; the emitter reports these itself,
                        // this is the belt to that braces (w1-1's note).
                        Diagnostics.Logging.warn("Kira", e.withTarget("C++").message ?: e.toString())
                        kotlin.system.exitProcess(1)
                    }
                    if (result.exitCode != 0) {
                        backendFailures += 1
                    }
                }

                CompilerTarget.PY -> {
                    Diagnostics.Logging.info("Kira", if (checkMode) "Checking py" else "Emitting py")
                    val result = KiraPyBackend.run(
                        unit = compilationUnit,
                        check = checkMode,
                        projectRoot = projectRoot,
                        outDirOverride = outDir,
                    )
                    if (result.exitCode != 0) {
                        backendFailures += 1
                    }
                }

                else -> {}
            }
        } else {
            Diagnostics.Logging.warn(
                "Kira",
                "Skipping backend emit because of $diagnosticCount diagnostic${
                    EnglishUtils.getPluralSuffix(diagnosticCount)
                }."
            )
        }

        diagnosticCount + backendFailures
    }
    Diagnostics.Logging.info("Kira", "Everything took ${result.duration}")
    if (result.value > 0) {
        kotlin.system.exitProcess(1)
    }
}

/** `<dir>/<fileName>` when `--out` was given, else the bare file name in the working directory. */
private fun outputPathIn(dir: String?, fileName: String): String {
    if (dir.isNullOrBlank()) {
        return fileName
    }
    val directory = File(dir)
    directory.mkdirs()
    return File(directory, fileName).path
}

private inline fun <T> diagnosedOrExit(block: () -> T): T = try {
    block()
} catch (e: DiagnosticsException) {
    Diagnostics.Logging.warn("Kira", "\n-- Diagnostic Report #1 ${Diagnostics.recordDiagnostics(e)}")
    kotlin.system.exitProcess(1)
}


