package net.exoad.kira.compiler.backend.codegen.py

import net.exoad.kira.compiler.analysis.types.Builtins
import net.exoad.kira.compiler.frontend.parser.ast.AstTree
import net.exoad.kira.compiler.analysis.types.ClassKind
import net.exoad.kira.compiler.analysis.types.ClassSymbol
import net.exoad.kira.compiler.analysis.types.ConstValue
import net.exoad.kira.compiler.analysis.types.FieldSymbol
import net.exoad.kira.compiler.analysis.types.FnSymbol
import net.exoad.kira.compiler.analysis.types.GlobalSymbol
import net.exoad.kira.compiler.analysis.types.KType
import net.exoad.kira.compiler.analysis.types.LocalSymbol
import net.exoad.kira.compiler.analysis.types.ModuleSymbol
import net.exoad.kira.compiler.analysis.types.Prim
import net.exoad.kira.compiler.analysis.types.Symbol
import net.exoad.kira.compiler.analysis.types.TraitSymbol
import net.exoad.kira.compiler.analysis.types.TypedProgram
import net.exoad.kira.compiler.analysis.types.AliasSymbol
import net.exoad.kira.compiler.analysis.types.constArgs
import net.exoad.kira.compiler.analysis.types.display
import net.exoad.kira.compiler.analysis.types.prim
import net.exoad.kira.compiler.analysis.types.typeArgs
import net.exoad.kira.compiler.backend.codegen.cpp.CppBindingTable
import net.exoad.kira.compiler.backend.codegen.cpp.CppDiagnostic
import net.exoad.kira.compiler.backend.codegen.cpp.CppUsage
import net.exoad.kira.compiler.frontend.parser.ast.ASTNode
import net.exoad.kira.compiler.frontend.parser.ast.elements.BinaryOp
import net.exoad.kira.compiler.frontend.parser.ast.elements.Identifier
import net.exoad.kira.compiler.frontend.parser.ast.expressions.AssignmentExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.CompoundAssignmentExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.FunctionCallExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.IntrinsicExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.PlaceAssignmentExpr
import java.nio.file.Path
import java.util.Collections
import java.util.IdentityHashMap

/**
 * One Kira module as one Python module (3.10 and later), from the typed model; what it does not
 * lower is refused as `py.unsupported`. Kira's values are copied wherever Python would share them
 * ([asValue]), and Kira's arithmetic and checks are the runtime's `_k_` helpers.
 */
