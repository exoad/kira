package net.exoad.kira.compiler.backend.codegen.js

import net.exoad.kira.compiler.CompilationUnit
import net.exoad.kira.compiler.backend.codegen.HalfOpenSyntax
import net.exoad.kira.compiler.backend.codegen.KiraCodeGenerator
import net.exoad.kira.compiler.backend.codegen.MinifyLanguage
import net.exoad.kira.compiler.backend.codegen.ModuleFunctionScopes
import net.exoad.kira.compiler.backend.codegen.OutputMinifier
import net.exoad.kira.compiler.backend.codegen.StdlibLayout
import net.exoad.kira.compiler.frontend.parser.ast.RootASTNode
import net.exoad.kira.compiler.analysis.types.Builtins
import net.exoad.kira.compiler.analysis.types.GeneratedTuples
import net.exoad.kira.compiler.analysis.types.TypedProgram
import net.exoad.kira.compiler.analysis.types.TypeDiagnostic
import net.exoad.kira.compiler.analysis.types.typer.KiraTyper
import net.exoad.kira.compiler.analysis.types.typer.TyperMode
import net.exoad.kira.compiler.analysis.types.typer.TyperOptions
import net.exoad.kira.compiler.frontend.parser.ast.UnsupportedConstruct
import net.exoad.kira.compiler.frontend.parser.ast.declarations.*
import net.exoad.kira.compiler.frontend.parser.ast.elements.BinaryOp
import net.exoad.kira.compiler.frontend.parser.ast.elements.Identifier
import net.exoad.kira.compiler.frontend.parser.ast.elements.Modifier
import net.exoad.kira.compiler.frontend.parser.ast.elements.Type
import net.exoad.kira.compiler.frontend.parser.ast.elements.UnaryOp
import net.exoad.kira.compiler.frontend.parser.ast.expressions.*
import net.exoad.kira.compiler.frontend.parser.ast.literals.*
import net.exoad.kira.compiler.frontend.parser.ast.statements.*
import net.exoad.kira.core.NamedArguments
import net.exoad.kira.core.OperatorIntrinsics
import java.io.File
import java.nio.file.Files

/**
 * JavaScript backend.
 *
 * Emits one self-contained Node script:
 *  1. Runtime prelude (`js_generator.js`): the stdlib surface as plain JS
 *  2. User / non-magic declarations only: `@_magic` and `kira:*` stdlib
 *     bodies are skipped; their runtime already lives in the prelude
 *
 * Design notes (the deltas from the C backend are the point):
 *  - Generics are erased: one class / function per template, type arguments
 *    dropped at the call site. No monomorphization.
 *  - Traits are erased: JS dispatch is duck-typed, so a trait-typed value is
 *    just the object. No interface structs, no vtables, no coercion.
 *  - ARC is a no-op: the GC owns memory. No kira_rc_* calls are emitted.
 *  - Magic receivers rewrite to prelude helpers where the JS shape differs
 *    (Str is a primitive string, Arr is a native Array); everything else is a
 *    natural method call on a runtime or user class.
 */
class KiraJSCodeGenerator(override val compilationUnit: CompilationUnit) : KiraCodeGenerator(compilationUnit) {
    companion object {
        /** Layer 1: Kira stdlib surface as plain JS (see js_generator.js). */
        const val TEMPLATE_FILE = "js_generator.js"
        const val DEFAULT_OUTPUT = "out.kira.js"
        /** The last line of the template: what the generated tuple classes go before, and what minify keeps. */
        const val PRELUDE_END = "// __KIRA_JS_PRELUDE_END__"
        /**
         * JS keywords + globals/builtins the codegen or runtime may reference
         * literally (Math.*, Object.freeze, process, ...): never renamed.
         */
        internal val JS_RESERVED = setOf(
            "break", "case", "catch", "class", "const", "continue", "debugger",
            "default", "delete", "do", "else", "enum", "export", "extends",
            "false", "finally", "for", "function", "if", "import", "in",
            "instanceof", "new", "null", "return", "super", "switch", "this",
            "throw", "true", "try", "typeof", "var", "void", "while", "with",
            "yield", "let", "static", "await", "async",
            "Object", "Array", "Function", "String", "Number", "Boolean",
            "Symbol", "BigInt", "Math", "JSON", "Date", "RegExp", "Error",
            "Promise", "Map", "Set", "WeakMap", "WeakSet", "Proxy", "Reflect",
            "Intl", "ArrayBuffer", "DataView", "undefined", "NaN", "Infinity",
            "globalThis", "process", "require", "module", "exports", "console",
            "Buffer", "arguments", "freeze",
            "max", "min", "abs", "floor", "ceil", "round", "sqrt", "pow",
            "random", "trunc", "sign", "hypot", "cbrt", "clz32", "exp", "log",
            "main",
        )
        fun fetchTemplateFileContents(sources: List<String>): String {
            // The stdlib owns its runtime: kira/js/ sits next to the modules
            // (see StdlibLayout). Resources remain a fallback for packaged jars.
            val fromStdlib = StdlibLayout.jsFile(TEMPLATE_FILE, sources)
            val resource = KiraJSCodeGenerator::class.java.getResource("/$TEMPLATE_FILE")
                ?: KiraJSCodeGenerator::class.java.getResource(TEMPLATE_FILE)
            return fromStdlib?.let { Files.readString(it) }
                ?: resource?.readText()
                ?: File("src/main/resources/$TEMPLATE_FILE").readText()
        }
    }

    override val targetName = "JS"
    override val defaultOutput: String = DEFAULT_OUTPUT
    override val lowersOmittedDefaults: Boolean get() = true

