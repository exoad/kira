package net.exoad.kira.compiler.backend.codegen.py

import net.exoad.kira.compiler.frontend.parser.ast.AstTree
import net.exoad.kira.compiler.analysis.types.ClassKind
import net.exoad.kira.compiler.analysis.types.ClassSymbol
import net.exoad.kira.compiler.analysis.types.FieldSymbol
import net.exoad.kira.compiler.analysis.types.FnSymbol
import net.exoad.kira.compiler.analysis.types.Foreign
import net.exoad.kira.compiler.analysis.types.GlobalSymbol
import net.exoad.kira.compiler.analysis.types.KType
import net.exoad.kira.compiler.analysis.types.ParamSymbol
import net.exoad.kira.compiler.analysis.types.Prim
import net.exoad.kira.compiler.analysis.types.display
import net.exoad.kira.compiler.analysis.types.prim
import net.exoad.kira.compiler.analysis.types.typeArgs
import net.exoad.kira.compiler.backend.codegen.cpp.CppDiagnostic
import net.exoad.kira.compiler.frontend.parser.ast.ASTNode
import net.exoad.kira.compiler.frontend.parser.ast.elements.Identifier
import net.exoad.kira.compiler.frontend.parser.ast.expressions.AssignmentExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.CompoundAssignmentExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.FunctionCallExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.ObjectInitExpr
import net.exoad.kira.compiler.frontend.parser.ast.expressions.PlaceAssignmentExpr
import net.exoad.kira.compiler.frontend.parser.ast.statements.Statement
import net.exoad.kira.core.intrinsics.ExternIntrinsic
import java.math.BigInteger
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.IdentityHashMap

/**
 * The declaration half of the py target: globals, functions, classes, opaque externs and the
 * sidecar (D67-D70), as extension functions on [PyModuleEmitter]. The orchestrator in
 * PyModuleEmitter.kt walks the typed program and calls into this file.
 */

/**
 * [globals] (those not folded into a literal) in an order where each starts after every
 * global its initializer reads, as C++ initializes a constant before its use: Python runs a
 * module's lines in order, so `A = B` before `B = [7, 8]` would name B unbound. Source order
 * otherwise, and for any cycle.
 */
internal fun PyModuleEmitter.initOrder(globals: List<GlobalSymbol>): List<GlobalSymbol> {
    val pending = globals.toSet()
    val out = LinkedHashSet<GlobalSymbol>()
    val visiting = HashSet<GlobalSymbol>()
    fun visit(g: GlobalSymbol) {
        if (g in out || !visiting.add(g)) {
            return
        }
        val reads = LinkedHashSet<GlobalSymbol>()
        g.init?.let { globalsRead(it, Collections.newSetFromMap(IdentityHashMap()), reads) }
        reads.filter { it in pending && it !== g }.forEach { visit(it) }
        out.add(g)
    }
    globals.forEach { visit(it) }
    return out.toList()
}

/** The module's globals [root] reads: named in it, or in a function it calls or a class it builds, transitively. */
internal fun PyModuleEmitter.globalsRead(root: ASTNode, seen: MutableSet<Any>, out: MutableSet<GlobalSymbol>) {
    AstTree.walk(root) { n ->
        when (n) {
            is Identifier -> (model.symbolOf(n) as? GlobalSymbol)?.takeIf { it.module === module }?.let { out.add(it) }
            is FunctionCallExpr -> model.call(n)?.fn?.takeIf { it.module === module && seen.add(it) }?.body?.forEach { globalsRead(it, seen, out) }
            is ObjectInitExpr -> model.init(n)?.cls?.takeIf { it.module === module && seen.add(it) }?.let { c ->
                c.fields.forEach { fd -> fd.default?.let { globalsRead(it, seen, out) } }
                c.initially?.forEach { globalsRead(it, seen, out) }
            }
            else -> {}
        }
    }
}

/** A global as (folded into a literal, its line): constants go before every definition. */
internal fun PyModuleEmitter.global(g: GlobalSymbol): Pair<Boolean, String>? {
    val decl = g.decl ?: return null
    checkName(g.name, decl)
    checkType(g.type, decl, "the global '${g.name}'")
    if (g.foreign != null) {
        refuse(decl, "the foreign global '${g.name}'")
        return null
    }
    val folded = g.constValue?.let { constText(it) }
    if (folded != null) {
        return true to "${pyName(g)} = $folded"
    }
    val init = g.init ?: return false to "${pyName(g)} = ${zeroValue(g.type, decl)}"
    return false to "${pyName(g)} = ${asValue(init, Frame(null, null), if (g.isMut) Use.STORE else Use.CONSTANT).text}"
}

