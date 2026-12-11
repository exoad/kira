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

internal fun KiraCCodeGenerator.emitBinaryExpr(binaryExpr: BinaryExpr) {
        // `x in r` is the Range's containment test; `x in a..b` builds the range in place.
        if (binaryExpr.operator == BinaryOp.IN) {
            val rhs = binaryExpr.rightExpr
            if (rhs is RangeExpr || receiverTypeOf(rhs) == "Range") {
                buffer.append("kira_range_contains(")
                rhs.accept(this)
                buffer.append(", (Int64)(")
                binaryExpr.leftExpr.accept(this)
                buffer.append("))")
                return
            }
            throw UnsupportedConstruct(binaryExpr, "`in` outside a while-in loop (x in a..b, x in r)", targetName)
        }
        val opName = OperatorIntrinsics.binaryName(binaryExpr.operator)
        // Non-primitive operands desugar to the op_* overload. When a side's
        // type is unknown we keep the direct C operator (status quo).
        if (opName != null &&
            (isKnownNonPrimitive(binaryExpr.leftExpr) || isKnownNonPrimitive(binaryExpr.rightExpr))
        ) {
            emitOperatorCall(opName, listOf(binaryExpr.leftExpr, binaryExpr.rightExpr))
            return
        }
        if (binaryExpr.operator == BinaryOp.USHR) {
            emitLogicalShiftRight(binaryExpr.leftExpr, binaryExpr.rightExpr)
            return
        }
        buffer.append("(")
        binaryExpr.leftExpr.accept(this)
        buffer.append(" ${binaryOpSymbol(binaryExpr.operator)} ")
        binaryExpr.rightExpr.accept(this)
        buffer.append(")")
    }

internal fun KiraCCodeGenerator.emitAssignmentExpr(assignmentExpr: AssignmentExpr) {
        storeInto(assignmentExpr.target, owned = !isBorrowedRef(assignmentExpr.value)) {
            assignmentExpr.value.accept(this)
        }
    }

