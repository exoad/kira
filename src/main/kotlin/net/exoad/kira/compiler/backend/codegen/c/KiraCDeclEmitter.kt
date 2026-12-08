package net.exoad.kira.compiler.backend.codegen.c


import net.exoad.kira.compiler.CompilationUnit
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

internal fun KiraCCodeGenerator.emitVariableDecl(variableDecl: VariableDecl) {
        if (isMagicDecl(variableDecl)) {
            return
        }
        userSymbols.add(cName(variableDecl.name.value))
        val typeName = typeNameOf(variableDecl.type)
        recordContainerTypeArgs(variableDecl.name.value, typeName, variableDecl.type)
        if (emittingClassMembers) {
            fieldTypes[variableDecl.name.value] = typeName
            // Field only: no initializer inside struct
            appendIndented("")
            variableDecl.type.accept(this)
            buffer.append(" ")
            // Field names must not go through this-> rewriting
            buffer.append(cName(variableDecl.name.value))
            buffer.appendLine(";")
            return
        }
        knownValueTypes[variableDecl.name.value] = typeName
        // Track locals needing scope-end cleanup: class references (refcounted)
        // and containers (own a heap buffer).
        if (userClassNames.contains(typeName) || typeName in disposableContainers) {
            registerArcLocal(variableDecl.name.value, typeName)
        }
        appendIndented("")
        variableDecl.type.accept(this)
        buffer.append(" ")
        variableDecl.name.accept(this)
        if (variableDecl.value != null) {
            buffer.append(" = ")
            // Empty Map/Arr typed locals with missing/empty init
            val value = variableDecl.value!!
            // Let an Arr literal see its declared element type so pointer
            // elements (Arr<Str>) get slot-cast instead of truncated.
            val previousElem = pendingArrayElementType
            pendingArrayElementType = containerTypeArgs[variableDecl.name.value]?.firstOrNull()
            if (value is ObjectInitExpr && value.positionalArgs.isEmpty() && isCollectionType(typeName)) {
                value.accept(this)
            } else if (typeName == "Maybe" && !isMaybeTyped(value)) {
                // `p: Maybe<Pet> { null }` -> Maybe_none(); any other value is
                // wrapped as present. Maybe is the only nullable shape.
                emitMaybeCoercion(value, containerTypeArgs[variableDecl.name.value]?.firstOrNull())
            } else {
                emitCoercedTraitValue(value, typeName)
            }
            pendingArrayElementType = previousElem
            // `b: Pet { a }` copies a reference we do not own; without a retain
            // both names would release the same object.
            if (userClassNames.contains(typeName) && isBorrowedRef(value)) {
                buffer.appendLine(";")
                appendIndented("kira_rc_retain(")
                variableDecl.name.accept(this)
                buffer.append(")")
            }
        } else if (isCollectionType(typeName)) {
            buffer.append(" = ")
            when (typeName) {
                "Map" -> buffer.append("Map_new_i()")
                "Arr" -> buffer.append("Arr_empty()")
                "Maybe" -> buffer.append("Maybe_none()")
                "Result" -> buffer.append("Result_err(0)")
                else -> buffer.append("${typeName}_new()")
            }
        } else if (userClassNames.contains(typeName)) {
            // Uninitialized class-typed local: null-init so scope-end release is safe.
            buffer.append(" = null")
        }
        buffer.appendLine(";")
    }

