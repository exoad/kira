package net.exoad.kira.compiler.analysis.symbols

data class KiraScopeFrame(
    val kind: SymbolScope,
    val symbols: MutableMap<String, SymbolEntry> = mutableMapOf(),
)