internal fun KiraCCodeGenerator.emitFunctionCallExpr(functionCallExpr: FunctionCallExpr) {
        if (HalfOpenSyntax.isEither(functionCallExpr)) {
            throw UnsupportedConstruct(functionCallExpr, "`until` or `indices` (removed: a range is `a..b`)", targetName)
        }
        guardNewCallForms(functionCallExpr)
        val nameExpr = functionCallExpr.name
        // Method call: receiver.method(args) -> Class_method(&receiver, args)
        // or Arr/Map runtime helpers for magic collection types.
        if (nameExpr is MemberAccessExpr) {
            // `this` in a magic type's body is its receiver, `self`.
            val onSelf = nameExpr.origin is ThisExpr && magicSelfType != null
            emitMethodCall(functionCallExpr, if (onSelf) MemberAccessExpr(Identifier("self"), nameExpr.member) else nameExpr)
            return
        }
        // A bare call of a member inside a magic type's body is a call on `self`.
        val self = magicSelfType
        if (self != null && nameExpr is Identifier && compilationUnit.isMagicMemberName(self, nameExpr.value)) {
            emitMethodCall(functionCallExpr, MemberAccessExpr(Identifier("self"), nameExpr))
            return
        }

        val rawName = functionLikeName(nameExpr)
        // Inside `recv with { ... }`, a bare call of one of the receiver's members is that member.
        val withReceiver = withReceivers.lastOrNull()
        if (nameExpr is Identifier && withReceiver?.type != null && isMemberOf(withReceiver.type, rawName)) {
            emitMethodCall(functionCallExpr, MemberAccessExpr(withReceiver.expr, nameExpr))
            return
        }
        // A call on a call (`f(1)(2)`): the callee is the inner call's result, an
        // Fx value — in C a function pointer. Emit the inner call as the callee,
        // then the arguments. C has no typer here, so a call the program cannot
        // mean (on a non-function) is the C compiler's to reject, never the old
        // silent `_anon`. An Fx value's parameters have no names, so named
        // arguments are refused rather than bound by guesswork.
        if (nameExpr is FunctionCallExpr) {
            if (functionCallExpr.namedParameters.isNotEmpty()) {
                throw UnsupportedConstruct(
                    functionCallExpr,
                    "a named argument on a call-on-call (an Fx value's parameters have no names)",
                    targetName,
                )
            }
            buffer.append("(")
            nameExpr.accept(this)
            buffer.append(")")
            buffer.append("(")
            functionCallExpr.positionalParameters.forEachIndexed { index, arg ->
                if (index > 0) buffer.append(", ")
                arg.value.accept(this)
            }
            buffer.append(")")
            return
        }
        if (isPrintLike(rawName)) {
            emitPrintCall(rawName, boundArguments(functionCallExpr, rawName, null))
            return
        }
        // Bare method call inside a class method: `methodName(args)` → `Class_method(this, args)`
        val currentMethodMangled = tryResolveAsCurrentMethod(rawName)
        if (currentMethodMangled != null) {
            val args = boundArguments(functionCallExpr, rawName, methodParamNames[currentMethodMangled])
            buffer.append(currentMethodMangled)
            buffer.append("(this")
            val paramTypes = methodParamTypes[currentMethodMangled]
            args.forEachIndexed { index, arg ->
                buffer.append(", ")
                emitCoercedTraitValue(arg, paramTypes?.getOrNull(index) ?: "Any")
            }
            buffer.append(")")
            return
        }
        // A function in the caller's scope (its module's own, or a `pub` one
        // of a module it `use`s) shadows the ambient magic name of the same
        // spelling: a user `fx ceil` is not libc's, so it is called as itself
        // and never resolved through the binding table. A function some other
        // module declares is out of scope, and the magic name stands. The
        // user's function is called by its C name (`floor_user` when its
        // Kira name is a C symbol the table lowers to), so the call never
        // reaches libc's symbol of the same spelling.
        val declaredHere = !isExternFunction(rawName) && functionScopes.resolves(callerModuleUri, rawName)
        if (!declaredHere) {
            includeForIntrinsic(rawName)
        }
        val functionName = functionCName(functionCallExpr)
        val args = boundArguments(
            functionCallExpr,
            rawName,
            functionParamNames[rawName] ?: functionParamNames[functionName],
            functionParamDefaults[rawName] ?: functionParamDefaults[functionName],
        )
        buffer.append(functionName)
        buffer.append("(")
        val paramTypes = functionParamTypes[rawName] ?: functionParamTypes[functionName]
        args.forEachIndexed { index, arg ->
            if (index > 0) buffer.append(", ")
            emitCoercedTraitValue(arg, paramTypes?.getOrNull(index) ?: "Any")
        }
        buffer.append(")")
    }

/** A method call `receiver.method(args)`: a builtin's helper, a helper for a magic type's body, or `Class_method(&receiver, args)`. */
internal fun KiraCCodeGenerator.emitMethodCall(functionCallExpr: FunctionCallExpr, nameExpr: MemberAccessExpr) {
        val methodName = (nameExpr.member as? Identifier)?.value ?: "_anon"
        val recvType = receiverTypeOf(nameExpr.origin)
        val traitSig = if (recvType != null && recvType in traitNames) {
            traitMethodSigs[recvType]?.firstOrNull { it.name == methodName }
        } else {
            null
        }
        val mangled = resolveMethodMangled(methodName, recvType)
        // Named arguments bind to the resolved callee's parameter names;
        // a stdlib collection method has none, so names are refused there.
        val args = boundArguments(
            functionCallExpr,
            methodName,
            traitSig?.paramNames ?: mangled?.let { methodParamNames[it] },
            mangled?.let { methodParamDefaults[it] },
        )
        if (recvType == "Range" && methodName == "contains" && args.size == 1) {
            buffer.append("kira_range_contains(")
            nameExpr.origin.accept(this)
            buffer.append(", (Int64)(")
            args[0].accept(this)
            buffer.append("))")
            return
        }
        if (tryEmitCollectionMethod(methodName, nameExpr.origin, args)) {
            return
        }
        // A magic type's own body comes after its builtin lowering, which binds first.
        val bodied = recvType?.let { compilationUnit.bodiedMagicMember(it, methodName) }
        if (bodied != null) {
            emitMagicHelperCall(functionCallExpr, bodied, nameExpr.origin, args)
            return
        }
        // Trait dispatch: recv.vtable->method(recv.data, args)
        if (traitSig != null) {
            nameExpr.origin.accept(this)
            buffer.append(".vtable->")
            buffer.append(methodName)
            buffer.append("(")
            nameExpr.origin.accept(this)
            buffer.append(".data")
            args.forEach { arg ->
                buffer.append(", ")
                arg.accept(this)
            }
            buffer.append(")")
            return
        }
        val target = mangled ?: methodName
        buffer.append(target)
        buffer.append("(")
        if (recvType != null && userClassNames.contains(recvType)) {
            // ARC class receiver is already a heap pointer.
            nameExpr.origin.accept(this)
        } else {
            // Value/struct receiver: pass by address for mutable field access.
            buffer.append("&")
            nameExpr.origin.accept(this)
        }
        val paramTypes = methodParamTypes[target]
        args.forEachIndexed { i, arg ->
            buffer.append(", ")
            emitCoercedTraitValue(arg, paramTypes?.getOrNull(i) ?: "Any")
        }
        buffer.append(")")
    }

