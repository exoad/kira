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

internal fun KiraJSCodeGenerator.emitBinaryExpr(binaryExpr: BinaryExpr) {
        // `x in r` and a range as a value need the typed model, which this backend does not read.
        if (binaryExpr.operator == BinaryOp.IN) {
            throw UnsupportedConstruct(binaryExpr, "`in` outside a while-in loop (x in a..b, x in r)", targetName)
        }
        val op = binaryExpr.operator
        // Non-primitive operands desugar to the op_* overload.
        if (OperatorIntrinsics.binaryName(op) != null &&
            (isKnownNonPrimitive(binaryExpr.leftExpr) || isKnownNonPrimitive(binaryExpr.rightExpr))
        ) {
            emitOperatorCall(
                OperatorIntrinsics.binaryName(op)!!,
                listOf(binaryExpr.leftExpr, binaryExpr.rightExpr)
            )
            return
        }
        // Kira int / int is integer division (C truncates toward zero); JS /
        // is float division, so non-float operands must be truncated.
        if (op == BinaryOp.DIV &&
            !isFloatTyped(binaryExpr.leftExpr) &&
            !isFloatTyped(binaryExpr.rightExpr)
        ) {
            buffer.append("Math.trunc((")
            binaryExpr.leftExpr.accept(this)
            buffer.append(" / ")
            binaryExpr.rightExpr.accept(this)
            buffer.append("))")
            return
        }
        buffer.append("(")
        binaryExpr.leftExpr.accept(this)
        buffer.append(" ${binaryOpSymbol(op)} ")
        binaryExpr.rightExpr.accept(this)
        buffer.append(")")
    }

internal fun KiraJSCodeGenerator.emitAssignmentExpr(assignmentExpr: AssignmentExpr) {
        assignmentExpr.target.accept(this)
        buffer.append(" = ")
        assignmentExpr.value.accept(this)
    }

internal fun KiraJSCodeGenerator.emitFunctionCallExpr(functionCallExpr: FunctionCallExpr) {
        if (HalfOpenSyntax.isEither(functionCallExpr)) {
            throw UnsupportedConstruct(functionCallExpr, "`until` or `indices` (removed: a range is `a..b`)", targetName)
        }
        guardNewCallForms(functionCallExpr)
        val nameExpr = functionCallExpr.name
        val args = boundArguments(functionCallExpr)

        if (nameExpr is MemberAccessExpr) {
            emitMethodCall(functionCallExpr, nameExpr, args)
            return
        }
        // In a magic type's body, a bare name of one of its members is a call on `self`.
        val self = magicSelfType
        if (self != null && nameExpr is Identifier && compilationUnit.isMagicMemberName(self, nameExpr.value)) {
            emitMethodCall(functionCallExpr, MemberAccessExpr(Identifier("self"), nameExpr), args)
            return
        }

        // Free-function / intrinsic / bare-method call.
        val rawName = functionLikeName(nameExpr)
        if (isPrintLike(rawName)) {
            emitPrintCall(rawName, args)
            return
        }
        // Bare method call inside a class body: `method(args)` -> `this.method(args)`.
        val cls = currentMethodClass
        if (cls != null && methodsByClass[cls]?.contains(rawName) == true) {
            buffer.append("this.")
            buffer.append(rawName)
            buffer.append("(")
            args.forEachIndexed { i, arg ->
                if (i > 0) buffer.append(", ")
                arg.accept(this)
            }
            buffer.append(")")
            return
        }
        // A function in the caller's scope (its module's own, or a `pub` one
        // of a module it `use`s) shadows the ambient magic name of the same
        // spelling: a user `fx ceil` is called, not Math.ceil, and a user
        // `fx assert` is called, not the runtime's kira_assert (the C backend
        // asks the same table, so both pick the same callee). A function some
        // other module declares is out of scope, and Math.ceil stands.
        val declaredHere = functionScopes.resolves(callerModuleUri, rawName)
        if (!declaredHere && rawName == "assert") {
            buffer.append("kira_assert(")
            args.forEachIndexed { i, arg ->
                if (i > 0) buffer.append(", ")
                arg.accept(this)
            }
            buffer.append(")")
            return
        }
        val math = if (declaredHere) null else jsIntrinsic(rawName)
        if (math != null) {
            buffer.append(math)
            buffer.append("(")
            args.forEachIndexed { i, arg ->
                if (i > 0) buffer.append(", ")
                arg.accept(this)
            }
            buffer.append(")")
            return
        }
        // Plain function. Generic type arguments are erased: id<Int32>(x) -> id(x).
        buffer.append(rawName)
        buffer.append("(")
        args.forEachIndexed { i, arg ->
            if (i > 0) buffer.append(", ")
            arg.accept(this)
        }
        buffer.append(")")
    }