/** A function's def. [magicReceiver]: a member with a body of a magic type, a def of its own whose first parameter is the receiver. */
internal fun PyModuleEmitter.function(fn: FnSymbol, cls: ClassSymbol?, magicReceiver: Boolean = false): List<String> {
    if (cls == null && fn.foreign is Foreign.Extern) {
        return externFunction(fn)
    }
    val at: ASTNode = fn.decl ?: module.source.ast
    checkName(fn.name, at)
    when {
        fn.isOperator -> refuse(at, "an operator overload")
        fn.foreign != null && !magicReceiver -> refuse(at, "the foreign function '${fn.name}'")
        fn.typeParams.isNotEmpty() -> refuse(at, "the generic function '${fn.name}'")
        !fn.hasBody || fn.body == null -> refuse(at, if (cls == null) "the body-less function '${fn.name}' (a sidecar's function is an @_extern fx)" else "the body-less method '${fn.name}'")
    }
    checkType(fn.ret, at, "the return type of '${fn.name}'")
    val frame = Frame(cls, fn)
    val params = fn.params.map { p ->
        val node: ASTNode = p.decl ?: at
        checkParam(p.name, node)
        checkType(p.type, node, "the parameter '${p.name}'")
        if (p.byRef && !byReference(p.type)) {
            refuse(node, "the mut parameter '${p.name}': ${p.type.display()} (only a List, a Map, a struct or a class is passed by reference)")
        }
        if (p.byRef && isClassRef(p.type) && rebinds(fn.body.orEmpty(), p)) {
            refuse(node, "a new ${p.type.display()} assigned to the mut parameter '${p.name}' (Python cannot give the caller's variable another object)")
        }
        frame.scopes.first().add(p.name)
        pyDefault(p)?.let { "${pyParam(p.name)}=$it" } ?: pyParam(p.name)
    }
    val name = if (magicReceiver) magicHelperName(fn) else pyName(fn)
    val head = "def $name(${(listOfNotNull(if (cls != null || magicReceiver) "self" else null) + params).joinToString(", ")}):"
    val body = mutableListOf<String>()
    assignedGlobals(fn.body.orEmpty()).takeIf { it.isNotEmpty() }?.let { body += "global ${it.joinToString(", ")}" }
    body += block(fn.body.orEmpty(), frame)
    return listOf(head) + indent(body)
}