internal fun KiraCCodeGenerator.emitFunctionDecl(functionDecl: FunctionDecl) {
        if (isMagicDecl(functionDecl)) {
            return
        }
        enterModuleOf(functionDecl)
        // Generic templates are monomorphized separately; skip the template body.
        if (isGenericFunction(functionDecl)) {
            return
        }
        // Methods inside classes: skip body emission in baseline (no vtable yet)
        if (emittingClassMembers) {
            return
        }

        val kiraName = functionLikeName(functionDecl.name)
        // @_extern stubs: prototype only (already emitted); never emit a body.
        if (isExternFunction(kiraName)) {
            knownValueTypes[kiraName] = typeNameOf(functionDecl.def.returnTypeSpecifier)
            return
        }
        val functionName = userFunctionCName(kiraName)
        val returnTypeName = typeNameOf(functionDecl.def.returnTypeSpecifier)
        val returnsVoid = returnTypeName == "Void"
        knownValueTypes[kiraName] = returnTypeName
        knownValueTypes[functionName] = returnTypeName
        userSymbols.add(functionName)
        functionDecl.def.parameters.forEach { userSymbols.add(it.name.value) }

        // Parameters are visible for print-format heuristics inside the body.
        functionDecl.def.parameters.forEach { param ->
            val paramType = typeNameOf(param.typeSpecifier)
            knownValueTypes[param.name.value] = paramType
            recordContainerTypeArgs(param.name.value, paramType, param.typeSpecifier)
        }

        appendIndented("")
        if (functionName == "main" && returnsVoid) {
            // Host entry: Int32 main(Void) per Jack guide
            buffer.append("Int32")
        } else {
            functionDecl.def.returnTypeSpecifier.accept(this)
        }
        buffer.append(" ")
        buffer.append(functionName)
        buffer.append("(")
        if (functionDecl.def.parameters.isEmpty()) {
            buffer.append("Void")
        } else {
            functionDecl.def.parameters.forEachIndexed { idx, parameter ->
                if (idx > 0) buffer.append(", ")
                parameter.accept(this)
            }
        }
        buffer.append(")")
        if (functionDecl.def.body == null) {
            buffer.appendLine(";")
            return
        }
        buffer.appendLine()
        appendIndentedLine("{")
        indentLevel++
        pushArcScope()
        val savedReturnType = currentReturnType
        currentReturnType = returnTypeName
        val savedHostMain = inHostMain
        inHostMain = functionName == "main" && returnsVoid
        functionDecl.def.body!!.forEach { it.accept(this) }
        inHostMain = savedHostMain
        currentReturnType = savedReturnType
        // Fall-through path: an explicit `return` already emitted its own
        // releases, so this only covers reaching the closing brace.
        val bodyTerminated = endsWithReturn(functionDecl.def.body)
        if (functionName == "main" && returnsVoid) {
            popArcScope(terminated = bodyTerminated)
            appendIndentedLine("return 0;")
        } else {
            popArcScope(terminated = bodyTerminated)
        }
        indentLevel--
        appendIndentedLine("}")
    }