internal fun KiraJSCodeGenerator.emitIntrinsicExpr(intrinsicExpr: IntrinsicExpr) {
        val rawName = intrinsicExpr.intrinsicKey.name
        val args = intrinsicExpr.parameters ?: emptyList()
        if (rawName == "_static_assert") {
            throw UnsupportedConstruct(intrinsicExpr, "@_static_assert", targetName)
        }
        if (isPrintLike(rawName)) {
            emitPrintCall(rawName, args)
            return
        }
        if (rawName == "assert") {
            buffer.append("kira_assert(")
            args.forEachIndexed { i, arg ->
                if (i > 0) buffer.append(", ")
                arg.accept(this)
            }
            buffer.append(")")
            return
        }
        val math = jsIntrinsic(rawName)
        if (math != null) {
            buffer.append(math)
            buffer.append("(")
            args.forEachIndexed { i, arg ->
                if (i > 0) buffer.append(", ")
                arg.accept(this)
            }
            buffer.append(")")
            return
        }
        if (intrinsicExpr.parameters == null) {
            buffer.append(rawName)
            return
        }
        buffer.append(rawName)
        buffer.append("(")
        args.forEachIndexed { i, arg ->
            if (i > 0) buffer.append(", ")
            arg.accept(this)
        }
        buffer.append(")")
    }

internal fun KiraJSCodeGenerator.emitCompoundAssignmentExpr(compoundAssignmentExpr: CompoundAssignmentExpr) {
        val opName = OperatorIntrinsics.binaryName(compoundAssignmentExpr.operator)
        // a += b on a non-primitive becomes a = op_add(a, b).
        if (opName != null && isKnownNonPrimitive(compoundAssignmentExpr.left)) {
            val target = compoundAssignmentExpr.left
            target.accept(this)
            buffer.append(" = ")
            emitOperatorCall(opName, listOf(target, compoundAssignmentExpr.right))
            return
        }
        // Same integer-division rule as visitBinaryExpr: /= on int operands
        // must truncate. Emitted as an explicit assignment (left twice; fine
        // for identifier targets, the shape the language actually uses).
        if (compoundAssignmentExpr.operator == BinaryOp.DIV &&
            !isFloatTyped(compoundAssignmentExpr.left) &&
            !isFloatTyped(compoundAssignmentExpr.right)
        ) {
            compoundAssignmentExpr.left.accept(this)
            buffer.append(" = Math.trunc((")
            compoundAssignmentExpr.left.accept(this)
            buffer.append(" / ")
            compoundAssignmentExpr.right.accept(this)
            buffer.append("))")
            return
        }
        compoundAssignmentExpr.left.accept(this)
        buffer.append(" ${binaryOpSymbol(compoundAssignmentExpr.operator)}= ")
        compoundAssignmentExpr.right.accept(this)
    }

internal fun KiraJSCodeGenerator.emitFunctionParameterExpr(functionDeclParameterExpr: FunctionDeclParameterExpr) {
        // Types are erased in JS; only the name survives.
        functionDeclParameterExpr.name.accept(this)
    }

internal fun KiraJSCodeGenerator.emitMemberAccessExpr(memberAccessExpr: MemberAccessExpr) {
        val origin = memberAccessExpr.origin
        val member = memberAccessExpr.member
        origin.accept(this)
        buffer.append(".")
        val prev = suppressThisRewrite
        suppressThisRewrite = true
        member.accept(this)
        suppressThisRewrite = prev
    }

internal fun KiraJSCodeGenerator.emitIdentifier(identifier: Identifier) {
        val name = identifier.value
        // Inside a method body, bare field names become this.field.
        val cls = currentMethodClass
        if (cls != null &&
            !suppressThisRewrite &&
            fieldTypes.containsKey(name) &&
            !knownValueTypes.containsKey(name)
        ) {
            buffer.append("this.")
            buffer.append(name)
            return
        }
        buffer.append(name)
    }

internal fun KiraJSCodeGenerator.emitRangeExpr(rangeExpr: RangeExpr) {
        // A while-in loop's own range never reaches here; any other is a Range value.
        throw UnsupportedConstruct(rangeExpr, "a range as a value (a..b outside a while-in loop's head)", targetName)
    }

internal fun KiraJSCodeGenerator.emitArrayIndexExpr(arrayIndexExpr: ArrayIndexExpr) {
        // Arr is a native array: index directly. A List is a KiraList
        // wrapper, so it reads through get() (range-checked, like C).
        if (receiverTypeOf(arrayIndexExpr.originExpr) == "List") {
            arrayIndexExpr.originExpr.accept(this)
            buffer.append(".get(")
            arrayIndexExpr.indexExpr.accept(this)
            buffer.append(")")
            return
        }
        arrayIndexExpr.originExpr.accept(this)
        buffer.append("[")
        arrayIndexExpr.indexExpr.accept(this)
        buffer.append("]")
    }

internal fun KiraJSCodeGenerator.emitThrowExpr(throwExpr: ThrowExpr) {
        buffer.append("throw ")
        throwExpr.value.accept(this)
    }