    /**
     * User-declared identifiers the minifier may rename in the emitted user
     * layer. Registered where codegen creates names; missing a name only
     * leaves it readable, never breaks the build.
     */
    internal val userSymbols = linkedSetOf<String>()
    internal val opaqueTypes by lazy {
        compilationUnit.collectIntrinsicMarkedTypeNames("_opaque") +
            compilationUnit.allOpaqueTypes()
    }
    internal val externFunctions by lazy {
        compilationUnit.allExternFunctions()
    }
    /** Simple name -> Kira type name for method-rewrite decisions. */
    internal val knownValueTypes = mutableMapOf<String, String>()
    /** Field name -> Kira type name (best-effort; last writer wins on collisions). */
    internal val fieldTypes = mutableMapOf<String, String>()
    /** User class method return types: "Class.method" -> Kira type name. */
    internal val methodReturnTypes = mutableMapOf<String, String>()
    /** User class name -> method names (for bare `method(args)` calls in bodies). */
    internal val methodsByClass = mutableMapOf<String, MutableSet<String>>()
    /** Free function name -> Kira parameter names, for binding named arguments. */
    internal val functionParamNames = mutableMapOf<String, List<String>>()
    /**
     * Which function names each module's calls reach before the ambient
     * magic names (its own members, then its `use`d modules' `pub` ones).
     */
    internal val functionScopes: ModuleFunctionScopes by lazy {
        ModuleFunctionScopes.collect(compilationUnit) { isMagicDecl(it) }
    }
    /**
     * The module whose code is being emitted, so a call in it resolves in
     * that module's scope; null outside any module's code, where a call
     * falls back to the intrinsic table.
     */
    internal var callerModuleUri: String? = null
    /** "Class.method" -> parameter names. */
    internal val methodParamNames = mutableMapOf<String, List<String>>()
    /** Method simple name -> the distinct parameter-name lists declared under it (classes and traits). */
    internal val methodParamNamesBySimpleName = mutableMapOf<String, MutableSet<List<String>>>()
    /** "Class.method" -> the parameter declarations, so a call can omit a defaulted one. */
    internal val methodParamDefaults = mutableMapOf<String, List<FunctionDeclParameterExpr>>()
    internal val methodParamDefaultsBySimpleName = mutableMapOf<String, MutableSet<List<FunctionDeclParameterExpr>>>()
    /** Free function name -> its parameter declarations with defaults. */
    internal val functionParamDefaults = mutableMapOf<String, List<FunctionDeclParameterExpr>>()
    /** User class or value struct name -> its field declarations, in construction order. */
    internal val userClassFields = mutableMapOf<String, List<VariableDecl>>()
    /** Value struct names, distinct from classes for the single-value block rule. */
    internal val structNames = mutableSetOf<String>()
    /** The receiver stack of a statement `recv with { ... }`. */
    internal val withReceivers = ArrayDeque<WithReceiver>()
    internal data class WithReceiver(val expr: Expr, val type: String?)
    /**
     * The capture-frame stack of the lambdas being emitted, innermost last. A lambda's frame
     * binds each name its body reads (a captured local's Kira name) to the JavaScript name that
     * holds the copy ([bindings]) and, when it captured the receiver, the name that holds that
     * copy ([thisName]). `emitIdentifier`, the bare field and method rewrites and `this` consult
     * the innermost frame first, so a capture shadows any same-named field or local.
     */
    internal val captureFrames = ArrayDeque<CaptureFrame>()
    /** One lambda's capture frame: Kira name -> JavaScript capture name, and the receiver's. */
    internal class CaptureFrame {
        val bindings = mutableMapOf<String, String>()
        var thisName: String? = null
    }
    /** The JavaScript name of the receiver a lambda body reads through: its capture, or `this`. */
    internal fun capturedThisName(): String = captureFrames.lastOrNull()?.thisName ?: "this"
    /** A serial for a lambda capture's temporary name. */
    internal var captureSerial = 0
    /** The typer's result for this emit: lambda types and captures. Null until [buildTranslationUnit] runs it. */
    internal var typedProgram: TypedProgram? = null
    /**
     * The typer's findings for this emit, for the CLI to report (the ADR 0002 follow-up, decided
     * in ADR 0003): the JS backend lowers a program that carries them, so they are rendered and
     * the exit code stays 0, unlike py and cpp, which fail on an ERROR. Empty before an emit.
     */
    internal fun typerFindings(): List<TypeDiagnostic> = typedProgram?.diagnostics.orEmpty()
    /** A serial for a stored-range loop's temporary. */
    internal var rangeSerial = 0
    /** The declared return type of the function or method being emitted, for a value-struct copy. */
    internal var currentReturnType: String? = null
    /** Non-magic user class names (generic templates included, erased in JS). */
    internal val userClassNames = mutableSetOf<String>()
    internal var emittingClassMembers = false
    /** True while emitting a method body: bare field names become this.field. */
    internal var currentMethodClass: String? = null
    /** The magic type whose body is being emitted as a helper, or null: a bare name of its member there is a call on `self`. */
    internal var magicSelfType: String? = null
    /** Helpers called so far whose definition is not written yet, and the names of all of them. */
    internal val pendingMagicHelpers = ArrayDeque<CompilationUnit.BodiedMagicMember>()
    internal val requestedMagicHelpers = mutableSetOf<String>()
    /** True on the `.member` side of MemberAccess: no this-> rewrite. */
    internal var suppressThisRewrite = false
    internal var hasMain = false

    internal val strMethods = setOf(
        "length", "isEmpty", "substring", "charAt", "contains",
        "startsWith", "endsWith", "split", "trim", "toLower", "toUpper",
        "equals", "hashCode",
    )
    internal val numMethods = setOf("toInt32", "toInt64", "toFloat32", "toFloat64", "abs")
    internal val numScalarTypes = setOf(
        "Int8", "Int16", "Int32", "Int64", "UInt8", "UInt16", "UInt32", "UInt64",
        "Float32", "Float64", "Num",
    )
    internal val collectionTypes = setOf(
        "Arr", "List", "Map", "Set", "Stack", "Queue", "Deque", "Maybe", "Result",
    )

