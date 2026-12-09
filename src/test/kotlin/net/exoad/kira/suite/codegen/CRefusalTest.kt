package net.exoad.kira.suite.codegen

import net.exoad.kira.compiler.frontend.parser.ast.UnsupportedConstruct
import org.junit.jupiter.api.assertThrows
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The C refusals that remain after the value-struct, generic-struct and Range work. Every one
 * of them is a deliberate boundary: a specialization that reaches a field owning storage cannot
 * be copied by value, a struct carrying a trait has no single C layout, and a float range would
 * be truncated by the Int64 runtime. Catching these here keeps a future lowering from dropping
 * the program silently.
 */
class CRefusalTest {
    private fun refused(program: String, expected: String) {
        val e = assertThrows<UnsupportedConstruct>("the C backend should refuse:\n$program") {
            CodegenEmit.emit(program)
        }
        val message = assertNotNull(e.message)
        assertTrue(message.contains(expected), "'$message' should name '$expected'")
    }

    @Test
    fun aGenericStructSpecializedToAnOwningFieldIsRefused() {
        refused(
            "Box<T>: Struct {\n    pub items: List<T>\n}\nf: () Void {\n    b: Box<Int32> { Box<Int32> { List<Int32> { } } }\n}\n",
            "a struct field of type 'List'",
        )
    }

    @Test
    fun aStructWithATraitHasNoSingleCLayout() {
        refused(
            """
            Shape: Any {
                pub area: () Int32
            }
            S: Struct, Shape {
                pub x: Int32 { 0 }
                override pub area: () Int32 { x }
            }
            """.trimIndent(),
            "a struct implementing a trait",
        )
    }

    @Test
    fun aStructFieldThatOwnsStorageCannotBeCopiedByValue() {
        refused(
            "C: Any {\n    pub n: Int32 { 0 }\n}\nS: Struct {\n    pub c: C\n}\n",
            "a struct field of type 'C'",
        )
        refused(
            "S: Struct {\n    pub xs: List<Int32>\n}\n",
            "a struct field of type 'List'",
        )
        refused(
            "Inner: Struct {\n    pub n: Int32 { 0 }\n}\nOuter: Struct {\n    pub i: Inner\n}\n",
            "a struct field of type 'Inner'",
        )
    }

    @Test
    fun aFloatRangeIsRefusedRatherThanTruncated() {
        refused(
            "f: () Void {\n    r: Range<Float32> { 1.0..2.0 }\n}\n",
            "a floating-point range value",
        )
    }

    @Test
    fun theOtherUnloweredCFormsStayRefused() {
        refused(
            "f: () Void {\n    g: Fx<T1<Int32>, Int32> { (x: Int32) Int32 { x } }\n}\n",
            "lambda expression",
        )
        refused(
            "f: () Int32 {\n    x: Int32 { try { 1 } on e: Str { 2 } }\n    x\n}\n",
            "a try used as a value",
        )
        refused(
            "f: (x: Any) Bool {\n    x == Int32\n}\n",
            "a conformance test",
        )
        refused(
            "f: () Void {\n    xs: Arr<Int32, 4> { @arrOf(1, 2, 3, 4) }\n}\n",
            "a const type argument",
        )
        refused(
            "P: Mutable<Any> {\n    pub x: Mutable<Int32> { 0 }\n}\nf: (p: P) Int32 {\n    q: P { p with {\n        x = 2\n    } }\n    q.x\n}\n",
            "a `with` builder used as a value",
        )
        refused(
            "f: () Void {\n    s: Set<Str> { @setOf(\"x\") }\n}\n",
            "@setOf",
        )
        refused(
            "f: () Void {\n    m: Map<Str, Int32> { @mapOf(\"k\", 1) }\n}\n",
            "@mapOf",
        )
    }
}