internal fun PyModuleEmitter.classDecl(c: ClassSymbol): List<String> {
    if (c.kind == ClassKind.OPAQUE) {
        return opaqueDecl(c)
    }
    val at: ASTNode = c.decl ?: module.source.ast
    checkName(c.name, at)
    when {
        c.kind != ClassKind.CLASS && c.kind != ClassKind.STRUCT -> refuse(at, "the ${c.kind.name.lowercase()} ${c.name}")
        c.typeParams.isNotEmpty() -> refuse(at, "the generic class ${c.name}")
        c.superclass != null -> refuse(at, "the subclass ${c.name} (class inheritance)")
        c.traits.isNotEmpty() -> refuse(at, "the class ${c.name} implementing a trait")
        c.foreign != null -> refuse(at, "the foreign class ${c.name}")
    }
    val out = mutableListOf("class ${pyName(c)}:")
    val body = mutableListOf<String>()
    val slots = c.fields.map { pyName(it) }
    body += "__slots__ = (${slots.joinToString(", ") { "\"$it\"" }}${if (slots.size == 1) "," else ""})"
    val required = c.fields.filter { isPositional(it) }
    val optional = c.fields.filter { isKeyword(it) }
    val frame = Frame(c, null)
    val init = mutableListOf<String>()
    assignedGlobals(c.initially.orEmpty()).takeIf { it.isNotEmpty() }?.let { init += "global ${it.joinToString(", ")}" }
    c.fields.forEach { f ->
        val node: ASTNode = f.decl ?: at
        checkName(f.name, node)
        // A field given at construction is a parameter of __init__, which would hide the module's own.
        if ((isPositional(f) || isKeyword(f)) && f.name in topNames) {
            refuse(node, "a field named like the module's own '${f.name}'")
        }
        checkType(f.type, node, "the field '${f.name}'")
        val given = if (holdsValue(f.type)) copyOf(Py(f.name, PyPrec.ATOM), f.type).text else f.name
        val absent = {
            when {
                f.default != null -> asValue(f.default, frame, Use.STORE)
                else -> zeroValue(f.type, node).let { Py(it, if (it.contains(" * ")) PyPrec.MUL else PyPrec.POSTFIX) }
            }
        }
        val v = when {
            isPositional(f) -> given
            isKeyword(f) -> {
                helpers.add("_k_unset")
                "${wrap(absent(), PyPrec.OR)} if ${f.name} is _k_unset else $given"
            }
            else -> absent().text
        }
        init += "self.${pyName(f)} = $v"
    }
    c.initially?.let { init += block(it, frame) }
    if (init.isNotEmpty()) {
        body += ""
        body += "def __init__(${(listOf("self") + required.map { it.name } + optional.map { "${it.name}=_k_unset" }).joinToString(", ")}):"
        body += indent(init)
    }
    if (c.kind == ClassKind.STRUCT) {
        // A struct is a value (D1): a `with`, a lambda's `this` and a sidecar (D68) copy one, sharing all but an
        // Arr ([cloneField]).
        val copied = c.fields.map { cloneField(it) }
        body += listOf("", "def _k_clone(self):") + indent(listOf("c = object.__new__(self.__class__)") + copied + "return c")
        if (usage.needsEquality(c)) {
            val same = c.fields.joinToString(" and ") { "self.${pyName(it)} == o.${pyName(it)}" }.ifEmpty { "True" }
            body += listOf("", "def __eq__(self, o):") + indent(listOf("return $same"))
        }
    }
    if (c in model.withCopied) {
        // A `with` copies it (a struct has its _k_clone already) and re-runs its initially on the copy.
        if (c.kind == ClassKind.CLASS) {
            val copied = c.fields.map { cloneField(it) }
            body += listOf("", "def _k_clone(self):") + indent(listOf("c = object.__new__(self.__class__)") + copied + "return c")
        }
        c.initially?.let { body += listOf("", "def _k_initially(self):") + indent(block(it, Frame(c, null))) }
    }
    c.methods.forEach { m ->
        body += ""
        body += function(m, c)
    }
    return out + indent(body)
}

/** A `_k_clone`'s copy of the field [f]: the value itself, but for an Arr (`set` changes one in place) or what holds one. */
internal fun PyModuleEmitter.cloneField(f: FieldSymbol): String {
    val self = Py("self.${pyName(f)}", PyPrec.POSTFIX)
    return "c.${pyName(f)} = ${if (!holdsValue(f.type)) self.text else copyOf(self, f.type).text}"
}

/** The def's own default when it and every later one fold to a literal; a call names any other. */
internal fun PyModuleEmitter.pyDefault(p: ParamSymbol): String? {
    val params = p.fn?.params ?: return null
    val folded = params.drop(params.indexOf(p)).map { q -> q.default?.let { model.const(it) }?.let { constText(it) } }
    return if (folded.all { it != null }) folded.first() else null
}

internal fun PyModuleEmitter.isPositional(f: FieldSymbol): Boolean = f.isRequired && f.default == null

internal fun PyModuleEmitter.isKeyword(f: FieldSymbol): Boolean = !isPositional(f) && f.isPub

/**
 * `main: (args: List<Str>) Int32` is handed the program's arguments, as C++'s runMain hands it argv. `_k_run()` returns
 * main's code (D85), so a console script or a Python caller runs the program as the guard does.
 */
internal fun PyModuleEmitter.mainCall(fn: FnSymbol): String? {
    val withArgs = fn.params.size == 1 && fn.ret == KType.INT32 && magicName(fn.params[0].type) == "List" && elementOf(fn.params[0].type) == KType.Str
    if (fn.params.isNotEmpty() && !withArgs || fn.ret != KType.Void && fn.ret != KType.INT32) {
        return null
    }
    val run = if (withArgs) call("_k_main", pyName(fn), "list(${helper("_k_sys")}.argv)").text else call("_k_main", pyName(fn)).text
    val guard = if (fn.ret == KType.INT32) call("_k_exit", "_k_run()").text else "_k_run()"
    return "def _k_run():\n    return $run\n\n\nif __name__ == \"__main__\":\n    $guard"
}

