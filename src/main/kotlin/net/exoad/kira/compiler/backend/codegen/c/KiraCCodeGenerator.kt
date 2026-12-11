package net.exoad.kira.compiler.backend.codegen.c

import net.exoad.kira.compiler.CompilationUnit
import net.exoad.kira.compiler.analysis.types.TypedProgram
import net.exoad.kira.compiler.analysis.types.TypeDiagnostic
import net.exoad.kira.compiler.analysis.types.typer.KiraTyper
import net.exoad.kira.compiler.analysis.types.typer.TyperMode
import net.exoad.kira.compiler.analysis.types.typer.TyperOptions
import net.exoad.kira.compiler.backend.codegen.HalfOpenSyntax
import net.exoad.kira.compiler.backend.codegen.KiraCodeGenerator
import net.exoad.kira.compiler.backend.codegen.MinifyLanguage
import net.exoad.kira.compiler.backend.codegen.ModuleFunctionScopes
import net.exoad.kira.compiler.backend.codegen.OutputMinifier
import net.exoad.kira.compiler.backend.codegen.StdlibLayout
import net.exoad.kira.compiler.frontend.parser.ast.ASTNode
import net.exoad.kira.compiler.frontend.parser.ast.RootASTNode
import net.exoad.kira.compiler.frontend.parser.ast.UnsupportedConstruct
import net.exoad.kira.compiler.frontend.parser.ast.declarations.*
import net.exoad.kira.compiler.frontend.parser.ast.elements.BinaryOp
import net.exoad.kira.compiler.frontend.parser.ast.elements.Identifier
import net.exoad.kira.compiler.frontend.parser.ast.elements.Type
import net.exoad.kira.compiler.frontend.parser.ast.elements.UnaryOp
import net.exoad.kira.compiler.frontend.parser.ast.expressions.*
import net.exoad.kira.compiler.frontend.parser.ast.literals.*
import net.exoad.kira.compiler.frontend.parser.ast.statements.*
import net.exoad.kira.core.NamedArguments
import net.exoad.kira.core.OperatorIntrinsics
import net.exoad.kira.core.intrinsics.ExternIntrinsic
import net.exoad.kira.source.SourceContext
import java.io.File
import java.nio.file.Files

/**
 * Baseline C backend.
 *
 * Emits one translation unit:
 *  1. Jack-style runtime prelude (shared types + print helpers)
 *  2. User / non-magic declarations only: `@_magic` and `kira:*` stdlib
 *     bodies are skipped; their types already live in the prelude
 *
 * Formatting follows Jack's C style guide: Allman braces, PascalCase types,
 * camelCase functions.
 */
class KiraCCodeGenerator(override val compilationUnit: CompilationUnit) : KiraCodeGenerator(compilationUnit) {
    companion object {
        /** Layer 0: cupup-style compiler bundle substrate (mangle hooks). */
        const val BUNDLE_FILE = "c_bundle.h"
        /** Layer 1: Kira facade types + thin Arr/Map runtime. */
        const val TEMPLATE_FILE = "c_generator.c"
        const val DEFAULT_OUTPUT = "out.kira.c"
        /** C keywords: never renamed by the minifier. */
        internal val C_KEYWORDS = setOf(
            "auto", "break", "case", "char", "const", "continue", "default", "do",
            "double", "else", "enum", "extern", "float", "for", "goto", "if",
            "inline", "int", "long", "register", "restrict", "return", "short",
            "signed", "sizeof", "static", "struct", "switch", "typedef", "union",
            "unsigned", "void", "volatile", "while", "_Bool", "_Complex",
            "_Imaginary", "_Alignas", "_Alignof", "_Atomic", "_Generic",
            "_Noreturn", "_Static_assert", "_Thread_local",
        )
        fun fetchBundleFileContents(sources: List<String>): String {
            // The stdlib owns its runtime: kira/c/ sits next to the modules
            // (see StdlibLayout). Resources remain a fallback for packaged jars.
            val fromStdlib = StdlibLayout.cFile(BUNDLE_FILE, sources)
            val resource = KiraCCodeGenerator::class.java.getResource("/$BUNDLE_FILE")
                ?: KiraCCodeGenerator::class.java.getResource(BUNDLE_FILE)
            return fromStdlib?.let { Files.readString(it) }
                ?: resource?.readText()
                ?: File("src/main/resources/$BUNDLE_FILE").readText()
        }

        fun fetchTemplateFileContents(sources: List<String>): String {
            val fromStdlib = StdlibLayout.cFile(TEMPLATE_FILE, sources)
            val resource = KiraCCodeGenerator::class.java.getResource("/$TEMPLATE_FILE")
                ?: KiraCCodeGenerator::class.java.getResource(TEMPLATE_FILE)
            return fromStdlib?.let { Files.readString(it) }
                ?: resource?.readText()
                ?: File("src/main/resources/$TEMPLATE_FILE").readText()
        }
    }

    override val targetName = "C"
    override val defaultOutput: String = DEFAULT_OUTPUT
    override val lowersOmittedDefaults: Boolean get() = true

    internal val magicBindings by lazy { CMagicBindingTable(compilationUnit.options.stdlibSources) }

    /**
     * User-declared identifiers that the minifier may rename in the emitted
     * user layer. Registered at the exact points where codegen creates names,
     * so the set is always precisely what was emitted (missing a name only
     * leaves it readable; never breaks the build).
     */
    internal val userSymbols = linkedSetOf<String>()
    internal val requiredIncludes = linkedSetOf<String>()
    /** The typer's result for this emit. Null until [buildTranslationUnit] runs it. */
    internal var typedProgram: TypedProgram? = null
    /**
     * The typer's findings for this emit, for the CLI to report: the C backend lowers a
     * program that carries them, so they are rendered and the exit code stays 0, the JS
     * backend's contract (ADR 0003) on the C target, unlike py and cpp, which fail on an
     * ERROR. Empty before an emit.
     */
    internal fun typerFindings(): List<TypeDiagnostic> = typedProgram?.diagnostics.orEmpty()
    /**
     * Which function names each module's calls reach before the ambient
     * magic names (its own members, then its `use`d modules' `pub` ones).
     * Lazy, because method bodies are emitted before the prototype pass that
     * fills [functionParamNames], so that table cannot serve the call side.
     */
    internal val functionScopes: ModuleFunctionScopes by lazy {
        ModuleFunctionScopes.collect(compilationUnit) { isMagicDecl(it) }
    }
    /**
     * The module whose code is being emitted, so a call in it resolves in
     * that module's scope. Set at every top-level declaration and at each
     * source of the final walk; null only outside any module's code, where
     * a call falls back to the binding table.
     */
    internal var callerModuleUri: String? = null
    /**
     * The C symbols the magic tables lower calls to (`floor`, `fmin`,
     * `kira_assert`, ...) and the magic names they lower (`abs`, `min`,
     * `assert`, ...). A user function may carry one of these as its Kira
     * name (a private `fx floor` in `app:util`, an Int32 `fx abs`), but its
     * C definition may not: see [userFunctionCName].
     */
    internal val cReservedFunctionNames: Set<String> by lazy {
        magicBindings.symbols() + CIntrinsicsTable.symbols() +
            magicBindings.names() + CIntrinsicsTable.names()
    }
    internal val opaqueTypes by lazy {
        compilationUnit.collectIntrinsicMarkedTypeNames("_opaque") +
            compilationUnit.allOpaqueTypes()
    }
    internal val externFunctions by lazy {
        compilationUnit.allExternFunctions()
    }
    /** Simple name -> Kira type name for print-format heuristics in the current unit. */
    internal val knownValueTypes = mutableMapOf<String, String>()
    /** The magic type whose body is being emitted as a helper, or null: `this` and a bare member call there name `self`. */
    internal var magicSelfType: String? = null
    /** Helpers called so far whose definition is not written yet, and the names of all of them. */
    internal val pendingMagicHelpers = ArrayDeque<CompilationUnit.BodiedMagicMember>()
    internal val requestedMagicHelpers = mutableSetOf<String>()
    internal val magicHelperPrototypes = mutableListOf<String>()
    /**
     * Simple name -> Kira type arguments of a container-typed value
     * (`entries: Map<Str, Int32>` records `[Str, Int32]`).
     *
     * Containers erase to `KiraSlot` in C, so this is what lets codegen cast a
     * slot back to the element type the program declared.
     */
    internal val containerTypeArgs = mutableMapOf<String, List<String>>()
    /**
     * Class methods lowered as free functions: mangledName -> return type.
     * Call site: `recv.method(args)` becomes `Class_method(&recv, args)`.
     */
    internal val methodReturnTypes = mutableMapOf<String, String>()
    /** Simple method name -> list of (className, mangledName) for call-site resolution. */
    internal val methodsBySimpleName = mutableMapOf<String, MutableList<Pair<String, String>>>()
    /** Class field name -> field type (best-effort; last writer wins on collisions). */
    internal val fieldTypes = mutableMapOf<String, String>()
    internal var currentModuleUri: String? = null
    internal var emittingClassMembers = false
    /** When emitting a method body, the receiver type name (for bare field refs). */
    internal var currentMethodClass: String? = null
    /** The C name a bare field is reached through: `this` in a method, `self` in a factory. */
    internal var fieldReceiverName = "this"
    /** Whether that receiver is a pointer (`Class* self`) or a value (`Struct self`). */
    internal var fieldReceiverArrow = true
    /** True while emitting the `.member` side of MemberAccess: no this-> rewrite. */
    internal var suppressThisRewrite = false

    /**
     * Generic class templates keyed by base name (`Box` for `class Box<T>`).
     * Specialized forms are emitted on demand from call/init sites.
     */
    internal val genericClassTemplates = mutableMapOf<String, ClassDecl>()
    /** Generic value-struct templates keyed by base name (`Boxed` for `struct Boxed<T>`). */
    internal val genericStructTemplates = mutableMapOf<String, StructDecl>()
    /** Generic free-function templates keyed by function name (`id` for `fx id<T>`). */
    internal val genericFunctionTemplates = mutableMapOf<String, FunctionDecl>()
    /** Requested class specializations: mangled name -> (template, type-arg names). */
    internal val classSpecializations = linkedMapOf<String, Pair<ClassDecl, List<String>>>()
    /** Requested value-struct specializations: mangled name -> (template, type-arg names). */
    internal val structSpecializations = linkedMapOf<String, Pair<StructDecl, List<String>>>()
    /** Requested function specializations: mangled name -> (template, type-arg names). */
    internal val functionSpecializations = linkedMapOf<String, Pair<FunctionDecl, List<String>>>()
    /**
     * Active type-parameter substitution while emitting a monomorphized body
     * (`T` -> `Int32`). Empty outside specialized emission.
     */
    internal var typeSubst: Map<String, String> = emptyMap()

    /** User-defined (non-magic) class names. These get ARC heap allocation. */
    internal val userClassNames = mutableSetOf<String>()
    /** User class name -> ordered list of (fieldName, fieldType) for init lowering. */
    internal val userClassFields = mutableMapOf<String, List<Pair<String, String>>>()
    /** User class name -> each field's declared value, in field order, for a construction that omits trailing fields. */
    internal val userClassDefaults = mutableMapOf<String, List<Expr?>>()
    /** Non-generic user `struct` names, their fields and their declared field values. */
    internal val structNames = mutableSetOf<String>()
    internal val structFields = mutableMapOf<String, List<Pair<String, String>>>()
    internal val structDefaults = mutableMapOf<String, List<Expr?>>()
    /**
     * Stack of ARC scopes, innermost last. Each holds the class-typed locals
     * declared directly in that block, so a release lands inside the C block
     * that declared the variable rather than at function scope.
     */
    internal val arcScopes = ArrayDeque<MutableList<Pair<String, String>>>()

    /** Collect non-magic user classes (concrete + specialized) for ARC lowering. */
    internal fun collectUserClasses() {
        eachClassDecl { decl ->
            val base = baseTypeNameOf(decl.name)
            if (isMagicDecl(decl) || isOpaqueTypeName(base)) return@eachClassDecl
            userClassNames.add(base)
            val fields = decl.members.filterIsInstance<VariableDecl>().map { field ->
                field.name.value to typeNameOf(field.type)
            }
            userClassFields[base] = fields
            userClassDefaults[base] = decl.members.filterIsInstance<VariableDecl>().map { it.value }
        }
        classSpecializations.keys.forEach { userClassNames.add(it) }
    }

    internal fun pushArcScope() {
        arcScopes.addLast(mutableListOf())
    }

    /** Register a class-typed local in the innermost open scope. */
    internal fun registerArcLocal(name: String, className: String) {
        arcScopes.lastOrNull()?.add(name to className)
    }

    /** Containers that own heap storage and must be disposed at scope end. */
    internal val disposableContainers = setOf("List", "Map", "Set", "Stack", "Queue", "Deque")

    /**
     * Emit the cleanup for one scope entry. Class references are refcounted;
     * containers own a buffer and are disposed. `Arr` is deliberately absent;
     * an Arr literal points at a stack compound literal, so freeing it by type
     * alone would be wrong.
     */
    internal fun emitArcRelease(name: String, kind: String) {
        if (kind in disposableContainers) {
            appendIndented(kind)
            buffer.append("_dispose(&")
            buffer.append(cName(name))
            buffer.appendLine(");")
            return
        }
        appendIndented("kira_rc_release(")
        buffer.append(cName(name))
        buffer.appendLine(");")
    }

