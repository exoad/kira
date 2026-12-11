package net.exoad.kira.compiler.backend.codegen.js


import net.exoad.kira.compiler.CompilationUnit
import net.exoad.kira.compiler.backend.codegen.HalfOpenSyntax
import net.exoad.kira.compiler.backend.codegen.KiraCodeGenerator
import net.exoad.kira.compiler.backend.codegen.MinifyLanguage
import net.exoad.kira.compiler.backend.codegen.ModuleFunctionScopes
import net.exoad.kira.compiler.backend.codegen.OutputMinifier
import net.exoad.kira.compiler.backend.codegen.StdlibLayout
import net.exoad.kira.compiler.frontend.parser.ast.RootASTNode
import net.exoad.kira.compiler.analysis.types.ArgBinding
import net.exoad.kira.compiler.analysis.types.Builtins
import net.exoad.kira.compiler.analysis.types.CallKind
import net.exoad.kira.compiler.analysis.types.Capture
import net.exoad.kira.compiler.analysis.types.ClassKind
import net.exoad.kira.compiler.analysis.types.ClassSymbol
import net.exoad.kira.compiler.analysis.types.KType
import net.exoad.kira.compiler.analysis.types.LocalSymbol
import net.exoad.kira.compiler.analysis.types.ParamSymbol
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
        // `x in r` is the Range's containment test; `x in a..b` builds the range in place.
        if (binaryExpr.operator == BinaryOp.IN) {
            val rhs = binaryExpr.rightExpr
            if (rhs is RangeExpr || receiverTypeOf(rhs) == "Range") {
                buffer.append("kira_range_contains(")
                rhs.accept(this)
                buffer.append(", ")
                binaryExpr.leftExpr.accept(this)
                buffer.append(")")
                return
            }
            throw UnsupportedConstruct(binaryExpr, "`in` outside a while-in loop (x in a..b, x in r)", targetName)
        }
        val op = binaryExpr.operator
        // A value struct, a tuple, an Arr or a List compares by value, the way C++'s
        // defaulted operator== and py's __eq__ do.
        val structuralEquality =
            (op == BinaryOp.EQUALS || op == BinaryOp.NOT_EQUAL) &&
                (isValueEqualityType(receiverTypeOf(binaryExpr.leftExpr)) ||
                    isValueEqualityType(receiverTypeOf(binaryExpr.rightExpr)))
        if (structuralEquality) {
            buffer.append("(")
            if (op == BinaryOp.NOT_EQUAL) buffer.append("!")
            buffer.append("kira_value_equals(")
            binaryExpr.leftExpr.accept(this)
            buffer.append(", ")
            binaryExpr.rightExpr.accept(this)
            buffer.append("))")
            return
        }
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
        val targetType = receiverTypeOf(assignmentExpr.target)
        assignmentExpr.target.accept(this)
        buffer.append(" = ")
        emitValueForType(assignmentExpr.value, targetType)
    }