/** The Python names of the module's globals [statements] assign: `global` for each. */
internal fun PyModuleEmitter.assignedGlobals(statements: List<Statement>): List<String> {
    val out = LinkedHashSet<String>()
    statements.forEach { s ->
        AstTree.walk(s) { n ->
            val target = when (n) {
                is AssignmentExpr -> n.target
                is CompoundAssignmentExpr -> n.left
                is PlaceAssignmentExpr -> n.target
                else -> null
            }
            val sym = (target as? Identifier)?.let { model.symbolOf(it) } as? GlobalSymbol
            if (sym != null && sym.module === module) {
                out.add(pyName(sym))
            }
        }
    }
    return out.toList()
}

// ---- the sidecar (D67-D70) -------------------------------------------------------------------

/** An @_extern function (D67) keeps the Kira function's Python name, so a Python caller of the module gets the checked call too. */
internal fun PyModuleEmitter.externFunction(fn: FnSymbol): List<String> {
    val at: ASTNode = fn.decl ?: module.source.ast
    checkName(fn.name, at)
    externChecks(fn, at, "the extern '${fn.name}'")
    sidecarNames += fn.name to fn.params.size
    val head = "def ${pyName(fn)}(${fn.params.joinToString(", ") { pyParam(it.name) }}):"
    return boundary(head, "_k_x.${fn.name}", fn, "$sidecarStem.${fn.name}", at)
}

/** An @_opaque class (D70): no Python class, as the sidecar makes the object, and a checked wrapper per method calling the object's own. */
internal fun PyModuleEmitter.opaqueDecl(c: ClassSymbol): List<String> {
    val at: ASTNode = c.decl ?: module.source.ast
    checkName(c.name, at)
    when {
        c.foreign != null -> refuse(at, "the foreign class ${c.name}")
        c.typeParams.isNotEmpty() -> refuse(at, "the generic class ${c.name}")
        c.fields.isNotEmpty() -> refuse(at, "a field of the opaque ${c.name}")
    }
    val out = mutableListOf<String>()
    c.methods.forEach { m ->
        val node: ASTNode = m.decl ?: at
        checkName(m.name, node)
        externChecks(m, node, "the method '${c.name}.${m.name}'")
        if (out.isNotEmpty()) {
            out += listOf("", "")
        }
        val head = "def ${opaqueWrapper(c, m)}(${(listOf("_k_o") + m.params.map { pyParam(it.name) }).joinToString(", ")}):"
        out += boundary(head, "_k_o.${m.name}", m, "${c.name}.${m.name}", node)
    }
    return out
}

internal fun PyModuleEmitter.opaqueWrapper(c: ClassSymbol, m: FnSymbol): String = "_k_o_${c.name}_${m.name}"

/** What [what], an extern or an opaque method, cannot declare on py. */
internal fun PyModuleEmitter.externChecks(fn: FnSymbol, at: ASTNode, what: String) {
    val named = (fn.foreign as? Foreign.Extern)?.params?.keys.orEmpty().filter { it != ExternIntrinsic.RAISES }
    when {
        named.isNotEmpty() -> refuse(at, "@_extern's ${named.joinToString(", ") { if (it.startsWith("symbol")) "positional symbol" else "$it =" }} on $what (py calls the sidecar's function of its own name)")
        fn.hasBody -> refuse(at, "$what with a body")
        fn.typeParams.isNotEmpty() -> refuse(at, "the generic $what")
    }
    fn.params.forEach { p ->
        val node: ASTNode = p.decl ?: at
        checkParam(p.name, node)
        when {
            p.default != null -> refuse(node, "a default on the parameter '${p.name}' of $what")
            p.byRef -> refuse(node, "the mut parameter '${p.name}' of $what (Python writes only into a MutView<UInt8> it is lent)")
            else -> crossing(p.type, false)?.let { refuse(node, "the parameter '${p.name}' of $what: $it") }
        }
    }
    crossing(fn.ret, true)?.let { refuse(at, "the result of $what: $it") }
}