internal fun KiraJSCodeGenerator.emitTryExpr(tryExpr: TryExpr) {
        // Stage 3's try value is a new form on this node: refused, never lowered as a statement.
        if (tryExpr.isValue) throw UnsupportedConstruct(tryExpr, "a try used as a value", targetName)
        appendIndentedLine("try {")
        indentLevel++
        tryExpr.tryBlock.forEach { it.accept(this) }
        indentLevel--
        appendIndented("} catch (")
        buffer.append(tryExpr.exceptionName?.value ?: "e")
        buffer.appendLine(") {")
        indentLevel++
        tryExpr.handlerBlock.forEach { it.accept(this) }
        indentLevel--
        appendIndentedLine("}")
    }

internal fun KiraJSCodeGenerator.emitObjectInitExpr(objectInitExpr: ObjectInitExpr) {
        // A primitive's block is its one value (typed as `x: T { value }` is); a user type of that name is built as any class.
        if (objectInitExpr is PrimInitExpr && !userClassNames.contains(typeNameOf(objectInitExpr.typeName))) {
            objectInitExpr.value.accept(this)
            return
        }
        if (objectInitExpr.namedArgs.isNotEmpty()) {
            throw UnsupportedConstruct(objectInitExpr, "named construction 'T { field = value }'", targetName)
        }
        val baseName = baseTypeNameOf(objectInitExpr.typeName)
        if (objectInitExpr.positionalArgs.isEmpty()) {
            when (baseName) {
                "Map", "List", "Set", "Stack", "Queue", "Deque" -> {
                    emitEmptyContainerFactory(baseName)
                    return
                }
                "Arr" -> {
                    buffer.append("[]")
                    return
                }
                "Maybe" -> {
                    buffer.append("kira_none()")
                    return
                }
                "Result" -> {
                    buffer.append("kira_err(undefined)")
                    return
                }
            }
        }
        val ctorName = when (baseName) {
            "T0" -> "KiraT0"
            "T1" -> "KiraT1"
            "T2", "Pair" -> "KiraT2"
            "T3" -> "KiraT3"
            "T4" -> "KiraT4"
            "T5" -> "KiraT5"
            "T6" -> "KiraT6"
            "T7" -> "KiraT7"
            "T8" -> "KiraT8"
            "T9" -> "KiraT9"
            "T10" -> "KiraT10"
            "Exception" -> "KiraException"
            else -> baseName
        }
        buffer.append("new ")
        buffer.append(ctorName)
        buffer.append("(")
        objectInitExpr.positionalArgs.forEachIndexed { i, arg ->
            if (i > 0) buffer.append(", ")
            arg.accept(this)
        }
        buffer.append(")")
    }

internal fun KiraJSCodeGenerator.emitTypeCastExpr(typeCastExpr: TypeCastExpr) {
        // Casts are erased; JS is dynamic. Keep the value.
        buffer.append("(")
        typeCastExpr.value.accept(this)
        buffer.append(")")
    }

internal fun KiraJSCodeGenerator.emitIntegerLiteral(integerLiteral: IntegerLiteral) {
        buffer.append(integerLiteral.value)
    }

internal fun KiraJSCodeGenerator.emitStringLiteral(stringLiteral: StringLiteral) {
        buffer.append("\"")
        buffer.append(escapeJsString(stringLiteral.value))
        buffer.append("\"")
    }

internal fun KiraJSCodeGenerator.emitFunctionDefExpr(functionDefExpr: FunctionDefExpr) {
        buffer.append("(")
        functionDefExpr.parameters.forEachIndexed { i, param ->
            if (i > 0) buffer.append(", ")
            buffer.append(param.name.value)
        }
        buffer.append(") => ")
        if (functionDefExpr.body == null) {
            buffer.append("{ /* noimpl */ }")
            return
        }
        buffer.appendLine("{")
        indentLevel++
        functionDefExpr.parameters.forEach { param ->
            knownValueTypes[param.name.value] = typeNameOf(param.typeSpecifier)
            recordContainerTypeArgs(param.name.value, param.typeSpecifier)
        }
        functionDefExpr.body!!.forEach { it.accept(this) }
        functionDefExpr.parameters.forEach { param ->
            knownValueTypes.remove(param.name.value)
        }
        indentLevel--
        appendIndented("}")
    }

internal fun KiraJSCodeGenerator.emitBuilderExpr(builderExpr: BuilderExpr) {
        if (builderExpr.kind == Builder.SET || builderExpr.kind == Builder.MAP) {
            throw UnsupportedConstruct(builderExpr, "@${builderExpr.kind.intrinsic}", targetName)
        }
        // Arr is a native array; an empty one is just []. A List is a KiraList.
        if (builderExpr.elements.isEmpty()) {
            buffer.append(if (builderExpr.kind == Builder.LIST) "kira_list_new()" else "[]")
            return
        }
        val list = builderExpr.kind == Builder.LIST
        buffer.append(if (list) "new KiraList([" else "[")
        builderExpr.elements.forEachIndexed { i, expr ->
            if (i > 0) buffer.append(", ")
            expr.accept(this)
        }
        buffer.append(if (list) "])" else "]")
    }

internal fun KiraJSCodeGenerator.emitType(type: Type) {
        // Types are erased in JS output.
    }
