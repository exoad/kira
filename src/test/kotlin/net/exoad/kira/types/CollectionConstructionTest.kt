package net.exoad.kira.types

import net.exoad.kira.py.PyTestSupport
import org.junit.jupiter.api.Test
import kotlin.test.assertTrue

/** `List<T> { a, b }`, `Set<T> { a, b }` and `Map<K, V> { T2<K, V> { k, v } }` build their elements. */
class CollectionConstructionTest {
    @Test
    fun listBracesTakeElementsAndKeepALoneElement() {
        val e = PyTestSupport.emit(
            """
            main: () Void {
                xs: List<Int32> { 1, 2 }
                ys: List<Int32> { xs }
                one: List<Int32> { 7 }
            }
            """,
        )
        assertTrue(e.errors.isEmpty(), e.errors.joinToString("\n"))
        val py = e.python()
        assertTrue(py.contains("xs = [1, 2]"), py)
        assertTrue(py.contains("ys = xs"), py)
        assertTrue(py.contains("one = [7]"), py)
    }

    @Test
    fun setAndMapBracesTakeTheirElements() {
        val e = PyTestSupport.emit(
            """
            main: () Void {
                seen: Set<Int32> { 1, 2, 3 }
                ages: Map<Str, Int32> { T2<Str, Int32> { "a", 1 }, T2<Str, Int32> { "b", 2 } }
            }
            """,
        )
        assertTrue(e.errors.isEmpty(), e.errors.joinToString("\n"))
        val py = e.python()
        assertTrue(py.contains("dict.fromkeys([1, 2, 3])"), py)
        assertTrue(py.contains("{\"a\": 1, \"b\": 2}"), py)
    }

    @Test
    fun aValueThatFitsNeitherAnElementNorTheCollectionIsRefused() {
        val p = TyperTestSupport.snippet("main: () Void {\n    xs: List<Int32> { true }\n}")
        assertTrue(p.diagnostics.any { it.code == "types.collection.value" }, p.diagnostics.joinToString("\n") { it.code })
    }

    @Test
    fun aMapElementThatIsNotAPairIsRefused() {
        val p = TyperTestSupport.snippet(
            """
            main: () Void {
                m: Map<Str, Int32> { "a" }
            }
            """,
        )
        assertTrue(
            p.diagnostics.any { it.code == "types.collection.pair" || it.code == "types.collection.value" },
            p.diagnostics.joinToString("; ") { it.code },
        )
    }
}