    /**
     * Close the innermost scope, releasing its locals in reverse declaration
     * order. [exclude] names a local whose ownership is moving out (a returned
     * value), so it must survive.
     *
     * When the block already ended in `return`, the return path emitted its own
     * releases; emitting again here would be unreachable code (and a second
     * release on any path that did reach it).
     */
    internal fun popArcScope(exclude: String? = null, terminated: Boolean = false) {
        val scope = arcScopes.removeLastOrNull() ?: return
        if (terminated) return
        scope.asReversed().forEach { (name, kind) ->
            if (name != exclude) emitArcRelease(name, kind)
        }
    }

    /** True when [statements] ends in a `return`, so control cannot fall through. */
    internal fun endsWithReturn(statements: List<Statement>?): Boolean {
        val last = statements?.lastOrNull() ?: return false
        return last is ReturnStatement || last.expr is ReturnStatement
    }

    /**
     * Releases for every open scope, innermost first, *without* popping:
     * used just before an early `return`, where the C block braces have not
     * been closed yet.
     */
    internal fun emitArcReleasesBeforeReturn(exclude: String?) {
        arcScopes.asReversed().forEach { scope ->
            scope.asReversed().forEach { (name, kind) ->
                if (name != exclude) emitArcRelease(name, kind)
            }
        }
    }

    /** True when [expr] is a bare reference we do not own (needs a retain to store). */
    internal fun isBorrowedRef(expr: Expr): Boolean {
        return expr is Identifier || expr is MemberAccessExpr
    }

    /** The scope-tracked local a return statement hands ownership of, if any. */
    internal fun returnedArcLocal(expr: Expr): String? {
        val name = (expr as? Identifier)?.value ?: return null
        return if (arcScopes.any { scope -> scope.any { it.first == name } }) name else null
    }

    /** One trait method signature, with concrete (resolved) param and return types. */
    internal data class TraitMethodSig(
        val name: String,
        val params: List<String>,
        val returnType: String,
        val paramNames: List<String> = emptyList(),
    )

    /** Non-generic user trait names (lower to by-value interface structs). */
    internal val traitNames = mutableSetOf<String>()
    /** Trait name -> ordered method signatures (flattened with trait ancestors). */
    internal val traitMethodSigs = mutableMapOf<String, List<TraitMethodSig>>()
    /** Class name -> trait names it implements (transitively through trait parents). */
    internal val classTraits = mutableMapOf<String, MutableList<String>>()
    /** Mangled method name -> parameter type names, for call-site trait coercion. */
    internal val methodParamTypes = mutableMapOf<String, List<String>>()

    /** Mangled method name -> Kira parameter names, for binding named arguments. */
    internal val methodParamNames = mutableMapOf<String, List<String>>()

    /** Free function name (Kira or specialized) -> Kira parameter names. */
    internal val functionParamNames = mutableMapOf<String, List<String>>()
    /** Free/specialized function name -> parameter type names, for call-site trait coercion. */
    internal val functionParamTypes = mutableMapOf<String, List<String>>()
    /** Return type of the function/method body currently being emitted. */
    internal var currentReturnType: String? = null

    /**
     * Discover user traits, their flattened method sets, and which classes
     * implement them (via the class parent list). Generic traits are skipped
     * for now: they are used by magic prelude classes, never lowered here.
     */
    internal fun collectTraits() {
        val rawTraits = linkedMapOf<String, TraitDecl>()
        compilationUnit.allSources().forEach { source ->
            if (shouldSkipSource(source)) return@forEach
            source.ast.statements.forEach { stmt ->
                val expr: Any? = when (stmt) {
                    is TraitDecl -> stmt
                    is Statement -> stmt.expr
                    else -> null
                }
                if (expr is TraitDecl && !isMagicDecl(expr)) {
                    val base = baseTypeNameOf(expr.name)
                    if (base !in rawTraits) rawTraits[base] = expr
                }
            }
        }

        fun flattenTrait(t: TraitDecl): List<TraitMethodSig> {
            val out = mutableListOf<TraitMethodSig>()
            t.parents.forEach { parent ->
                rawTraits[baseTypeNameOf(parent)]?.let { out.addAll(flattenTrait(it)) }
            }
            // Trait members are signature declarations (no body), so isStub()
            // is true by design; include every member regardless.
            t.members.forEach { member ->
                out.add(
                    TraitMethodSig(
                        functionLikeName(member.name),
                        member.def.parameters.map { typeNameOf(it.typeSpecifier) },
                        typeNameOf(member.def.returnTypeSpecifier),
                        member.def.parameters.map { it.name.value },
                    )
                )
            }
            return out
        }

        rawTraits.forEach { (name, decl) ->
            traitNames.add(name)
            traitMethodSigs[name] = flattenTrait(decl)
        }

        eachClassDecl { decl ->
            val className = typeNameOf(decl.name)
            decl.parents.forEach { parent ->
                val parentBase = baseTypeNameOf(parent)
                if (parentBase in traitNames) {
                    classTraits.getOrPut(className) { mutableListOf() }.add(parentBase)
                }
            }
        }

        // Transitive: implementing trait T also satisfies T's trait parents.
        fun addAncestors(trait: String, seen: MutableSet<String>) {
            rawTraits[trait]?.parents?.forEach { parent ->
                val parentBase = baseTypeNameOf(parent)
                if (parentBase in traitNames && seen.add(parentBase)) {
                    classTraits.forEach { (cls, traits) ->
                        if (trait in traits && parentBase !in traits) traits.add(parentBase)
                    }
                    addAncestors(parentBase, seen)
                }
            }
        }
        traitNames.toList().forEach { addAncestors(it, mutableSetOf()) }
    }

    /** Emit trait interface structs + vtable structs (no trampolines yet). */
    internal fun emitTraitStructs() {
        traitNames.sorted().forEach { trait ->
            val sigs = traitMethodSigs[trait] ?: return@forEach
            if (sigs.isEmpty()) return@forEach
            buffer.appendLine("typedef struct $trait $trait;")
            buffer.appendLine("typedef struct ${trait}VTable ${trait}VTable;")
            buffer.appendLine("struct ${trait}VTable")
            buffer.appendLine("{")
            indentLevel++
            sigs.forEach { sig ->
                appendIndented("")
                buffer.append(mapTypeName(sig.returnType))
                buffer.append(" (*")
                buffer.append(sig.name)
                buffer.appendLine(")(void* self);")
            }
            indentLevel--
            buffer.appendLine("};")
            buffer.appendLine()
            buffer.appendLine("struct $trait")
            buffer.appendLine("{")
            indentLevel++
            appendIndentedLine("void* data;")
            appendIndented("")
            buffer.append(trait)
            buffer.appendLine("VTable* vtable;")
            indentLevel--
            buffer.appendLine("};")
            buffer.appendLine()
        }
    }

    /**
     * Emit per (class, trait) trampolines + static vtables. Must run after
     * emitFunctionPrototypes so every class method is registered. Also
     * validates that the class actually provides every trait method.
     */
    internal fun emitTraitTables() {
        classTraits.forEach { (className, traits) ->
            traits.distinct().sorted().forEach { trait ->
                val sigs = traitMethodSigs[trait] ?: return@forEach
                if (sigs.isEmpty()) return@forEach
                sigs.forEach { sig ->
                    if (resolveMethodMangled(sig.name, className) == null) {
                        throw IllegalStateException(
                            "Class '$className' implements trait '$trait' but is missing method '${sig.name}'"
                        )
                    }
                }
                sigs.forEach { sig ->
                    val mangled = resolveMethodMangled(sig.name, className)!!
                    appendIndented("static ")
                    buffer.append(mapTypeName(sig.returnType))
                    buffer.append(" ${trait}_${sig.name}_tramp_$className(void* self")
                    sig.params.forEach { param ->
                        buffer.append(", ")
                        buffer.append(mapTypeName(param))
                        buffer.append(" arg${sig.params.indexOf(param)}")
                    }
                    buffer.append(") { return ")
                    buffer.append(mangled)
                    buffer.append("(($className*)self")
                    sig.params.forEachIndexed { i, _ -> buffer.append(", arg$i") }
                    buffer.appendLine("); }")
                }
                appendIndented("static ${trait}VTable ${trait}_vtable_$className = { ")
                buffer.append(sigs.joinToString(", ") { "${trait}_${it.name}_tramp_$className" })
                buffer.appendLine(" };")
            }
        }
    }

    /**
     * Emit an expression, wrapping it in `(Trait){ .data = expr, .vtable = &Trait_vtable_Class }`
     * when the declared target type is a trait and the expression is a class
     * value of a type implementing it.
     */
    internal fun emitCoercedTraitValue(expr: Expr, declaredType: String) {
        val argType = receiverTypeOf(expr)
        val implTraits = argType?.let { classTraits[it] }
        if (declaredType in traitNames && implTraits != null && declaredType in implTraits) {
            buffer.append("((")
            buffer.append(declaredType)
            buffer.append("){ .data = ")
            expr.accept(this)
            buffer.append(", .vtable = &")
            buffer.append(declaredType)
            buffer.append("_vtable_")
            buffer.append(argType)
            buffer.append(" })")
        } else {
            expr.accept(this)
        }
    }

    /** Minify + obfuscate the user layer, keeping the prelude untouched. */
    override fun minifyWritten(source: String): String {
        val marker = "#endif /* KIRA_RUNTIME_H */"
        val idx = source.lastIndexOf(marker)
        require(idx >= 0) { "C prelude end marker not found in emitted source" }
        val cut = idx + marker.length
        val prelude = source.substring(0, cut)
        val user = source.substring(cut)
        val reserved = OutputMinifier.extractIdentifiers(fetchBundleFileContents(compilationUnit.options.stdlibSources)) +
            OutputMinifier.extractIdentifiers(fetchTemplateFileContents(compilationUnit.options.stdlibSources)) +
            C_KEYWORDS + externFunctions.values + opaqueTypes + setOf("main", "this", "_empty")
        val rename = OutputMinifier.buildRenameMap(collectUserSymbols(), reserved)
        return prelude + "\n" + OutputMinifier.minify(MinifyLanguage.C, user, rename)
    }

    /**
     * Every identifier codegen created while emitting the user layer: module
     * surface names plus the composed forms (mangled methods, specializations,
     * vtable / trampoline names) the emitter actually wrote.
     */
    internal fun collectUserSymbols(): Set<String> {
        userSymbols.addAll(userClassNames)
        userSymbols.addAll(methodReturnTypes.keys)
        userSymbols.addAll(classSpecializations.keys)
        userSymbols.addAll(functionSpecializations.keys)
        traitNames.forEach { trait ->
            userSymbols.add(trait)
            userSymbols.add("${trait}VTable")
        }
        classTraits.forEach { (cls, traits) ->
            traits.distinct().forEach { trait ->
                traitMethodSigs[trait]?.forEach { sig ->
                    userSymbols.add("${trait}_${sig.name}_tramp_$cls")
                }
                userSymbols.add("${trait}_vtable_$cls")
            }
        }
        return userSymbols.toSet()
    }

    override fun buildTranslationUnit(): String {
        // The C backend types the program here, the way py, cpp and JS do. Its diagnostics are
        // reported by the CLI and never fail emit (ADR 0005); a finding the C lowering cannot
        // honour is refused where it is written.
        typedProgram = KiraTyper.run(
            compilationUnit, TyperMode.STRICT,
            TyperOptions(withFold = true, target = "c", lowersWith = true),
        )
        // Cupup-style layering: substrate first, then facade/runtime, then user.
        // Layer 0: compiler bundle (fixed-width types + named hooks)
        buffer.appendLine(fetchBundleFileContents(compilationUnit.options.stdlibSources).trimEnd())
        buffer.appendLine()
        // Layer 1: Kira-facing typedefs + thin collections
        buffer.appendLine(fetchTemplateFileContents(compilationUnit.options.stdlibSources).trimEnd())
        buffer.appendLine()

        // Extra includes requested by intrinsics (math.h, etc.)
        // Collected while walking; prepended after the walk.
        val bodyStart = buffer.length

        // Ensure @_opaque / @_extern marks are registered even if semantics skipped apply().
        harvestForeignMarks()

        // Discover generic templates + monomorphization sites before any emit.
        collectGenericTemplates()
        collectSpecializationSites()
        collectUserClasses()
        collectStructs()
        collectTraits()

        // Layer 2: user program
        // 1) Forward-declare structs (concrete + specialized)
        // 2) Emit full struct bodies (complete types before prototypes)
        // 3) Trait interface + vtable structs
        // 4) Forward-declare free functions + methods (+ specialized generics)
        // 5) Trait trampolines + static vtables (needs registered methods)
        // 6) Emit everything else: classes/specialized already emitted
        emitStructForwardDecls()
        emitStructBodies()
        emitSpecializedClassBodies()
        emitTraitStructs()
        emitGlobalDeclarations()
        emitFunctionPrototypes()
        emitTraitTables()
        emitSpecializedFunctionBodies()

        emittableSources().forEach { source ->
            callerModuleUri = runCatching { source.getModuleUri() }.getOrNull()
            visitRootASTNodeSkippingTypes(source.ast)
        }
        callerModuleUri = null

        // The helpers of magic types' bodies are written after the walk, then placed ahead of the
        // user's code with their prototypes, so a call anywhere reaches a declared function.
        val helpersStart = buffer.length
        emitPendingMagicHelpers()
        val helpers = buffer.substring(helpersStart)
        buffer.delete(helpersStart, buffer.length)
        if (helpers.isNotEmpty()) {
            buffer.insert(bodyStart, magicHelperPrototypes.joinToString("\n", postfix = "\n\n") + helpers)
        }

        // The Fx typedefs are collected while resolving types during the walk, and
        // must precede every use: placed here, ahead of the helpers and the user's
        // code, and after the includes the final step prepends.
        if (fxTypedefs.isNotEmpty()) {
            buffer.insert(bodyStart, fxTypedefs.values.joinToString("\n", postfix = "\n\n"))
        }

        if (requiredIncludes.isNotEmpty()) {
            val body = buffer.substring(bodyStart)
            val header = buildString {
                requiredIncludes.forEach { appendLine("#include <$it>") }
                appendLine()
            }
            buffer.delete(bodyStart, buffer.length)
            buffer.insert(bodyStart, header)
            // body already appended after delete+insert? no, re-append
            buffer.append(body)
        }

        return buffer.toString()
    }

