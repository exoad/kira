package net.exoad.kira.compiler.analysis.symbols


sealed class SymbolScope(open val name: String) {
    val symbols: Map<String, SymbolEntry> = mutableMapOf()

    object Global : SymbolScope("global")

    data class Module(override val name: String) : SymbolScope(name)

    data class Class(override val name: String) : SymbolScope(name)

    data class Function(override val name: String) : SymbolScope(name)

    data class Block(override val name: String) : SymbolScope(name)

    data class Trait(override val name: String) : SymbolScope(name)
}