/**
 * A call of a member with a body on a magic type that has no builtin lowering: the body is
 * emitted once as `Owner_member(self, args)`. A magic type is spelled by value here (Str is
 * already a pointer, and an Int32 is a scalar), so the receiver is passed as is.
 */
private fun KiraCCodeGenerator.emitMagicHelperCall(call: FunctionCallExpr, member: CompilationUnit.BodiedMagicMember, receiver: Expr, args: List<Expr>) {
        if (CMagicTypeLowering.resolve(member.owner) == null) {
            throw UnsupportedConstruct(call, "a method written in Kira on the magic type '${member.owner}' ('${member.name}') (the type has no C representation)", targetName)
        }
        requestMagicHelper(member)
        val paramTypes = member.decl.def.parameters.map { typeNameOf(it.typeSpecifier) }
        buffer.append(magicHelperName(member))
        buffer.append("(")
        receiver.accept(this)
        args.forEachIndexed { i, arg ->
            buffer.append(", ")
            emitCoercedTraitValue(arg, paramTypes.getOrNull(i) ?: "Any")
        }
        buffer.append(")")
    }

private fun KiraCCodeGenerator.magicHelperName(member: CompilationUnit.BodiedMagicMember): String = "${cName(member.owner)}_${cName(member.name)}"

private fun KiraCCodeGenerator.requestMagicHelper(member: CompilationUnit.BodiedMagicMember) {
        if (requestedMagicHelpers.add(magicHelperName(member))) {
            pendingMagicHelpers.addLast(member)
        }
    }

internal fun KiraCCodeGenerator.emitPendingMagicHelpers() {
        while (pendingMagicHelpers.isNotEmpty()) {
            emitMagicHelper(pendingMagicHelpers.removeFirst())
        }
    }

/** One helper: the body of a magic type's member, with `self` the receiver and the members of that type called on it. */
private fun KiraCCodeGenerator.emitMagicHelper(member: CompilationUnit.BodiedMagicMember) {
        val decl = member.decl
        val returnTypeName = typeNameOf(decl.def.returnTypeSpecifier)
        val params = listOf("${mapTypeName(member.owner)} self") + decl.def.parameters.map { param ->
            "${mapTypeName(typeNameOf(param.typeSpecifier))} ${param.name.value}"
        }
        val signature = "static ${mapTypeName(returnTypeName)} ${magicHelperName(member)}(${params.joinToString(", ")})"
        magicHelperPrototypes += "$signature;"
        val savedSelf = magicSelfType
        val savedReturnType = currentReturnType
        magicSelfType = member.owner
        knownValueTypes["self"] = member.owner
        decl.def.parameters.forEach { param ->
            knownValueTypes[param.name.value] = typeNameOf(param.typeSpecifier)
        }
        buffer.appendLine(signature)
        appendIndentedLine("{")
        indentLevel++
        pushArcScope()
        currentReturnType = returnTypeName
        decl.def.body!!.forEach { it.accept(this) }
        popArcScope(terminated = endsWithReturn(decl.def.body))
        currentReturnType = savedReturnType
        magicSelfType = savedSelf
        indentLevel--
        appendIndentedLine("}")
        buffer.appendLine()
    }