/** `raises =`'s names (D69): a catch-all or a BaseException-only spelling is refused here, any other bad name at import. */
internal fun PyModuleEmitter.raisesOf(fn: FnSymbol, at: ASTNode): List<String> {
    val text = (fn.foreign as? Foreign.Extern)?.params?.get(ExternIntrinsic.RAISES) ?: return emptyList()
    val names = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (names.isEmpty()) {
        refuse(at, "a raises = that names no exception")
    }
    names.firstOrNull { it in UNLISTABLE }?.let { refuse(at, "raises = \"$it\" (${UNLISTABLE.getValue(it)})") }
    return names
}

/** The call of [callee] (D68, D69); its result is checked outside the try, so a wrong value is a panic, never a throw. */
internal fun PyModuleEmitter.boundary(head: String, callee: String, fn: FnSymbol, where: String, at: ASTNode): List<String> {
    val lends = mutableListOf<String>()
    val args = fn.params.mapIndexed { i, p ->
        val t = p.type
        val element = elementOf(t)
        when {
            // The call is the Fx's owner while it runs: a throw from it on this thread reaches Kira's try (D76).
            t is KType.Fn -> "_k_f$i".also {
                lends += "${call("_k_fx", pyParam(p.name), fxSpecs(t, at), pyString("the Fx ${p.name} given to $where")).text} as $it"
            }
            isView(t) -> "_k_v$i".also { lends += "${helper("_k_lend")}(${pyParam(p.name)}, ${if (magicName(t) == "MutView") "True" else "False"}) as $it" }
            isJson(t) -> pyParam(p.name)
            isBytes(t) -> "bytes(${pyParam(p.name)})"
            isSet(t) -> "${helper("_k_builtins")}.set(${pyParam(p.name)})"
            isList(t) && element != null && !mayHold(element) -> "list(${pyParam(p.name)})"
            mayHold(t) -> call("_k_out", pyParam(p.name)).text
            else -> pyParam(p.name)
        }
    }
    val called = "$callee(${args.joinToString(", ")})"
    val names = raisesOf(fn, at)
    // A Json goes as itself, so what Python wrote into it is checked as a result is.
    val written = fn.params.filter { isJson(it.type) }.map {
        call("_k_check", pyParam(it.name), "(\"J\",)", pyString("$where's argument ${it.name}"), "\"Json\"").text
    }
    val checked = { r: String -> "return ${call("_k_check", r, spec(fn.ret, at) ?: "None", pyString(where), pyString(fn.ret.display())).text}" }
    if (names.isEmpty() && lends.isEmpty() && written.isEmpty()) {
        return listOf(head) + indent(listOf(checked(called)))
    }
    var body = listOf("_k_r = $called")
    if (names.isNotEmpty()) {
        val r = "_k_r${raised.size}"
        raised += where to names
        body = listOf("try:") + indent(body) + "except $r as _k_e:" + indent(listOf(call("_k_thrown", "_k_e", r, pyTuple(names.map { pyString(it) })).text))
    }
    if (lends.isNotEmpty()) {
        body = listOf("with ${lends.joinToString(", ")}:") + indent(body)
    }
    return listOf(head) + indent(body + written + checked("_k_r"))
}

/** Whether a value of [t] may hold a Python list, dict or tuple, which a sidecar is handed as a copy (D68). */
internal fun PyModuleEmitter.mayHold(t: KType): Boolean =
    isValue(t) || isStruct(t) || isTuple(t) || isJson(t) || (isMaybe(t) && mayHold((t as KType.Nominal).typeArgs()[0]))