class PyModuleEmitter(
    internal val program: TypedProgram,
    internal val module: ModuleSymbol,
    internal val bindings: PyBindingTable,
    internal val runtime: PyRuntime,
    internal val imports: PyImports? = null,
    internal val shared: Shared = Shared(),
    internal val usage: CppUsage = CppUsage.NONE,
) {
    /** One generated module's state, shared with the emitters of the stdlib functions it carries. */
    class Shared {
        val diagnostics = mutableListOf<CppDiagnostic>()
        val helpers = LinkedHashSet<String>()
        val reported: MutableSet<ASTNode> = Collections.newSetFromMap(IdentityHashMap())
        val bundled = LinkedHashSet<FnSymbol>()
        val pending = ArrayDeque<FnSymbol>()

        /** Each lambda's module-level def (D74), `_k_lam<i>` the i-th. */
        val lambdas = mutableListOf<List<String>>()
    }

    internal val model = program.model
    val diagnostics: MutableList<CppDiagnostic> get() = shared.diagnostics
    internal val helpers: MutableSet<String> get() = shared.helpers
    internal val reported: MutableSet<ASTNode> get() = shared.reported

    /** The Python names of the module's own top-level declarations: a local may not take one. */
    internal val topNames = HashSet<String>()

    internal val used = LinkedHashMap<ModuleSymbol, String>()

    /** Loop variables, each bound to an element of what its loop walks, not a value of its own. */
    internal val elementBound: MutableSet<LocalSymbol> = Collections.newSetFromMap(IdentityHashMap())

    /** The call being written as a whole statement. */
    internal var statementCall: FunctionCallExpr? = null

    /** A test block's temporary (stage 3b) that reads as its subject, a name or a field, while its checks are written. */
    internal val testSubjects: IdentityHashMap<LocalSymbol, Py> = IdentityHashMap()

    /** The functions the sidecar must define, with their arities, checked at import (D67). */
    internal val sidecarNames = mutableListOf<Pair<String, Int>>()

    /** The module's `raises =` lists (D69), each resolved once, at import, and named for its wrapper in a panic. */
    internal val raised = mutableListOf<Pair<String, List<String>>>()

    internal val sidecarStem: String get() = Path.of(module.source.file).fileName.toString().removeSuffix(".kira") + "_ext"

    /** The module's text, [header] lines first, or null when anything was refused. */
    fun emit(header: List<String>): String? {
        module.uses.forEach { use ->
            val target = program.module(use.moduleUri) ?: return@forEach
            if (!target.isStdlib && target !== module) {
                alias(target, use)
            }
        }
        if (module.operators.isNotEmpty()) {
            refuse(module.operators.first().decl ?: module.source.ast, "an operator overload")
        }
        module.declarations.forEach { sym ->
            when (sym) {
                is FnSymbol, is ClassSymbol, is GlobalSymbol -> topNames.add(pyName(sym))
                else -> {}
            }
        }
        module.statements.forEach { st ->
            val e = st.expr
            if (!(e is IntrinsicExpr && e.intrinsicKey.name == "_static_assert")) {
                refuse(st, "a statement at module level")
            }
        }
        val constants = mutableListOf<String>()
        val definitions = mutableListOf<List<String>>()
        val globals = LinkedHashMap<GlobalSymbol, String>()
        var main: FnSymbol? = null
        module.declarations.forEach { sym ->
            when (sym) {
                is GlobalSymbol -> global(sym)?.let { (folded, line) -> if (folded) constants += line else globals[sym] = line }
                is FnSymbol -> {
                    definitions += function(sym, null)
                    if (sym.name == "main") {
                        main = sym
                    }
                }
                is ClassSymbol -> classDecl(sym).takeIf { it.isNotEmpty() }?.let { definitions.add(it) }
                is AliasSymbol -> {}
                is TraitSymbol -> refuse(sym.decl ?: module.source.ast, "the trait ${sym.name}")
                else -> refuse(sym.decl ?: module.source.ast, "the declaration ${sym.name}")
            }
        }
        val entry = main?.let { mainCall(it) }
        val stdlib = mutableListOf<List<String>>()
        while (shared.pending.isNotEmpty()) {
            val fn = shared.pending.removeFirst()
            stdlib += PyModuleEmitter(program, fn.module, bindings, runtime, null, shared).function(fn, null, magicReceiver = fn.owner != null)
        }
        val sidecar = if (sidecarNames.isNotEmpty() || raised.isNotEmpty()) sidecarPath() else null
        // The constants come before the loads: in a use cycle the other module reads them while this one is half loaded.
        // A module registers itself under its real path first (D85), so a use of it from anywhere finds this one.
        val loads = mutableListOf(call("_k_self").text)
        if (sidecar != null) {
            loads += "_k_x = ${call("_k_extern", "__file__", pyString(sidecar), pyTuple(sidecarNames.map { (n, k) -> pyTuple(listOf(pyString(n), "$k")) })).text}"
        }
        raised.forEachIndexed { i, (where, names) ->
            loads += "_k_r$i = ${call("_k_raises", "_k_x", pyString(where), pyTuple(names.map { pyString(it) })).text}"
        }
        used.forEach { (m, name) -> loads += "$name = ${call("_k_use", "__file__", pyString(imports?.path(m) ?: "")).text}" }
        if (diagnostics.any { it.isError }) {
            return null
        }
        val out = StringBuilder()
        header.forEach { out.append(it).append('\n') }
        val sections = mutableListOf<String>()
        runtime.select(helpers).takeIf { it.isNotEmpty() }?.let { sections += it }
        if (constants.isNotEmpty()) {
            sections += constants.joinToString("\n")
        }
        if (loads.isNotEmpty()) {
            sections += loads.joinToString("\n")
        }
        stdlib.forEach { sections += it.joinToString("\n") }
        definitions.forEach { sections += it.joinToString("\n") }
        shared.lambdas.forEach { sections += it.joinToString("\n") }
        if (globals.isNotEmpty()) {
            sections += initOrder(globals.keys.toList()).joinToString("\n") { globals.getValue(it) }
        }
        entry?.let { sections += it }
        sections.forEach { out.append("\n\n").append(it).append('\n') }
        return out.toString()
    }

    internal fun alias(target: ModuleSymbol, at: ASTNode): String? {
        used[target]?.let { return it }
        if (imports?.path(target) == null) {
            return refuseText(at, "a use of '${target.uri}', whose generated file has no path relative to this one's")
        }
        val base = "_k_m_" + sanitized(target.uri)
        var name = base
        var n = 2
        while (name in used.values) {
            name = "${base}_${n++}"
        }
        used[target] = name
        return name
    }

    /** A top-level function, class or global as Python names it here; a Kira-written stdlib function is queued to be carried. */
    internal fun ref(sym: Symbol, at: ASTNode): String? = when {
        sym.module.isStdlib -> if (sym is FnSymbol && sym.foreign == null && sym.body != null && sym.owner == null) {
            if (shared.bundled.add(sym)) {
                shared.pending.addLast(sym)
            }
            pyName(sym)
        } else {
            refuseText(at, "the stdlib's '${sym.name}'")
        }
        sym.module === module -> pyName(sym)
        else -> alias(sym.module, at)?.let { "$it.${pyName(sym)}" }
    }

    internal fun folded(g: GlobalSymbol): String? = g.constValue?.let { constText(it) }

    // ---- names and literals ------------------------------------------------------------------

    internal fun pyTuple(items: List<String>): String = "(${items.joinToString(", ")}${if (items.size == 1) "," else ""})"

    /** [op] as Kira spells it (`<<`, `&`, `%`). */
    internal fun spelled(op: BinaryOp): String = op.symbol.joinToString("") { it.rep.toString() }

    internal fun magicName(t: KType?): String? = CppBindingTable.magicName(t)

    internal fun isMaybe(t: KType): Boolean = magicName(t) == "Maybe"

    /** A List, or an Arr (growable or fixed), which is one too: a Python list, a bytearray of UInt8. */
    internal fun isList(t: KType): Boolean = magicName(t).let { it == "List" || it == "Arr" }

    /** A List or Arr of UInt8: a bytearray. */
    internal fun isBytes(t: KType): Boolean = isList(t) && (t as? KType.Nominal)?.typeArgs()?.firstOrNull() == KType.UINT8

    internal fun isMap(t: KType?): Boolean = magicName(t) == "Map"

    internal fun isJson(t: KType?): Boolean = magicName(t) == "Json" && ((t as KType.Nominal).sym.module.uri == "kira:json")

    internal fun isSet(t: KType?): Boolean = magicName(t) == "Set"

    internal fun isStack(t: KType?): Boolean = magicName(t) == "Stack"

    internal fun isQueue(t: KType?): Boolean = magicName(t).let { it == "Queue" || it == "Deque" }

    /** A value (D44) Python shares: copied where a second name could see a write. */
    internal fun isValue(t: KType): Boolean = isList(t) || isMap(t) || isSet(t) || isStack(t) || isQueue(t)

    /** A View or MutView: what it was lent from (a list, a bytearray), a memoryview of bytes, or a copied slice. */
    internal fun isView(t: KType): Boolean = magicName(t).let { it == "View" || it == "MutView" }

    internal fun isUserClass(owner: Any?): Boolean =
        owner is ClassSymbol && (owner.kind == ClassKind.CLASS || owner.kind == ClassKind.STRUCT) && !owner.module.isStdlib && owner.typeParams.isEmpty()

    internal fun isStruct(t: KType?): Boolean = ((t as? KType.Nominal)?.sym as? ClassSymbol)?.let { it.kind == ClassKind.STRUCT && hasFields(it) } == true

    /** A user class's value is one shared object, so a `mut` one goes as itself while nothing assigns it another. */
    internal fun isClassRef(t: KType?): Boolean = ((t as? KType.Nominal)?.sym as? ClassSymbol)?.let { it.kind == ClassKind.CLASS && isUserClass(it) } == true

    /** What Python writes in place, so a `mut` parameter or a Mutex can hold it. */
    internal fun byReference(t: KType): Boolean = isValue(t) || isStruct(t) || isClassRef(t)

    /** Whether [body] assigns [sym] itself, not one of its fields. */
    internal fun rebinds(body: List<ASTNode>, sym: Symbol): Boolean {
        var found = false
        body.forEach { s ->
            AstTree.walk(s) { n ->
                val target = when (n) {
                    is AssignmentExpr -> n.target
                    is CompoundAssignmentExpr -> n.left
                    is PlaceAssignmentExpr -> n.target
                    else -> null
                }
                if (target is Identifier && model.symbolOf(target) === sym) {
                    found = true
                }
            }
        }
        return found
    }

    /** A stdlib magic class as the runtime's `_k_<Name>` (D80), whether or not C++ has a header for it (E1); null where the runtime has none. */
    internal fun runtimeClass(s: ClassSymbol): String? =
        "_k_${s.name}".takeIf { s.kind == ClassKind.MAGIC && s.module.isStdlib && it in runtime.names }

    /** A stdlib struct the runtime defines as `_k_<Name>` (D84): built with every field, copied and compared as a user struct, never crossing to a sidecar. */
    internal fun isRuntimeStruct(owner: Any?): Boolean =
        owner is ClassSymbol && owner.kind == ClassKind.STRUCT && owner.module.isStdlib && "_k_${owner.name}" in runtime.names

    /** A class whose fields are its Python object's attributes. */
    internal fun hasFields(owner: Any?): Boolean = isUserClass(owner) || isRuntimeStruct(owner)

    /** The Python class of a struct: the runtime's for a stdlib one, else the module's own or another's. */
    internal fun structClass(s: ClassSymbol, at: ASTNode): String? = if (isRuntimeStruct(s)) helper("_k_${s.name}") else ref(s, at)

    /** Whether a value of [t] holds an opaque handle, whose == is the sidecar's own on py and the pointer's on C++ (D70). */
    internal fun holdsHandle(t: KType, seen: MutableSet<ClassSymbol> = HashSet()): Boolean {
        val s = ((t as? KType.Nominal)?.sym as? ClassSymbol)
        return isOpaque(t) || (isStruct(t) && seen.add(s!!) && s.fields.any { holdsHandle(it.type, seen) }) ||
            (t as? KType.Nominal)?.takeIf { isValue(it) || isMaybe(it) || isTuple(it) }?.typeArgs()?.any { holdsHandle(it, seen) } == true
    }

    /** A handle of an @_opaque class (D70): the Python object a sidecar made, never copied. */
    internal fun isOpaque(t: KType?): Boolean = ((t as? KType.Nominal)?.sym as? ClassSymbol)?.let {
        it.kind == ClassKind.OPAQUE && it.foreign == null && !it.module.isStdlib && it.typeParams.isEmpty()
    } == true

    /**
     * Whether a value of [t] is copied where a second name could see a write, or a Maybe of one. Stage 4 shares
     * every Mutable value; of the rest, an Arr changes in place, and a stdlib struct holding a container (a user's
     * is Mutable once it holds one) holds it by value on C++, so those two are still copied.
     */
    internal fun holdsValue(t: KType?): Boolean =
        t != null && (magicName(t) == "Arr" || holdsContainer(t, HashSet())) ||
            t != null && isMaybe(t) && holdsValue((t as KType.Nominal).typeArgs().firstOrNull())

    /** A struct with a container among its fields, at any depth of structs and Maybes. */
    internal fun holdsContainer(t: KType, seen: MutableSet<ClassSymbol>): Boolean {
        val c = (t as? KType.Nominal)?.sym as? ClassSymbol ?: return false
        if (!isStruct(t) || !seen.add(c)) return false
        return c.fields.any { f ->
            val ft = f.type
            isValue(ft) || holdsContainer(ft, seen) || (isMaybe(ft) && (ft as KType.Nominal).typeArgs().firstOrNull()?.let { isValue(it) || holdsContainer(it, seen) } == true)
        }
    }

    internal fun elementOf(t: KType): KType? = (t as? KType.Nominal)?.typeArgs()?.let { if (isMap(t)) it.getOrNull(1) else it.firstOrNull() }

    /** Why the py target cannot hold a value of [t], or null when it can. */
    internal fun unsupportedType(t: KType): String? = when (t) {
        is KType.Scalar -> when (t.prim) {
            Prim.FLOAT32 -> "Float32 (Float64 is Python's float)"
            else -> null
        }
        KType.Str, KType.Void, KType.NullT, KType.Never -> null
        is KType.Nominal -> when (val s = t.sym) {
            is ClassSymbol -> when {
                s.kind == ClassKind.MAGIC && s.name in setOf("Maybe", "List", "Arr", "View", "MutView") -> {
                    val inner = t.typeArgs().singleOrNull()
                    when {
                        inner == null -> "${article(s.name)} without its element type"
                        s.name == "Maybe" && isJson(inner) -> "${article(t.display())} (none and JSON null are both None on the py target)"
                        isView(inner) || (isMaybe(t) && isMaybe(inner)) -> article(t.display())
                        // Text is a Str, never a view of Chars; a Str's view would index as a str.
                        isView(t) && inner == KType.CHAR -> "${article(t.display())} (text is a Str on the py target)"
                        // A view of other elements is a copied slice, which a write would not reach.
                        s.name == "MutView" && inner != KType.UINT8 -> "${article(t.display())} (a MutView<UInt8> is the one that writes through)"
                        else -> unsupportedType(inner)
                    }
                }
                s.kind == ClassKind.MAGIC && s.name == "Map" -> mapRefusal(t)
                isJson(t) -> null
                s.kind == ClassKind.MAGIC && (isSet(t) || isStack(t) || isQueue(t)) -> {
                    val e = t.typeArgs().singleOrNull()
                    when {
                        e == null -> "${article(s.name)} without its element type"
                        isSet(t) -> keyRefusal(e, t)
                        isView(e) -> article(t.display())
                        else -> unsupportedType(e)
                    }
                }
                s.kind == ClassKind.MAGIC && s.name == "Result" -> resultRefusal(t)
                isRef(t) -> when (val a = t.typeArgs().singleOrNull()) {
                    null -> "a Ref without its type"
                    else -> unsupportedType(a) ?: if (isView(a)) article(t.display()) else null
                }
                syncClass(t) != null -> syncRefusal(t)
                s.kind == ClassKind.MAGIC && isTuple(t) -> t.typeArgs().firstNotNullOfOrNull { a ->
                    unsupportedType(a) ?: if (isView(a)) "${article(t.display())} (a view lives only as long as the call it is lent to)" else null
                }
                runtimeClass(s) != null -> t.typeArgs().firstNotNullOfOrNull { unsupportedType(it) }
                s.kind == ClassKind.MAGIC -> "the type ${s.name}"
                // A generic runtime struct (Range<T>) holds its type arguments: Python erases them.
                isRuntimeStruct(s) && s.typeParams.isNotEmpty() -> t.typeArgs().firstNotNullOfOrNull { unsupportedType(it) }
                isRuntimeStruct(s) -> s.fields.firstNotNullOfOrNull { unsupportedType(it.type) }
                isUserClass(s) || isOpaque(t) -> null
                else -> "the ${if (s.typeParams.isNotEmpty()) "generic " else ""}${s.kind.name.lowercase()} ${s.name}"
            }
            is TraitSymbol -> "the trait ${s.name}"
            else -> "the type ${t.display()}"
        }
        is KType.Fn -> t.params.firstNotNullOfOrNull { p ->
            unsupportedType(p.type) ?: if (p.byRef && !byReference(p.type)) {
                "an Fx taking a mut ${p.type.display()} (only a List, a Map, a struct or a class is passed by reference)"
            } else {
                null
            }
        } ?: unsupportedType(t.ret)
        is KType.Param -> "a type parameter"
        KType.Error -> "an untyped value"
    }

    /** A NaN key is a new entry at each put in kira::Map; a Map of Maybes is refused where its get, a Maybe of a Maybe, is read. */
    internal fun mapRefusal(t: KType.Nominal): String? {
        val (k, v) = t.typeArgs().takeIf { it.size == 2 } ?: return "a Map without its key and value types"
        return keyRefusal(k, t) ?: when {
            isView(v) -> "${article(t.display())} (a Map's value is no view)"
            isJson(v) -> "${article(t.display())} (get's None could not tell a missing key from JSON null)"
            else -> unsupportedType(v)
        }
    }

    internal fun keyRefusal(k: KType, t: KType): String? {
        val kp = k.prim
        val keyed = k == KType.Str || (kp != null && (kp.isInteger || kp == Prim.BOOL || kp == Prim.CHAR))
        return when {
            kp == Prim.FLOAT64 || kp == Prim.FLOAT32 -> "${article(t.display())} (a float key: a NaN key differs between kira::Map and a dict)"
            unsupportedType(k) != null -> unsupportedType(k)
            !keyed -> "${article(t.display())} (a Map's key is a Str, an integer, a Bool or a Char)"
            else -> null
        }
    }

    /** A Result, as a Tuple, is immutable: what goes in is a copy and what comes out is copied where it is kept. */
    internal fun resultRefusal(t: KType.Nominal): String? {
        val args = t.typeArgs().takeIf { it.size == 2 } ?: return "a Result without its value and error types"
        return args.firstNotNullOfOrNull { a ->
            unsupportedType(a) ?: if (isView(a)) "${article(t.display())} (a view lives only as long as the call it is lent to)" else null
        }
    }

    internal fun isTuple(t: KType?): Boolean = magicName(t)?.let { Builtins.tupleArity(it) != null } == true

    /** Thread, Mutex, Atomic or BlockingQueue of kira:sync (D77), each one runtime object shared by reference. */
    internal fun syncClass(t: KType?): String? = magicName(t)?.takeIf { (t as KType.Nominal).sym.module.uri == "kira:sync" }

    internal fun syncRefusal(t: KType.Nominal): String? {
        val a = t.typeArgs().firstOrNull()
        return when (syncClass(t)) {
            "Thread" -> null
            "Mutex" -> when {
                a == null -> "a Mutex without its type"
                unsupportedType(a) != null -> unsupportedType(a)
                // Python cannot hand the body an Int32 by reference: the value is one Python writes in place.
                !byReference(a) -> "${article(t.display())} (a Mutex on py holds a List, a Map, a struct or a class)"
                else -> null
            }
            "Atomic" -> if (a?.prim?.let { it == Prim.BOOL || it == Prim.FLOAT64 || it.isInteger } == true) null else "${article(t.display())} (an Atomic holds a Bool, an integer or a Float64)"
            "BlockingQueue" -> when {
                a == null -> "a BlockingQueue without its type"
                isView(a) -> article(t.display())
                else -> unsupportedType(a)
            }
            else -> "the type ${t.sym.name}"
        }
    }

    /** A Ref<T> (D74): one `_k_Ref` cell, shared by every copy of the reference. */
    internal fun isRef(t: KType?): Boolean = magicName(t) == "Ref" && (t as KType.Nominal).sym.module.isStdlib

    internal fun isRefCell(owner: Any?): Boolean = owner is ClassSymbol && owner.kind == ClassKind.MAGIC && owner.name == "Ref" && owner.module.isStdlib

    internal fun article(word: String): String = if (word.first() in "AEIOaeio") "an $word" else "a $word"

    internal fun checkType(t: KType, at: ASTNode, what: String) {
        unsupportedType(t)?.let { refuse(at, "$what: $it") }
    }

    internal fun checkName(name: String, at: ASTNode) {
        PyNames.refusal(name)?.let { refuse(at, "the name $it") }
    }

    /** A local or parameter takes any Kira name but the py target's private ones; [local] renames the rest. */
    internal fun checkLocal(name: String, at: ASTNode) {
        PyNames.privateRefusal(name)?.let { refuse(at, "the name $it") }
    }

    /** A function's parameter may be named at a call in another module, so it takes no module declaration's name. */
    internal fun checkParam(name: String, at: ASTNode) {
        checkLocal(name, at)
        if (name in topNames) {
            refuse(at, "a parameter named like the module's own '$name'")
        }
    }

    /** A parameter's Python name, the same in every module: one Python reserves is `k_<name>`. */
    internal fun pyParam(name: String): String = if (name in PyNames.KEYWORDS || name in PyNames.RESERVED) "k_$name" else name

    /** A local's Python name: a module declaration's, which it would hide from the whole function, is `k_<name>` too. */
    internal fun local(name: String): String = if (name in topNames) "k_$name" else pyParam(name)

    /** A Kira-written stdlib function is `_k_kira_math_clamp`: every module that calls one carries its own copy. */
    internal fun pyName(sym: Symbol): String {
        if (sym.module.isStdlib && (sym is FnSymbol && sym.owner == null || sym is GlobalSymbol)) {
            return "_k_${sanitized(sym.module.uri)}_${sym.name}"
        }
        val pub = when (sym) {
            is FnSymbol -> sym.isPub
            is ClassSymbol -> sym.isPub
            is GlobalSymbol -> sym.isPub
            is FieldSymbol -> sym.isPub
            else -> true
        }
        return if (pub) sym.name else "_${sym.name}"
    }

    internal fun sanitized(text: String): String =
        text.map { if (it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9') it else '_' }.joinToString("")

    /**
     * A value of [t] before anything assigns one (D38): 0, 0.0, False, "", None, [], bytearray(),
     * {}; an `Arr<T, N>` holds N zeros (`[0] * N`, `bytearray(N)`).
     */
    internal fun zeroValue(t: KType, at: ASTNode): String {
        val prim = t.prim
        val n = (t as? KType.Nominal)?.takeIf { isList(it) }?.constArgs()?.firstOrNull()
        return when {
            prim == Prim.BOOL -> "False"
            prim == Prim.FLOAT64 -> "0.0"
            prim?.isInteger == true || prim == Prim.CHAR -> "0"
            t == KType.Str -> "\"\""
            isMaybe(t) -> "None"
            magicName(t) == "Result" -> "(False, ${zeroValue((t as KType.Nominal).typeArgs()[1], at)})"
            isTuple(t) -> (t as KType.Nominal).typeArgs().map { zeroValue(it, at) }.let { "(${it.joinToString(", ")}${if (it.size == 1) "," else ""})" }
            isBytes(t) -> if (n == null) "bytearray()" else "bytearray($n)"
            isList(t) && n == null -> "[]"
            isList(t) && holdsValue(elementOf(t)) -> "[${zeroValue(elementOf(t)!!, at)} for _k_i in range($n)]"
            isList(t) -> "[${zeroValue(elementOf(t)!!, at)}] * $n"
            isMap(t) || isSet(t) -> "{}"
            isStack(t) -> "[]"
            isQueue(t) -> "${helper("_k_collections")}.deque()"
            isStruct(t) -> ((t as KType.Nominal).sym as ClassSymbol).let { s ->
                if (isRuntimeStruct(s)) {
                    "${helper("_k_${s.name}")}(${s.fields.joinToString(", ") { declaredDefault(it, at) }})"
                } else {
                    "${ref(s, at) ?: "None"}(${s.fields.filter { isPositional(it) }.joinToString(", ") { zeroValue(it.type, at) }})"
                }
            }
            else -> refuseText(at, "${article(t.display())} without a value") ?: "None"
        }
    }

    /** A folded constant as a Python literal, or null for one Python has no literal for. */
    internal fun constText(c: ConstValue): String? = when (c) {
        is ConstValue.IntConst -> c.value.toString()
        is ConstValue.FloatConst -> if (c.prim == Prim.FLOAT64 && c.value.isFinite()) floatText(c.value) else null
        is ConstValue.BoolConst -> if (c.value) "True" else "False"
        is ConstValue.StrConst -> pyString(c.value)
        is ConstValue.CharConst -> c.value.toString()
        is ConstValue.NullConst -> "None"
        else -> null
    }

    // ---- diagnostics -------------------------------------------------------------------------

    internal fun refuse(at: ASTNode, construct: String) {
        report(at, "$construct is not supported on the py target yet")
    }

    /** A manifest's `py: { unsupported }` (D83): a decision, refused with its reason. */
    internal fun refusedFor(at: ASTNode, construct: String, why: String): Py {
        report(at, "$construct is not supported on the py target: $why")
        return Py("None", PyPrec.ATOM)
    }

    internal fun report(at: ASTNode, message: String) {
        if (!reported.add(at)) {
            return
        }
        val where = program.locate(at)
        diagnostics += CppDiagnostic(UNSUPPORTED_CODE, message, file = where?.first?.file ?: module.source.file, position = where?.second)
    }

    internal fun refusePy(at: ASTNode, construct: String): Py {
        refuse(at, construct)
        return Py("None", PyPrec.ATOM)
    }

    internal fun refuseText(at: ASTNode, construct: String): String? {
        refuse(at, construct)
        return null
    }

    companion object {
        const val UNSUPPORTED_CODE = "py.unsupported"

        /** A missing sidecar that a module's externs or `raises =` need (D67). */
        const val EXTERN_CODE = "py.extern"

    }
}
