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

internal fun KiraCCodeGenerator.emitIfSelectionStatement(ifSelectionStatement: IfSelectionStatement) {
        appendIndented("if(")
        ifSelectionStatement.expr.accept(this)
        buffer.appendLine(")")
        appendIndentedLine("{")
        indentLevel++
        pushArcScope()
        ifSelectionStatement.thenStatements.forEach { it.accept(this) }
        popArcScope(terminated = endsWithReturn(ifSelectionStatement.thenStatements))
        indentLevel--
        appendIndented("}")
        if (ifSelectionStatement.elseBranches.isEmpty()) {
            buffer.appendLine()
            return
        }
        // Keep "} else" / "} else if" on the same structural block
        ifSelectionStatement.elseBranches.forEach { branch ->
            buffer.append(" ")
            branch.accept(this)
        }
    }

internal fun KiraCCodeGenerator.emitIfElseIfBranchStatement(ifElseIfBranchNode: ElseIfBranchStatement) {
        buffer.append("else if(")
        ifElseIfBranchNode.condition.accept(this)
        buffer.appendLine(")")
        appendIndentedLine("{")
        indentLevel++
        pushArcScope()
        ifElseIfBranchNode.statements.forEach { it.accept(this) }
        popArcScope(terminated = endsWithReturn(ifElseIfBranchNode.statements))
        indentLevel--
        appendIndentedLine("}")
    }

internal fun KiraCCodeGenerator.emitElseBranchStatement(elseBranchNode: ElseBranchStatement) {
        buffer.appendLine("else")
        appendIndentedLine("{")
        indentLevel++
        pushArcScope()
        elseBranchNode.statements.forEach { it.accept(this) }
        popArcScope(terminated = endsWithReturn(elseBranchNode.statements))
        indentLevel--
        appendIndentedLine("}")
    }

internal fun KiraCCodeGenerator.emitWhileIterationStatement(whileIterationStatement: WhileIterationStatement) {
        appendIndented("while(")
        whileIterationStatement.condition.accept(this)
        buffer.appendLine(")")
        appendIndentedLine("{")
        indentLevel++
        pushArcScope()
        whileIterationStatement.statements.forEach { it.accept(this) }
        popArcScope(terminated = endsWithReturn(whileIterationStatement.statements))
        indentLevel--
        appendIndentedLine("}")
    }

internal fun KiraCCodeGenerator.emitReturnStatement(returnStatement: ReturnStatement) {
        // A returned `c ? a : b` lowers as the if/else of returns it reads as.
        (returnStatement.expr as? net.exoad.kira.compiler.frontend.parser.ast.expressions.IfExpr)?.let { returnsOf(it) }?.let {
            it.accept(this)
            return
        }
        // Releases must precede the `return`, or they are dead code. The
        // returned local (if any) keeps its +1: ownership moves to the caller.
        val moved = if (returnStatement.expr !is NoExpr) {
            returnedArcLocal(returnStatement.expr)
        } else {
            null
        }
        emitArcReleasesBeforeReturn(moved)
        appendIndented("return")
        if (returnStatement.expr is NoExpr && inHostMain) {
            // Kira's `main: () Void` is the host's `Int32 main`, so a bare
            // return there must still produce the exit status.
            buffer.append(" 0")
        }
        if (returnStatement.expr !is NoExpr) {
            buffer.append(" ")
            val rt = currentReturnType
            if (rt != null && rt in traitNames) {
                emitCoercedTraitValue(returnStatement.expr, rt)
            } else {
                returnStatement.expr.accept(this)
            }
        }
        buffer.appendLine(";")
    }