internal fun KiraCCodeGenerator.emitThisExpr(thisExpr: ThisExpr) {
        buffer.append(if (magicSelfType != null) "self" else fieldReceiverName)
    }

/**
 * An if-expression as a C conditional. Only a value in each branch lowers: a branch holding
 * statements is not a value, and used to be refused as one.
 */
internal fun KiraCCodeGenerator.emitIfExpr(ifExpr: IfExpr) {
        val thenValue = ifExpr.thenBranch.singleOrNull()?.expr
        val elseValue = ifExpr.elseBranch.singleOrNull()?.expr
        if (thenValue == null || elseValue == null) {
            throw UnsupportedConstruct(ifExpr, "an if-expression with statement branches", targetName)
        }
        buffer.append("(")
        ifExpr.condition.accept(this)
        buffer.append(" ? ")
        thenValue.accept(this)
        buffer.append(" : ")
        elseValue.accept(this)
        buffer.append(")")
    }

internal fun KiraCCodeGenerator.emitCharLiteral(charLiteral: CharLiteral) {
        buffer.append("((UInt8)")
        buffer.append(charLiteral.value)
        buffer.append(")")
    }

internal fun KiraCCodeGenerator.emitIntrinsicExpr(intrinsicExpr: IntrinsicExpr) {
        val rawName = intrinsicExpr.intrinsicKey.name
        val args = intrinsicExpr.parameters ?: emptyList()
        // `@_static_assert(c, message)` is C11's compile-time assertion; the
        // analyzer has already checked the arity.
        if (rawName == "_static_assert") {
            buffer.append("_Static_assert(")
            args[0].accept(this)
            buffer.append(", ")
            if (args.size > 1) args[1].accept(this) else buffer.append("\"static assertion failed\"")
            buffer.append(")")
            return
        }
        if (isPrintLike(rawName)) {
            emitPrintCall(rawName, args)
            return
        }
        includeForIntrinsic(rawName)
        val mappedName = mapIntrinsicName(rawName)
        if (intrinsicExpr.parameters == null) {
            buffer.append(mappedName)
            return
        }
        buffer.append(mappedName)
        buffer.append("(")
        args.forEachIndexed { idx, expr ->
            if (idx > 0) buffer.append(", ")
            expr.accept(this)
        }
        buffer.append(")")
    }

/**
 * `p.f = v` and `xs[i] = v`: the same store path as a bare assignment, so an
 * ARC field keeps its retain. A compound operator on a place is not lowered.
 */
internal fun KiraCCodeGenerator.emitPlaceAssignmentExpr(placeAssignmentExpr: PlaceAssignmentExpr) {
        val operator = placeAssignmentExpr.operator
        if (operator != null) {
            val targetType = receiverTypeOf(placeAssignmentExpr.target)
            if (targetType != null && userClassNames.contains(targetType)) {
                throw UnsupportedConstruct(
                    placeAssignmentExpr,
                    "a compound assignment to a class-typed place (its operator overload would have to run)",
                    targetName
                )
            }
            if (operator == BinaryOp.USHR) {
                placeAssignmentExpr.target.accept(this)
                buffer.append(" = ")
                emitLogicalShiftRight(placeAssignmentExpr.target, placeAssignmentExpr.value)
                return
            }
            placeAssignmentExpr.target.accept(this)
            buffer.append(" ${binaryOpSymbol(operator)}= ")
            placeAssignmentExpr.value.accept(this)
            return
        }
        storeInto(placeAssignmentExpr.target, owned = !isBorrowedRef(placeAssignmentExpr.value)) {
            placeAssignmentExpr.value.accept(this)
        }
    }