    /**
     * Pre-register every function / class signature so method-rewrite
     * decisions work regardless of source order (JS has no prototypes, but
     * the walk must still know what `shout` returns before `main` uses it).
     */
    internal fun collectSignatures() {
        emittableSources().forEach { source ->
            source.ast.statements.forEach { stmt ->
                val expr: Any? = when (stmt) {
                    is FunctionDecl -> stmt
                    is ClassDecl -> stmt
                    is StructDecl -> stmt
                    is Statement -> stmt.expr
                    else -> null
                }
                when (expr) {
                    is FunctionDecl -> {
                        if (!isMagicDecl(expr)) {
                            val name = functionLikeName(expr.name)
                            knownValueTypes[name] = typeNameOf(expr.def.returnTypeSpecifier)
                            functionParamNames[name] = expr.def.parameters.map { it.name.value }
                            if (expr.def.parameters.any { it.defaultValue != null }) {
                                functionParamDefaults[name] = expr.def.parameters
                            }
                            if (name == "main") hasMain = true
                        }
                    }
                    is ClassDecl -> {
                        if (!isMagicDecl(expr)) collectObjectType(expr.name, expr.members)
                    }
                    is StructDecl -> {
                        if (!isMagicDecl(expr)) collectObjectType(expr.name, expr.members, isStruct = true)
                    }
                    is TraitDecl -> {
                        if (isMagicDecl(expr)) return@forEach
                        expr.members.forEach { method ->
                            val mname = functionLikeName(method.name)
                            methodParamNamesBySimpleName.getOrPut(mname) { linkedSetOf() }
                                .add(method.def.parameters.map { it.name.value })
                        }
                    }
                    else -> {}
                }
            }
        }
    }

    /** Register one class or value struct's fields and methods before any body is emitted. */
    internal fun collectObjectType(name: Type, members: List<Decl>, isStruct: Boolean = false) {
        val base = baseTypeNameOf(name)
        if (isOpaqueTypeName(base)) return
        userClassNames.add(base)
        if (isStruct) structNames.add(base)
        val fields = members.filterIsInstance<VariableDecl>()
        userClassFields[base] = fields
        fields.forEach { field ->
            fieldTypes[field.name.value] = typeNameOf(field.type)
            recordContainerTypeArgs(field.name.value, field.type)
        }
        members.filterIsInstance<FunctionDecl>().forEach { method ->
            if (method.isStub()) return@forEach
            val mname = functionLikeName(method.name)
            methodsByClass.getOrPut(base) { mutableSetOf() }.add(mname)
            methodReturnTypes["$base.$mname"] = typeNameOf(method.def.returnTypeSpecifier)
            val paramNames = method.def.parameters.map { it.name.value }
            methodParamNames["$base.$mname"] = paramNames
            methodParamNamesBySimpleName.getOrPut(mname) { linkedSetOf() }.add(paramNames)
            if (method.def.parameters.any { it.defaultValue != null }) {
                methodParamDefaults["$base.$mname"] = method.def.parameters
                methodParamDefaultsBySimpleName.getOrPut(mname) { linkedSetOf() }.add(method.def.parameters)
            }
        }
    }

    /** Minify + obfuscate the user layer, keeping the prelude untouched. */
    override fun minifyWritten(source: String): String {
        val marker = PRELUDE_END
        val idx = source.lastIndexOf(marker)
        require(idx >= 0) { "JS prelude end marker not found in emitted source" }
        val cut = idx + marker.length
        val prelude = source.substring(0, cut)
        val user = source.substring(cut)
        val reserved = OutputMinifier.extractIdentifiers(fetchTemplateFileContents(compilationUnit.options.stdlibSources)) +
            JS_RESERVED
        val rename = OutputMinifier.buildRenameMap(collectUserSymbols(), reserved)
        return prelude + "\n" + OutputMinifier.minify(MinifyLanguage.JS, user, rename)
    }

    /**
     * Every identifier codegen created while emitting the user layer: user
     * class names, method names, and field names (collected from the
     * signature registries) plus everything registered during the walk.
     */
    internal fun collectUserSymbols(): Set<String> {
        userSymbols.addAll(userClassNames)
        userSymbols.addAll(fieldTypes.keys)
        methodsByClass.values.forEach { userSymbols.addAll(it) }
        return userSymbols.toSet()
    }

    override fun buildTranslationUnit(): String {
        // A lambda lowers from the typer's capture list (design 5.6, D74), so the JS backend types
        // the program here, the way the py and cpp backends do. Its diagnostics are reported by the
        // CLI and never fail emit (ADR 0003); a lambda whose type the typer did not resolve is
        // refused where it is written.
        typedProgram = KiraTyper.run(compilationUnit, TyperMode.STRICT, TyperOptions(withFold = true, target = "js", lowersWith = true))

        // Layer 1 is the stdlib runtime, then Layer 2 is the user program. The tuple classes a program
        // names above the hand-written arities sit at the end of Layer 1, before the marker minify keeps.
        val prelude = fetchTemplateFileContents(compilationUnit.options.stdlibSources).trimEnd()
        val marker = prelude.lastIndexOf(PRELUDE_END)
        val generated = GeneratedTuples.jsClasses(GeneratedTuples.arities(compilationUnit))
        buffer.append(if (marker < 0 || generated.isEmpty()) prelude else prelude.substring(0, marker) + generated + prelude.substring(marker))
        buffer.appendLine()
        buffer.appendLine()

        // Ensure @_opaque / @_extern marks are registered even if semantics skipped apply().
        harvestForeignMarks()
        collectSignatures()

        emittableSources().forEach { source ->
            callerModuleUri = runCatching { source.getModuleUri() }.getOrNull()
            visitRootASTNode(source.ast)
        }
        callerModuleUri = null
        emitPendingMagicHelpers()

        // The C backend gets `main` from the host C runtime; Node has no entry
        // convention, so a Kira `main` is invoked explicitly at the end.
        if (hasMain) {
            buffer.appendLine()
            appendIndentedLine("main();")
        }

        return buffer.toString()
    }

