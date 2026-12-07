package net.exoad.kira.compiler

/** The output a compile run emits; [NONE] parses and types only, as the language server does. */
enum class CompilerTarget {
    C,
    JS,

    /** C++20: one header (and at most one source) per module. */
    CPP,

    /** Python 3.10+: one `x_kira.py` per module. */
    PY,
    NONE,
}

/** The choices that belong to one compile run, carried by its [CompilationUnit]. */
data class CompilerOptions(
    val target: CompilerTarget = CompilerTarget.NONE,
    val minify: Boolean = true,
    /** The resolved `kira:` stdlib sources this run was typed against. */
    val stdlibSources: List<String> = emptyList(),
)