internal fun KiraCCodeGenerator.emitCompoundAssignmentExpr(compoundAssignmentExpr: CompoundAssignmentExpr) {
        val opName = OperatorIntrinsics.binaryName(compoundAssignmentExpr.operator)
        // a += b on a non-primitive becomes a = op_add(a, b). The call result
        // is a fresh +1 (owned); storeInto keeps class-typed stores on ARC.
        if (opName != null && isKnownNonPrimitive(compoundAssignmentExpr.left)) {
            val target = compoundAssignmentExpr.left
            storeInto(target, owned = true) {
                emitOperatorCall(opName, listOf(target, compoundAssignmentExpr.right))
            }
            return
        }
        if (compoundAssignmentExpr.operator == BinaryOp.USHR) {
            compoundAssignmentExpr.left.accept(this)
            buffer.append(" = ")
            emitLogicalShiftRight(compoundAssignmentExpr.left, compoundAssignmentExpr.right)
            return
        }
        compoundAssignmentExpr.left.accept(this)
        buffer.append(" ${binaryOpSymbol(compoundAssignmentExpr.operator)}= ")
        compoundAssignmentExpr.right.accept(this)
    }

internal fun KiraCCodeGenerator.emitFunctionParameterExpr(functionDeclParameterExpr: FunctionDeclParameterExpr) {
        functionDeclParameterExpr.typeSpecifier.accept(this)
        buffer.append(" ")
        functionDeclParameterExpr.name.accept(this)
    }

internal fun KiraCCodeGenerator.emitMemberAccessExpr(memberAccessExpr: MemberAccessExpr) {
        val origin = memberAccessExpr.origin
        val member = memberAccessExpr.member
        origin.accept(this)
        // ARC user classes are heap pointers: member access uses "->".
        // Magic collections / value types stay on ".".
        val originType = receiverTypeOf(origin)
        // A method's `this` is a pointer; a magic type's body reads its `self` by value.
        val hostThis = origin is ThisExpr && magicSelfType == null
        val arrow = (hostThis && fieldReceiverArrow) || (originType != null && userClassNames.contains(originType))
        buffer.append(if (arrow) "->" else ".")
        val prev = suppressThisRewrite
        suppressThisRewrite = true
        member.accept(this)
        suppressThisRewrite = prev
    }

internal fun KiraCCodeGenerator.emitIdentifier(identifier: Identifier) {
        val name = identifier.value
        // Inside `recv with { ... }`, a bare field of the receiver is that field. The receiver
        // expression itself is exempt, or `items with { add(1) }` would read `items->items`.
        val withReceiver = withReceivers.lastOrNull()
        if (withReceiver?.type != null &&
            withReceiver.expr !== identifier &&
            !suppressThisRewrite &&
            !knownValueTypes.containsKey(name) &&
            classFieldsFor(withReceiver.type).any { it.first == name }
        ) {
            withReceiver.expr.accept(this)
            buffer.append(if (userClassNames.contains(withReceiver.type)) "->" else ".")
            buffer.append(cName(name))
            return
        }
        // Inside a method body, bare field names become this->field.
        // Skip when we are already emitting the member side of a MemberAccess
        // (nested.field must stay ".field", not ".this->field").
        val cls = currentMethodClass
        if (cls != null &&
            !suppressThisRewrite &&
            fieldTypes.containsKey(name) &&
            !knownValueTypes.containsKey(name)
        ) {
            buffer.append(fieldReceiverName)
            buffer.append(if (fieldReceiverArrow) "->" else ".")
            buffer.append(cName(name))
            return
        }
        // A bare name that is a user function of the caller's scope is that
        // function's C name, even when a libc symbol of the same spelling
        // exists: passing `floor` as an Fx value must reach the program's
        // function, not libc's. The call path resolves a name the same way.
        buffer.append(
            if (name in cReservedFunctionNames && functionScopes.resolves(callerModuleUri, name)) {
                userFunctionCName(name)
            } else {
                cName(name)
            }
        )
    }

internal fun KiraCCodeGenerator.emitRangeExpr(rangeExpr: RangeExpr) {
        // A while-in loop's own range never reaches here; any other is a Range value. The
        // runtime stores 64-bit integer ends, so a float range is refused rather than truncated.
        val floatEnds = scalarTypeOf(rangeExpr.begin) in setOf("Float32", "Float64") ||
            scalarTypeOf(rangeExpr.end) in setOf("Float32", "Float64")
        if (floatEnds) {
            throw UnsupportedConstruct(rangeExpr, "a floating-point range value (C stores Range ends as Int64)", targetName)
        }
        buffer.append("((Range){ (Int64)(")
        rangeExpr.begin.accept(this)
        buffer.append("), (Int64)(")
        rangeExpr.end.accept(this)
        buffer.append("), ")
        buffer.append(if (rangeExpr.exclusive) "true" else "false")
        buffer.append(" })")
    }