    /** Pull @_opaque / @_extern from parser marks into CompilationUnit registries. */
    internal fun harvestForeignMarks() {
        compilationUnit.allSources().forEach { source ->
            if (shouldSkipSource(source)) return@forEach
            val marks = runCatching { source.astIntrinsicMarked }.getOrNull() ?: return@forEach
            marks.forEach { (node, intrinsics) ->
                val names = intrinsics.map { it.name }.toSet()
                if ("_opaque" in names) {
                    when (node) {
                        is ClassDecl -> compilationUnit.registerOpaqueType(baseTypeNameOf(node.name))
                        is TypeAliasDecl -> {
                            val n = (node.alias.identifier as? Identifier)?.value
                            if (n != null) compilationUnit.registerOpaqueType(n)
                        }
                        else -> {}
                    }
                }
                if ("_extern" in names && node is FunctionDecl) {
                    val kiraName = functionLikeName(node.name)
                    if (compilationUnit.externCNameOrNull(kiraName) == null) {
                        compilationUnit.registerExternFunction(kiraName, kiraName)
                    }
                }
            }
            // Also walk AST for class/function decls that carry marks only on nested nodes
            source.ast.statements.forEach { stmt ->
                val expr: Any? = when (stmt) {
                    is ClassDecl -> stmt
                    is Statement -> stmt.expr
                    else -> null
                }
                val node = expr ?: return@forEach
                val nodeMarks = runCatching {
                    compilationUnit.allSources().flatMap { s ->
                        runCatching { s.astIntrinsicMarked }.getOrNull().orEmpty().entries
                            .filter { it.key === node }
                            .flatMap { it.value.map { m -> m.name } }
                    }
                }.getOrNull().orEmpty()
                if ("_opaque" in nodeMarks && node is ClassDecl) {
                    compilationUnit.registerOpaqueType(baseTypeNameOf(node.name))
                }
                if ("_extern" in nodeMarks && node is FunctionDecl) {
                    val kiraName = functionLikeName(node.name)
                    if (compilationUnit.externCNameOrNull(kiraName) == null) {
                        compilationUnit.registerExternFunction(kiraName, kiraName)
                    }
                }
            }
        }
    }

    override fun isMagicDecl(decl: Decl): Boolean {
        if (declHasIntrinsic(decl, "_magic")) {
            return true
        }
        // The name fallback below covers a stdlib declaration whose mark was
        // missed. It must never apply to user code: a module's own `Ref` or
        // `parseInt64` shadows the ambient `kira:*` name and must be emitted.
        if (!isStdlibDecl(decl)) {
            return false
        }
        val name = when (decl) {
            is ClassDecl -> baseTypeNameOf(decl.name)
            is TraitDecl -> baseTypeNameOf(decl.name)
            is TypeAliasDecl -> when (val id = decl.alias.identifier) {
                is Identifier -> id.value
                else -> null
            }
            is FunctionDecl -> functionLikeName(decl.name)
            is VariableDecl -> decl.name.value
            else -> null
        }
        return name != null && discoveredMagicTypes.contains(name)
    }

    internal fun isOpaqueTypeName(typeName: String): Boolean = opaqueTypes.contains(typeName)

    internal fun isExternFunction(name: String): Boolean = externFunctions.containsKey(name)

    internal fun baseTypeNameOf(type: Type): String {
        // Every lowering of a type passes through here, so this is where a
        // form this backend cannot lower is refused.
        guardNewTypeForms(type)
        return when (val id = type.identifier) {
            is Identifier -> id.value
            else -> "_anon"
        }
    }

    /** JS erases generics, so a type always lowers to its base name. */
    internal fun typeNameOf(type: Type): String = baseTypeNameOf(type)

    internal fun isStrType(typeName: String): Boolean = typeName == "Str"

    internal fun isNumScalar(typeName: String): Boolean = typeName in numScalarTypes

    internal fun isCollectionType(typeName: String): Boolean = typeName in collectionTypes

    /**
     * Best-effort receiver type of an expression, used to pick method-call
     * rewrites. Mirrors the C backend's inference: locals, fields, function
     * returns, and object-init types.
     */
    internal override fun receiverTypeOf(expr: Expr): String? {
        return when (expr) {
            is Identifier -> knownValueTypes[expr.value] ?: fieldTypes[expr.value]
            is MemberAccessExpr -> {
                val memberName = (expr.member as? Identifier)?.value
                if (memberName != null && isTupleTypeName(receiverTypeOf(expr.origin))) {
                    // A tuple's field read has its declared type, so `t.first` a struct copies as one.
                    val originName = valueNameOf(expr.origin)
                    val index = tupleFieldIndex(memberName)
                    val args = originName?.let { containerTypeArgs[it] }
                    if (args != null && index != null) args.getOrNull(index) else fieldTypes[memberName]
                } else {
                    memberName?.let { fieldTypes[it] } ?: knownValueTypes[memberName]
                }
            }
            is FunctionCallExpr -> {
                val name = functionLikeName(expr.name)
                knownValueTypes[name]?.let { return it }
                methodReturnTypes[name]?.let { return it }
                // receiver.method(args): resolve the method's return type from
                // the receiver's class so chained calls rewrite correctly.
                val n = expr.name
                if (n is MemberAccessExpr) {
                    val m = (n.member as? Identifier)?.value ?: return null
                    val recv = receiverTypeOf(n.origin) ?: return null
                    methodReturnTypes["$recv.$m"]?.let { return it }
                }
                null
            }
            is StringLiteral -> "Str"
            is InterpolatedStringLiteral -> "Str"
            is CharLiteral -> "Char"
            is RangeExpr -> "Range"
            is ThisExpr -> currentMethodClass ?: magicSelfType
            is ObjectInitExpr -> typeNameOf(expr.typeName)
            // `xs[i]` has the container's declared element type.
            is ArrayIndexExpr -> elementTypeOf(expr.originExpr)
            else -> null
        }
    }

    /** Container- or tuple-typed name -> its type arguments (`List<Str>` -> [Str], `T2<Str, Int>` -> [Str, Int]). */
    internal val containerTypeArgs = mutableMapOf<String, List<String>>()

    internal fun recordContainerTypeArgs(name: String, type: Type) {
        if (type.children.isEmpty()) return
        val base = baseTypeNameOf(type)
        if (!isCollectionType(base) && !isTupleTypeName(base)) return
        containerTypeArgs[name] = type.children.map { baseTypeNameOf(it) }
    }

    /** The simple name an expression is filed under in [containerTypeArgs]. */
    internal fun valueNameOf(expr: Expr): String? = when (expr) {
        is Identifier -> expr.value
        is MemberAccessExpr -> (expr.member as? Identifier)?.value
        else -> null
    }

    /** `T<n>` and the `Pair` alias, whose runtime shape is a tuple too; a user type of that name is not one. */
    internal fun isTupleTypeName(typeName: String?): Boolean =
        typeName != null && !userClassNames.contains(typeName) &&
            (typeName == "Pair" || Builtins.tupleArity(typeName) != null)

