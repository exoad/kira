package net.exoad.kira.compiler.analysis.validation

import net.exoad.kira.compiler.analysis.semantic.KiraSymbolTable
import net.exoad.kira.compiler.diagnostics.DiagnosticsException

data class ValidatorResults(
    val diagnostics: List<DiagnosticsException>,
    val kiraSymbolTable: KiraSymbolTable,
    val isHealthy: Boolean,
)