/** Why a value of [t] cannot cross between Kira and the sidecar ([back]: Python hands it to Kira), or null (D68). */
internal fun PyModuleEmitter.crossing(t: KType, back: Boolean, top: Boolean = true, seen: MutableSet<ClassSymbol> = HashSet()): String? {
    unsupportedType(t)?.let { return it }
    val prim = t.prim
    val args = (t as? KType.Nominal)?.typeArgs().orEmpty()
    return when {
        prim == Prim.CHAR -> "a Char (a one-character Str crosses)"
        prim != null || t == KType.Str || t == KType.Void || isJson(t) || isOpaque(t) -> null
        isView(t) -> when {
            back -> "${article(t.display())} (Python is lent a view, never gives one)"
            args.firstOrNull() == KType.UINT8 -> null
            else -> "${article(t.display())} (a View or MutView of UInt8 is what is lent)"
        }
        isMaybe(t) -> crossing(args[0], back, false, seen)
        isList(t) -> if (back && magicName(t) == "Arr") "${article(t.display())} (a List comes back)" else crossing(args[0], back, false, seen)
        isMap(t) -> crossing(args[0], back, false, seen) ?: crossing(args[1], back, false, seen)
        // A Set goes out as a Python set and comes back from any set: one only a parameter or a result is.
        isSet(t) -> if (top) crossing(args[0], back, false, seen) else "${article(t.display())} inside a value (a Set crosses as a parameter or a result)"
        isTuple(t) -> args.firstNotNullOfOrNull { crossing(it, back, false, seen) }
        // An Fx parameter goes out wrapped (D75): Python's arguments come back to Kira, its result goes out.
        t is KType.Fn -> when {
            back -> "an ${t.display()} (Python hands Kira no function)"
            !top -> "an ${t.display()} inside a value (only an Fx parameter is wrapped)"
            t.ret is KType.Fn -> "an ${t.display()} (an Fx returning an Fx)"
            else -> t.params.firstNotNullOfOrNull { p ->
                if (p.byRef) "an ${t.display()} (Python writes back through no mut parameter)" else crossing(p.type, true, false)
            } ?: crossing(t.ret, false, false)
        }
        // Python reads every field of a struct or class it is handed, by the rules of the top level.
        isUserClass((t as? KType.Nominal)?.sym) -> when {
            back -> "${t.display()}, a Kira object Python cannot make"
            !seen.add((t as KType.Nominal).sym as ClassSymbol) -> null
            else -> (t.sym as ClassSymbol).fields.firstNotNullOfOrNull { f ->
                crossing(f.type, false, false, seen)?.let { "${t.display()}, whose field '${f.name}' is $it" }
            }
        }
        else -> article(t.display())
    }
}

/** The `_k_check` spec of a result of [t] that [crossing] lets back (D68). */
internal fun PyModuleEmitter.spec(t: KType, at: ASTNode): String? {
    val prim = t.prim
    val args = (t as? KType.Nominal)?.typeArgs().orEmpty()
    fun of(kind: String, vararg parts: String) = pyTuple(listOf("\"$kind\"") + parts)
    return when {
        t == KType.Void -> of("V")
        prim == Prim.BOOL -> of("B")
        prim == Prim.FLOAT64 -> of("F")
        prim != null && prim.isInteger -> {
            val lo = if (prim.signed) BigInteger.ONE.shiftLeft(prim.bits - 1).negate() else BigInteger.ZERO
            val hi = BigInteger.ONE.shiftLeft(if (prim.signed) prim.bits - 1 else prim.bits) - BigInteger.ONE
            of("I", "$lo", "$hi")
        }
        t == KType.Str -> of("S")
        isMaybe(t) -> spec(args[0], at)?.let { of("M", it) }
        isBytes(t) -> of("Y")
        isList(t) -> spec(args[0], at)?.let { of("L", it) }
        isMap(t) -> of("D", spec(args[0], at) ?: return null, spec(args[1], at) ?: return null)
        isSet(t) -> spec(args[0], at)?.let { of("Z", it) }
        isTuple(t) -> of("T", *args.map { spec(it, at) ?: return null }.toTypedArray())
        isJson(t) -> of("J")
        isOpaque(t) -> of("O")
        else -> null
    }
}

/** Each parameter of [t] as the `_k_check` spec of what Python passes and the type it names (D75). */
internal fun PyModuleEmitter.fxSpecs(t: KType.Fn, at: ASTNode): String =
    pyTuple(t.params.map { pyTuple(listOf(spec(it.type, at) ?: "None", pyString(it.type.display()))) })

/** The sidecar beside the module's source (D67), as a path from the generated file; null, with an error, when it is missing. */
internal fun PyModuleEmitter.sidecarPath(): String? {
    val source = Path.of(module.source.file).toAbsolutePath().normalize()
    val file = source.resolveSibling("$sidecarStem.py")
    if (!Files.isRegularFile(file)) {
        diagnostics += CppDiagnostic(
            PyModuleEmitter.EXTERN_CODE,
            "${source.fileName} declares externs, whose sidecar ${file.fileName} is not beside it",
            file = module.source.file,
        )
        return null
    }
    return imports?.relative(file) ?: refuseText(module.source.ast, "the sidecar ${file.fileName}, which has no path from the generated file")
}
