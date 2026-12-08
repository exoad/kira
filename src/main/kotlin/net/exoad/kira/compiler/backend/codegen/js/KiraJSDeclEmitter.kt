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

internal fun KiraJSCodeGenerator.emitVariableDecl(variableDecl: VariableDecl) {
        if (isMagicDecl(variableDecl)) {
            return
        }
        userSymbols.add(variableDecl.name.value)
        val typeName = typeNameOf(variableDecl.type)
        val name = variableDecl.name.value
        recordContainerTypeArgs(name, variableDecl.type)
        if (emittingClassMembers) {
            fieldTypes[name] = typeName
            return
        }
        knownValueTypes[name] = typeName
        val isMutable = variableDecl.modifiers.any { it == Modifier.MUTABLE }
        val kind = if (isMutable) "let" else "const"
        appendIndented("$kind $name")
        when {
            variableDecl.value != null -> {
                buffer.append(" = ")
                val value = variableDecl.value!!
                if (value is ObjectInitExpr && value.positionalArgs.isEmpty() && isCollectionType(typeName)) {
                    emitEmptyContainerFactory(baseTypeNameOf(value.typeName))
                } else {
                    // `p: Maybe<T> { null }` -> kira_none(); any other value is the
                    // present case. A struct, Arr or Maybe copies at the boundary.
                    emitValueForType(value, typeName)
                }
            }
            isCollectionType(typeName) -> {
                buffer.append(" = ")
                emitEmptyContainerFactory(typeName)
            }
            userClassNames.contains(typeName) -> {
                buffer.append(" = null")
            }
            else -> {
                // Scalars stay undefined until assigned.
            }
        }
        buffer.appendLine(";")
    }

internal fun KiraJSCodeGenerator.emitFunctionDecl(functionDecl: FunctionDecl) {
        if (isMagicDecl(functionDecl)) {
            return
        }
        enterModuleOf(functionDecl)
        // Methods inside classes: emitted in visitClassDecl.
        if (emittingClassMembers) {
            return
        }
        val kiraName = functionLikeName(functionDecl.name)
        if (isExternFunction(kiraName)) {
            appendIndentedLine("// @_extern $kiraName: foreign edge not supported on the JS backend yet")
            return
        }
        userSymbols.add(kiraName)
        functionDecl.def.parameters.forEach { userSymbols.add(it.name.value) }
        val returnTypeName = typeNameOf(functionDecl.def.returnTypeSpecifier)
        knownValueTypes[kiraName] = returnTypeName

        appendIndented("function ")
        buffer.append(kiraName)
        buffer.append("(")
        functionDecl.def.parameters.forEachIndexed { idx, param ->
            if (idx > 0) buffer.append(", ")
            buffer.append(param.name.value)
            param.defaultValue?.let { default ->
                buffer.append(" = ")
                default.accept(this)
            }
        }
        buffer.appendLine(") {")
        indentLevel++
        functionDecl.def.parameters.forEach { param ->
            knownValueTypes[param.name.value] = typeNameOf(param.typeSpecifier)
            recordContainerTypeArgs(param.name.value, param.typeSpecifier)
        }
        if (functionDecl.def.body != null) {
            val savedReturn = currentReturnType
            currentReturnType = returnTypeName
            functionDecl.def.body!!.forEach { it.accept(this) }
            currentReturnType = savedReturn
        } else {
            appendIndentedLine("// noimpl")
        }
        functionDecl.def.parameters.forEach { param ->
            knownValueTypes.remove(param.name.value)
        }
        indentLevel--
        appendIndentedLine("}")
        buffer.appendLine()
    }

internal fun KiraJSCodeGenerator.emitClassDecl(classDecl: ClassDecl) {
        if (isMagicDecl(classDecl)) {
            return
        }
        enterModuleOf(classDecl)
        val base = baseTypeNameOf(classDecl.name)
        if (isOpaqueTypeName(base)) {
            appendIndentedLine("// @_opaque $base: foreign edge not supported on the JS backend yet")
            return
        }
        emitObjectTypeDecl(
            className = typeNameOf(classDecl.name),
            fields = classDecl.members.filterIsInstance<VariableDecl>(),
            methods = classDecl.members.filterIsInstance<FunctionDecl>(),
            initially = classDecl.initially,
            isStruct = false,
        )
    }

internal fun KiraJSCodeGenerator.emitStructDecl(structDecl: StructDecl) {
        if (isMagicDecl(structDecl)) {
            return
        }
        enterModuleOf(structDecl)
        val base = baseTypeNameOf(structDecl.name)
        if (isOpaqueTypeName(base)) {
            appendIndentedLine("// @_opaque $base: foreign edge not supported on the JS backend yet")
            return
        }
        emitObjectTypeDecl(
            className = typeNameOf(structDecl.name),
            fields = structDecl.members.filterIsInstance<VariableDecl>(),
            methods = structDecl.members.filterIsInstance<FunctionDecl>(),
            initially = structDecl.initially,
            isStruct = true,
        )
    }

/** One JS class for a user class or a value struct. Every field is a constructor parameter, so a
 * construction can pass defaults and named construction can leave a hole as `undefined`; the
 * class's `initially` runs at the end of the constructor, after every field holds. */