internal fun KiraCCodeGenerator.emitClassDecl(classDecl: ClassDecl) {
        if (isMagicDecl(classDecl)) {
            return
        }
        enterModuleOf(classDecl)
        // Generic class templates are monomorphized into specialized structs.
        if (isGenericClass(classDecl)) {
            return
        }
        // @_opaque foreign types: incomplete struct only (no Kira fields/ARC).
        if (isOpaqueTypeName(baseTypeNameOf(classDecl.name))) {
            return
        }
        val className = typeNameOf(classDecl.name)
        val fields = classDecl.members.filterIsInstance<VariableDecl>()
        val methods = classDecl.members.filterIsInstance<FunctionDecl>()
        userSymbols.add(className)

        // Forward decl already emitted `typedef struct Class Class;`.
        // Define the body with a tagged struct so the typedef alias completes.
        appendIndented("struct ")
        buffer.append(className)
        buffer.appendLine()
        appendIndentedLine("{")
        indentLevel++
        if (fields.isEmpty()) {
            // Empty struct: one unused char to stay standard-compliant
            appendIndentedLine("Utf8 _empty;")
        } else {
            emittingClassMembers = true
            fields.forEach { it.accept(this) }
            emittingClassMembers = false
        }
        indentLevel--
        appendIndentedLine("};")
        buffer.appendLine()

        // Lower methods as free functions: Ret Class_method(Class* this, ...)
        methods.forEach { method ->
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
            userSymbols.add(methodName)
            method.def.parameters.forEach { userSymbols.add(it.name.value) }

            appendIndented("")
            buffer.append(mapTypeName(returnTypeName))
            buffer.append(" ")
            buffer.append(mangled)
            buffer.append("(")
            buffer.append(className)
            buffer.append("* this")
            method.def.parameters.forEach { param ->
                buffer.append(", ")
                param.accept(this)
            }
            buffer.appendLine(")")
            appendIndentedLine("{")
            indentLevel++
            // Parameters are locals for this body
            method.def.parameters.forEach { param ->
                val paramType = typeNameOf(param.typeSpecifier)
                knownValueTypes[param.name.value] = paramType
                recordContainerTypeArgs(param.name.value, paramType, param.typeSpecifier)
            }
            pushArcScope()
            currentMethodClass = className
            val savedReturnType = currentReturnType
            currentReturnType = returnTypeName
            method.def.body?.forEach { it.accept(this) }
            currentReturnType = savedReturnType
            currentMethodClass = null
            popArcScope(terminated = endsWithReturn(method.def.body))
            // Drop param locals so they don't leak
            method.def.parameters.forEach { param ->
                knownValueTypes.remove(param.name.value)
            }
            indentLevel--
            appendIndentedLine("}")
            buffer.appendLine()
        }

        // ARC factory: Class_new(field args...) -> heap-allocated Class* with RC=1.
        // A fieldless class gets one too, so `T { }` is constructible and `initially` can run.
        run {
            userSymbols.add("${className}_new")
            userSymbols.add("${className}_finalize")
            emitClassFinalizer(
                className,
                fields.filter { userClassNames.contains(typeNameOf(it.type)) }.map { cName(it.name.value) }
            )
            appendIndented("simple ")
            buffer.append(mapTypeName(className))
            buffer.append(" ")
            buffer.append(className)
            buffer.append("_new(")
            fields.forEachIndexed { i, field ->
                if (i > 0) buffer.append(", ")
                buffer.append(mapTypeName(typeNameOf(field.type)))
                buffer.append(" ")
                buffer.append(cName(field.name.value))
            }
            buffer.appendLine(")")
            appendIndentedLine("{")
            indentLevel++
            val owned = fields.filter { userClassNames.contains(typeNameOf(it.type)) }
                .map { cName(it.name.value) }
            appendIndented("")
            buffer.append(mapTypeName(className))
            buffer.append(" self = (")
            buffer.append(className)
            buffer.append("*)kira_rc_alloc_with(sizeof(")
            buffer.append(className)
            buffer.append("), ")
            buffer.append(if (owned.isEmpty()) "null" else "${className}_finalize")
            buffer.appendLine(");")
            fields.forEach { field ->
                appendIndented("self->")
                buffer.append(cName(field.name.value))
                buffer.append(" = ")
                buffer.append(cName(field.name.value))
                buffer.appendLine(";")
            }
            emitInitially(className, classDecl.initially, receiverName = "self")
            appendIndentedLine("return self;")
            indentLevel--
            appendIndentedLine("}")
            buffer.appendLine()
        }
    }

