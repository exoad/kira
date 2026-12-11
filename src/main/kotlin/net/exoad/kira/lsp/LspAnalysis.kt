package net.exoad.kira.lsp

import net.exoad.kira.compiler.FrontendService
import net.exoad.kira.compiler.Project
import net.exoad.kira.compiler.analysis.types.Severity
import net.exoad.kira.compiler.analysis.types.TypedProgram
import net.exoad.kira.compiler.analysis.types.TypeDiagnostic
import net.exoad.kira.compiler.analysis.types.typer.KiraTyper
import net.exoad.kira.compiler.analysis.types.typer.TyperMode
import net.exoad.kira.compiler.analysis.types.typer.TyperOptions
import net.exoad.kira.compiler.frontend.parser.ast.elements.Identifier
import net.exoad.kira.source.SourcePosition

/**
 * One workspace's analysis: the shared frontend result plus the typed program the typer
 * built from it. The language server computes one per change and every feature reads
 * it, so no request compiles.
 */
class LspSnapshot(
    val result: FrontendService.FrontendResult,
    /** Null when the unit failed to parse enough to type, or the typer failed outright. */
    val program: TypedProgram?,
)

/**
 * Runs the typer over a frontend result and turns the typer's findings into diagnostics
 * in publication form, merged with the validator's.
 *
 * STRICT mode, the same as the CLI's `--dump-typed`: errors are errors. A buffer broken
 * mid-edit still types everything before the break (the typer never throws, and its model
 * is filled phase by phase), so hover, definition and completion degrade instead of
 * going dark.
 */
object LspAnalysis {
    fun analyze(result: FrontendService.FrontendResult): LspSnapshot {
        val unit = result.compilationUnit ?: return LspSnapshot(result, null)
        val program = try {
            KiraTyper.run(unit, TyperMode.STRICT, options(result.project))
        } catch (_: Exception) {
            // KiraTyper.run guards its own phases; this is the belt to those braces.
            null
        }
        return LspSnapshot(result, program)
    }

    /**
     * The one derivation (ADR 0006): the project's target and its own `cpp` settings, as
     * the build types. The editor and the build must not type the same program differently:
     * a pass without the target never drops `@_only`, so the editor showed declarations
     * the build would not have.
     */
    private fun options(project: Project?): TyperOptions = TyperOptions.forBuild(project?.target, project?.cpp)

    /** The validator's diagnostics plus the typer's, deduplicated, validator findings first. */
    fun diagnostics(snapshot: LspSnapshot): List<FrontendService.Diagnostic> {
        val out = ArrayList(snapshot.result.diagnostics)
        val seen = out.map { DiagnosticKey(it.file, it.start, it.message) }.toCollection(mutableSetOf())
        val program = snapshot.program ?: return out
        for (d in program.diagnostics) {
            val mapped = fromTypeDiagnostic(program, d) ?: continue
            if (seen.add(DiagnosticKey(mapped.file, mapped.start, mapped.message))) out += mapped
        }
        return out
    }

    private data class DiagnosticKey(val file: String, val at: SourcePosition, val message: String)

    private fun fromTypeDiagnostic(program: TypedProgram, d: TypeDiagnostic): FrontendService.Diagnostic? {
        var position = d.position
        var file = d.source?.file.orEmpty()
        if (position == null || position.lineNumber < 0 || file.isBlank()) {
            val located = d.node?.let { program.locate(it) }
            if (located != null) {
                if (position == null || position.lineNumber < 0) position = located.second
                if (file.isBlank()) file = located.first.file
            }
        }
        if (position == null || position.lineNumber < 0) return null
        val severity = when (d.severity) {
            Severity.ERROR -> FrontendService.Diagnostic.Severity.ERROR
            Severity.WARNING -> FrontendService.Diagnostic.Severity.WARNING
            Severity.NOTE -> FrontendService.Diagnostic.Severity.INFORMATION
        }
        val span = ((d.node as? Identifier)?.value?.length ?: 1).coerceAtLeast(1)
        return FrontendService.Diagnostic(
            file = file,
            message = d.message,
            tag = d.code,
            start = position,
            end = position.offsetBy(0, span),
            severity = severity,
        )
    }
}