    internal fun eachClassDecl(action: (ClassDecl) -> Unit) {
        compilationUnit.allSources().forEach { source ->
            if (shouldSkipSource(source)) return@forEach
            source.ast.statements.forEach { stmt ->
                val expr: Any? = when (stmt) {
                    is ClassDecl -> stmt
                    is Statement -> stmt.expr
                    else -> null
                }
                if (expr is ClassDecl && !isMagicDecl(expr)) {
                    action(expr)
                }
            }
        }
    }

    /**
     * The C symbol the `@_extern` mark on [node] names (design 7.3): its positional string
     * (`@_extern("fopen")`), else its `c =`, else the Kira name. Read from the parser's stored
     * invocation, so the symbol reaches this backend whether or not the semantic pass ran
     * [ExternIntrinsic.apply] (a `runSemantic = false` emit skips it).
     */
    internal fun externCSymbolOf(source: SourceContext, node: ASTNode, kiraName: String): String {
        val invocation = runCatching { source.intrinsicInvocationsOf(node) }.getOrNull()
            ?.firstOrNull { it.intrinsicKey.name == ExternIntrinsic.name }
            ?: return kiraName
        return ExternIntrinsic.cSymbolOf(invocation) ?: kiraName
    }

    /**
     * Pull @_opaque / @_extern from parser marks into CompilationUnit registries.
     * Semantic apply() may not run on all stub shapes; emit must still see them.
     *
     * An `@_extern` function is a C function only when it is a module-level declaration: the
     * marks map holds every marked node, a method of an extern class included, and reading a
     * method from it registered `count` as a free C extern, so a user's own `fx count` lost its
     * body to `extern Int32 count(Void);` and the link failed (measured). The semantic pass
     * refuses every other target of `@_extern` under `--target c` ([ExternIntrinsic.apply]);
     * this backend reads the top-level statements only, whether or not that pass ran.
     */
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
            }
            // The module-level declarations: an @_opaque class, an @_extern function.
            source.ast.statements.forEach { stmt ->
                val expr: Any? = when (stmt) {
                    is ClassDecl, is FunctionDecl -> stmt
                    is Statement -> stmt.expr
                    else -> null
                }
                when (expr) {
                    is ClassDecl -> {
                        val marked = marks[expr]?.any { it.name == "_opaque" } == true
                        if (marked) compilationUnit.registerOpaqueType(baseTypeNameOf(expr.name))
                    }
                    is FunctionDecl -> {
                        val marked = marks[expr]?.any { it.name == "_extern" } == true
                        if (marked) {
                            val kiraName = functionLikeName(expr.name)
                            if (compilationUnit.externCNameOrNull(kiraName) == null) {
                                compilationUnit.registerExternFunction(kiraName, externCSymbolOf(source, expr, kiraName))
                            }
                        }
                    }
                }
            }
        }
    }

    internal fun eachFunctionDecl(action: (FunctionDecl) -> Unit) {
        compilationUnit.allSources().forEach { source ->
            if (shouldSkipSource(source)) return@forEach
            source.ast.statements.forEach { stmt ->
                val expr: Any? = when (stmt) {
                    is FunctionDecl -> stmt
                    is Statement -> stmt.expr
                    else -> null
                }
                if (expr is FunctionDecl && !isMagicDecl(expr)) {
                    action(expr)
                }
            }
        }
    }

    /** True when the class declaration introduces type parameters (`class Box<T>`). */
    internal fun isGenericClass(classDecl: ClassDecl): Boolean {
        return classDecl.name.children.isNotEmpty()
    }

    internal fun isGenericFunction(functionDecl: FunctionDecl): Boolean {
        return functionDecl.generics.isNotEmpty()
    }

    internal fun specializedName(base: String, typeArgs: List<String>): String {
        if (typeArgs.isEmpty()) return base
        return base + typeArgs.joinToString(separator = "") { "_$it" }
    }

    /** The typedef declarations collected for the `Fx` signatures this emit reached. */
    internal val fxTypedefs = linkedMapOf<String, String>()

    /**
     * The C name of an `Fx<P, R>` value: a typedef per signature, emitted ahead
     * of the program. The parameters are the tuple's element types (`T0` holds
     * none); each is resolved like any other type, so a nested `Fx` gets its own
     * typedef. A `mut` parameter never reaches here: the type-form guard refuses
     * it upstream.
     */
    internal fun fxTypedefFor(params: Type, ret: Type): String {
        val retC = mapTypeName(resolveKiraTypeName(ret))
        val paramCs = params.children.map { mapTypeName(resolveKiraTypeName(it)) }
        val key = paramCs.size.toString() + "_" + paramCs.joinToString(separator = "_") + "#" + retC
        val name = "kira_fx_" + key.map { if (it.isLetterOrDigit()) it.toString() else "_" }.joinToString("")
        fxTypedefs.putIfAbsent(
            name,
            "typedef $retC (*$name)(${paramCs.ifEmpty { listOf("void") }.joinToString(", ")});"
        )
        return name
    }

    internal fun baseTypeNameOf(type: Type): String {
        // Every lowering of a type passes through here, so this is where a
        // form this backend cannot lower is refused.
        guardNewTypeForms(type)
        return when (val identifier = type.identifier) {
            is Identifier -> identifier.value
            is IntrinsicExpr -> identifier.intrinsicKey.name
            else -> "Any"
        }
    }

    /**
     * Resolve a Kira type name with active type-param substitution and
     * specialization mangling (`Box<Int32>` -> `Box_Int32`, bare `T` -> `Int32`).
     * Magic collections (`Arr`/`Map`/...) erase type args at the C boundary.
     */
    internal fun resolveKiraTypeName(type: Type): String {
        val base = baseTypeNameOf(type)
        val resolvedBase = typeSubst[base] ?: base
        // An Fx value (`Fx<P, R>`) is a C function pointer: every signature gets
        // one typedef, used in every position (parameter, local, return), where
        // a bare `R (*)(P)` declarator would not fit.
        if (base == "Fx" && type.children.size == 2) {
            return fxTypedefFor(type.children[0], type.children[1])
        }
        if (type.children.isEmpty()) {
            return resolvedBase
        }
        // Only monomorphize user generic types we hold a template for.
        // Prelude/magic generics (Arr, Map, ...) keep the erased base name.
        if (!genericClassTemplates.containsKey(resolvedBase) && !genericStructTemplates.containsKey(resolvedBase)) {
            return resolvedBase
        }
        val args = type.children.map { resolveKiraTypeName(it) }
        return specializedName(resolvedBase, args)
    }

    internal fun collectGenericTemplates() {
        eachClassDecl { decl ->
            if (isGenericClass(decl)) {
                genericClassTemplates[baseTypeNameOf(decl.name)] = decl
            }
        }
        eachStructDecl { decl ->
            if (decl.name.children.isNotEmpty()) {
                genericStructTemplates[baseTypeNameOf(decl.name)] = decl
            }
        }
        eachFunctionDecl { decl ->
            if (isGenericFunction(decl)) {
                genericFunctionTemplates[functionLikeName(decl.name)] = decl
            }
        }
    }

    internal fun requestClassSpecialization(type: Type) {
        val base = baseTypeNameOf(type)
        if (type.children.isEmpty()) return
        val structTemplate = genericStructTemplates[base]
        if (structTemplate != null) {
            val structArgs = type.children.map { resolveKiraTypeName(it) }
            val structMangled = specializedName(base, structArgs)
            structSpecializations.putIfAbsent(structMangled, structTemplate to structArgs)
            type.children.forEach { requestClassSpecialization(it) }
            return
        }
        val template = genericClassTemplates[base] ?: return
        val args = type.children.map { resolveKiraTypeName(it) }
        val mangled = specializedName(base, args)
        classSpecializations.putIfAbsent(mangled, template to args)
        // Nested type args may themselves need specialization.
        type.children.forEach { requestClassSpecialization(it) }
    }

    internal fun requestFunctionSpecialization(name: String, typeArgs: List<Type>) {
        if (typeArgs.isEmpty()) return
        val template = genericFunctionTemplates[name] ?: return
        val args = typeArgs.map { resolveKiraTypeName(it) }
        val mangled = specializedName(name, args)
        functionSpecializations.putIfAbsent(mangled, template to args)
        typeArgs.forEach { requestClassSpecialization(it) }
    }

    internal fun collectSpecializationSites() {
        compilationUnit.allSources().forEach { source ->
            if (shouldSkipSource(source)) return@forEach
            walkExprs(source.ast) { expr ->
                when (expr) {
                    is PrimInitExpr -> {}
                    is ObjectInitExpr -> requestClassSpecialization(expr.typeName)
                    is FunctionCallExpr -> {
                        val fname = functionLikeName(expr.name)
                        if (expr.typeArguments.isNotEmpty()) {
                            requestFunctionSpecialization(fname, expr.typeArguments)
                        }
                    }
                    is VariableDecl -> requestClassSpecialization(expr.type)
                    else -> {}
                }
            }
            // VariableDecl is a Decl, not always reached via expr walk of statements
            source.ast.statements.forEach { stmt ->
                val node: Any? = when (stmt) {
                    is VariableDecl -> stmt
                    is Statement -> stmt.expr
                    else -> null
                }
                if (node is VariableDecl) {
                    requestClassSpecialization(node.type)
                }
            }
        }
    }

    /**
     * Lightweight AST walk for specialization discovery. Covers the node shapes
     * the baseline backend actually emits; unknown nodes are skipped.
     */
    internal fun walkExprs(node: Any?, visit: (Any) -> Unit) {
        if (node == null) return
        visit(node)
        when (node) {
            is RootASTNode -> node.statements.forEach { walkExprs(it, visit) }
            is Statement -> walkExprs(node.expr, visit)
            is FunctionDecl -> {
                walkExprs(node.def, visit)
            }
            is FunctionDefExpr -> {
                node.parameters.forEach { walkExprs(it, visit) }
                node.body?.forEach { walkExprs(it, visit) }
            }
            is ClassDecl -> node.members.forEach { walkExprs(it, visit) }
            is VariableDecl -> {
                walkExprs(node.type, visit)
                walkExprs(node.value, visit)
            }
            is FunctionCallExpr -> {
                walkExprs(node.name, visit)
                node.typeArguments.forEach { walkExprs(it, visit) }
                node.positionalParameters.forEach { walkExprs(it.value, visit) }
                node.namedParameters.forEach { walkExprs(it.value, visit) }
            }
            is ObjectInitExpr -> {
                walkExprs(node.typeName, visit)
                node.positionalArgs.forEach { walkExprs(it, visit) }
            }
            is BinaryExpr -> {
                walkExprs(node.leftExpr, visit)
                walkExprs(node.rightExpr, visit)
            }
            is UnaryExpr -> walkExprs(node.operand, visit)
            is AssignmentExpr -> {
                walkExprs(node.target, visit)
                walkExprs(node.value, visit)
            }
            is MemberAccessExpr -> {
                walkExprs(node.origin, visit)
                walkExprs(node.member, visit)
            }
            is ArrayIndexExpr -> {
                walkExprs(node.originExpr, visit)
                walkExprs(node.indexExpr, visit)
            }
            is IfSelectionStatement -> {
                walkExprs(node.expr, visit)
                node.thenStatements.forEach { walkExprs(it, visit) }
                node.elseBranches.forEach { walkExprs(it, visit) }
            }
            is ElseIfBranchStatement -> {
                walkExprs(node.condition, visit)
                node.statements.forEach { walkExprs(it, visit) }
            }
            is ElseBranchStatement -> node.statements.forEach { walkExprs(it, visit) }
            is WhileIterationStatement -> {
                walkExprs(node.condition, visit)
                node.statements.forEach { walkExprs(it, visit) }
            }
            is InIterationStatement -> {
                walkExprs(node.inIterationExpr, visit)
                node.body.forEach { walkExprs(it, visit) }
            }
            is ReturnStatement -> walkExprs(node.expr, visit)
            is TypeCheckExpr -> {
                walkExprs(node.value, visit)
                walkExprs(node.type, visit)
            }
            is TypeCastExpr -> {
                walkExprs(node.value, visit)
                walkExprs(node.type, visit)
            }
            is BuilderExpr -> node.elements.forEach { walkExprs(it, visit) }
            is InterpolatedStringLiteral -> node.parts.forEach { part ->
                if (part is InterpolationPart.Hole) walkExprs(part.expr, visit)
            }
            is Type -> node.children.forEach { walkExprs(it, visit) }
            else -> {}
        }
    }

    internal fun emitStructForwardDecls() {
        val names = linkedSetOf<String>()
        eachClassDecl {
            if (!isGenericClass(it) && !isOpaqueTypeName(baseTypeNameOf(it.name))) {
                names.add(baseTypeNameOf(it.name))
            }
        }
        classSpecializations.keys.forEach { names.add(it) }
        structSpecializations.keys.forEach { names.add(it) }
        structNames.forEach { names.add(it) }
        // Opaque foreign types: incomplete struct + pointer typedef handled in emitOpaqueTypedefs
        if (names.isEmpty() && opaqueTypes.isEmpty()) return
        names.forEach { name ->
            buffer.appendLine("typedef struct $name $name;")
        }
        emitOpaqueTypedefs()
        buffer.appendLine()
    }

    internal fun emitOpaqueTypedefs() {
        opaqueTypes.sorted().forEach { name ->
            // Incomplete struct tag; values are name* in mapTypeName.
            buffer.appendLine("typedef struct $name $name;")
        }
    }

    internal fun emitStructBodies() {
        eachClassDecl {
            if (!isGenericClass(it) && !isOpaqueTypeName(baseTypeNameOf(it.name))) {
                visitClassDecl(it)
            }
        }
        eachStructDecl { if (it.name.children.isEmpty()) emitStructDecl(it) }
        structSpecializations.entries.toList().forEach { (mangled, pair) ->
            emitSpecializedStruct(mangled, pair.first, pair.second)
        }
    }

    internal fun emitSpecializedStruct(mangled: String, template: StructDecl, args: List<String>) {
        val paramNames = template.name.children.map { baseTypeNameOf(it) }
        val prev = typeSubst
        typeSubst = paramNames.zip(args).toMap()
        emitStructDecl(template, mangled)
        typeSubst = prev
    }

    /** Collect non-generic, non-magic value structs before any code is emitted. */
    internal fun collectStructs() {
        eachStructDecl { decl ->
            if (isMagicDecl(decl) || decl.name.children.isNotEmpty()) return@eachStructDecl
            val base = baseTypeNameOf(decl.name)
            structNames.add(base)
            structFields[base] = decl.members.filterIsInstance<VariableDecl>().map { field ->
                field.name.value to typeNameOf(field.type)
            }
            structDefaults[base] = decl.members.filterIsInstance<VariableDecl>().map { it.value }
        }
    }

    internal fun eachStructDecl(action: (StructDecl) -> Unit) {
        compilationUnit.allSources().forEach { source ->
            if (shouldSkipSource(source)) return@forEach
            source.ast.statements.forEach { stmt ->
                val expr: Any? = when (stmt) {
                    is StructDecl -> stmt
                    is Statement -> stmt.expr
                    else -> null
                }
                if (expr is StructDecl) action(expr)
            }
        }
    }

    internal fun emitSpecializedClassBodies() {
        // Snapshot keys: specialization set is fixed after collection.
        classSpecializations.entries.toList().forEach { (mangled, pair) ->
            val (template, args) = pair
            emitSpecializedClass(mangled, template, args)
        }
    }

    internal fun emitSpecializedClass(mangled: String, template: ClassDecl, args: List<String>) {
        enterModuleOf(template)
        val paramNames = template.name.children.map { baseTypeNameOf(it) }
        val subst = paramNames.zip(args).toMap()
        val prev = typeSubst
        typeSubst = subst

        val fields = template.members.filterIsInstance<VariableDecl>()
        val methods = template.members.filterIsInstance<FunctionDecl>()

        appendIndented("struct ")
        buffer.append(mangled)
        buffer.appendLine()
        appendIndentedLine("{")
        indentLevel++
        if (fields.isEmpty()) {
            appendIndentedLine("Utf8 _empty;")
        } else {
            emittingClassMembers = true
            fields.forEach { field ->
                fieldTypes[field.name.value] = resolveKiraTypeName(field.type)
                userSymbols.add(cName(field.name.value))
                appendIndented("")
                buffer.append(mapTypeName(resolveKiraTypeName(field.type)))
                buffer.append(" ")
                buffer.append(cName(field.name.value))
                buffer.appendLine(";")
            }
            emittingClassMembers = false
        }
        indentLevel--
        appendIndentedLine("};")
        buffer.appendLine()

        methods.forEach { method ->
            if (method.isStub()) return@forEach
            val methodName = functionLikeName(method.name)
            val returnTypeName = resolveKiraTypeName(method.def.returnTypeSpecifier)
            val mangledMethod = registerMethod(
                mangled,
                methodName,
                returnTypeName,
                method.def.parameters.map { resolveKiraTypeName(it.typeSpecifier) },
                method.def.parameters.map { it.name.value },
            )
            if (method.def.parameters.any { it.defaultValue != null }) {
                methodParamDefaults[mangledMethod] = method.def.parameters
            }
            userSymbols.add(methodName)
            method.def.parameters.forEach { userSymbols.add(it.name.value) }

            appendIndented("")
            buffer.append(mapTypeName(returnTypeName))
            buffer.append(" ")
            buffer.append(mangledMethod)
            buffer.append("(")
            buffer.append(mangled)
            buffer.append("* this")
            method.def.parameters.forEach { param ->
                buffer.append(", ")
                buffer.append(mapTypeName(resolveKiraTypeName(param.typeSpecifier)))
                buffer.append(" ")
                buffer.append(param.name.value)
            }
            buffer.appendLine(")")
            appendIndentedLine("{")
            indentLevel++
            method.def.parameters.forEach { param ->
                val paramType = resolveKiraTypeName(param.typeSpecifier)
                knownValueTypes[param.name.value] = paramType
                recordContainerTypeArgs(param.name.value, paramType, param.typeSpecifier)
            }
            currentMethodClass = mangled
            val savedReturnType = currentReturnType
            currentReturnType = returnTypeName
            method.def.body?.forEach { it.accept(this) }
            currentReturnType = savedReturnType
            currentMethodClass = null
            method.def.parameters.forEach { param ->
                knownValueTypes.remove(param.name.value)
            }
            indentLevel--
            appendIndentedLine("}")
            buffer.appendLine()
        }

        // ARC factory for the specialized class: Box_Int32_new(...) with RC=1.
        run {
            userSymbols.add("${mangled}_new")
            userSymbols.add("${mangled}_finalize")
            emitClassFinalizer(
                mangled,
                fields.filter { userClassNames.contains(resolveKiraTypeName(it.type)) }.map { cName(it.name.value) }
            )
            appendIndented("simple ")
            buffer.append(mapTypeName(mangled))
            buffer.append(" ")
            buffer.append(mangled)
            buffer.append("_new(")
            fields.forEachIndexed { i, field ->
                if (i > 0) buffer.append(", ")
                buffer.append(mapTypeName(resolveKiraTypeName(field.type)))
                buffer.append(" ")
                buffer.append(cName(field.name.value))
            }
            buffer.appendLine(")")
            appendIndentedLine("{")
            indentLevel++
            val ownedM = fields.filter { userClassNames.contains(resolveKiraTypeName(it.type)) }
                .map { cName(it.name.value) }
            appendIndented("")
            buffer.append(mapTypeName(mangled))
            buffer.append(" self = (")
            buffer.append(mangled)
            buffer.append("*)kira_rc_alloc_with(sizeof(")
            buffer.append(mangled)
            buffer.append("), ")
            buffer.append(if (ownedM.isEmpty()) "null" else "${mangled}_finalize")
            buffer.appendLine(");")
            fields.forEach { field ->
                appendIndented("self->")
                buffer.append(cName(field.name.value))
                buffer.append(" = ")
                buffer.append(cName(field.name.value))
                buffer.appendLine(";")
            }
            emitInitially(mangled, template.initially, baseTypeNameOf(template.name), receiverName = "self")
            appendIndentedLine("return self;")
            indentLevel--
            appendIndentedLine("}")
            buffer.appendLine()
        }

        typeSubst = prev
    }

    internal fun emitSpecializedFunctionBodies() {
        functionSpecializations.entries.toList().forEach { (mangled, pair) ->
            val (template, args) = pair
            emitSpecializedFunction(mangled, template, args)
        }
    }

    internal fun emitSpecializedFunction(mangled: String, template: FunctionDecl, args: List<String>) {
        enterModuleOf(template)
        val paramNames = template.generics.map { baseTypeNameOf(it) }
        val subst = paramNames.zip(args).toMap()
        val prev = typeSubst
        typeSubst = subst

        val returnTypeName = resolveKiraTypeName(template.def.returnTypeSpecifier)
        knownValueTypes[mangled] = returnTypeName
        template.def.parameters.forEach { param ->
            val paramType = resolveKiraTypeName(param.typeSpecifier)
            knownValueTypes[param.name.value] = paramType
            recordContainerTypeArgs(param.name.value, paramType, param.typeSpecifier)
            userSymbols.add(param.name.value)
        }

        appendIndented("")
        buffer.append(mapTypeName(returnTypeName))
        buffer.append(" ")
        buffer.append(mangled)
        buffer.append("(")
        if (template.def.parameters.isEmpty()) {
            buffer.append("Void")
        } else {
            template.def.parameters.forEachIndexed { idx, parameter ->
                if (idx > 0) buffer.append(", ")
                buffer.append(mapTypeName(resolveKiraTypeName(parameter.typeSpecifier)))
                buffer.append(" ")
                buffer.append(parameter.name.value)
            }
        }
        buffer.append(")")
        if (template.def.body == null) {
            buffer.appendLine(";")
            typeSubst = prev
            return
        }
        buffer.appendLine()
        appendIndentedLine("{")
        indentLevel++
        template.def.body!!.forEach { it.accept(this) }
        indentLevel--
        appendIndentedLine("}")
        buffer.appendLine()

        template.def.parameters.forEach { param ->
            knownValueTypes.remove(param.name.value)
        }
        typeSubst = prev
    }

    internal fun visitRootASTNodeSkippingTypes(node: RootASTNode) {
        node.statements.forEach { stmt ->
            val expr: Any? = when (stmt) {
                is ClassDecl -> stmt
                is Statement -> stmt.expr
                else -> stmt
            }
            if (expr is ClassDecl || expr is StructDecl) {
                // Already emitted in emitStructBodies
                return@forEach
            }
            stmt.accept(this)
        }
    }

    /** Each user module-level binding declared before any body: a body may read one a later module defines. */
    internal fun emitGlobalDeclarations() {
        var any = false
        emittableSources().filterNot { shouldSkipSource(it) }.forEach { source ->
            source.ast.statements.forEach { stmt ->
                val decl = ((stmt as? Statement)?.expr ?: stmt) as? VariableDecl ?: return@forEach
                if (isMagicDecl(decl)) return@forEach
                buffer.append("extern ")
                decl.type.accept(this)
                buffer.append(" ")
                decl.name.accept(this)
                buffer.appendLine(";")
                any = true
            }
        }
        if (any) buffer.appendLine()
    }

    internal fun emitFunctionPrototypes() {
        val prototypes = linkedSetOf<String>()
        emittableSources().forEach { source ->
            collectFunctionPrototypes(source.ast, prototypes)
        }
        if (prototypes.isEmpty()) return
        prototypes.forEach { buffer.appendLine(it) }
        buffer.appendLine()
    }

    internal fun collectFunctionPrototypes(node: RootASTNode, out: MutableSet<String>) {
        node.statements.forEach { stmt ->
            val expr: Any? = when (stmt) {
                is FunctionDecl -> stmt
                is ClassDecl -> stmt
                is Statement -> stmt.expr
                else -> null
            }
            when (expr) {
                is FunctionDecl -> {
                    if (!isMagicDecl(expr) && !isGenericFunction(expr)) {
                        val kiraName = functionLikeName(expr.name)
                        functionParamTypes[kiraName] =
                            expr.def.parameters.map { typeNameOf(it.typeSpecifier) }
                        functionParamNames[kiraName] = expr.def.parameters.map { it.name.value }
                        if (expr.def.parameters.any { it.defaultValue != null }) {
                            functionParamDefaults[kiraName] = expr.def.parameters
                        }
                        out.add(functionPrototypeLine(expr))
                    }
                }
                is ClassDecl -> {
                    if (isMagicDecl(expr) || isGenericClass(expr) || isOpaqueTypeName(baseTypeNameOf(expr.name))) return@forEach
                    val className = typeNameOf(expr.name)
                    // Register fields early for print-format / method body rewriting
                    expr.members.filterIsInstance<VariableDecl>().forEach { field ->
                        fieldTypes[field.name.value] = typeNameOf(field.type)
                    }
                    expr.members.filterIsInstance<FunctionDecl>().forEach { method ->
                        if (method.isStub()) return@forEach
                        val methodName = functionLikeName(method.name)
                        val returnTypeName = typeNameOf(method.def.returnTypeSpecifier)
                        val mangled = registerMethod(
                            className,
                            methodName,
                            returnTypeName,
                            method.def.parameters.map { typeNameOf(it.typeSpecifier) },
                            method.def.parameters.map { it.name.value },
                        )
                        if (method.def.parameters.any { it.defaultValue != null }) {
                            methodParamDefaults[mangled] = method.def.parameters
                        }
                        val params = buildString {
                            append(className)
                            append("* this")
                            method.def.parameters.forEach { param ->
                                append(", ")
                                append(mapTypeName(typeNameOf(param.typeSpecifier)))
                                append(" ")
                                append(param.name.value)
                            }
                        }
                        out.add("${mapTypeName(returnTypeName)} $mangled($params);")
                    }
                }
                is StructDecl -> {
                    if (isMagicDecl(expr) || expr.name.children.isNotEmpty() || expr.traits.isNotEmpty()) return@forEach
                    val base = typeNameOf(expr.name)
                    expr.members.filterIsInstance<VariableDecl>().forEach { field ->
                        fieldTypes[field.name.value] = typeNameOf(field.type)
                    }
                    expr.members.filterIsInstance<FunctionDecl>().forEach { method ->
                        if (method.isStub()) return@forEach
                        val methodName = functionLikeName(method.name)
                        val returnTypeName = typeNameOf(method.def.returnTypeSpecifier)
                        val mangled = registerMethod(
                            base,
                            methodName,
                            returnTypeName,
                            method.def.parameters.map { typeNameOf(it.typeSpecifier) },
                            method.def.parameters.map { it.name.value },
                        )
                        if (method.def.parameters.any { it.defaultValue != null }) {
                            methodParamDefaults[mangled] = method.def.parameters
                        }
                        val params = buildString {
                            append(base)
                            append("* this")
                            method.def.parameters.forEach { param ->
                                append(", ")
                                append(mapTypeName(typeNameOf(param.typeSpecifier)))
                                append(" ")
                                append(param.name.value)
                            }
                        }
                        out.add("${mapTypeName(returnTypeName)} $mangled($params);")
                    }
                }
            }
        }
        // Specialized generic free functions
        functionSpecializations.forEach { (mangled, pair) ->
            val (template, args) = pair
            val paramNames = template.generics.map { baseTypeNameOf(it) }
            val subst = paramNames.zip(args).toMap()
            val prev = typeSubst
            typeSubst = subst
            val returnTypeName = resolveKiraTypeName(template.def.returnTypeSpecifier)
            knownValueTypes[mangled] = returnTypeName
            functionParamTypes[mangled] =
                template.def.parameters.map { resolveKiraTypeName(it.typeSpecifier) }
            functionParamNames[mangled] = template.def.parameters.map { it.name.value }
            val params = if (template.def.parameters.isEmpty()) {
                "Void"
            } else {
                template.def.parameters.joinToString(", ") { param ->
                    "${mapTypeName(resolveKiraTypeName(param.typeSpecifier))} ${param.name.value}"
                }
            }
            out.add("${mapTypeName(returnTypeName)} $mangled($params);")
            typeSubst = prev
        }
        // Specialized generic class methods
        classSpecializations.forEach { (classMangled, pair) ->
            val (template, args) = pair
            val paramNames = template.name.children.map { baseTypeNameOf(it) }
            val subst = paramNames.zip(args).toMap()
            val prev = typeSubst
            typeSubst = subst
            template.members.filterIsInstance<VariableDecl>().forEach { field ->
                fieldTypes[field.name.value] = resolveKiraTypeName(field.type)
            }
            template.members.filterIsInstance<FunctionDecl>().forEach { method ->
                if (method.isStub()) return@forEach
                val methodName = functionLikeName(method.name)
                val returnTypeName = resolveKiraTypeName(method.def.returnTypeSpecifier)
                val mangled = registerMethod(
                    classMangled,
                    methodName,
                    returnTypeName,
                    method.def.parameters.map { resolveKiraTypeName(it.typeSpecifier) },
                    method.def.parameters.map { it.name.value },
                )
                val params = buildString {
                    append(classMangled)
                    append("* this")
                    method.def.parameters.forEach { param ->
                        append(", ")
                        append(mapTypeName(resolveKiraTypeName(param.typeSpecifier)))
                        append(" ")
                        append(param.name.value)
                    }
                }
                out.add("${mapTypeName(returnTypeName)} $mangled($params);")
            }
            typeSubst = prev
        }
        // Specialized generic struct methods
        structSpecializations.forEach { (structMangled, pair) ->
            val (template, args) = pair
            val paramNames = template.name.children.map { baseTypeNameOf(it) }
            val subst = paramNames.zip(args).toMap()
            val prev = typeSubst
            typeSubst = subst
            template.members.filterIsInstance<VariableDecl>().forEach { field ->
                fieldTypes[field.name.value] = resolveKiraTypeName(field.type)
            }
            template.members.filterIsInstance<FunctionDecl>().forEach { method ->
                if (method.isStub()) return@forEach
                val methodName = functionLikeName(method.name)
                val returnTypeName = resolveKiraTypeName(method.def.returnTypeSpecifier)
                val mangled = registerMethod(
                    structMangled,
                    methodName,
                    returnTypeName,
                    method.def.parameters.map { resolveKiraTypeName(it.typeSpecifier) },
                    method.def.parameters.map { it.name.value },
                )
                val params = buildString {
                    append(structMangled)
                    append("* this")
                    method.def.parameters.forEach { param ->
                        append(", ")
                        append(mapTypeName(resolveKiraTypeName(param.typeSpecifier)))
                        append(" ")
                        append(param.name.value)
                    }
                }
                out.add("${mapTypeName(returnTypeName)} $mangled($params);")
            }
            typeSubst = prev
        }
    }

    internal fun functionPrototypeLine(functionDecl: FunctionDecl): String {
        val kiraName = functionLikeName(functionDecl.name)
        val functionName = if (isExternFunction(kiraName)) externCName(kiraName) else userFunctionCName(kiraName)
        val returnTypeName = typeNameOf(functionDecl.def.returnTypeSpecifier)
        val returnsVoid = returnTypeName == "Void"
        val retC = if (kiraName == "main" && returnsVoid) {
            "Int32"
        } else {
            mapTypeName(returnTypeName)
        }
        val params = if (functionDecl.def.parameters.isEmpty()) {
            "Void"
        } else {
            functionDecl.def.parameters.joinToString(", ") { param ->
                "${mapTypeName(typeNameOf(param.typeSpecifier))} ${param.name.value}"
            }
        }
        // Register return type early so print-format works even if a call
        // appears before the definition in the walk order.
        knownValueTypes[kiraName] = returnTypeName
        if (functionName != kiraName) {
            knownValueTypes[functionName] = returnTypeName
        }
        functionDecl.def.parameters.forEach { param ->
            val paramType = typeNameOf(param.typeSpecifier)
            knownValueTypes[param.name.value] = paramType
            recordContainerTypeArgs(param.name.value, paramType, param.typeSpecifier)
        }
        val linkage = if (isExternFunction(kiraName)) "extern " else ""
        return "$linkage$retC $functionName($params);"
    }




    internal fun typeNameOf(type: Type): String {
        // Prefer specialized / substituted names so Box<Int32> and bare T lower correctly.
        return resolveKiraTypeName(type)
    }

    /**
     * The C symbol a free call names, including the monomorphized name of a
     * generic function (`id<Int64>` -> `id_Int64`). Print formats and
     * interpolation read the return type through this name, so a generic call
     * is not mistaken for an untyped one.
     */
    internal fun functionCName(call: FunctionCallExpr): String {
        val rawName = functionLikeName(call.name)
        if (isExternFunction(rawName)) return externCName(rawName)
        val declaredHere = functionScopes.resolves(callerModuleUri, rawName)
        if (call.typeArguments.isNotEmpty()) {
            val typeArgNames = call.typeArguments.map { resolveKiraTypeName(it) }
            return specializedName(if (declaredHere) rawName else mapIntrinsicName(rawName), typeArgNames)
        }
        return if (declaredHere) userFunctionCName(rawName) else mapIntrinsicName(rawName)
    }

    internal fun mapIntrinsicName(rawName: String): String {
        val canonical = rawName.removePrefix("@").trim('_').lowercase()
        // Magic names resolve through the loaded binding manifest first; the
        // intrinsic table remains as a fallback for unbound names (print family
        // is handled before this point, so it never arrives here in practice).
        return magicBindings.resolveFunctionOrNull(canonical)
            ?: CIntrinsicsTable.resolveFunctionOrNull(canonical)
            ?: rawName.removePrefix("@")
    }

    internal fun includeForIntrinsic(rawName: String) {
        val canonical = rawName.removePrefix("@").trim('_').lowercase()
        val includes = magicBindings.includesOrNull(canonical)
            ?: CIntrinsicsTable.resolveIncludes(canonical)
        requiredIncludes.addAll(includes)
    }

    internal fun mapTypeName(typeName: String): String {
        CMagicTypeLowering.resolve(typeName)?.let { return it.cType }
        // Foreign opaque handles are C pointers (never Kira ARC objects).
        if (opaqueTypes.contains(typeName)) {
            return "$typeName*"
        }
        // User classes are ARC heap objects: every reference is a pointer.
        if (userClassNames.contains(typeName)) {
            return "$typeName*"
        }
        // Always map well-known builtins even without magic registration
        return when (typeName) {
            "Int8", "Int16", "Int32", "Int64",
            "Float32", "Float64", "Bool", "Void", "Never",
            "Str", "Any",
            "Arr", "List", "Map", "Set" ->
                CMagicTypeLowering.resolve(typeName)?.cType ?: typeName
            else -> typeName
        }
    }

    internal fun isOpaqueTypeName(typeName: String): Boolean {
        return opaqueTypes.contains(typeName)
    }

    internal fun isExternFunction(name: String): Boolean {
        return externFunctions.containsKey(name)
    }

    internal fun externCName(name: String): String {
        return externFunctions[name] ?: name
    }

    internal fun isCollectionType(typeName: String?): Boolean {
        return typeName != null && typeName in CMagicTypeLowering.slotContainers
    }

    /**
     * Remember `Map<Str, Int32>` as `[Str, Int32]` for [name] so slot casts can
     * recover the element type later. No-op for non-container types.
     */
    internal fun recordContainerTypeArgs(name: String, typeName: String, type: Type) {
        // A Range's element type is not a slot: it decides whether the range is an integer one
        // (which C lowers) or a float one (which it refuses).
        if (typeName == "Range") {
            type.children.firstOrNull()?.let { rangeTypeArgs[name] = resolveKiraTypeName(it) }
            return
        }
        if (typeName !in CMagicTypeLowering.slotContainers) return
        if (type.children.isEmpty()) return
        containerTypeArgs[name] = type.children.map { resolveKiraTypeName(it) }
    }

    /** Element type of the Arr literal currently being emitted, when known. */
    internal var pendingArrayElementType: String? = null

    /** True while emitting the body of `main: () Void`, which is `Int32 main` in C. */
    internal var inHostMain = false

    /**
     * Serial number for container while-in loops: each loop's view and index
     * locals get a fresh name, so sibling loops in one C scope never clash.
     */
    internal var forInSerial = 0

    /** The declared element type of a `Range<T>` value, so a float range is refused rather than truncated. */
    internal val rangeTypeArgs = mutableMapOf<String, String>()
    /** The receiver stack of a statement `recv with { ... }`. */
    internal val withReceivers = ArrayDeque<WithReceiver>()
    internal data class WithReceiver(val expr: Expr, val type: String?)
    /** Declared parameter lists with defaults, by Kira free-function name and by mangled method. */
    internal val functionParamDefaults = mutableMapOf<String, List<FunctionDeclParameterExpr>>()
    internal val methodParamDefaults = mutableMapOf<String, List<FunctionDeclParameterExpr>>()

    internal fun isStrType(kiraType: String?): Boolean {
        return kiraType == "Str"
    }

    /** True when [expr] already produces a `Maybe` (so it needs no wrapping). */
    internal fun isMaybeTyped(expr: Expr): Boolean {
        return receiverTypeOf(expr) == "Maybe"
    }

    /** True when [expr] is the stdlib `null` global. */
    internal fun isNullLiteral(expr: Expr): Boolean {
        return expr is NullLiteral || (expr is Identifier && expr.value == "null")
    }

    /** Wrap a plain value into `Maybe<T>`; `null` becomes the absent case. */
    internal fun emitMaybeCoercion(expr: Expr, elementType: String?) {
        if (isNullLiteral(expr)) {
            buffer.append("Maybe_none()")
            return
        }
        buffer.append("Maybe_some(")
        emitSlotIn(elementType, expr)
        buffer.append(")")
    }

    /** Kira types whose C representation is a pointer, so they slot via intptr_t. */
    internal fun isPointerSlotType(kiraType: String?): Boolean {
        if (kiraType == null) return false
        return kiraType == "Str" || kiraType == "Any" ||
            userClassNames.contains(kiraType) || opaqueTypes.contains(kiraType)
    }

    /** Wrap an element as it goes *into* a slot container. */
    internal fun emitSlotIn(elementType: String?, value: Expr) {
        buffer.append(if (isPointerSlotType(elementType)) "KIRA_SLOT_PTR(" else "KIRA_SLOT(")
        value.accept(this)
        buffer.append(")")
    }

    /** Unwrap a slot back to [elementType]; emits [inner] as the slot expression. */
    internal fun emitSlotOut(elementType: String?, inner: () -> Unit) {
        if (elementType == null || elementType == "Void") {
            inner()
            return
        }
        val cType = mapTypeName(elementType)
        buffer.append(if (isPointerSlotType(elementType)) "KIRA_UNSLOT_PTR(" else "KIRA_UNSLOT(")
        buffer.append(cType)
        buffer.append(", ")
        inner()
        buffer.append(")")
    }

    /** Kira type arguments recorded for a container-typed value (`Map<Str, Int32>` -> [Str, Int32]). */
    internal fun receiverTypeArgs(expr: Expr): List<String> {
        val name = when (expr) {
            is Identifier -> expr.value
            is MemberAccessExpr -> (expr.member as? Identifier)?.value
            is FunctionCallExpr -> functionLikeName(expr.name)
            else -> null
        } ?: return emptyList()
        return containerTypeArgs[name] ?: emptyList()
    }

    /** `Type_method(&recv, ...)` with each argument emitted by its own lambda. */
    internal fun emitRuntimeCall(
        fn: String,
        receiver: Expr,
        byPointer: Boolean = true,
        argEmitters: List<() -> Unit> = emptyList()
    ) {
        buffer.append(fn)
        buffer.append("(")
        if (byPointer) buffer.append("&")
        receiver.accept(this)
        argEmitters.forEach {
            buffer.append(", ")
            it()
        }
        buffer.append(")")
    }

    /**
     * Lower a stdlib method call on a magic receiver. Returns true if handled.
     *
     * Containers erase their element type to `KiraSlot`, so anything crossing
     * that boundary is wrapped on the way in and cast back on the way out using
     * the type arguments recorded at declaration time.
     */
    internal fun tryEmitCollectionMethod(methodName: String, receiver: Expr, args: List<Expr>): Boolean {
        val recvType = receiverTypeOf(receiver) ?: return false
        val targs = receiverTypeArgs(receiver)
        return when (recvType) {
            "Str" -> emitStrMethod(methodName, receiver, args)
            "Num", "Int8", "Int16", "Int32", "Int64",
            "Float32", "Float64" -> emitNumMethod(methodName, recvType, receiver, args)
            "Arr" -> emitArrMethod(methodName, receiver, args, targs.getOrNull(0))
            "List" -> emitListMethod(methodName, receiver, args, targs.getOrNull(0))
            "Map" -> emitMapMethod(methodName, receiver, args, targs.getOrNull(0), targs.getOrNull(1))
            "Set" -> emitSetMethod(methodName, receiver, args, targs.getOrNull(0))
            "Stack", "Queue", "Deque" -> emitLinearAdtMethod(methodName, recvType, receiver, args, targs.getOrNull(0))
            "Maybe" -> emitMaybeMethod(methodName, receiver, args, targs.getOrNull(0))
            "Result" -> emitResultMethod(methodName, receiver, args, targs.getOrNull(0), targs.getOrNull(1))
            else -> false
        }
    }

    // ---- Str -------------------------------------------------------------

    internal fun emitStrMethod(methodName: String, receiver: Expr, args: List<Expr>): Boolean {
        val arity = when (methodName) {
            "length", "isEmpty", "trim", "toLower", "toUpper", "hashCode" -> 0
            "charAt", "contains", "startsWith", "endsWith", "equals", "split" -> 1
            "substring" -> 2
            else -> return false
        }
        if (args.size != arity) return false
        // Str is already a pointer, so these take the receiver by value.
        buffer.append("Str_")
        buffer.append(methodName)
        buffer.append("(")
        receiver.accept(this)
        args.forEach {
            buffer.append(", ")
            it.accept(this)
        }
        buffer.append(")")
        return true
    }

    // ---- Num -------------------------------------------------------------

    internal fun emitNumMethod(methodName: String, recvType: String, receiver: Expr, args: List<Expr>): Boolean {
        // Numeric conversions are plain C casts; abs picks the right libc call.
        val target = when (methodName) {
            "toInt32" -> "Int32"
            "toInt64" -> "Int64"
            "toFloat32" -> "Float32"
            "toFloat64" -> "Float64"
            "abs" -> null
            else -> return false
        }
        if (args.isNotEmpty()) return false
        if (target != null) {
            buffer.append("((")
            buffer.append(mapTypeName(target))
            buffer.append(")(")
            receiver.accept(this)
            buffer.append("))")
            return true
        }
        val isFloat = recvType == "Float32" || recvType == "Float64"
        if (isFloat) {
            requiredIncludes.add("math.h")
            buffer.append("fabs(")
        } else {
            requiredIncludes.add("stdlib.h")
            buffer.append("llabs(")
        }
        receiver.accept(this)
        buffer.append(")")
        return true
    }

    // ---- Arr -------------------------------------------------------------

    internal fun emitArrMethod(methodName: String, receiver: Expr, args: List<Expr>, elem: String?): Boolean {
        when (methodName) {
            "size", "isEmpty" -> {
                emitRuntimeCall("Arr_$methodName", receiver)
                return true
            }
            "get" -> {
                if (args.size != 1) return false
                // Arr_get takes the receiver by value, not by pointer.
                emitSlotOut(elem) {
                    buffer.append("Arr_get(")
                    receiver.accept(this)
                    buffer.append(", ")
                    args[0].accept(this)
                    buffer.append(")")
                }
                return true
            }
            "set" -> {
                if (args.size != 2) return false
                buffer.append("Arr_set(")
                receiver.accept(this)
                buffer.append(", ")
                args[0].accept(this)
                buffer.append(", ")
                emitSlotIn(elem, args[1])
                buffer.append(")")
                return true
            }
            "contains" -> {
                if (args.size != 1) return false
                emitRuntimeCall("Arr_contains", receiver, argEmitters = listOf { emitSlotIn(elem, args[0]) })
                return true
            }
            "clone" -> {
                emitRuntimeCall("Arr_clone", receiver)
                return true
            }
            else -> return false
        }
    }

    // ---- List ------------------------------------------------------------

    internal fun emitListMethod(methodName: String, receiver: Expr, args: List<Expr>, elem: String?): Boolean {
        when (methodName) {
            "size", "isEmpty", "clear", "toArr" -> {
                emitRuntimeCall("List_$methodName", receiver)
                return true
            }
            "add" -> {
                if (args.size != 1) return false
                emitRuntimeCall("List_add", receiver, argEmitters = listOf { emitSlotIn(elem, args[0]) })
                return true
            }
            "addAll" -> {
                if (args.size != 1) return false
                emitRuntimeCall("List_addAll", receiver, argEmitters = listOf { args[0].accept(this) })
                return true
            }
            "contains" -> {
                if (args.size != 1) return false
                emitRuntimeCall("List_contains", receiver, argEmitters = listOf { emitSlotIn(elem, args[0]) })
                return true
            }
            "get" -> {
                if (args.size != 1) return false
                emitSlotOut(elem) {
                    emitRuntimeCall("List_get", receiver, argEmitters = listOf { args[0].accept(this) })
                }
                return true
            }
            "set" -> {
                if (args.size != 2) return false
                emitRuntimeCall(
                    "List_set", receiver,
                    argEmitters = listOf({ args[0].accept(this) }, { emitSlotIn(elem, args[1]) })
                )
                return true
            }
            // `remove` on a List is positional, matching removeAt.
            "removeAt", "remove" -> {
                if (args.size != 1) return false
                emitSlotOut(elem) {
                    emitRuntimeCall("List_removeAt", receiver, argEmitters = listOf { args[0].accept(this) })
                }
                return true
            }
            else -> return false
        }
    }

    // ---- Map -------------------------------------------------------------

    internal fun emitMapMethod(
        methodName: String,
        receiver: Expr,
        args: List<Expr>,
        keyType: String?,
        valueType: String?
    ): Boolean {
        when (methodName) {
            "size", "isEmpty", "clear" -> {
                emitRuntimeCall("Map_$methodName", receiver)
                return true
            }
            "put" -> {
                if (args.size != 2) return false
                emitRuntimeCall(
                    "Map_put", receiver,
                    argEmitters = listOf({ emitSlotIn(keyType, args[0]) }, { emitSlotIn(valueType, args[1]) })
                )
                return true
            }
            // get / remove return Maybe<V>; the payload is unwrapped at use sites.
            "get", "remove" -> {
                if (args.size != 1) return false
                emitRuntimeCall("Map_$methodName", receiver, argEmitters = listOf { emitSlotIn(keyType, args[0]) })
                return true
            }
            "containsKey" -> {
                if (args.size != 1) return false
                emitRuntimeCall("Map_containsKey", receiver, argEmitters = listOf { emitSlotIn(keyType, args[0]) })
                return true
            }
            "containsValue" -> {
                if (args.size != 1) return false
                emitRuntimeCall("Map_containsValue", receiver, argEmitters = listOf { emitSlotIn(valueType, args[0]) })
                return true
            }
            "keys", "valuesArr", "entries" -> {
                emitRuntimeCall("Map_$methodName", receiver)
                return true
            }
            else -> return false
        }
    }

    // ---- Set -------------------------------------------------------------

    internal fun emitSetMethod(methodName: String, receiver: Expr, args: List<Expr>, elem: String?): Boolean {
        when (methodName) {
            "size", "isEmpty", "clear", "toArr" -> {
                emitRuntimeCall("Set_$methodName", receiver)
                return true
            }
            "add", "remove", "contains" -> {
                if (args.size != 1) return false
                emitRuntimeCall("Set_$methodName", receiver, argEmitters = listOf { emitSlotIn(elem, args[0]) })
                return true
            }
            else -> return false
        }
    }

    // ---- Stack / Queue / Deque -------------------------------------------

    internal fun emitLinearAdtMethod(
        methodName: String,
        recvType: String,
        receiver: Expr,
        args: List<Expr>,
        elem: String?
    ): Boolean {
        val pushLike = setOf("push", "enqueue", "pushFront", "pushBack")
        // pop/peek variants return Maybe<T>; payload unwrapped at use sites.
        val popLike = setOf("pop", "dequeue", "peek", "popFront", "popBack")
        when {
            methodName in setOf("size", "isEmpty", "clear") -> {
                emitRuntimeCall("${recvType}_$methodName", receiver)
                return true
            }
            methodName in pushLike -> {
                if (args.size != 1) return false
                emitRuntimeCall("${recvType}_$methodName", receiver, argEmitters = listOf { emitSlotIn(elem, args[0]) })
                return true
            }
            methodName in popLike -> {
                if (args.isNotEmpty()) return false
                emitRuntimeCall("${recvType}_$methodName", receiver)
                return true
            }
            else -> return false
        }
    }

    // ---- Maybe / Result --------------------------------------------------

    internal fun emitMaybeMethod(methodName: String, receiver: Expr, args: List<Expr>, elem: String?): Boolean {
        when (methodName) {
            "isSome", "isNone" -> {
                emitRuntimeCall("Maybe_$methodName", receiver, byPointer = false)
                return true
            }
            "unwrap" -> {
                emitSlotOut(elem) { emitRuntimeCall("Maybe_unwrap", receiver, byPointer = false) }
                return true
            }
            "unwrapOr" -> {
                if (args.size != 1) return false
                emitSlotOut(elem) {
                    emitRuntimeCall("Maybe_unwrapOr", receiver, byPointer = false, argEmitters = listOf { emitSlotIn(elem, args[0]) })
                }
                return true
            }
            else -> return false
        }
    }

    internal fun emitResultMethod(
        methodName: String,
        receiver: Expr,
        args: List<Expr>,
        okType: String?,
        errType: String?
    ): Boolean {
        when (methodName) {
            "isOk", "isErr" -> {
                emitRuntimeCall("Result_$methodName", receiver)
                return true
            }
            "unwrap" -> {
                emitSlotOut(okType) { emitRuntimeCall("Result_unwrap", receiver) }
                return true
            }
            "unwrapErr" -> {
                emitSlotOut(errType) { emitRuntimeCall("Result_unwrapErr", receiver) }
                return true
            }
            else -> return false
        }
    }

    override fun isMagicDecl(decl: Decl): Boolean {
        // Marks live on SourceContext.astIntrinsicMarked, not decl.attachedIntrinsics
        // (that list is rarely populated). Treat @_magic only, not @_opaque/@_extern.
        if (declHasIntrinsic(decl, "_magic")) {
            return true
        }
        // Also treat known magic type names as skippable even if marker missed.
        // But only for a declaration the stdlib itself made. A user module
        // may declare its own `Ref` or `parseInt64` (module members shadow the
        // ambient `kira:*` names), and that declaration must be emitted, not
        // mistaken for the stdlib's signature of the same name.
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

    /**
     * The C spelling of a user identifier. Every generated C name joins its
     * parts with `_` followed by a letter (`Esc_step`, `MODE_DRIVE`,
     * `Box_Int32`, `Sensor_vtable_Lidar`), so a user constant such as
     * `MODE_DRIVE` or `KIRA_SLOT` could collide with one, or with the
     * prelude. User underscores therefore become `_0`: `MAX_SIZE` is
     * `MAX_0SIZE` in C. A generated separator is never followed by a digit,
     * so the two name spaces cannot meet, and the mapping is one-to-one.
     * Names without an underscore (the vast majority) are unchanged.
     * The maps keyed by name (`knownValueTypes`, `fieldTypes`, ...) keep the
     * Kira spelling; only emission goes through here.
     */
    internal fun cName(name: String): String {
        return if (name.indexOf('_') < 0) name else name.replace("_", "_0")
    }

    /**
     * The C name of a user free function. Its Kira name may be one of the C
     * symbols the magic tables lower calls to (a private `fx floor` in
     * `app:util`, a `fx sqrt` in the module that calls it), and C has one
     * global namespace: defined as `floor`, the user's function would be the
     * `floor` every other module's `floor(2.7)` reaches, redefine libc's,
     * and make the minifier rename every `floor` token with it. Such a
     * function is `floor_user` in C. So is one whose Kira name is a magic
     * name the tables lower (`abs`, `min`, `max`, `assert`): the table's
     * symbol differs (`fabs`, `fmin`), but the prelude's `<stdlib.h>`
     * declares `int abs(int)` itself, so an Int32 `fx abs` defined as `abs`
     * conflicted with it or, where the types happened to agree, replaced
     * libc's; the Windows SDK makes `min` and `max` macros, and `assert`
     * is C's one-argument macro. Every other function keeps its Kira name,
     * as today (free function names do not go through [cName]: the
     * operator lowering calls a user `op_add` by that spelling, so a user
     * `fx floor_user` could meet the suffix, as a user `fx Point_new` can
     * meet a constructor). Extern functions never come here: they carry
     * their own C name.
     */
    internal fun userFunctionCName(kiraName: String): String {
        return if (kiraName in cReservedFunctionNames) "${kiraName}_user" else kiraName
    }

    override fun clean() {
        buffer.clear()
        userSymbols.clear()
        requiredIncludes.clear()
        fxTypedefs.clear()
        typedProgram = null
        knownValueTypes.clear()
        magicSelfType = null
        pendingMagicHelpers.clear()
        requestedMagicHelpers.clear()
        magicHelperPrototypes.clear()
        methodReturnTypes.clear()
        methodsBySimpleName.clear()
        fieldTypes.clear()
        genericClassTemplates.clear()
        genericStructTemplates.clear()
        genericFunctionTemplates.clear()
        classSpecializations.clear()
        structSpecializations.clear()
        functionSpecializations.clear()
        typeSubst = emptyMap()
        indentLevel = 0
        currentModuleUri = null
        callerModuleUri = null
        emittingClassMembers = false
        currentMethodClass = null
        suppressThisRewrite = false
    }

    /**
     * Makes [decl]'s module the scope calls resolve in while its body is
     * emitted. A declaration no source owns at top level (none today) keeps
     * the enclosing scope.
     */
    internal fun enterModuleOf(decl: Decl) {
        functionScopes.moduleOf(decl)?.let { callerModuleUri = it }
    }

    internal fun mangleMethodName(className: String, methodName: String): String {
        return "${className}_$methodName"
    }

    internal fun registerMethod(
        className: String,
        methodName: String,
        returnType: String,
        paramTypes: List<String> = emptyList(),
        paramNames: List<String> = emptyList(),
    ): String {
        val mangled = mangleMethodName(className, methodName)
        methodReturnTypes[mangled] = returnType
        methodParamTypes[mangled] = paramTypes
        methodParamNames[mangled] = paramNames
        methodsBySimpleName.getOrPut(methodName) { mutableListOf() }.add(className to mangled)
        knownValueTypes[mangled] = returnType
        userSymbols.add(mangled)
        return mangled
    }

    internal fun resolveMethodMangled(methodName: String, receiverType: String?): String? {
        val candidates = methodsBySimpleName[methodName] ?: return null
        if (receiverType != null) {
            candidates.firstOrNull { it.first == receiverType }?.let { return it.second }
        }
        // Single candidate: unambiguous even without receiver type.
        if (candidates.size == 1) return candidates[0].second
        return null
    }

    /**
     * True when [name] is a member a `with` block can call on a receiver of [type]: a user or
     * trait method, a magic type's Kira body, or a builtin collection/string method.
     */
    internal fun isMemberOf(type: String, name: String): Boolean {
        if (resolveMethodMangled(name, type) != null) return true
        if (traitMethodSigs[type]?.any { it.name == name } == true) return true
        if (compilationUnit.bodiedMagicMember(type, name) != null) return true
        if (stdlibMethodReturnType(type, name, emptyList()) != null) return true
        val collectionMethods = setOf(
            "add", "set", "remove", "removeAt", "clear", "addAll", "get", "size", "isEmpty",
            "contains", "containsKey", "containsValue", "keys", "valuesArr", "entries", "clone",
            "toArr", "put", "push", "pop", "peek", "enqueue", "dequeue",
            "pushFront", "pushBack", "popFront", "popBack",
        )
        return type in setOf("Arr", "List", "Map", "Set", "Stack", "Queue", "Deque") && name in collectionMethods
    }

    /** Fields of a class or value struct, with a generic template's as the fallback. */
    internal fun classFieldsFor(typeName: String, baseName: String = typeName): List<Pair<String, String>> {
        return userClassFields[typeName] ?: userClassFields[baseName]
            ?: structFields[typeName] ?: structFields[baseName].orEmpty()
    }

    /** Declared field values of a class or value struct, with a template's as the fallback. */
    internal fun classDefaultsFor(typeName: String, baseName: String = typeName): List<Expr?> {
        return userClassDefaults[typeName] ?: userClassDefaults[baseName]
            ?: structDefaults[typeName] ?: structDefaults[baseName].orEmpty()
    }

    /** The declared type of [fieldName] on [ownerType], or null when the owner or field is unknown. */
    internal fun fieldTypeOf(ownerType: String?, fieldName: String): String? {
        if (ownerType == null) return null
        return classFieldsFor(ownerType).firstOrNull { it.first == fieldName }?.second
    }

    internal override fun receiverTypeOf(expr: Expr): String? {
        return when (expr) {
            is InterpolatedStringLiteral -> "Str"
            is RangeExpr -> "Range"
            is WithExpr -> receiverTypeOf(expr.receiver)
            is Identifier -> {
                // Check locals first, then fields (for bare field refs inside methods like `cells`)
                knownValueTypes[expr.value] ?: fieldTypes[expr.value]
            }
            is MemberAccessExpr -> {
                // nested.field: the receiver's type owns the field, so a generic
                // struct's specialization picks the right field type even when
                // another specialization uses the same field name.
                val memberName = (expr.member as? Identifier)?.value
                memberName?.let { fieldTypeOf(receiverTypeOf(expr.origin), it) }
                    ?: memberName?.let { fieldTypes[it] }
                    ?: knownValueTypes[memberName]
            }
            is FunctionCallExpr -> {
                val nameExpr = expr.name
                if (nameExpr is MemberAccessExpr) {
                    // Chained call: the receiver's type is the inner method's
                    // return type, so `s.trim().length()` can see a Str receiver.
                    val methodName = (nameExpr.member as? Identifier)?.value
                    val innerType = receiverTypeOf(nameExpr.origin)
                    stdlibMethodReturnType(innerType, methodName, receiverTypeArgs(nameExpr.origin))
                        ?: traitMethodSigs[innerType]?.firstOrNull { it.name == methodName }?.returnType
                        ?: methodName?.let { resolveMethodMangled(it, innerType) }
                            ?.let { methodReturnTypes[it] }
                } else {
                    val name = functionCName(expr)
                    knownValueTypes[name] ?: methodReturnTypes[name]
                }
            }
            is StringLiteral -> "Str"
            is ThisExpr -> magicSelfType ?: currentMethodClass
            is ObjectInitExpr -> typeNameOf(expr.typeName)
            // `xs[i]` has the container's declared element type.
            is ArrayIndexExpr -> receiverTypeArgs(expr.originExpr).firstOrNull()
            else -> null
        }
    }

    /**
     * Types that keep direct C operators: scalars, bools, strings, and the
     * Any/Num roots. Anything else statically known (user classes,
     * opaque handles, containers) is a candidate for an `@op_*` overload.
     */

    /**
     * Emit a call to an operator intrinsic (`op_add(...)`, ...). User
     * overloads named `@op_add` lower to the same C identifier, so an
     * overloaded expression and a literal `@op_add(a, b)` call agree.
     */
    internal override fun emitOperatorCall(opName: String, args: List<Expr>) {
        buffer.append(mapIntrinsicName(opName))
        buffer.append("(")
        args.forEachIndexed { index, arg ->
            if (index > 0) buffer.append(", ")
            arg.accept(this)
        }
        buffer.append(")")
    }

    /**
     * Check if a bare function call name is actually a method on the current class.
     * Returns the mangled method name if found, null otherwise.
     */
    internal fun tryResolveAsCurrentMethod(funcName: String): String? {
        if (currentMethodClass == null) return null
        return resolveMethodMangled(funcName, currentMethodClass!!)
    }

    override fun toString(): String {
        // Prefer emitToString for full unit; this returns the current buffer
        // so existing tests that call visitRootASTNode + toString still work.
        if (buffer.isEmpty()) {
            return emitToString()
        }
        // If someone only walked a root without prelude, prepend it
        val text = buffer.toString()
        if (!text.contains("KIRA_RUNTIME_H") && !text.contains("typedef int32_t Int32")) {
            return fetchTemplateFileContents(compilationUnit.options.stdlibSources).trimEnd() + "\n\n" + text
        }
        return text
    }



    /**
     * A statement-position `recv with { ... }` lowers to a block whose bare member calls go to
     * the receiver. The expression's value (the receiver) is discarded, which is what a bare
     * statement does with any value; a `with` used as a value stays refused.
     */
    override fun visitStatement(statement: Statement) {
        val expr = statement.expr
        if (expr is WithExpr) {
            emitWithStatement(expr)
            return
        }
        super.visitStatement(statement)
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



    override fun visitBinaryExpr(binaryExpr: BinaryExpr) {
        emitBinaryExpr(binaryExpr)
    }

    /**
     * Best-effort static type of a scalar expression, for the places where
     * the C we emit depends on it (logical shifts, print formats). Literals
     * are Int32 unless they need 64 bits; compound expressions take the type
     * of their first typed operand. Null when nothing is known.
     */
    internal fun scalarTypeOf(expr: Expr): String? {
        return when (expr) {
            is IntegerLiteral -> if (expr.value in Int.MIN_VALUE..Int.MAX_VALUE) "Int32" else "Int64"
            is FloatLiteral -> "Float64"
            is StringLiteral -> "Str"
            is CharLiteral -> "Char"
            is InterpolatedStringLiteral -> "Str"
            is RangeExpr -> "Range"
            is Identifier -> when (expr.value) {
                "true", "false" -> "Bool"
                else -> receiverTypeOf(expr)
            }
            is TypeCastExpr -> typeNameOf(expr.type)
            is UnaryExpr -> if (expr.operator == UnaryOp.NOT) "Bool" else scalarTypeOf(expr.operand)
            is BinaryExpr -> when (expr.operator) {
                BinaryOp.EQUALS, BinaryOp.NOT_EQUAL,
                BinaryOp.GREATER_THAN, BinaryOp.GREATER_THAN_OR_EQUAL,
                BinaryOp.LESS_THAN, BinaryOp.LESS_THAN_OR_EQUAL,
                BinaryOp.AND, BinaryOp.OR -> "Bool"
                else -> scalarTypeOf(expr.leftExpr) ?: scalarTypeOf(expr.rightExpr)
            }
            is ArrayIndexExpr -> receiverTypeArgs(expr.originExpr).firstOrNull()
            else -> receiverTypeOf(expr)
        }
    }

    /**
     * `a >>> n`: C has no logical shift operator, so shift through the
     * unsigned type of the operand's width and come back. Unknown widths
     * fall back to 64 bits.
     */
    internal fun emitLogicalShiftRight(left: Expr, right: Expr) {
        val (unsigned, signed) = when (scalarTypeOf(left)) {
            "Int8" -> "UInt8" to "Int8"
            "Int16" -> "UInt16" to "Int16"
            "Int32" -> "UInt32" to "Int32"
            else -> "UInt64" to "Int64"
        }
        buffer.append("(($signed)(($unsigned)(")
        left.accept(this)
        buffer.append(") >> (")
        right.accept(this)
        buffer.append(")))")
    }


    override fun visitAssignmentExpr(assignmentExpr: AssignmentExpr) {
        emitAssignmentExpr(assignmentExpr)
    }

    /**
     * Emit `target = <value>`, routing class-typed stores through ARC helpers.
     * [owned] says the incoming value is a fresh +1 (constructor or callee
     * return); borrowed values (plain reads like `a = a`) go through
     * kira_rc_store which retains first.
     */
    internal fun storeInto(target: Expr, owned: Boolean, emitValue: () -> Unit) {
        val targetType = receiverTypeOf(target)
        if (targetType != null && userClassNames.contains(targetType)) {
            val helper = if (owned) "kira_rc_store_owned" else "kira_rc_store"
            buffer.append(helper)
            buffer.append("((Void**)&")
            target.accept(this)
            buffer.append(", ")
            emitValue()
            buffer.append(")")
            return
        }
        target.accept(this)
        buffer.append(" = ")
        emitValue()
    }

    /**
     * Best-effort printf format for a single trace/print argument.
     * Strings and string-returning calls use "%s"; everything else "%d"
     * (good enough for Int* in the baseline backend).
     */
    internal fun printfFormatFor(expr: Expr): String {
        return when (expr) {
            is StringLiteral, is InterpolatedStringLiteral -> "%s"
            is FloatLiteral -> "%g"
            is IntegerLiteral -> formatForTypeName(scalarTypeOf(expr))
            // Operators, casts and element reads carry a type we can compute;
            // an Int64 sum printed with %d is a miscompile, not a heuristic.
            is BinaryExpr, is UnaryExpr, is TypeCastExpr, is ArrayIndexExpr ->
                formatForTypeName(scalarTypeOf(expr))
            is FunctionCallExpr -> {
                // Method call: name is MemberAccess
                val nameExpr = expr.name
                if (nameExpr is MemberAccessExpr) {
                    val methodName = (nameExpr.member as? Identifier)?.value
                    val recvType = receiverTypeOf(nameExpr.origin)
                    // Trait dispatch: use the trait signature's return type.
                    val traitRet = if (recvType != null && recvType in traitNames && methodName != null) {
                        traitMethodSigs[recvType]?.firstOrNull { it.name == methodName }?.returnType
                    } else {
                        null
                    }
                    val stdlibRet = stdlibMethodReturnType(
                        recvType, methodName, receiverTypeArgs(nameExpr.origin)
                    )
                    if (traitRet != null) {
                        formatForTypeName(traitRet)
                    } else if (stdlibRet != null) {
                        formatForTypeName(stdlibRet)
                    } else {
                        val mangled = methodName?.let { resolveMethodMangled(it, recvType) }
                        formatForTypeName(mangled?.let { methodReturnTypes[it] })
                    }
                } else {
                    val ret = knownValueTypes[functionCName(expr)]
                    formatForTypeName(ret)
                }
            }
            is MemberAccessExpr -> {
                val memberName = (expr.member as? Identifier)?.value
                val fieldType = memberName?.let { fieldTypeOf(receiverTypeOf(expr.origin), it) }
                formatForTypeName(fieldType ?: memberName?.let { fieldTypes[it] } ?: knownValueTypes[memberName])
            }
            is Identifier -> {
                when (expr.value) {
                    "true", "false" -> "%d"
                    else -> formatForTypeName(knownValueTypes[expr.value] ?: fieldTypes[expr.value])
                }
            }
            else -> "%d"
        }
    }

    internal fun formatForTypeName(typeName: String?): String {
        return when (typeName) {
            null -> "%d"
            "Str" -> "%s"
            "Float32", "Float64" -> "%g"
            "Bool" -> "%d"
            // int64_t is `long` on LP64 and `long long` on LLP64; the print site
            // casts to long long so %lld is right on both.
            "Int64", "UInt64" -> "%lld"
            else -> "%d"
        }
    }

    /**
     * Return type of a stdlib method on a magic receiver, mirroring
     * [tryEmitCollectionMethod]. Used for print-format selection, where the
     * user-class method table has nothing to say.
     */
    internal fun stdlibMethodReturnType(
        recvType: String?,
        methodName: String?,
        typeArgs: List<String>
    ): String? {
        if (recvType == null || methodName == null) return null
        return when (recvType) {
            "Str" -> when (methodName) {
                "length" -> "Int32"
                "isEmpty", "contains", "startsWith", "endsWith", "equals" -> "Bool"
                "substring", "charAt", "trim", "toLower", "toUpper" -> "Str"
                "hashCode" -> "Int64"
                "split" -> "List"
                else -> null
            }
            "Num", "Int8", "Int16", "Int32", "Int64",
            "Float32", "Float64" -> when (methodName) {
                "toInt32" -> "Int32"
                "toInt64" -> "Int64"
                "toFloat32" -> "Float32"
                "toFloat64" -> "Float64"
                "abs" -> recvType
                else -> null
            }
            "Arr", "List" -> when (methodName) {
                "size" -> "Int32"
                "isEmpty", "contains" -> "Bool"
                "get", "removeAt", "remove" -> typeArgs.getOrNull(0)
                "clone", "toArr" -> "Arr"
                else -> null
            }
            "Map" -> when (methodName) {
                "size" -> "Int32"
                "isEmpty", "containsKey", "containsValue" -> "Bool"
                "get", "remove" -> "Maybe"
                "keys", "valuesArr", "entries" -> "Arr"
                else -> null
            }
            "Set" -> when (methodName) {
                "size" -> "Int32"
                "isEmpty", "add", "remove", "contains" -> "Bool"
                "toArr" -> "Arr"
                else -> null
            }
            "Stack", "Queue", "Deque" -> when (methodName) {
                "size" -> "Int32"
                "isEmpty" -> "Bool"
                "pop", "peek", "dequeue", "popFront", "popBack" -> "Maybe"
                else -> null
            }
            "Maybe" -> when (methodName) {
                "isSome", "isNone" -> "Bool"
                "unwrap", "unwrapOr" -> typeArgs.getOrNull(0)
                else -> null
            }
            "Result" -> when (methodName) {
                "isOk", "isErr" -> "Bool"
                "unwrap" -> typeArgs.getOrNull(0)
                "unwrapErr" -> typeArgs.getOrNull(1)
                else -> null
            }
            else -> null
        }
    }


    internal fun emitPrintCall(rawName: String, args: List<Expr>) {
        includeForIntrinsic(rawName)
        val canonical = rawName.removePrefix("@").trim('_').lowercase()
        // Kira's @trace is line-oriented in practice; treat it like println.
        val isPrintln = canonical == "println" || canonical == "trace" || canonical == "_trace_"
        val isEprint = canonical == "eprint"

        if (args.isEmpty()) {
            if (isPrintln) {
                buffer.append("println(\"\")")
            } else {
                buffer.append("print(\"\")")
            }
            return
        }

        // Single-arg path covers the common case.
        val arg = args.first()
        val spec = printfFormatFor(arg)
        val fmt = spec + if (isPrintln) "\\n" else ""
        val needsWiden = spec == "%lld"
        buffer.append(if (isEprint) "fprintf(stderr, \"" else "print(\"")
        buffer.append(fmt)
        buffer.append("\", ")
        if (needsWiden) buffer.append("(long long)(")
        arg.accept(this)
        if (needsWiden) buffer.append(")")
        buffer.append(")")
    }

    override fun visitThisExpr(thisExpr: ThisExpr) {
        emitThisExpr(thisExpr)
    }

    override fun visitIfExpr(ifExpr: IfExpr) {
        emitIfExpr(ifExpr)
    }

    override fun visitPlaceAssignmentExpr(placeAssignmentExpr: PlaceAssignmentExpr) {
        emitPlaceAssignmentExpr(placeAssignmentExpr)
    }

    override fun visitCharLiteral(charLiteral: CharLiteral) {
        emitCharLiteral(charLiteral)
    }

    override fun visitFunctionCallExpr(functionCallExpr: FunctionCallExpr) {
        emitFunctionCallExpr(functionCallExpr)
    }

    /**
     * The call's arguments in parameter order. An unbindable call (a name the
     * callee does not declare, a duplicate, a callee this backend cannot
     * resolve) is refused: the semantic analyzer reports the same case as a
     * diagnostic, so this only fires when analysis was skipped.
     */
    internal fun boundArguments(
        call: FunctionCallExpr,
        calleeName: String,
        parameterNames: List<String>?,
        defaults: List<FunctionDeclParameterExpr>? = null,
    ): List<Expr> {
        // A call may leave a default-valued parameter out, including one in the middle
        // (`f(1, c = 3)`). Bind it here rather than through NamedArguments, which refuses a
        // parameter without an argument, then append each missing declared value.
        if (defaults != null) {
            val slots = arrayOfNulls<Expr>(defaults.size)
            call.positionalParameters.forEachIndexed { index, arg ->
                if (index >= slots.size) {
                    throw IllegalStateException("Call to '$calleeName' has more arguments than parameters")
                }
                slots[index] = arg.value
            }
            call.namedParameters.forEach { named ->
                val index = defaults.indexOfFirst { it.name.value == named.name.value }
                if (index < 0) {
                    throw IllegalStateException("Call to '$calleeName' names no parameter '${named.name.value}'")
                }
                if (slots[index] != null) {
                    throw IllegalStateException("Call to '$calleeName' gives parameter '${named.name.value}' twice")
                }
                slots[index] = named.value
            }
            val out = ArrayList<Expr>(slots.size)
            for (index in slots.indices) {
                val value = slots[index] ?: defaults[index].defaultValue
                    ?: throw IllegalStateException(
                        "Call to '$calleeName' leaves parameter '${defaults[index].name.value}' without an argument"
                    )
                if (slots[index] == null && !isCallSiteDefault(value)) {
                    throw UnsupportedConstruct(
                        call,
                        "a call to '$calleeName' that omits '${defaults[index].name.value}', whose default value the C backend cannot evaluate at the call site",
                        targetName,
                    )
                }
                out += value
            }
            return out
        }
        return when (val binding = NamedArguments.bind(call, calleeName, parameterNames)) {
            is NamedArguments.Binding.Ordered -> binding.arguments
            is NamedArguments.Binding.Unbound -> throw IllegalStateException(binding.message)
        }
    }

    /** A default value that means the same thing at a call site as in the callee: no parameters or `this`. */
    internal fun isCallSiteDefault(expr: Expr): Boolean {
        return when (expr) {
            is IntegerLiteral, is FloatLiteral, is StringLiteral, is CharLiteral, is NullLiteral -> true
            is Identifier -> expr.value == "true" || expr.value == "false"
            is UnaryExpr -> isCallSiteDefault(expr.operand)
            is BinaryExpr -> isCallSiteDefault(expr.leftExpr) && isCallSiteDefault(expr.rightExpr)
            is TypeCastExpr -> isCallSiteDefault(expr.value)
            else -> false
        }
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

    override fun visitWithExpr(withExpr: WithExpr) {
        throw UnsupportedConstruct(
            withExpr,
            "a `with` builder used as a value (only a statement `recv with { ... }` is lowered)",
            targetName,
        )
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

    override fun visitInterpolatedStringLiteral(interpolatedStringLiteral: InterpolatedStringLiteral) {
        emitInterpolatedStringLiteral(interpolatedStringLiteral)
    }

    /**
     * Re-escape decoded string characters for a C literal. Control
     * characters use three-digit octal so a following digit cannot extend
     * the escape (as it would with `\x`).
     */
    internal fun escapeCString(value: String): String {
        val sb = StringBuilder(value.length + 8)
        value.forEach { c ->
            when (c) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\t' -> sb.append("\\t")
                '\r' -> sb.append("\\r")
                else -> {
                    if (c.code < 0x20 || c.code == 0x7f) {
                        sb.append('\\')
                        sb.append(Integer.toOctalString(c.code).padStart(3, '0'))
                    } else {
                        sb.append(c)
                    }
                }
            }
        }
        return sb.toString()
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

    override fun visitVariableDecl(variableDecl: VariableDecl) {
        emitVariableDecl(variableDecl)
    }

    override fun visitFunctionDecl(functionDecl: FunctionDecl) {
        emitFunctionDecl(functionDecl)
    }

    override fun visitClassDecl(classDecl: ClassDecl) {
        emitClassDecl(classDecl)
    }

    override fun visitStructDecl(structDecl: StructDecl) {
        emitStructDecl(structDecl)
    }

    /**
     * Emit `Class_finalize` when the class owns class-typed fields, and return
     * the finalizer argument for kira_rc_alloc_with (`null` when it owns none).
     *
     * Constructor arguments arrive borrowed, so the factory retains each owned
     * field; the finalizer releases them when the owner's count hits zero.
     */
    /**
     * A class's `initially` block runs at the end of its ARC factory, after every field holds
     * its constructor value. Bare field names in the block are the new object's fields, not
     * constructor parameters of the same spelling; locals declared in the block shadow them.
     */
    internal fun emitInitially(
        className: String,
        statements: List<Statement>?,
        baseName: String = className,
        receiverName: String = "this",
        receiverArrow: Boolean = true,
    ) {
        if (statements.isNullOrEmpty()) return
        val savedClass = currentMethodClass
        val savedReturn = currentReturnType
        val savedReceiver = fieldReceiverName
        val savedArrow = fieldReceiverArrow
        currentMethodClass = className
        fieldReceiverName = receiverName
        fieldReceiverArrow = receiverArrow
        currentReturnType = "Void"
        // A field is reached through `this`; a parameter of the factory never is.
        val shadowed = mutableMapOf<String, String>()
        classFieldsFor(className, baseName).map { it.first }.forEach { name ->
            knownValueTypes[name]?.let { shadowed[name] = it }
            knownValueTypes.remove(name)
        }
        pushArcScope()
        statements.forEach { it.accept(this) }
        popArcScope(terminated = endsWithReturn(statements))
        shadowed.forEach { (name, type) -> knownValueTypes[name] = type }
        currentReturnType = savedReturn
        currentMethodClass = savedClass
        fieldReceiverName = savedReceiver
        fieldReceiverArrow = savedArrow
    }

    internal fun emitClassFinalizer(cName: String, ownedFields: List<String>): String {
        if (ownedFields.isEmpty()) return "null"
        appendIndented("static Void ")
        buffer.append(cName)
        buffer.appendLine("_finalize(Void* p)")
        appendIndentedLine("{")
        indentLevel++
        appendIndented("")
        buffer.append(cName)
        buffer.append("* self = (")
        buffer.append(cName)
        buffer.appendLine("*)p;")
        ownedFields.forEach { field ->
            appendIndented("kira_rc_release(self->")
            buffer.append(field)
            buffer.appendLine(");")
        }
        indentLevel--
        appendIndentedLine("}")
        buffer.appendLine()
        return "${cName}_finalize"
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
