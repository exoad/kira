package net.exoad.kira.compiler.backend.codegen.py

import net.exoad.kira.compiler.analysis.types.ClassSymbol
import net.exoad.kira.compiler.analysis.types.FieldSymbol
import net.exoad.kira.compiler.analysis.types.FnSymbol
import net.exoad.kira.compiler.analysis.types.Prim
import net.exoad.kira.compiler.analysis.types.Symbol
import net.exoad.kira.compiler.frontend.parser.ast.elements.BinaryOp
import java.util.Collections
import java.util.IdentityHashMap

/**
 * State shared by the four py emitter files: the frame of the body being written, the
 * per-function type tables, and the literals and helper-name tables the statements and
 * expressions both use.
 */

/** A body being written: its class (`self`), its function, the locals live in each block. */
internal class Frame(val cls: ClassSymbol?, val fn: FnSymbol?, val lambda: Boolean = false) {
    val scopes = ArrayDeque<MutableSet<String>>().apply { addLast(HashSet()) }
    var temps = 0
    fun fresh(): String = "_k_t${temps++}"

    /** A lambda's captures (D74): immutable copies the closure owns, never written. */
    val captured: MutableSet<Symbol> = Collections.newSetFromMap(IdentityHashMap())

    /** A struct field a lambda captured as a copy of its own, by the name it has in the closure. */
    val fieldNames = IdentityHashMap<FieldSymbol, String>()

    /** The lines that run before the statement being written: each `with` in it. Null outside a statement. */
    var pre: MutableList<String>? = null

    /** The held test-block subjects (lambda parameters) around the expression: a def before the statement takes them. */
    val held = mutableListOf<String>()
}

/** Python text and its precedence ([PyPrec]). */
internal data class Py(val text: String, val prec: Int)

/**
 * Where a List or Map value goes: into a variable or field, into a global without `mut`
 * (which nothing can write), out of a return, or to a parameter.
 */
internal enum class Use { STORE, CONSTANT, RETURN, ARG }

/** What `raises =` may not list (D69), and why. */
internal val UNLISTABLE = mapOf(
    "BaseException" to "it would catch Kira's own throw and panic",
    "Exception" to "it would catch Kira's own throw and panic",
    "RuntimeError" to "it would catch Kira's panic",
    "KeyboardInterrupt" to "no Exception, it always passes through",
    "SystemExit" to "no Exception, it always passes through",
    "GeneratorExit" to "no Exception, it always passes through",
)

/** The methods that lend a view of their receiver, a MutView of a mutable List or Arr. */
internal val LENDERS = setOf("from", "slice", "view")


internal val SHALLOW = setOf("toArr", "clone", "toList", "valuesArr")

internal val BORROWERS = setOf("get", "unwrap", "unwrapOr", "unwrapErr", "peek")

internal val COMPARISONS = mapOf(
    BinaryOp.EQUALS to "==",
    BinaryOp.NOT_EQUAL to "!=",
    BinaryOp.LESS_THAN to "<",
    BinaryOp.LESS_THAN_OR_EQUAL to "<=",
    BinaryOp.GREATER_THAN to ">",
    BinaryOp.GREATER_THAN_OR_EQUAL to ">=",
)

/** The result of `+`, `-`, `*` and unary `-` in each integer type. */
internal val INT_HELPERS = mapOf(
    Prim.INT8 to "_k_i8", Prim.INT16 to "_k_i16", Prim.INT32 to "_k_i32", Prim.INT64 to "_k_i64",
    Prim.UINT8 to "_k_u8", Prim.UINT16 to "_k_u16", Prim.UINT32 to "_k_u32", Prim.UINT64 to "_k_u64", Prim.SIZE to "_k_u64",
)

/** `as` into each integer type: a wrap, Int32 and Int64 included. */
internal val AS_HELPERS = INT_HELPERS + mapOf(Prim.INT32 to "_k_as_i32", Prim.INT64 to "_k_as_i64")

/** The bitwise operators and the shifts: integers only. */
internal val BITS = setOf(BinaryOp.CONJUNCTIVE_AND, BinaryOp.CONJUNCTIVE_OR, BinaryOp.XOR, BinaryOp.SHL, BinaryOp.SHR, BinaryOp.USHR)

/** A width's bits, which `>>>` keeps of a signed value. */
internal val MASKS = mapOf(8 to "0xFF", 16 to "0xFFFF", 32 to "0xFFFFFFFF", 64 to "0xFFFFFFFFFFFFFFFF")

/** A Float64 as a Python literal that reads back to the same double (Java's shortest repr). */
internal fun floatText(v: Double): String {
    val s = java.lang.Double.toString(v)
    return if (s.contains('.') || s.contains('E') || s.contains('e')) s else "$s.0"
}

/** [s] as a Python string literal. */
internal fun pyString(s: String): String {
    val sb = StringBuilder("\"")
    s.forEach { c ->
        when {
            c == '\\' -> sb.append("\\\\")
            c == '"' -> sb.append("\\\"")
            c == '\n' -> sb.append("\\n")
            c == '\r' -> sb.append("\\r")
            c == '\t' -> sb.append("\\t")
            c.code < 0x20 || c.code == 0x7F -> sb.append(String.format("\\x%02x", c.code))
            else -> sb.append(c)
        }
    }
    return sb.append('"').toString()
}