internal fun KiraJSCodeGenerator.emitObjectTypeDecl(
        className: String,
        fields: List<VariableDecl>,
        methods: List<FunctionDecl>,
        initially: List<Statement>?,
        isStruct: Boolean,
) {
        userSymbols.add(className)
        methods.forEach { method ->
            userSymbols.add(functionLikeName(method.name))
            method.def.parameters.forEach { userSymbols.add(it.name.value) }
        }
        fields.forEach { userSymbols.add(it.name.value) }

        appendIndented("class ")
        buffer.append(className)
        buffer.appendLine(" {")
        indentLevel++

        // Constructor: every field is a positional parameter. Call sites fill a
        // defaulted field, and a named construction leaves an omitted one as undefined.
        appendIndented("constructor(")
        fields.forEachIndexed { i, field ->
            if (i > 0) buffer.append(", ")
            buffer.append(field.name.value)
        }
        if (fields.isEmpty() && initially == null) {
            buffer.appendLine(") {}")
        } else {
            buffer.appendLine(") {")
            indentLevel++
            fields.forEach { field ->
                appendIndented("this.")
                buffer.append(field.name.value)
                buffer.append(" = ")
                buffer.append(field.name.value)
                buffer.appendLine(";")
            }
            if (initially != null) {
                val savedClass = currentMethodClass
                currentMethodClass = className
                initially.forEach { it.accept(this) }
                currentMethodClass = savedClass
            }
            indentLevel--
            appendIndentedLine("}")
        }

        // C copies a struct at every value boundary. The copy takes every declared field,
        // recursively (a nested struct, an Arr's or a Maybe's contents), and does not rerun
        // `initially`, which already ran when the source was built.
        if (isStruct) {
            userSymbols.add("__kira_copy")
            appendIndentedLine("__kira_copy() {")
            indentLevel++
            appendIndented("const copy = Object.create(")
            buffer.append(className)
            buffer.appendLine(".prototype);")
            fields.forEach { field ->
                appendIndented("copy.")
                buffer.append(field.name.value)
                buffer.append(" = kira_value_copy(this.")
                buffer.append(field.name.value)
                buffer.appendLine(");")
            }
            appendIndentedLine("return copy;")
            indentLevel--
            appendIndentedLine("}")

            // `==` on a value struct compares every field, recursively, as C++'s defaulted
            // operator== and py's __eq__ do. Field names are the minifier's own, so this body
            // survives minification where a runtime walk over field names would not.
            userSymbols.add("__kira_eq")
            appendIndentedLine("__kira_eq(other) {")
            indentLevel++
            appendIndented("return other instanceof ")
            buffer.append(className)
            if (fields.isEmpty()) {
                buffer.appendLine(";")
            } else {
                buffer.appendLine(" &&")
                fields.forEachIndexed { index, field ->
                    appendIndented("kira_value_equals(this.")
                    buffer.append(field.name.value)
                    buffer.append(", other.")
                    buffer.append(field.name.value)
                    buffer.append(")")
                    buffer.appendLine(if (index == fields.size - 1) ";" else " &&")
                }
            }
            indentLevel--
            appendIndentedLine("}")
        }

        // Methods: plain prototype methods; JS dispatch is natural. A method's
        // default parameters are the source of an omitted argument's value.
        methods.forEach { method ->
            if (method.isStub()) return@forEach
            val methodName = functionLikeName(method.name)
            appendIndented(methodName)
            buffer.append("(")
            val savedClass = currentMethodClass
            currentMethodClass = null
            method.def.parameters.forEachIndexed { idx, param ->
                if (idx > 0) buffer.append(", ")
                buffer.append(param.name.value)
                param.defaultValue?.let { default ->
                    buffer.append(" = ")
                    default.accept(this)
                }
            }
            currentMethodClass = savedClass
            buffer.appendLine(") {")
            indentLevel++
            method.def.parameters.forEach { param ->
                knownValueTypes[param.name.value] = typeNameOf(param.typeSpecifier)
                recordContainerTypeArgs(param.name.value, param.typeSpecifier)
            }
            val savedReturn = currentReturnType
            currentReturnType = typeNameOf(method.def.returnTypeSpecifier)
            currentMethodClass = className
            method.def.body?.forEach { it.accept(this) }
            currentReturnType = savedReturn
            currentMethodClass = savedClass
            method.def.parameters.forEach { param ->
                knownValueTypes.remove(param.name.value)
            }
            indentLevel--
            appendIndentedLine("}")
        }

        indentLevel--
        appendIndentedLine("}")
        buffer.appendLine()
    }

internal fun KiraJSCodeGenerator.emitModuleDecl(moduleDecl: ModuleDecl) {
        appendIndentedLine("// module \"${moduleDecl.uri.value}\"")
    }

internal fun KiraJSCodeGenerator.emitTraitDecl(traitDecl: TraitDecl) {
        // Traits are erased at runtime; duck typing does the dispatch.
        appendIndentedLine("// trait ${baseTypeNameOf(traitDecl.name)}")
    }

internal fun KiraJSCodeGenerator.emitTypeAliasDecl(typeAliasDecl: TypeAliasDecl) {
        if (isMagicDecl(typeAliasDecl)) {
            return
        }
        // Type aliases are erased at runtime.
        appendIndentedLine("// alias ${(typeAliasDecl.alias.identifier as? Identifier)?.value ?: "?"}")
    }