internal fun KiraCCodeGenerator.emitInIterationStatement(inIterationStatement: InIterationStatement) {
        val iterExpr = inIterationStatement.inIterationExpr
        val target = iterExpr.target
        // A stored Range value: read it once, then walk it the way the literal range is walked.
        // The runtime holds Int64 ends, so a float range is refused rather than truncated.
        if (target !is RangeExpr && receiverTypeOf(target) == "Range") {
            val element = (target as? Identifier)?.value?.let { rangeTypeArgs[it] }
            if (element in setOf("Float32", "Float64")) {
                throw UnsupportedConstruct(target, "iteration over a floating-point Range", targetName)
            }
            val declared = iterExpr.declaredType?.let { typeNameOf(it) }
            if (declared in setOf("Float32", "Float64")) {
                throw UnsupportedConstruct(target, "iteration with a floating-point loop variable over a Range", targetName)
            }
            val cType = declared?.let { mapTypeName(it) } ?: "Int32"
            val serial = forInSerial++
            val range = "kira_range$serial"
            val name = cName(iterExpr.initializer.value)
            appendIndentedLine("{")
            indentLevel++
            appendIndented("Range $range = ")
            target.accept(this)
            buffer.appendLine(";")
            appendIndented("$cType $name = ($cType)$range.begin;")
            buffer.appendLine()
            appendIndentedLine("_Bool ${name}_more = 1;")
            appendIndented(
                "for(; ${name}_more && ($range.exclusive ? $name < ($cType)$range.end : $name <= ($cType)$range.end); " +
                    "${name}_more = $name != ($cType)$range.end && (++$name, 1))"
            )
            buffer.appendLine()
            appendIndentedLine("{")
            indentLevel++
            pushArcScope()
            if (declared != null) knownValueTypes[iterExpr.initializer.value] = declared
            inIterationStatement.body.forEach { it.accept(this) }
            popArcScope(terminated = endsWithReturn(inIterationStatement.body))
            indentLevel--
            appendIndentedLine("}")
            indentLevel--
            appendIndentedLine("}")
            return
        }
        if (target is RangeExpr) {
            val name = cName(iterExpr.initializer.value)
            val declared = iterExpr.declaredType?.let { typeNameOf(it) }
            val cType = declared?.let { mapTypeName(it) } ?: "Int32"
            // `while i: T in a..b` holds b: the end is read once, and the step stops there before `++`
            // could pass the type's last value; `continue` takes the step too.
            appendIndentedLine("{")
            indentLevel++
            if (target.exclusive) {
                // `a..<b`: the end is read once and the loop stops below it, so the step never passes it.
                appendIndented("for($cType $name = ")
                target.begin.accept(this)
                buffer.append(", ${name}_end = ")
                target.end.accept(this)
                buffer.appendLine("; $name < ${name}_end; ++$name)")
            } else {
                appendIndentedLine("_Bool ${name}_more = 1;")
                appendIndented("for($cType $name = ")
                target.begin.accept(this)
                buffer.append(", ${name}_last = ")
                target.end.accept(this)
                buffer.appendLine("; ${name}_more && $name <= ${name}_last; ${name}_more = $name != ${name}_last && (++$name, 1))")
            }
            appendIndentedLine("{")
            indentLevel++
            pushArcScope()
            if (declared != null) {
                knownValueTypes[iterExpr.initializer.value] = declared
            }
            inIterationStatement.body.forEach { it.accept(this) }
            popArcScope(terminated = endsWithReturn(inIterationStatement.body))
            indentLevel--
            appendIndentedLine("}")
            indentLevel--
            appendIndentedLine("}")
            return
        }
        // Iteration over a container. The target is evaluated once into a
        // view local (a shallow struct copy: the original keeps ownership),
        // each element is unslotted into a loop variable of the declared
        // element type, and that read is borrowed: it is never registered
        // as an ARC local of the body. (This path used to be a stub that ran
        // the body exactly once.)
        val targetName = (target as? Identifier)?.value ?: target.toString()
        val recvType = receiverTypeOf(target)
        val (seqType, sizeOf, getAt) = when (recvType) {
            "Arr" -> Triple("Arr", "Arr_size(&SEQ)", "Arr_get(SEQ, IDX)")
            "List" -> Triple("List", "List_size(&SEQ)", "List_get(&SEQ, IDX)")
            "Set" -> Triple("Set", "Set_size(&SEQ)", "KiraVec_get(&SEQ.items, IDX)")
            else -> throw IllegalStateException(
                "while-in over '$targetName': the C backend needs it to be an Arr, List or Set with a declared element type" +
                    (recvType?.let { " (it is '$it')" } ?: " (its type is not known here)")
            )
        }
        val elem = receiverTypeArgs(target).firstOrNull()
            ?: throw IllegalStateException(
                "while-in over '$targetName': its element type is unknown; declare it as $recvType<T>"
            )
        val serial = forInSerial++
        val seq = "kira_seq$serial"
        val idx = "kira_idx$serial"
        val name = cName(iterExpr.initializer.value)
        appendIndented("$seqType $seq = ")
        target.accept(this)
        buffer.appendLine(";")
        appendIndentedLine("for(Int32 $idx = 0; $idx < ${sizeOf.replace("SEQ", seq)}; ++$idx)")
        appendIndentedLine("{")
        indentLevel++
        appendIndented("")
        buffer.append(mapTypeName(elem))
        buffer.append(" ")
        buffer.append(name)
        buffer.append(" = ")
        emitSlotOut(elem) { buffer.append(getAt.replace("SEQ", seq).replace("IDX", idx)) }
        buffer.appendLine(";")
        knownValueTypes[iterExpr.initializer.value] = elem
        pushArcScope()
        inIterationStatement.body.forEach { it.accept(this) }
        popArcScope(terminated = endsWithReturn(inIterationStatement.body))
        indentLevel--
        appendIndentedLine("}")
    }

internal fun KiraCCodeGenerator.emitUseStatement(useStatement: UseStatement) {
        appendIndentedLine("/* use ${useStatement.moduleUri} */")
    }