internal fun KiraJSCodeGenerator.emitFunctionCallExpr(functionCallExpr: FunctionCallExpr) {
        if (HalfOpenSyntax.isEither(functionCallExpr)) {
            throw UnsupportedConstruct(functionCallExpr, "`until` or `indices` (removed: a range is `a..b`)", targetName)
        }
        guardNewCallForms(functionCallExpr)
        val nameExpr = functionCallExpr.name
        // A call on a call (`f(1)(2)`): the callee is the inner call's result, an Fx value. The
        // typer resolves such a call to a CallKind.FN_VALUE ResolvedCall, which lowers as the
        // callee expression followed by its bound arguments, the py and cpp backends' shape. A
        // call-on-call the model did not resolve (a non-Fn callee, or named arguments on an Fx
        // value, which have no names) is refused, never the old silent `_anon`.
        if (nameExpr is FunctionCallExpr) {
            emitChainedCall(functionCallExpr)
            return
        }
        val args = boundArguments(functionCallExpr)

        if (nameExpr is MemberAccessExpr) {
            emitMethodCall(functionCallExpr, nameExpr, args)
            return
        }
        // Inside `recv with { ... }`, a bare call of one of the receiver's members is that member.
        val withReceiver = withReceivers.lastOrNull()
        if (nameExpr is Identifier && withReceiver?.type != null && isMemberOf(withReceiver.type, nameExpr.value)) {
            emitMethodCall(functionCallExpr, MemberAccessExpr(withReceiver.expr, nameExpr), args)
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
        // Bare method call inside a class body: `method(args)` -> `this.method(args)`, and inside
        // a lambda that captured the receiver, a call on the copy it captured.
        val cls = currentMethodClass
        if (cls != null && methodsByClass[cls]?.contains(rawName) == true) {
            buffer.append(capturedThisName())
            buffer.append(".")
            buffer.append(rawName)
            buffer.append("(")
            args.forEachIndexed { i, arg ->
                if (i > 0) buffer.append(", ")
                emitCallArgument(arg)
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
            emitCallArgument(arg)
        }
        buffer.append(")")
    }

    /**
     * A call on a call (`f(1)(2)`): the inner call is the callee, an Fx value. Lowers as the
     * callee expression followed by the bound arguments, the py backend's `fnValueCall` shape.
     * An argument the model did not bind as `Given` is refused, never dropped.
     */
    internal fun KiraJSCodeGenerator.emitChainedCall(c: FunctionCallExpr) {
        val program = typedProgram
            ?: throw UnsupportedConstruct(c, "a call-on-call with no typed program", targetName)
        val rc = program.model.call(c)
        if (rc?.kind != CallKind.FN_VALUE) {
            throw UnsupportedConstruct(c, "a call-on-call the typer did not resolve", targetName)
        }
        c.name.accept(this)
        buffer.append("(")
        rc.args.forEachIndexed { i, a ->
            if (i > 0) buffer.append(", ")
            val given = a as? ArgBinding.Given
                ?: throw UnsupportedConstruct(c, "an Fx call without its arguments", targetName)
            emitCallArgument(given.expr)
        }
        buffer.append(")")
    }

internal fun KiraJSCodeGenerator.emitIntrinsicExpr(intrinsicExpr: IntrinsicExpr) {
        val rawName = intrinsicExpr.intrinsicKey.name
        val args = intrinsicExpr.parameters ?: emptyList()
        if (rawName == "_static_assert") {
            buffer.append("kira_assert(")
            args.getOrNull(0)?.accept(this)
            buffer.append(", ")
            if (args.size > 1) args[1].accept(this) else buffer.append("\"static assertion failed\"")
            buffer.append(")")
            return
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
        // A name a lambda captured is the copy it captured, ahead of any field or local of the
        // same name: the innermost capture frame shadows everything below.
        captureFrames.lastOrNull()?.bindings?.get(name)?.let {
            buffer.append(it)
            return
        }
        // Inside `recv with { ... }`, a bare field of the receiver is that field. The receiver
        // expression itself is exempt, or `items with { add(1) }` would read `items.items`.
        val withReceiver = withReceivers.lastOrNull()
        if (withReceiver?.type != null &&
            withReceiver.expr !== identifier &&
            !suppressThisRewrite &&
            !knownValueTypes.containsKey(name) &&
            classFieldsFor(withReceiver.type).any { it.name.value == name }
        ) {
            withReceiver.expr.accept(this)
            buffer.append(".")
            buffer.append(name)
            return
        }
        // Inside a method body, bare field names become this.field; inside a lambda that captured
        // the receiver, the copy it captured.
        val cls = currentMethodClass
        if (cls != null &&
            !suppressThisRewrite &&
            fieldTypes.containsKey(name) &&
            !knownValueTypes.containsKey(name)
        ) {
            buffer.append(capturedThisName())
            buffer.append(".")
            buffer.append(name)
            return
        }
        buffer.append(name)
    }

internal fun KiraJSCodeGenerator.emitRangeExpr(rangeExpr: RangeExpr) {
        // A while-in loop's own range never reaches here; any other is a Range value.
        buffer.append("new KiraRange(")
        rangeExpr.begin.accept(this)
        buffer.append(", ")
        rangeExpr.end.accept(this)
        buffer.append(", ")
        buffer.append(if (rangeExpr.exclusive) "true" else "false")
        buffer.append(")")
    }

internal fun KiraJSCodeGenerator.emitCharLiteral(charLiteral: CharLiteral) {
        // Char is one byte (0..255), the same number the C backend stores in UInt8.
        buffer.append(charLiteral.value)
    }

internal fun KiraJSCodeGenerator.emitIfExpr(ifExpr: IfExpr) {
        if (isTernaryShaped(ifExpr)) {
            buffer.append("(")
            ifExpr.condition.accept(this)
            buffer.append(" ? ")
            ifExpr.thenBranch.single().expr.accept(this)
            buffer.append(" : ")
            ifExpr.elseBranch.single().expr.accept(this)
            buffer.append(")")
            return
        }
        emitIfExprIife(ifExpr)
    }

/**
 * Whether every branch of [e] is one value expression, the shape `?:` reads as: both branches
 * a single plain statement whose expression is a value, and an if-expression arm itself of
 * this shape. This is the AST reading of the model's ifShape; the JS backend runs no typer,
 * so the shape is read from the AST. An if-expression that is not one lowers as an arrow
 * IIFE instead.
 */
private fun KiraJSCodeGenerator.isTernaryShaped(e: IfExpr): Boolean =
    e.thenBranch.isNotEmpty() && e.elseBranch.isNotEmpty() &&
        isValueArm(e.thenBranch) && isValueArm(e.elseBranch)

/** One branch's shape: a single plain statement holding a value expression, and an
 * if-expression arm itself ternary-shaped. A `throw` or a `try` arm is not one. */
private fun KiraJSCodeGenerator.isValueArm(branch: List<Statement>): Boolean {
    val last = branch.singleOrNull() ?: return false
    val value = branchValueOf(last) ?: return false
    return when (value) {
        is ThrowExpr, is TryExpr -> false
        is IfExpr -> isTernaryShaped(value)
        else -> true
    }
}

/**
 * The expression a branch's last statement stands for as a value, or null when it is not one:
 * not a plain statement, or one holding a declaration, an assignment, a statement `try` or
 * nothing. The typer refuses those as a branch's value; read here without a model.
 */
private fun KiraJSCodeGenerator.branchValueOf(last: Statement): Expr? {
    if (last.javaClass != Statement::class.java) return null
    return when (val e = last.expr) {
        is NoExpr, is Decl, is AssignmentExpr, is CompoundAssignmentExpr, is PlaceAssignmentExpr -> null
        is TryExpr -> if (e.isValue) e else null
        else -> e
    }
}

/**
 * An if-expression whose branches hold statements lowers as an arrow IIFE, the C++ backend's
 * ifExprLambda shape: `(() => { if (c) { ...; return a; } else { ...; return b; } })()`. The
 * arrow keeps `this`, and each branch runs its statements before returning its value.
 */
private fun KiraJSCodeGenerator.emitIfExprIife(e: IfExpr) {
    escapingJumpIn(e)?.let { jump ->
        // Inside the IIFE a return would leave the arrow, not the function, and a break or
        // continue would have no loop: refused rather than lowered to something else.
        throw UnsupportedConstruct(
            jump,
            "a ${jumpName(jump)} inside a branch of an if-expression that is not a ternary (its branches become a JavaScript arrow)",
            targetName,
        )
    }
    buffer.appendLine("(() => {")
    indentLevel++
    appendIndented("")
    emitIifeIfChain(e)
    indentLevel--
    appendIndented("})()")
}

/**
 * `if (c) { ... } else <tail>` of the IIFE, positioned: the caller has written the line's
 * indent. An `else if` whose arm holds statements chains into this chain; any other else is
 * a block whose last statement returns the nested if-expression.
 */
private fun KiraJSCodeGenerator.emitIifeIfChain(e: IfExpr) {
    buffer.append("if (")
    e.condition.accept(this)
    buffer.appendLine(") {")
    indentLevel++
    emitIifeBranch(e.thenBranch, e)
    indentLevel--
    val nested = e.elseBranch.singleOrNull()
        ?.takeIf { it.javaClass == Statement::class.java }
        ?.expr as? IfExpr
    if (nested != null && !isTernaryShaped(nested)) {
        appendIndented("} else ")
        emitIifeIfChain(nested)
    } else {
        appendIndentedLine("} else {")
        indentLevel++
        emitIifeBranch(e.elseBranch, e)
        indentLevel--
        appendIndentedLine("}")
    }
}

/**
 * A branch of the IIFE: its statements, then `return` of the value it ends in. A branch
 * ending in a `throw`, or in a statement without a value, renders as written: `return throw`
 * is not JavaScript, and an empty branch has no value to return.
 */
private fun KiraJSCodeGenerator.emitIifeBranch(branch: List<Statement>, e: IfExpr) {
    val last = branch.lastOrNull()
        ?: throw UnsupportedConstruct(e, "an if-expression with an empty branch", targetName)
    branch.dropLast(1).forEach { it.accept(this) }
    val value = branchValueOf(last)
    if (value == null || value is ThrowExpr) {
        last.accept(this)
        return
    }
    appendIndented("return ")
    value.accept(this)
    buffer.appendLine(";")
}

/**
 * A `return` anywhere in [e]'s branches, or a `break` or `continue` outside a loop the
 * branches hold themselves: a jump out of the if-expression, not into a nested one, whose own
 * IIFE holds its own jumps. A jump inside a lambda is the lambda's.
 */
private fun KiraJSCodeGenerator.escapingJumpIn(e: IfExpr): Statement? {
    fun scan(statements: List<Statement>, inLoop: Boolean): Statement? {
        for (s in statements) {
            val found: Statement? = when (s) {
                is ReturnStatement -> s
                is BreakStatement, is ContinueStatement -> if (inLoop) null else s
                is WhileIterationStatement -> scan(s.statements, true)
                is InIterationStatement -> scan(s.body, true)
                is IfSelectionStatement -> scan(s.thenStatements, inLoop)
                    ?: s.elseBranches.firstNotNullOfOrNull { b ->
                        when (b) {
                            is ElseIfBranchStatement -> scan(b.statements, inLoop)
                            is ElseBranchStatement -> scan(b.statements, inLoop)
                        }
                    }
                else -> (s.expr as? TryExpr)?.let { scan(it.tryBlock, inLoop) ?: scan(it.handlerBlock, inLoop) }
                    ?: (s.expr as? IfExpr)?.let { scan(it.thenBranch, inLoop) ?: scan(it.elseBranch, inLoop) }
            }
            if (found != null) {
                return found
            }
        }
        return null
    }
    return scan(e.thenBranch, false) ?: scan(e.elseBranch, false)
}

private fun KiraJSCodeGenerator.jumpName(s: Statement): String = when (s) {
    is ReturnStatement -> "return"
    is BreakStatement -> "break"
    else -> "continue"
}

/**
 * A lambda (design 5.6, D74). A capture-free lambda lowers to a plain block-bodied arrow; a
 * capturing lambda lowers to an inline IIFE factory of its captures,
 * `((__kira_capN) => (params) => { body })(valueExprs)`, the JS reading of the C++ backend's
 * explicit capture list and the py backend's D74 factory, so each closure holds the copies C++'s
 * `[k]`, `[c_k = k]` and `[*this]` take. Captures are by value and immutable: a capture already
 * bound in an enclosing frame is reused as-is, and a lambda nested in one that captured the
 * receiver reuses that receiver's copy. A struct's receiver is copied; a class's is shared. A
 * lambda whose type the typer did not resolve is refused, never emitted as a closure of an unknown
 * shape.
 */
internal fun KiraJSCodeGenerator.emitLambdaExpr(l: LambdaExpr) {
    val program = typedProgram
        ?: throw UnsupportedConstruct(l, "a lambda with no typed program", targetName)
    val model = program.model
    if (model.typeOrNull(l) !is KType.Fn) {
        throw UnsupportedConstruct(l, "a lambda the typer did not resolve", targetName)
    }
    val captures = model.captures(l)
        ?: throw UnsupportedConstruct(l, "a lambda without its captures", targetName)
    val enclosing = captureFrames.lastOrNull()

    // A capture of the receiver copies a struct's and shares a class's.
    val owner = captures.filterIsInstance<Capture.This>().firstOrNull()?.owner
    val copyThis = (owner as? ClassSymbol)?.kind == ClassKind.STRUCT

    val frame = KiraJSCodeGenerator.CaptureFrame()
    val capNames = mutableListOf<String>()
    val capValues = mutableListOf<String>()
    captures.forEach { c ->
        when (c) {
            is Capture.Value -> {
                val sym = c.symbol
                val reused = enclosing?.bindings[sym.name]
                if (reused != null) {
                    frame.bindings[sym.name] = reused
                } else {
                    if (sym !is LocalSymbol && sym !is ParamSymbol) {
                        throw UnsupportedConstruct(l, "a capture of '${sym.name}'", targetName)
                    }
                    val capName = "__kira_cap${captureSerial++}"
                    frame.bindings[sym.name] = capName
                    capNames += capName
                    capValues += "kira_value_copy(${sym.name})"
                }
            }
            is Capture.Field -> {
                val reused = enclosing?.bindings[c.field.name]
                if (reused != null) {
                    frame.bindings[c.field.name] = reused
                } else {
                    val capName = "__kira_cap${captureSerial++}"
                    frame.bindings[c.field.name] = capName
                    capNames += capName
                    capValues += "kira_value_copy(${enclosing?.thisName ?: "this"}.${c.field.name})"
                }
            }
            is Capture.This -> {
                val outerThis = enclosing?.thisName
                if (outerThis != null) {
                    frame.thisName = outerThis
                } else {
                    val capName = "__kira_cap${captureSerial++}"
                    frame.thisName = capName
                    capNames += capName
                    capValues += if (copyThis) "kira_value_copy(this)" else "this"
                }
            }
        }
    }

    val def = l.def
    val returnTypeName = typeNameOf(def.returnTypeSpecifier)

    captureFrames.addLast(frame)
    try {
        val savedReturn = currentReturnType
        currentReturnType = returnTypeName
        def.parameters.forEach {
            knownValueTypes[it.name.value] = typeNameOf(it.typeSpecifier)
            userSymbols.add(it.name.value)
        }
        try {
            if (capNames.isEmpty()) {
                buffer.append("(")
                emitLambdaParamList(def)
                buffer.appendLine(") => {")
                indentLevel++
                def.body?.forEach { it.accept(this) }
                indentLevel--
                appendIndented("}")
            } else {
                buffer.append("((")
                buffer.append(capNames.joinToString(", "))
                buffer.append(") => (")
                emitLambdaParamList(def)
                buffer.appendLine(") => {")
                indentLevel++
                def.body?.forEach { it.accept(this) }
                indentLevel--
                appendIndented("})(")
                buffer.append(capValues.joinToString(", "))
                buffer.append(")")
            }
        } finally {
            def.parameters.forEach { knownValueTypes.remove(it.name.value) }
            currentReturnType = savedReturn
        }
    } finally {
        captureFrames.removeLast()
    }
}

/** A lambda's parameter list: names and defaults, types erased as everywhere else in JS. */
private fun KiraJSCodeGenerator.emitLambdaParamList(def: FunctionDefExpr) {
    def.parameters.forEachIndexed { i, p ->
        if (i > 0) buffer.append(", ")
        buffer.append(p.name.value)
        p.defaultValue?.let { default ->
            buffer.append(" = ")
            default.accept(this)
        }
    }
}

internal fun KiraJSCodeGenerator.emitPlaceAssignmentExpr(placeAssignmentExpr: PlaceAssignmentExpr) {
        val operator = placeAssignmentExpr.operator
        if (operator != null) {
            val opName = OperatorIntrinsics.binaryName(operator)
            if (opName != null && isKnownNonPrimitive(placeAssignmentExpr.target)) {
                placeAssignmentExpr.target.accept(this)
                buffer.append(" = ")
                emitOperatorCall(opName, listOf(placeAssignmentExpr.target, placeAssignmentExpr.value))
                return
            }
            placeAssignmentExpr.target.accept(this)
            buffer.append(" ${binaryOpSymbol(operator)}= ")
            placeAssignmentExpr.value.accept(this)
            return
        }
        placeAssignmentExpr.target.accept(this)
        buffer.append(" = ")
        emitValueForType(placeAssignmentExpr.value, receiverTypeOf(placeAssignmentExpr.target))
    }

/** `"text ${hole}"` as JS string concatenation, with Char and Bool rendered as Kira does. */
internal fun KiraJSCodeGenerator.emitInterpolatedStringLiteral(literal: InterpolatedStringLiteral) {
        val parts = literal.parts.filterNot { it is InterpolationPart.Text && it.text.isEmpty() }
        if (parts.isEmpty()) {
            buffer.append("\"\"")
            return
        }
        buffer.append("(")
        parts.forEachIndexed { index, part ->
            if (index > 0) buffer.append(" + ")
            when (part) {
                is InterpolationPart.Text -> {
                    buffer.append("\"")
                    buffer.append(escapeJsString(part.text))
                    buffer.append("\"")
                }
                is InterpolationPart.Hole -> {
                    when (jsScalarTypeOf(part.expr)) {
                        "Str" -> part.expr.accept(this)
                        "Char" -> {
                            buffer.append("String.fromCharCode(")
                            part.expr.accept(this)
                            buffer.append(")")
                        }
                        "Bool" -> {
                            buffer.append("(")
                            part.expr.accept(this)
                            buffer.append(" ? \"true\" : \"false\")")
                        }
                        else -> {
                            buffer.append("String(")
                            part.expr.accept(this)
                            buffer.append(")")
                        }
                    }
                }
            }
        }
        buffer.append(")")
    }

/** The types whose `==` compares values: a struct, a tuple, an Arr and a List. */
internal fun KiraJSCodeGenerator.isValueEqualityType(typeName: String?): Boolean =
    isStructTypeName(typeName) || isTupleTypeName(typeName) || typeName == "Arr" || typeName == "List"

internal fun KiraJSCodeGenerator.jsScalarTypeOf(expr: Expr): String? = when (expr) {
        is StringLiteral, is InterpolatedStringLiteral -> "Str"
        is CharLiteral -> "Char"
        is IntegerLiteral -> if (expr.value in Int.MIN_VALUE..Int.MAX_VALUE) "Int32" else "Int64"
        is FloatLiteral -> "Float64"
        is Identifier -> when (expr.value) {
            "true", "false" -> "Bool"
            else -> knownValueTypes[expr.value] ?: fieldTypes[expr.value]
        }
        is MemberAccessExpr -> (expr.member as? Identifier)?.value?.let { fieldTypes[it] ?: knownValueTypes[it] }
        is FunctionCallExpr -> receiverTypeOf(expr)
        is UnaryExpr -> if (expr.operator == UnaryOp.NOT) "Bool" else jsScalarTypeOf(expr.operand)
        is BinaryExpr -> jsScalarTypeOf(expr.leftExpr) ?: jsScalarTypeOf(expr.rightExpr)
        is TypeCastExpr -> typeNameOf(expr.type)
        is ObjectInitExpr -> typeNameOf(expr.typeName)
        else -> null
    }

/**
 * A statement-position `recv with { ... }`: bare fields and member calls act on the receiver.
 * Like C, the receiver must be a name, a field, or `this`, so it is evaluated once.
 */
internal fun KiraJSCodeGenerator.emitWithStatement(withExpr: WithExpr) {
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
        } ?: throw UnsupportedConstruct(withExpr, "a `with` whose receiver type the JS backend cannot name", targetName)
        appendIndentedLine("{")
        indentLevel++
        withReceivers.addLast(KiraJSCodeGenerator.WithReceiver(receiver, type))
        withExpr.body.forEach { it.accept(this) }
        withReceivers.removeLast()
        indentLevel--
        appendIndentedLine("}")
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
        // A primitive's block is its one value (typed as `x: T { value }` is); a user type of
        // that name is built as any class. A value struct's block is also its one value, the
        // shape `p: Pair { Pair { ... } }` uses.
        val initialType = typeNameOf(objectInitExpr.typeName)
        if (objectInitExpr is PrimInitExpr &&
            (!userClassNames.contains(initialType) || structNames.contains(initialType))
        ) {
            objectInitExpr.value.accept(this)
            return
        }
        val baseName = baseTypeNameOf(objectInitExpr.typeName)
        val typeName = initialType
        if (userClassNames.contains(typeName)) {
            val fields = classFieldsFor(typeName)
            val args = arrayOfNulls<Expr>(fields.size)
            objectInitExpr.positionalArgs.forEachIndexed { index, arg ->
                if (index >= args.size) {
                    throw UnsupportedConstruct(
                        objectInitExpr,
                        "a construction with more values than '$typeName' has fields",
                        targetName,
                    )
                }
                args[index] = arg
            }
            objectInitExpr.namedArgs.forEach { named ->
                val index = fields.indexOfFirst { it.name.value == named.name.value }
                if (index < 0) {
                    throw UnsupportedConstruct(
                        objectInitExpr,
                        "named construction '$typeName { ${named.name.value} = ... }' names no field",
                        targetName,
                    )
                }
                if (args[index] != null) {
                    throw UnsupportedConstruct(objectInitExpr, "constructed field '${named.name.value}' twice", targetName)
                }
                args[index] = named.value
            }
            buffer.append("new ")
            buffer.append(typeName)
            buffer.append("(")
            args.forEachIndexed { index, given ->
                if (index > 0) buffer.append(", ")
                val value = given ?: fields[index].value
                if (value != null) {
                    emitValueForType(value, typeNameOf(fields[index].type))
                } else {
                    buffer.append("undefined")
                }
            }
            buffer.append(")")
            return
        }
        if (objectInitExpr.namedArgs.isNotEmpty()) {
            // A tuple's fields are first..sixth, then seventh.. and item11... Named construction
            // fills them in any order, and a value element is copied on the way in.
            val arity = if (isTupleTypeName(baseName)) tupleArityOf(baseName) else null
            if (arity != null) {
                val args = arrayOfNulls<Expr>(arity)
                objectInitExpr.positionalArgs.forEachIndexed { index, arg ->
                    if (index >= arity) {
                        throw UnsupportedConstruct(
                            objectInitExpr,
                            "a construction with more values than '$baseName' has fields",
                            targetName,
                        )
                    }
                    args[index] = arg
                }
                objectInitExpr.namedArgs.forEach { named ->
                    val index = tupleFieldIndex(named.name.value)
                    if (index == null || index >= arity) {
                        throw UnsupportedConstruct(
                            objectInitExpr,
                            "named construction '$baseName { ${named.name.value} = ... }' names no field",
                            targetName,
                        )
                    }
                    if (args[index] != null) {
                        throw UnsupportedConstruct(objectInitExpr, "constructed field '${named.name.value}' twice", targetName)
                    }
                    args[index] = named.value
                }
                buffer.append("new ")
                buffer.append(if (baseName == "Pair") "KiraT2" else "KiraT$arity")
                buffer.append("(")
                args.forEachIndexed { index, given ->
                    if (index > 0) buffer.append(", ")
                    if (given != null) {
                        buffer.append("kira_value_copy(")
                        given.accept(this)
                        buffer.append(")")
                    } else {
                        buffer.append("undefined")
                    }
                }
                buffer.append(")")
                return
            }
            throw UnsupportedConstruct(objectInitExpr, "named construction 'T { field = value }'", targetName)
        }
        if (objectInitExpr.positionalArgs.isEmpty()) {
            when (baseName) {
                "Map", "List", "Set", "Stack", "Queue", "Deque" -> {
                    emitEmptyContainerFactory(baseName)
                    return
                }
                "Arr" -> {
                    buffer.append("KIRA_EMPTY_ARR")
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
            "Pair" -> "KiraT2"
            "Exception" -> "KiraException"
            else -> Builtins.tupleArity(baseName)?.let { "KiraT$it" } ?: baseName
        }
        val tuple = isTupleTypeName(baseName)
        buffer.append("new ")
        buffer.append(ctorName)
        buffer.append("(")
        objectInitExpr.positionalArgs.forEachIndexed { i, arg ->
            if (i > 0) buffer.append(", ")
            // A tuple's elements are values, so a struct (or an Arr, a Maybe, a Result, a
            // nested tuple) goes in as a copy.
            if (tuple) buffer.append("kira_value_copy(")
            arg.accept(this)
            if (tuple) buffer.append(")")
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
        // Arr is a native array; an empty one is the prelude's shared frozen KIRA_EMPTY_ARR. A List is a KiraList.
        if (builderExpr.elements.isEmpty()) {
            buffer.append(
                when (builderExpr.kind) {
                    Builder.ARR -> "KIRA_EMPTY_ARR"
                    Builder.LIST -> "kira_list_new()"
                    else -> "[]"
                },
            )
            return
        }
        val list = builderExpr.kind == Builder.LIST
        buffer.append(if (list) "new KiraList([" else "[")
        builderExpr.elements.forEachIndexed { i, expr ->
            if (i > 0) buffer.append(", ")
            // KiraList's constructor copies each element; a native Arr holds values,
            // so the emitter copies what each literal stores.
            if (!list) {
                buffer.append("kira_value_copy(")
                expr.accept(this)
                buffer.append(")")
            } else {
                expr.accept(this)
            }
        }
        buffer.append(if (list) "])" else "]")
    }

internal fun KiraJSCodeGenerator.emitType(type: Type) {
        // Types are erased in JS output.
    }
