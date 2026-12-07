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
                } else if (typeName == "Maybe" && !producesMaybe(value)) {
                    // `p: Maybe<T> { null }` -> kira_none(); any other value is the
                    // present case. Mirrors the C backend so null safety behaves
                    // the same on both targets.
                    if (isNullValue(value)) {
                        buffer.append("kira_none()")
                    } else {
                        buffer.append("kira_some(")
                        value.accept(this)
                        buffer.append(")")
                    }
                } else {
                    value.accept(this)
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
        }
        buffer.appendLine(") {")
        indentLevel++
        functionDecl.def.parameters.forEach { param ->
            knownValueTypes[param.name.value] = typeNameOf(param.typeSpecifier)
            recordContainerTypeArgs(param.name.value, param.typeSpecifier)
        }
        if (functionDecl.def.body != null) {
            functionDecl.def.body!!.forEach { it.accept(this) }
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
        if (classDecl.initially != null) {
            throw UnsupportedConstruct(classDecl, "a class with an 'initially' block", targetName)
        }
        if (isMagicDecl(classDecl)) {
            return
        }
        enterModuleOf(classDecl)
        val base = baseTypeNameOf(classDecl.name)
        if (isOpaqueTypeName(base)) {
            appendIndentedLine("// @_opaque $base: foreign edge not supported on the JS backend yet")
            return
        }
        val className = typeNameOf(classDecl.name)
        val fields = classDecl.members.filterIsInstance<VariableDecl>()
        val methods = classDecl.members.filterIsInstance<FunctionDecl>()
        // A field with no value is given at construction; one with a value defaults to it.
        val requireFields = fields.filter { field -> field.value == null }
        val defaultFields = fields.filter { field -> field.value != null }
        userSymbols.add(className)
        methods.forEach { userSymbols.add(functionLikeName(it.name)) }

        appendIndented("class ")
        buffer.append(className)
        buffer.appendLine(" {")
        indentLevel++

        // Constructor: require fields become positional params; defaulted
        // fields are set from their initializer inside the body.
        appendIndented("constructor(")
        requireFields.forEachIndexed { i, field ->
            if (i > 0) buffer.append(", ")
            buffer.append(field.name.value)
        }
        if (requireFields.isEmpty() && defaultFields.isEmpty()) {
            buffer.appendLine(") {}")
        } else {
            buffer.appendLine(") {")
            indentLevel++
            requireFields.forEach { field ->
                appendIndented("this.")
                buffer.append(field.name.value)
                buffer.append(" = ")
                buffer.append(field.name.value)
                buffer.appendLine(";")
            }
            defaultFields.forEach { field ->
                appendIndented("this.")
                buffer.append(field.name.value)
                buffer.append(" = ")
                field.value!!.accept(this)
                buffer.appendLine(";")
            }
            indentLevel--
            appendIndentedLine("}")
        }

        // Methods: plain prototype methods; JS dispatch is natural.
        methods.forEach { method ->
            if (method.isStub()) return@forEach
            val methodName = functionLikeName(method.name)
            method.def.parameters.forEach { userSymbols.add(it.name.value) }
            appendIndented(methodName)
            buffer.append("(")
            method.def.parameters.forEachIndexed { idx, param ->
                if (idx > 0) buffer.append(", ")
                buffer.append(param.name.value)
            }
            buffer.appendLine(") {")
            indentLevel++
            method.def.parameters.forEach { param ->
                knownValueTypes[param.name.value] = typeNameOf(param.typeSpecifier)
            recordContainerTypeArgs(param.name.value, param.typeSpecifier)
            }
            val savedClass = currentMethodClass
            currentMethodClass = className
            method.def.body?.forEach { it.accept(this) }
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
