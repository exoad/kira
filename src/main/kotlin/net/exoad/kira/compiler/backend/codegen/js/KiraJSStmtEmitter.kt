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

internal fun KiraJSCodeGenerator.emitIfSelectionStatement(ifSelectionStatement: IfSelectionStatement) {
        appendIndented("if (")
        ifSelectionStatement.expr.accept(this)
        buffer.appendLine(") {")
        indentLevel++
        ifSelectionStatement.thenStatements.forEach { it.accept(this) }
        indentLevel--
        appendIndented("}")
        if (ifSelectionStatement.elseBranches.isEmpty()) {
            buffer.appendLine()
            return
        }
        ifSelectionStatement.elseBranches.forEach { branch ->
            buffer.append(" ")
            branch.accept(this)
        }
    }

internal fun KiraJSCodeGenerator.emitIfElseIfBranchStatement(ifElseIfBranchNode: ElseIfBranchStatement) {
        buffer.append("else if (")
        ifElseIfBranchNode.condition.accept(this)
        buffer.appendLine(") {")
        indentLevel++
        ifElseIfBranchNode.statements.forEach { it.accept(this) }
        indentLevel--
        appendIndentedLine("}")
    }

internal fun KiraJSCodeGenerator.emitElseBranchStatement(elseBranchNode: ElseBranchStatement) {
        buffer.appendLine("else {")
        indentLevel++
        elseBranchNode.statements.forEach { it.accept(this) }
        indentLevel--
        appendIndentedLine("}")
    }

internal fun KiraJSCodeGenerator.emitWhileIterationStatement(whileIterationStatement: WhileIterationStatement) {
        appendIndented("while (")
        whileIterationStatement.condition.accept(this)
        buffer.appendLine(") {")
        indentLevel++
        whileIterationStatement.statements.forEach { it.accept(this) }
        indentLevel--
        appendIndentedLine("}")
    }

internal fun KiraJSCodeGenerator.emitReturnStatement(returnStatement: ReturnStatement) {
        // A returned `c ? a : b` lowers as the if/else of returns it reads as.
        (returnStatement.expr as? net.exoad.kira.compiler.frontend.parser.ast.expressions.IfExpr)?.let { returnsOf(it) }?.let {
            it.accept(this)
            return
        }
        appendIndented("return")
        if (returnStatement.expr !is NoExpr) {
            buffer.append(" ")
            if (isStructTypeName(currentReturnType)) {
                emitStructCopy(returnStatement.expr)
            } else {
                returnStatement.expr.accept(this)
            }
        }
        buffer.appendLine(";")
    }

internal fun KiraJSCodeGenerator.emitInIterationStatement(inIterationStatement: InIterationStatement) {
        val iterExpr = inIterationStatement.inIterationExpr
        val target = iterExpr.target
        // A stored Range value: read it once, then walk it the way the literal range is walked.
        if (target !is RangeExpr && receiverTypeOf(target) == "Range") {
            val name = iterExpr.initializer.value
            val serial = rangeSerial++
            val range = "kira_range$serial"
            appendIndentedLine("{")
            indentLevel++
            appendIndented("const $range = ")
            target.accept(this)
            buffer.appendLine(";")
            appendIndented("for (let $name = $range.begin; ")
            buffer.append("$range.exclusive ? $name < $range.end : $name <= $range.end; ++$name")
            buffer.appendLine(") {")
            iterExpr.declaredType?.let { knownValueTypes[name] = typeNameOf(it) }
            indentLevel++
            inIterationStatement.body.forEach { it.accept(this) }
            indentLevel--
            appendIndentedLine("}")
            indentLevel--
            appendIndentedLine("}")
            return
        }
        if (target is RangeExpr) {
            val name = iterExpr.initializer.value
            appendIndented("for (let ")
            buffer.append(name)
            buffer.append(" = ")
            // `while i: T in a..b` holds b, read once.
            target.begin.accept(this)
            if (target.exclusive) {
                // `a..<b` leaves b out.
                buffer.append(", ${name}_end = ")
                target.end.accept(this)
                buffer.append("; $name < ${name}_end; ++$name")
            } else {
                buffer.append(", ${name}_last = ")
                target.end.accept(this)
                buffer.append("; $name <= ${name}_last; ++$name")
            }
            buffer.appendLine(") {")
            iterExpr.declaredType?.let { knownValueTypes[name] = typeNameOf(it) }
            indentLevel++
            inIterationStatement.body.forEach { it.accept(this) }
            indentLevel--
            appendIndentedLine("}")
            return
        }
        // Iteration over a container: an Arr is a native array; KiraList and
        // KiraSet keep their elements in `.values`. (This used to be a stub
        // that ran the body exactly once.)
        val targetName = (target as? Identifier)?.value ?: target.toString()
        val name = iterExpr.initializer.value
        appendIndented("for (let $name of ")
        when (val recvType = receiverTypeOf(target)) {
            "Arr" -> target.accept(this)
            "List", "Set" -> {
                target.accept(this)
                buffer.append(".values")
            }
            else -> throw IllegalStateException(
                "while-in over '$targetName': the JS backend needs it to be an Arr, List or Set" +
                    (recvType?.let { " (it is '$it')" } ?: " (its type is not known here)")
            )
        }
        buffer.appendLine(") {")
        elementTypeOf(target)?.let { knownValueTypes[name] = it }
        indentLevel++
        inIterationStatement.body.forEach { it.accept(this) }
        indentLevel--
        appendIndentedLine("}")
    }

internal fun KiraJSCodeGenerator.emitUseStatement(useStatement: UseStatement) {
        appendIndentedLine("// use \"${useStatement.moduleUri}\"")
    }