internal fun KiraCCodeGenerator.emitStructDecl(structDecl: StructDecl) {
        val base = baseTypeNameOf(structDecl.name)
        if (isMagicDecl(structDecl) || base == "Range") return
        if (structDecl.name.children.isNotEmpty()) {
            throw UnsupportedConstruct(structDecl, "a generic struct declaration", targetName)
        }
        if (structDecl.traits.isNotEmpty()) {
            throw UnsupportedConstruct(structDecl, "a struct implementing a trait", targetName)
        }
        val fields = structDecl.members.filterIsInstance<VariableDecl>()
        fields.forEach { field ->
            val fieldType = typeNameOf(field.type)
            if (userClassNames.contains(fieldType) || fieldType in disposableContainers || structNames.contains(fieldType)) {
                throw UnsupportedConstruct(
                    structDecl,
                    "a struct field of type '$fieldType' (a value copy would share its storage)",
                    targetName,
                )
            }
        }
        val className = typeNameOf(structDecl.name)
        structNames.add(className)
        structFields[className] = fields.map { it.name.value to typeNameOf(it.type) }
        structDefaults[className] = fields.map { it.value }
        userSymbols.add(className)
        userSymbols.add("${className}_new")

        appendIndented("struct ")
        buffer.appendLine(className)
        appendIndentedLine("{")
        indentLevel++
        if (fields.isEmpty()) {
            appendIndentedLine("Utf8 _empty;")
        } else {
            fields.forEach { field ->
                fieldTypes[field.name.value] = typeNameOf(field.type)
                userSymbols.add(cName(field.name.value))
                appendIndented("")
                buffer.append(mapTypeName(typeNameOf(field.type)))
                buffer.append(" ")
                buffer.append(cName(field.name.value))
                buffer.appendLine(";")
            }
        }
        indentLevel--
        appendIndentedLine("};")
        buffer.appendLine()

        // Value factory: fields by value (the construction fills declared defaults), then
        // `initially`; the result is the struct itself, not a heap object.
        appendIndented("simple ")
        buffer.append(className)
        buffer.append(" ")
        buffer.append(className)
        buffer.append("_new(")
        if (fields.isEmpty()) {
            buffer.append("Void")
        } else {
            fields.forEachIndexed { index, field ->
                if (index > 0) buffer.append(", ")
                buffer.append(mapTypeName(typeNameOf(field.type)))
                buffer.append(" ")
                buffer.append(cName(field.name.value))
            }
        }
        buffer.appendLine(")")
        appendIndentedLine("{")
        indentLevel++
        appendIndented(className)
        buffer.appendLine(" self;")
        fields.forEach { field ->
            appendIndented("self.")
            buffer.append(cName(field.name.value))
            buffer.append(" = ")
            buffer.append(cName(field.name.value))
            buffer.appendLine(";")
        }
        if (fields.isEmpty()) appendIndentedLine("self._empty = 0;")
        emitInitially(className, structDecl.initially, receiverName = "self", receiverArrow = false)
        appendIndentedLine("return self;")
        indentLevel--
        appendIndentedLine("}")
        buffer.appendLine()

        structDecl.members.filterIsInstance<FunctionDecl>().forEach { method ->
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
            userSymbols.add(methodName)
            method.def.parameters.forEach { userSymbols.add(it.name.value) }

            appendIndented("")
            buffer.append(mapTypeName(returnTypeName))
            buffer.append(" ")
            buffer.append(mangled)
            buffer.append("(")
            buffer.append(className)
            buffer.append("* this")
            method.def.parameters.forEach { param ->
                buffer.append(", ")
                param.accept(this)
            }
            buffer.appendLine(")")
            appendIndentedLine("{")
            indentLevel++
            method.def.parameters.forEach { param ->
                val paramType = typeNameOf(param.typeSpecifier)
                knownValueTypes[param.name.value] = paramType
                recordContainerTypeArgs(param.name.value, paramType, param.typeSpecifier)
            }
            pushArcScope()
            currentMethodClass = className
            fieldReceiverName = "this"
            fieldReceiverArrow = true
            val savedReturnType = currentReturnType
            currentReturnType = returnTypeName
            method.def.body?.forEach { it.accept(this) }
            currentReturnType = savedReturnType
            currentMethodClass = null
            fieldReceiverName = "this"
            fieldReceiverArrow = true
            popArcScope(terminated = endsWithReturn(method.def.body))
            method.def.parameters.forEach { param -> knownValueTypes.remove(param.name.value) }
            indentLevel--
            appendIndentedLine("}")
            buffer.appendLine()
        }
    }

internal fun KiraCCodeGenerator.emitModuleDecl(moduleDecl: ModuleDecl) {
        currentModuleUri = moduleDecl.uri.value
        appendIndentedLine("/* module ${moduleDecl.uri.value} */")
    }

internal fun KiraCCodeGenerator.emitTraitDecl(traitDecl: TraitDecl) {
        // Traits are lowered structurally in emitTraitStructs / emitTraitTables.
        // Nothing to emit at the statement site.
    }

internal fun KiraCCodeGenerator.emitTypeAliasDecl(typeAliasDecl: TypeAliasDecl) {
        if (isMagicDecl(typeAliasDecl)) {
            return
        }
        appendIndented("typedef ")
        typeAliasDecl.target.accept(this)
        buffer.append(" ")
        when (val id = typeAliasDecl.alias.identifier) {
            is Identifier -> {
                userSymbols.add(id.value)
                buffer.append(id.value)
            }
            else -> typeAliasDecl.alias.accept(this)
        }
        buffer.appendLine(";")
    }