internal fun KiraCCodeGenerator.emitArrayIndexExpr(arrayIndexExpr: ArrayIndexExpr) {
        // Containers store 64-bit slots; the read unslots to the declared
        // element type (Arr<Str> -> Str, Arr<Pet> -> Pet*). It used to be
        // Arr_get_i32 whatever the element type, which truncated pointers.
        val origin = arrayIndexExpr.originExpr
        val elem = receiverTypeArgs(origin).firstOrNull()
        if (receiverTypeOf(origin) == "List") {
            // List_get takes the list by pointer.
            emitSlotOut(elem) {
                buffer.append("List_get(&")
                origin.accept(this)
                buffer.append(", ")
                arrayIndexExpr.indexExpr.accept(this)
                buffer.append(")")
            }
            return
        }
        if (elem == null) {
            // Element type unknown (untyped receiver): keep the Int32 read.
            buffer.append("Arr_get_i32(")
            origin.accept(this)
            buffer.append(", ")
            arrayIndexExpr.indexExpr.accept(this)
            buffer.append(")")
            return
        }
        emitSlotOut(elem) {
            buffer.append("Arr_get(")
            origin.accept(this)
            buffer.append(", ")
            arrayIndexExpr.indexExpr.accept(this)
            buffer.append(")")
        }
    }

internal fun KiraCCodeGenerator.emitThrowExpr(throwExpr: ThrowExpr) {
        buffer.append("abort()")
    }

internal fun KiraCCodeGenerator.emitTryExpr(tryExpr: TryExpr) {
        // Stage 3's try value is a new form on this node: refused, never lowered as a statement.
        if (tryExpr.isValue) throw UnsupportedConstruct(tryExpr, "a try used as a value", targetName)
        appendIndentedLine("/* try/on: baseline backend lowers try-block only */")
        tryExpr.tryBlock.forEach { it.accept(this) }
    }

