package net.exoad.kira.suite.codegen

import net.exoad.kira.suite.codegen.CodegenEmit.emit
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** C backend shape: generics monomorphize. */
class CodegenGenericTest {
    @Test
    fun genericsMonomorphize() {
        val output = emit(
            """
            pub Box<T>: Any {
                pub value: T
            }

            id<T>: (value: T) T {
                value
            }

            main: () Void {
                wrapped: Box<Int32> { Box<Int32> { 7 } }
                value: Int32 { id<Int32>(wrapped.value) }
                trace(value)
            }
            """
        )
        assertTrue(output.contains("typedef struct Box_Int32 Box_Int32;"), output)
        assertTrue(output.contains("struct Box_Int32"), output)
        assertTrue(output.contains("Int32 id_Int32(Int32 value)"), output)
        assertTrue(output.contains("Box_Int32_new(7)"), output)
        assertFalse(output.contains("T id(T"), output)
    }

    @Test
    fun genericStructMonomorphizesFieldsMethodsAndInitially() {
        val output = emit(
            """
            pub Boxed<T>: Struct {
                pub value: T
                pub seen: Int32 { 0 }

                initially {
                    seen += 1
                }

                pub get: () T { value }
            }

            main: () Void {
                b: Boxed<Int32> { Boxed<Int32> { 4 } }
                println(b.get())
                println(b.seen)
                println(b.value)
                s: Boxed<Str> { Boxed<Str> { "ada" } }
                println(s.value)
            }
            """
        )
        assertTrue(output.contains("typedef struct Boxed_Int32 Boxed_Int32;"), output)
        assertTrue(output.contains("typedef struct Boxed_Str Boxed_Str;"), output)
        assertTrue(output.contains("struct Boxed_Int32"), output)
        assertTrue(output.contains("Int32 value;"), output)
        assertTrue(output.contains("Str value;"), output)
        assertTrue(output.contains("Int32 Boxed_Int32_get(Boxed_Int32* this)"), output)
        assertTrue(output.contains("self.seen += 1;"), output)
        assertTrue(output.contains("Boxed_Int32_new(4, 0)"), output)
        assertTrue(output.contains("print(\"%d\\n\", b.value);"), output)
        assertTrue(output.contains("print(\"%s\\n\", s.value);"), output)
    }

    @Test
    fun nestedGenericsLowerToNestedLiteralsAndAccessors() {
        val output = emit(
            """
            main: () Void {
                grid: Arr<Arr<Int32>> { @arrOf(@arrOf(1, 2), @arrOf(3, 4)) }
                trace(grid[1][0])
            }
            """
        )
        // Outer and inner Arr literals both appear, nested.
        assertTrue(output.contains("Arr_lit((KiraSlot[]){ Arr_lit((KiraSlot[]){ 1, 2 }, 2)"), output)
        // Chained element access composes the get helper. The outer read
        // unslots to the declared element type `Arr` (which is what `cc`
        // rejects); the inner one has no element type to go on.
        assertTrue(output.contains("Arr_get_i32(KIRA_UNSLOT(Arr, Arr_get(grid, 1)), 0)"), output)
    }

    @Test
    fun genericCallReturnTypeSelectsThePrintFormat() {
        // A generic call names its monomorphized function, so the print-format
        // heuristic must read that name's return type. Otherwise Int64 prints
        // through %d and Str through %d, which is a miscompile, not a fallback.
        val output = emit(
            """
            id<T>: (value: T) T {
                value
            }

            main: () Void {
                trace(id<Int32>(7))
                trace(id<Int64>(7))
                trace(id<Str>("ada"))
                trace(id<Float64>(1.5))
                trace(id<Bool>(true))
            }
            """
        )
        assertTrue(output.contains("Str id_Str(Str value)"), output)
        assertTrue(output.contains("print(\"%d\\n\", id_Int32(7));"), output)
        assertTrue(output.contains("print(\"%lld\\n\", (long long)(id_Int64(7)));"), output)
        assertTrue(output.contains("print(\"%s\\n\", id_Str(\"ada\"));"), output)
        assertTrue(output.contains("print(\"%g\\n\", id_Float64(1.5));"), output)
        assertTrue(output.contains("print(\"%d\\n\", id_Bool(true));"), output)
    }

    @Test
    fun genericCallsUseTheirSpecializedReturnTypeInInterpolation() {
        // Interpolation picks its kira_str_from helper from the same return
        // type. A generic method's template return type and a generic free
        // function's own must both resolve to the instantiation's type.
        val output = emit(
            """
            pub Box<T>: Any {
                pub value: T
                pub get: () T { value }
            }

            id<T>: (value: T) T {
                value
            }

            main: () Void {
                b: Box<Int32> { Box<Int32> { 4 } }
                println("${'$'}{b.get()} ${'$'}{id<Int32>(7)} ${'$'}{id<Int64>(8)} ${'$'}{id<Str>("ada")}")
            }
            """
        )
        assertTrue(output.contains("kira_str_fromInt((Int64)(Box_Int32_get(b)))"), output)
        assertTrue(output.contains("kira_str_fromInt((Int64)(id_Int32(7)))"), output)
        assertTrue(output.contains("kira_str_fromInt((Int64)(id_Int64(8)))"), output)
        assertTrue(output.contains("id_Str(\"ada\")"), output)
    }
}