    /** A tuple's field count: `Pair` is `T2`, and `T<n>` is n. */
    internal fun tupleArityOf(typeName: String): Int? =
        if (typeName == "Pair") 2 else Builtins.tupleArity(typeName)

    /** `first`..`tenth` then `item11`, `item12`, ...; null for a name no tuple field has. */
    internal fun tupleFieldIndex(name: String): Int? {
        val fixed = listOf("first", "second", "third", "fourth", "fifth", "sixth", "seventh", "eighth", "ninth", "tenth")
        val index = fixed.indexOf(name)
        if (index >= 0) return index
        if (!name.startsWith("item")) return null
        return name.removePrefix("item").toIntOrNull()?.minus(1)?.takeIf { it >= fixed.size }
    }

    /** Declared element type of a container-typed expression, when it is a plain name. */
    internal fun elementTypeOf(expr: Expr): String? {
        val name = when (expr) {
            is Identifier -> expr.value
            is MemberAccessExpr -> (expr.member as? Identifier)?.value
            else -> null
        } ?: return null
        return containerTypeArgs[name]?.firstOrNull()
    }

    /** Declared fields of a class or value struct, in construction order. */
    internal fun classFieldsFor(typeName: String): List<VariableDecl> = userClassFields[typeName].orEmpty()

    internal fun isStructTypeName(typeName: String?): Boolean = typeName != null && structNames.contains(typeName)

    /** Emit [expr] as a fresh struct value; callers use this at every point C copies by value. */
    internal fun emitStructCopy(expr: Expr) {
        buffer.append("(")
        expr.accept(this)
        buffer.append(").__kira_copy()")
    }

    /** Emit [expr] as a fresh value of [typeName], copying an Arr's, Maybe's, Result's or tuple's contents too. */
    internal fun emitValueCopy(expr: Expr, typeName: String?) {
        when {
            isStructTypeName(typeName) -> emitStructCopy(expr)
            typeName == "Arr" || typeName == "Maybe" || typeName == "Result" || isTupleTypeName(typeName) -> {
                buffer.append("kira_value_copy(")
                expr.accept(this)
                buffer.append(")")
            }
            else -> expr.accept(this)
        }
    }

    /** Emit [expr] as a value of [typeName], wrapping a raw value into a Maybe where Kira coerces one. */
    internal fun emitValueForType(expr: Expr, typeName: String?) {
        if (typeName == "Maybe" && !producesMaybe(expr)) {
            if (isNullValue(expr)) {
                buffer.append("kira_none()")
            } else {
                buffer.append("kira_some(")
                expr.accept(this)
                buffer.append(")")
            }
            return
        }
        emitValueCopy(expr, typeName)
    }

    internal fun emitCallArgument(expr: Expr) {
        emitValueCopy(expr, receiverTypeOf(expr))
    }

    private val collectionMethods = setOf(
        "add", "set", "remove", "removeAt", "clear", "addAll", "get", "size", "isEmpty",
        "contains", "containsKey", "containsValue", "keys", "valuesArr", "entries", "clone",
        "toArr", "put", "push", "pop", "peek", "enqueue", "dequeue",
        "pushFront", "pushBack", "popFront", "popBack",
    )

    /** True when [name] is a member a `with` block can call on a receiver of [type]. */
    internal fun isMemberOf(type: String, name: String): Boolean {
        if (methodsByClass[type]?.contains(name) == true) return true
        if (compilationUnit.bodiedMagicMember(type, name) != null) return true
        if (isStrType(type) && name in strMethods) return true
        if (isNumScalar(type) && name in numMethods) return true
        return type in setOf("Arr", "List", "Map", "Set", "Stack", "Queue", "Deque") && name in collectionMethods
    }


    /**
     * Types that keep direct JS operators. Anything else statically known
     * (user classes, opaque handles, containers) is a candidate for
     * an `@op_*` overload.
     */

    /** Emit a call to an operator intrinsic (`op_add(...)`, ...). */
    internal override fun emitOperatorCall(opName: String, args: List<Expr>) {
        buffer.append(opName)
        buffer.append("(")
        args.forEachIndexed { index, arg ->
            if (index > 0) buffer.append(", ")
            arg.accept(this)
        }
        buffer.append(")")
    }

    /** True when an expression is statically a float-typed scalar. */
    internal fun isFloatTyped(expr: Expr): Boolean {
        val floatTypes = setOf("Float32", "Float64")
        return when (expr) {
            is FloatLiteral -> true
            is IntegerLiteral -> false
            is Identifier -> {
                val t = knownValueTypes[expr.value] ?: fieldTypes[expr.value] ?: return false
                t in floatTypes
            }
            is MemberAccessExpr -> {
                val m = (expr.member as? Identifier)?.value ?: return false
                fieldTypes[m] in floatTypes
            }
            is FunctionCallExpr -> receiverTypeOf(expr) in floatTypes
            is ObjectInitExpr -> typeNameOf(expr.typeName) in floatTypes
            is UnaryExpr -> isFloatTyped(expr.operand)
            // Arithmetic on a float propagates float-ness (mixed int/float
            // follows the same promotion the C backend gets for free). Without
            // this, `(value - a) / (b - a)` looked like integer division and
            // Math.trunc turned 0.4 into 0.
            is BinaryExpr ->
                isFloatTyped(expr.leftExpr) || isFloatTyped(expr.rightExpr)
            else -> false
        }
    }



    /** Emit the empty-container factory for a magic collection type. */
    internal fun emitEmptyContainerFactory(baseName: String) {
        when (baseName) {
            "Map" -> buffer.append("kira_map_new()")
            "Arr" -> buffer.append("KIRA_EMPTY_ARR")
            "List" -> buffer.append("kira_list_new()")
            "Set" -> buffer.append("kira_set_new()")
            "Stack" -> buffer.append("kira_stack_new()")
            "Queue" -> buffer.append("kira_queue_new()")
            "Deque" -> buffer.append("kira_deque_new()")
            "Maybe" -> buffer.append("kira_none()")
            "Result" -> buffer.append("kira_err(undefined)")
            else -> buffer.append("null")
        }
    }