internal fun KiraCCodeGenerator.emitObjectInitExpr(objectInitExpr: ObjectInitExpr) {
        // A primitive's block is its one value (typed as `x: T { value }` is); a user type of that name is built as any class.
        if (objectInitExpr is PrimInitExpr && !userClassNames.contains(typeNameOf(objectInitExpr.typeName))) {
            objectInitExpr.value.accept(this)
            return
        }
        val baseName = baseTypeNameOf(objectInitExpr.typeName)
        val typeName = typeNameOf(objectInitExpr.typeName)
        // User classes (concrete + specialized) construct via ARC factory: Class_new(...)
        if (userClassNames.contains(typeName) || genericClassTemplates.containsKey(baseName) || structNames.contains(typeName)) {
            val fieldTypes = classFieldsFor(typeName, baseName)
            val defaults = classDefaultsFor(typeName, baseName)
            // Positional values take the leading fields; a named value takes the field it names.
            // Anything left out takes that field's declared value, so `P { y = 2 }` works.
            val args = arrayOfNulls<Expr>(fieldTypes.size)
            objectInitExpr.positionalArgs.forEachIndexed { index, arg ->
                if (index >= args.size) {
                    throw UnsupportedConstruct(
                        objectInitExpr,
                        "a construction with more values than '$typeName' has fields",
                        targetName
                    )
                }
                args[index] = arg
            }
            objectInitExpr.namedArgs.forEach { named ->
                val index = fieldTypes.indexOfFirst { it.first == named.name.value }
                if (index < 0) {
                    throw UnsupportedConstruct(
                        objectInitExpr,
                        "named construction '$typeName { ${named.name.value} = ... }' names no field",
                        targetName
                    )
                }
                if (args[index] != null) {
                    throw UnsupportedConstruct(objectInitExpr, "constructed field '${named.name.value}' twice", targetName)
                }
                args[index] = named.value
            }
            buffer.append(typeName)
            buffer.append("_new(")
            args.forEachIndexed { index, given ->
                if (index > 0) buffer.append(", ")
                val value = given ?: defaults.getOrNull(index)
                    ?: throw UnsupportedConstruct(
                        objectInitExpr,
                        "a construction without field '${fieldTypes[index].first}'",
                        targetName
                    )
                // A field takes ownership of what it holds, so each class-typed
                // argument must arrive with a +1. Fresh temporaries already have
                // one; a borrowed local needs a retain first.
                val fieldType = fieldTypes.getOrNull(index)?.second
                if (given != null && fieldType != null && userClassNames.contains(fieldType) && isBorrowedRef(given)) {
                    buffer.append("(")
                    buffer.append(mapTypeName(fieldType))
                    buffer.append(")kira_rc_retained(")
                    given.accept(this)
                    buffer.append(")")
                } else {
                    value.accept(this)
                }
            }
            buffer.append(")")
            return
        }
        // A value block around a container expression (`List<Str> { s.split(",") }`) is
        // the value itself, not a C compound literal: the block only groups the initializer.
        if (objectInitExpr.namedArgs.isEmpty() &&
            objectInitExpr.positionalArgs.size == 1 &&
            baseName in CMagicTypeLowering.slotContainers &&
            receiverTypeOf(objectInitExpr.positionalArgs.single()) == baseName
        ) {
            objectInitExpr.positionalArgs.single().accept(this)
            return
        }
        if (objectInitExpr.namedArgs.isNotEmpty()) {
            throw UnsupportedConstruct(objectInitExpr, "named construction 'T { field = value }'", targetName)
        }
        // Empty container constructors use runtime helpers.
        if (objectInitExpr.positionalArgs.isEmpty()) {
            when (baseName) {
                "Map" -> {
                    // Key kind decides hashing/equality: Str keys compare by content.
                    val keyType = objectInitExpr.typeName.children.firstOrNull()?.let { resolveKiraTypeName(it) }
                    buffer.append(if (isStrType(keyType)) "Map_new_s()" else "Map_new_i()")
                    return
                }
                "Arr" -> {
                    buffer.append("Arr_empty()")
                    return
                }
                "List", "Set", "Stack", "Queue", "Deque" -> {
                    buffer.append("${baseName}_new()")
                    return
                }
            }
        }
        buffer.append("(")
        buffer.append(mapTypeName(typeName))
        buffer.append(") { ")
        objectInitExpr.positionalArgs.forEachIndexed { i, arg ->
            if (i > 0) buffer.append(", ")
            arg.accept(this)
        }
        buffer.append(" }")
    }

internal fun KiraCCodeGenerator.emitTypeCastExpr(typeCastExpr: TypeCastExpr) {
        buffer.append("((")
        typeCastExpr.type.accept(this)
        buffer.append(") ")
        typeCastExpr.value.accept(this)
        buffer.append(")")
    }

internal fun KiraCCodeGenerator.emitIntegerLiteral(integerLiteral: IntegerLiteral) {
        // C has no literal for the most negative 64-bit value: the digits
        // overflow before the unary minus applies. Spell it the way limits.h
        // does. Every other value is a plain decimal constant, which C types
        // as int / long / long long as needed.
        if (integerLiteral.value == Long.MIN_VALUE) {
            buffer.append("(-9223372036854775807LL - 1)")
            return
        }
        buffer.append(integerLiteral.value)
    }

internal fun KiraCCodeGenerator.emitStringLiteral(stringLiteral: StringLiteral) {
        appendCString(stringLiteral.value)
    }

internal fun KiraCCodeGenerator.emitFunctionDefExpr(functionDefExpr: FunctionDefExpr) {
        buffer.append("/* function literal */")
    }

internal fun KiraCCodeGenerator.emitBuilderExpr(builderExpr: BuilderExpr) {
        if (builderExpr.kind == Builder.SET || builderExpr.kind == Builder.MAP) {
            throw UnsupportedConstruct(builderExpr, "@${builderExpr.kind.intrinsic}", targetName)
        }
        // Compound-literal backed Arr view over KiraSlot elements. Lifetime is
        // the enclosing block: fine for locals and immediate call arguments.
        val n = builderExpr.elements.size
        if (n == 0) {
            // (KiraSlot[]){ } is a GCC extension with zero size; prefer the helper.
            buffer.append("Arr_empty()")
            return
        }
        val elem = pendingArrayElementType
        buffer.append("Arr_lit((KiraSlot[]){ ")
        builderExpr.elements.forEachIndexed { i, expr ->
            if (i > 0) buffer.append(", ")
            // Integer literals already widen to KiraSlot; only pointers need the cast.
            if (isPointerSlotType(elem)) emitSlotIn(elem, expr) else expr.accept(this)
        }
        buffer.append(" }, ")
        buffer.append(n)
        buffer.append(")")
    }

