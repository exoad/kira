package net.exoad.kira.types

import net.exoad.kira.compiler.diagnostics.DiagnosticsException
import net.exoad.kira.py.PyTestSupport
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The tuples are T0 to T6 by hand: an alias may name any of them, and T7 and up are generated on use. */
class TupleArityTest {
    @Test
    fun anAliasOfASevenTupleTypesAndEmits() {
        // bibo's detection_filter.kira:20 shape.
        val text = """
            pub T7<Bool, Str, Float64, Float64, Float64, Float64, Float64> as Raw

            pub score: (r: Raw) Float64 {
                r.first ? r.third + r.seventh : 0.0
            }
        """.trimIndent() + "\n"
        val program = TyperTestSupport.snippet(text)
        assertTrue(program.diagnostics.none { it.isError }, program.diagnostics.joinToString(" | ") { it.message })
        assertTrue(PyTestSupport.emit(text).python().contains("def score("))
    }

    @Test
    fun tuplesAboveTheHandWrittenSetAreGenerated() {
        val ten = TyperTestSupport.snippet(
            "pub last: (t: T10<Int32, Int32, Int32, Int32, Int32, Int32, Int32, Int32, Int32, Str>) Str {\n    t.tenth\n}\n"
        )
        assertTrue(ten.diagnostics.none { it.isError }, ten.diagnostics.joinToString(" | ") { it.message })
        val eleven = TyperTestSupport.snippet(
            "pub last: (t: T11<Int32, Int32, Int32, Int32, Int32, Int32, Int32, Int32, Int32, Int32, Str>) Str {\n    t.item11\n}\n"
        )
        assertTrue(eleven.diagnostics.none { it.isError }, eleven.diagnostics.joinToString(" | ") { it.message })
    }
}
