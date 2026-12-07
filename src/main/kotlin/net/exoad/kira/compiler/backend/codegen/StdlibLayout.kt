package net.exoad.kira.compiler.backend.codegen

import java.nio.file.Files
import java.nio.file.Path

/**
 * Resolves the stdlib directory layout the backends load from.
 *
 * The stdlib is one self-contained directory: the `kira` folder holds the
 * `.kira` declarations, the `*.bind.yaml` magic binding manifests, and the
 * per-backend runtime implementations under `c/` (C prelude) and `js/` (JS
 * prelude). Nothing stdlib-shaped is embedded in the compiler jar; a backend
 * asks [StdlibLayout] where its runtime file lives, next to the modules it
 * was asked to compile.
 *
 * Resolution order:
 *  1. The directory holding the loaded stdlib `.kira` sources ([sources],
 *     from the resolved `kira:` dependencies).
 *  2. A `kira/` directory in the process working directory (test / dev
 *     fallback when no sources were given).
 */
object StdlibLayout {
    fun stdlibRoot(sources: List<String> = emptyList()): Path? {
        // The sources hold every dependency's modules, sorted by path: the stdlib is the one that has
        // core.kira, not whichever dependency sorts first.
        val kiraSources = sources.filter { it.endsWith(".kira") }
        val fromSources = (kiraSources.firstOrNull { Path.of(it).fileName.toString() == "core.kira" } ?: kiraSources.firstOrNull())
            ?.let { Path.of(it).parent }
        if (fromSources != null && Files.isDirectory(fromSources)) {
            return fromSources
        }
        val cwd = Path.of("kira").toAbsolutePath().normalize()
        return if (Files.isDirectory(cwd)) cwd else null
    }

    /** A runtime implementation file under `kira/<backend>/`, or null. */
    fun runtimeFile(backend: String, fileName: String, sources: List<String> = emptyList()): Path? {
        val root = stdlibRoot(sources) ?: return null
        val file = root.resolve(backend).resolve(fileName).normalize()
        return if (Files.isRegularFile(file)) file else null
    }

    fun cFile(fileName: String, sources: List<String> = emptyList()): Path? = runtimeFile("c", fileName, sources)
    fun jsFile(fileName: String, sources: List<String> = emptyList()): Path? = runtimeFile("js", fileName, sources)

    /**
     * `<stdlib>/cpp`: the C++ runtime (the `kira/` headers) and its tests. Returned
     * whether or not it exists, so the installer can say precisely what is
     * missing; null only when no stdlib root resolves at all.
     */
    fun cppDir(sources: List<String> = emptyList()): Path? = stdlibRoot(sources)?.resolve("cpp")?.normalize()
}