    internal fun emitPrintCall(rawName: String, args: List<Expr>) {
        val canonical = rawName.removePrefix("@").trim('_').lowercase()
        val fn = when {
            canonical == "eprint" -> "kira_eprint"
            canonical == "print" -> "kira_print"
            else -> "kira_trace" // trace / println / _trace_
        }
        buffer.append(fn)
        buffer.append("(")
        args.forEachIndexed { i, arg ->
            if (i > 0) buffer.append(", ")
            arg.accept(this)
        }
        buffer.append(")")
    }

    /** Math intrinsics lower straight to Math.* (no prelude helper needed). */
    internal fun jsIntrinsic(rawName: String): String? {
        val canonical = rawName.removePrefix("@").trim('_').lowercase()
        return when (canonical) {
            "sqrt" -> "Math.sqrt"
            "pow" -> "Math.pow"
            "floor" -> "Math.floor"
            "ceil" -> "Math.ceil"
            "round" -> "Math.round"
            "sin" -> "Math.sin"
            "cos" -> "Math.cos"
            "tan" -> "Math.tan"
            "abs" -> "Math.abs"
            "min" -> "Math.min"
            "max" -> "Math.max"
            else -> null
        }
    }

    internal fun escapeJsString(value: String): String {
        val sb = StringBuilder()
        value.forEach { c ->
            when (c) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    if (c.code < 0x20) {
                        sb.append("\\u")
                        sb.append(String.format("%04x", c.code))
                    } else {
                        sb.append(c)
                    }
                }
            }
        }
        return sb.toString()
    }

    override fun clean() {
        buffer.clear()
        userSymbols.clear()
        knownValueTypes.clear()
        fieldTypes.clear()
        methodReturnTypes.clear()
        methodsByClass.clear()
        methodParamNames.clear()
        methodParamNamesBySimpleName.clear()
        methodParamDefaults.clear()
        methodParamDefaultsBySimpleName.clear()
        functionParamNames.clear()
        functionParamDefaults.clear()
        userClassFields.clear()
        structNames.clear()
        userClassNames.clear()
        containerTypeArgs.clear()
        withReceivers.clear()
        captureFrames.clear()
        captureSerial = 0
        typedProgram = null
        rangeSerial = 0
        currentReturnType = null
        indentLevel = 0
        emittingClassMembers = false
        currentMethodClass = null
        magicSelfType = null
        pendingMagicHelpers.clear()
        requestedMagicHelpers.clear()
        suppressThisRewrite = false
        hasMain = false
        callerModuleUri = null
    }

    /**
     * Makes [decl]'s module the scope calls resolve in while its body is
     * emitted. A declaration no source owns at top level keeps the
     * enclosing scope.
     */
    internal fun enterModuleOf(decl: Decl) {
        functionScopes.moduleOf(decl)?.let { callerModuleUri = it }
    }



    override fun visitIfSelectionStatement(ifSelectionStatement: IfSelectionStatement) {
        emitIfSelectionStatement(ifSelectionStatement)
    }

    override fun visitIfElseIfBranchStatement(ifElseIfBranchNode: ElseIfBranchStatement) {
        emitIfElseIfBranchStatement(ifElseIfBranchNode)
    }

    override fun visitElseBranchStatement(elseBranchNode: ElseBranchStatement) {
        emitElseBranchStatement(elseBranchNode)
    }

    override fun visitWhileIterationStatement(whileIterationStatement: WhileIterationStatement) {
        emitWhileIterationStatement(whileIterationStatement)
    }

    override fun visitReturnStatement(returnStatement: ReturnStatement) {
        emitReturnStatement(returnStatement)
    }

    override fun visitInIterationStatement(inIterationStatement: InIterationStatement) {
        emitInIterationStatement(inIterationStatement)
    }

    override fun visitUseStatement(useStatement: UseStatement) {
        emitUseStatement(useStatement)
    }

    override fun visitStatement(statement: Statement) {
        val expr = statement.expr
        if (expr is WithExpr) {
            emitWithStatement(expr)
            return
        }
        super.visitStatement(statement)
    }

    override fun visitThisExpr(thisExpr: ThisExpr) {
        // Inside a lambda that captured the receiver, `this` is the copy it captured.
        buffer.append(capturedThisName())
    }

    override fun visitCharLiteral(charLiteral: CharLiteral) {
        emitCharLiteral(charLiteral)
    }

    override fun visitInterpolatedStringLiteral(interpolatedStringLiteral: InterpolatedStringLiteral) {
        emitInterpolatedStringLiteral(interpolatedStringLiteral)
    }

    override fun visitIfExpr(ifExpr: IfExpr) {
        emitIfExpr(ifExpr)
    }

    override fun visitLambdaExpr(lambdaExpr: LambdaExpr) {
        emitLambdaExpr(lambdaExpr)
    }

    override fun visitPlaceAssignmentExpr(placeAssignmentExpr: PlaceAssignmentExpr) {
        emitPlaceAssignmentExpr(placeAssignmentExpr)
    }

    override fun visitWithExpr(withExpr: WithExpr) {
        throw UnsupportedConstruct(
            withExpr,
            "a `with` builder used as a value (only a statement `recv with { ... }` is lowered)",
            targetName,
        )
    }

    override fun visitStructDecl(structDecl: StructDecl) {
        emitStructDecl(structDecl)
    }



    override fun visitBinaryExpr(binaryExpr: BinaryExpr) {
        emitBinaryExpr(binaryExpr)
    }


    override fun visitAssignmentExpr(assignmentExpr: AssignmentExpr) {
        emitAssignmentExpr(assignmentExpr)
    }

    /**
     * The call's arguments in parameter order (see [NamedArguments]). A
     * method callee resolves through the receiver's class when known, else
     * by simple name when every declaration of it agrees; a call with names
     * that cannot be bound is refused, never silently reordered.
     */
    internal fun boundArguments(functionCallExpr: FunctionCallExpr): List<Expr> {
        val nameExpr = functionCallExpr.name
        val calleeName: String
        val parameterNames: List<String>?
        val defaults: List<FunctionDeclParameterExpr>?
        if (nameExpr is MemberAccessExpr) {
            calleeName = (nameExpr.member as? Identifier)?.value ?: "_anon"
            val recvType = receiverTypeOf(nameExpr.origin)
            parameterNames = methodParamNames["$recvType.$calleeName"]
                ?: methodParamNamesBySimpleName[calleeName]?.singleOrNull()
            defaults = methodParamDefaults["$recvType.$calleeName"]
                ?: methodParamDefaultsBySimpleName[calleeName]?.singleOrNull()
        } else {
            calleeName = functionLikeName(nameExpr)
            val cls = currentMethodClass
            val isClassMethod = cls != null && methodsByClass[cls]?.contains(calleeName) == true
            parameterNames = if (isClassMethod) {
                methodParamNames["$cls.$calleeName"]
            } else {
                functionParamNames[calleeName]
            }
            defaults = if (isClassMethod) {
                methodParamDefaults["$cls.$calleeName"]
            } else {
                functionParamDefaults[calleeName]
            }
        }
        if (defaults != null) {
            val slots = arrayOfNulls<Expr>(defaults.size)
            functionCallExpr.positionalParameters.forEachIndexed { index, arg ->
                if (index >= slots.size) {
                    throw IllegalStateException("Call to '$calleeName' has more arguments than parameters")
                }
                slots[index] = arg.value
            }
            functionCallExpr.namedParameters.forEach { named ->
                val index = defaults.indexOfFirst { it.name.value == named.name.value }
                if (index < 0) {
                    throw IllegalStateException("Call to '$calleeName' names no parameter '${named.name.value}'")
                }
                if (slots[index] != null) {
                    throw IllegalStateException("Call to '$calleeName' gives parameter '${named.name.value}' twice")
                }
                slots[index] = named.value
            }
            // A missing slot is the callee's own default parameter, applied by JS on undefined.
            return slots.map { it ?: Identifier("undefined") }
        }
        return when (val binding = NamedArguments.bind(functionCallExpr, calleeName, parameterNames)) {
            is NamedArguments.Binding.Ordered -> binding.arguments
            is NamedArguments.Binding.Unbound -> throw IllegalStateException(binding.message)
        }
    }

    /** A method call `receiver.method(args)`: a builtin's rewrite, a helper for a magic type's body, or a plain method call. */
    internal fun emitMethodCall(call: FunctionCallExpr, nameExpr: MemberAccessExpr, args: List<Expr>) {
        val methodName = (nameExpr.member as? Identifier)?.value ?: "_anon"
        val recvType = receiverTypeOf(nameExpr.origin)

        // `Result.success(v)` and `Result.error(e)` are compiler-known factories (D39).
        val originName = (nameExpr.origin as? Identifier)?.value
        if (originName == "Result" && !userClassNames.contains("Result") &&
            (methodName == "success" || methodName == "error")
        ) {
            buffer.append(if (methodName == "success") "kira_ok(" else "kira_err(")
            args.forEachIndexed { index, arg ->
                if (index > 0) buffer.append(", ")
                emitCallArgument(arg)
            }
            buffer.append(")")
            return
        }

        // Str is a JS primitive: rewrite to kira_str_* helpers.
        if (recvType != null && isStrType(recvType) && methodName in strMethods) {
            buffer.append("kira_str_")
            buffer.append(methodName)
            buffer.append("(")
            nameExpr.origin.accept(this)
            args.forEach { arg ->
                buffer.append(", ")
                arg.accept(this)
            }
            buffer.append(")")
            return
        }

        // Num scalars are JS numbers: conversions are identity, abs is Math.abs.
        if (recvType != null && isNumScalar(recvType) && methodName in numMethods) {
            val helper = when (methodName) {
                "toInt32" -> "kira_num_toInt32"
                "toInt64" -> "kira_num_toInt64"
                "toFloat32" -> "kira_num_toFloat32"
                "toFloat64" -> "kira_num_toFloat64"
                "abs" -> "Math.abs"
                else -> null
            }
            if (helper != null) {
                buffer.append(helper)
                buffer.append("(")
                nameExpr.origin.accept(this)
                buffer.append(")")
                return
            }
        }

        // Arr is a JS Array: size/get/set/contains/clone rewrite to array ops.
        if (recvType == "Arr") {
            when (methodName) {
                "get" -> {
                    buffer.append("kira_value_copy(")
                    nameExpr.origin.accept(this)
                    buffer.append("[")
                    args.getOrNull(0)?.accept(this)
                    buffer.append("])")
                    return
                }
                "size" -> {
                    nameExpr.origin.accept(this)
                    buffer.append(".length")
                    return
                }
                "isEmpty" -> {
                    nameExpr.origin.accept(this)
                    buffer.append(".length === 0")
                    return
                }
                "contains" -> {
                    nameExpr.origin.accept(this)
                    buffer.append(".includes(")
                    args.getOrNull(0)?.accept(this)
                    buffer.append(")")
                    return
                }
                "clone" -> {
                    buffer.append("kira_value_copy(")
                    nameExpr.origin.accept(this)
                    buffer.append(")")
                    return
                }
                "set" -> {
                    buffer.append("(")
                    nameExpr.origin.accept(this)
                    buffer.append("[")
                    args.getOrNull(0)?.accept(this)
                    buffer.append("] = ")
                    buffer.append("kira_value_copy(")
                    args.getOrNull(1)?.accept(this)
                    buffer.append("))")
                    return
                }
            }
        }

        // A magic type's body comes after the builtin lowerings above. A tuple is not one: its runtime class has the member.
        val bodied = recvType?.let { compilationUnit.bodiedMagicMember(it, methodName) }
        if (bodied != null && Builtins.tupleArity(bodied.owner) == null) {
            emitMagicHelperCall(call = call, member = bodied, receiver = nameExpr.origin, args = args)
            return
        }

        // Natural dispatch: user classes, runtime container classes, tuples,
        // and erased trait receivers all lower to a plain method call.
        nameExpr.origin.accept(this)
        buffer.append(".")
        buffer.append(methodName)
        buffer.append("(")
        args.forEachIndexed { i, arg ->
            if (i > 0) buffer.append(", ")
            emitCallArgument(arg)
        }
        buffer.append(")")
        return
    }

    /**
     * A call of a member with a body on a magic type with no builtin lowering: the body is emitted
     * once as `Owner_member(self, args)`. Only a stdlib magic type has a runtime behind it.
     */
    internal fun emitMagicHelperCall(call: FunctionCallExpr, member: CompilationUnit.BodiedMagicMember, receiver: Expr, args: List<Expr>) {
        if (!member.stdlib) {
            throw UnsupportedConstruct(call, "a method written in Kira on the magic type '${member.owner}' ('${member.name}'), a type the program declares, which no runtime backs", targetName)
        }
        requestMagicHelper(member)
        buffer.append(magicHelperName(member))
        buffer.append("(")
        receiver.accept(this)
        args.forEach { arg ->
            buffer.append(", ")
            emitCallArgument(arg)
        }
        buffer.append(")")
    }

    internal fun magicHelperName(member: CompilationUnit.BodiedMagicMember): String = "${member.owner}_${member.name}"

    internal fun requestMagicHelper(member: CompilationUnit.BodiedMagicMember) {
        if (requestedMagicHelpers.add(magicHelperName(member))) {
            pendingMagicHelpers.addLast(member)
        }
    }

    internal fun emitPendingMagicHelpers() {
        while (pendingMagicHelpers.isNotEmpty()) {
            emitMagicHelper(pendingMagicHelpers.removeFirst())
        }
    }

    /** One helper: the body of a magic type's member, `self` its receiver, the members of that type called on it. */
    internal fun emitMagicHelper(member: CompilationUnit.BodiedMagicMember) {
        val decl = member.decl
        buffer.append("function ")
        buffer.append(magicHelperName(member))
        buffer.append("(self")
        decl.def.parameters.forEach { param ->
            buffer.append(", ")
            buffer.append(param.name.value)
        }
        buffer.appendLine(") {")
        val savedSelf = magicSelfType
        magicSelfType = member.owner
        knownValueTypes["self"] = member.owner
        decl.def.parameters.forEach { param ->
            knownValueTypes[param.name.value] = typeNameOf(param.typeSpecifier)
        }
        indentLevel++
        decl.def.body!!.forEach { it.accept(this) }
        indentLevel--
        decl.def.parameters.forEach { param -> knownValueTypes.remove(param.name.value) }
        knownValueTypes.remove("self")
        magicSelfType = savedSelf
        appendIndentedLine("}")
        buffer.appendLine()
    }

    override fun visitFunctionCallExpr(functionCallExpr: FunctionCallExpr) {
        emitFunctionCallExpr(functionCallExpr)
    }

    override fun visitIntrinsicExpr(intrinsicExpr: IntrinsicExpr) {
        emitIntrinsicExpr(intrinsicExpr)
    }

    override fun visitCompoundAssignmentExpr(compoundAssignmentExpr: CompoundAssignmentExpr) {
        emitCompoundAssignmentExpr(compoundAssignmentExpr)
    }

    override fun visitFunctionParameterExpr(functionDeclParameterExpr: FunctionDeclParameterExpr) {
        emitFunctionParameterExpr(functionDeclParameterExpr)
    }

    override fun visitMemberAccessExpr(memberAccessExpr: MemberAccessExpr) {
        emitMemberAccessExpr(memberAccessExpr)
    }

    override fun visitIdentifier(identifier: Identifier) {
        emitIdentifier(identifier)
    }


    override fun visitRangeExpr(rangeExpr: RangeExpr) {
        emitRangeExpr(rangeExpr)
    }

    override fun visitArrayIndexExpr(arrayIndexExpr: ArrayIndexExpr) {
        emitArrayIndexExpr(arrayIndexExpr)
    }

    override fun visitThrowExpr(throwExpr: ThrowExpr) {
        emitThrowExpr(throwExpr)
    }

    override fun visitTryExpr(tryExpr: TryExpr) {
        emitTryExpr(tryExpr)
    }

    override fun visitObjectInitExpr(objectInitExpr: ObjectInitExpr) {
        emitObjectInitExpr(objectInitExpr)
    }


    override fun visitTypeCastExpr(typeCastExpr: TypeCastExpr) {
        emitTypeCastExpr(typeCastExpr)
    }





    override fun visitIntegerLiteral(integerLiteral: IntegerLiteral) {
        emitIntegerLiteral(integerLiteral)
    }

    override fun visitStringLiteral(stringLiteral: StringLiteral) {
        emitStringLiteral(stringLiteral)
    }


    override fun visitFunctionDefExpr(functionDefExpr: FunctionDefExpr) {
        emitFunctionDefExpr(functionDefExpr)
    }

    override fun visitBuilderExpr(builderExpr: BuilderExpr) {
        emitBuilderExpr(builderExpr)
    }


    override fun visitType(type: Type) {
        emitType(type)
    }

    /** True when [expr] is the stdlib `null` global (or the legacy null literal). */
    internal fun isNullValue(expr: Expr): Boolean {
        return expr is NullLiteral || (expr is Identifier && expr.value == "null")
    }

    /** Stdlib methods that already hand back a `Maybe`, keyed by receiver type. */
    internal val maybeReturningMethods = mapOf(
        "Map" to setOf("get", "remove"),
        "Stack" to setOf("pop", "peek"),
        "Queue" to setOf("dequeue", "peek"),
        "Deque" to setOf("popFront", "popBack")
    )

    /** True when [expr] already evaluates to a `Maybe`, so wrapping would nest one. */
    internal fun producesMaybe(expr: Expr): Boolean {
        if (receiverTypeOf(expr) == "Maybe") return true
        val call = expr as? FunctionCallExpr ?: return false
        val member = call.name as? MemberAccessExpr ?: return false
        val method = (member.member as? Identifier)?.value ?: return false
        val recv = receiverTypeOf(member.origin) ?: return false
        return maybeReturningMethods[recv]?.contains(method) == true
    }

    override fun visitVariableDecl(variableDecl: VariableDecl) {
        emitVariableDecl(variableDecl)
    }

    override fun visitFunctionDecl(functionDecl: FunctionDecl) {
        emitFunctionDecl(functionDecl)
    }

    override fun visitClassDecl(classDecl: ClassDecl) {
        emitClassDecl(classDecl)
    }

    override fun visitModuleDecl(moduleDecl: ModuleDecl) {
        emitModuleDecl(moduleDecl)
    }

    override fun visitTraitDecl(traitDecl: TraitDecl) {
        emitTraitDecl(traitDecl)
    }

    override fun visitTypeAliasDecl(typeAliasDecl: TypeAliasDecl) {
        emitTypeAliasDecl(typeAliasDecl)
    }
}
