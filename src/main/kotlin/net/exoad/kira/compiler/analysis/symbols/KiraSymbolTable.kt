package net.exoad.kira.compiler.analysis.symbols

class KiraSymbolTable : Iterable<KiraScopeFrame> {

    private val scopeStack = ArrayDeque<KiraScopeFrame>()

    init {
        // ensure there is always at least one global module scope to avoid empty-stack access
        enter(SymbolScope.Global)
    }

    fun enter(kind: SymbolScope) {
        if (kind == SymbolScope.Global && scopeStack.any { it.kind == SymbolScope.Global }) {
            throw KiraRuntimeException("Cannot enter global scope: already exists!")
        }
        scopeStack.addFirst(KiraScopeFrame(kind))
    }

    fun totalSymbols(): Int {
        return scopeStack.sumOf { it.symbols.size }
    }

    fun clean() {
        scopeStack.clear()
    }

    fun exit() {
        if (scopeStack.isEmpty()) {
            throw IllegalStateException("Cannot exit scope: no scope to exit!")
        }
        scopeStack.removeFirst()
    }

    fun findScope(kind: SymbolScope): KiraScopeFrame? {
        return scopeStack.find { it.kind == kind }
    }

    fun declare(identifier: String, symbol: SymbolEntry): Boolean {
        val current = scopeStack.first().symbols
        if (current.containsKey(identifier)) return false
        current[identifier] = symbol
        return true
    }

    fun declareGlobal(identifier: String, symbol: SymbolEntry): Boolean {
        for (scope in scopeStack) {
            if (scope.symbols.containsKey(identifier)) return false
        }
        scopeStack.last().symbols[identifier] = symbol
        return true
    }

    fun resolve(identifier: String): SymbolEntry? {
        for (scope in scopeStack) {
            scope.symbols[identifier]?.let { return it }
        }
        return null
    }

    fun resolveType(identifier: String): SymbolEntry? {
        val symbol = resolve(identifier) ?: return null
        if (symbol.kind == SymbolKind.TYPE_ALIAS && symbol.aliasedType != null) {
            val targetIdentifier = symbol.aliasedType.identifier
            if (targetIdentifier is net.exoad.kira.compiler.frontend.parser.ast.elements.Identifier) {
                return resolveType(targetIdentifier.value) ?: symbol
            }
        }
        return symbol
    }

    fun containsInCurrentScope(identifier: String): Boolean {
        return scopeStack.first().symbols.containsKey(identifier)
    }

    fun peek(): Map<String, SymbolEntry> {
        return scopeStack.first().symbols.toMap()
    }

    fun where(): SymbolScope {
        return scopeStack.first().kind
    }

    override fun iterator(): Iterator<KiraScopeFrame> {
        return scopeStack.iterator()
    }
}