internal fun KiraCCodeGenerator.emitType(type: Type) {
        buffer.append(mapTypeName(typeNameOf(type)))
    }

/**
 * A statement-position `recv with { ... }`: the receiver is named, not copied, so a block's
 * bare member calls edit the caller's List, Map, Set or class in place. The block is emitted
 * in its own C scope; the value (the receiver) is discarded like any bare statement value.
 */
internal fun KiraCCodeGenerator.emitWithStatement(withExpr: WithExpr) {
        val receiver = withExpr.receiver
        if (receiver !is Identifier && receiver !is MemberAccessExpr && receiver !is ThisExpr) {
            throw UnsupportedConstruct(
                withExpr,
                "a `with` over a value that is not a name or field (the receiver must be evaluated once)",
                targetName,
            )
        }
        val type = when (receiver) {
            is ThisExpr -> currentMethodClass ?: magicSelfType
            else -> receiverTypeOf(receiver)
        } ?: throw UnsupportedConstruct(withExpr, "a `with` whose receiver type the C backend cannot name", targetName)
        appendIndentedLine("{")
        indentLevel++
        pushArcScope()
        withReceivers.addLast(KiraCCodeGenerator.WithReceiver(receiver, type))
        withExpr.body.forEach { it.accept(this) }
        withReceivers.removeLast()
        popArcScope(terminated = endsWithReturn(withExpr.body))
        indentLevel--
        appendIndentedLine("}")
    }

/**
 * `"text ${hole} text"` as nested `kira_str_concat` calls, with every hole rendered to a Str
 * first. C has no generic value-to-text conversion, so a hole of a type with no rendering is
 * refused rather than printed as a pointer or a raw bit pattern.
 */
internal fun KiraCCodeGenerator.emitInterpolatedStringLiteral(literal: InterpolatedStringLiteral) {
        val parts = literal.parts.filterNot { it is InterpolationPart.Text && it.text.isEmpty() }
        if (parts.isEmpty()) {
            appendCString("")
            return
        }
        fun emitFrom(index: Int) {
            if (index == parts.lastIndex) {
                emitInterpolationPiece(parts[index])
                return
            }
            buffer.append("kira_str_concat(")
            emitInterpolationPiece(parts[index])
            buffer.append(", ")
            emitFrom(index + 1)
            buffer.append(")")
        }
        emitFrom(0)
    }

private fun KiraCCodeGenerator.emitInterpolationPiece(part: InterpolationPart) {
        when (part) {
            is InterpolationPart.Text -> appendCString(part.text)
            is InterpolationPart.Hole -> emitInterpolationHole(part.expr)
        }
    }

private fun KiraCCodeGenerator.emitInterpolationHole(expr: Expr) {
        when (val type = scalarTypeOf(expr)) {
            "Str" -> expr.accept(this)
            "Char" -> {
                buffer.append("kira_str_fromChar(")
                expr.accept(this)
                buffer.append(")")
            }
            "Bool" -> {
                buffer.append("kira_str_fromBool(")
                expr.accept(this)
                buffer.append(")")
            }
            "Int8", "Int16", "Int32", "Int64",
            "UInt8", "UInt16", "UInt32", "UInt64" -> {
                buffer.append("kira_str_fromInt((Int64)(")
                expr.accept(this)
                buffer.append("))")
            }
            "Float32", "Float64" -> {
                buffer.append("kira_str_fromFloat((Float64)(")
                expr.accept(this)
                buffer.append("))")
            }
            else -> throw UnsupportedConstruct(
                expr,
                "an interpolation hole of type '${type ?: "unknown"}' (C renders Str, Char, Bool, the integer types and the float types)",
                targetName,
            )
        }
    }

internal fun KiraCCodeGenerator.appendCString(value: String) {
        buffer.append('"')
        buffer.append(escapeCString(value))
        buffer.append('"')
    }
