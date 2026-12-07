package net.exoad.kira.compiler.frontend.parser.ast

import net.exoad.kira.compiler.frontend.parser.ast.ASTNode
import net.exoad.kira.compiler.frontend.parser.ast.declarations.*
import net.exoad.kira.compiler.frontend.parser.ast.elements.*
import net.exoad.kira.compiler.frontend.parser.ast.expressions.*
import net.exoad.kira.compiler.frontend.parser.ast.literals.*
import net.exoad.kira.compiler.frontend.parser.ast.statements.*

/**
 * Kira source text for an expression, rebuilt from the AST (the parser keeps no end
 * positions). Blocks are elided as `{ ... }`; operators are parenthesized where precedence
 * needs it, so the text reads back as the same tree.
 */
object KiraUnparser {
    fun text(node: ASTNode?): String = when (node) {
        null -> ""
        is Expr -> expr(node, 0)
        is Statement -> statement(node)
        else -> node.javaClass.simpleName
    }

    private fun statement(s: Statement): String = when (s) {
        is ReturnStatement -> if (s.expr === NoExpr) "return" else if (s.implicit) expr(s.expr, 0) else "return ${expr(s.expr, 0)}"
        is BreakStatement -> "break"
        is ContinueStatement -> "continue"
        is UseStatement -> "${s.uri.value} as ${s.alias?.value}"
        is IfSelectionStatement -> "if ${expr(s.expr, 0)} { ... }"
        is WhileIterationStatement -> "while ${expr(s.condition, 0)} { ... }"
        is InIterationStatement -> "while ${expr(s.inIterationExpr, 0)} { ... }"
        else -> expr(s.expr, 0)
    }

    private fun op(o: BinaryOp): String = when (o) {
        BinaryOp.TYPE_CHECK -> "is"
        BinaryOp.IN -> "in"
        BinaryOp.TYPE_CAST -> "as"
        else -> o.symbol.joinToString("") { it.rep.toString() }
    }

    private const val BS = '\\'

    private fun quote(s: String): String {
        val sb = StringBuilder("\"")
        for (c in s) {
            when (c) {
                BS -> sb.append(BS).append(BS)
                '\n' -> sb.append(BS).append('n')
                '\t' -> sb.append(BS).append('t')
                '\r' -> sb.append(BS).append('r')
                '"' -> sb.append(BS).append('"')
                '$' -> sb.append(BS).append('$')
                else -> sb.append(c)
            }
        }
        return sb.append('"').toString()
    }

    private fun charText(c: Int): String = when (c) {
        '\n'.code -> "${BS}n"
        '\t'.code -> "${BS}t"
        '\r'.code -> "${BS}r"
        BS.code -> "$BS$BS"
        '\''.code -> "$BS'"
        0 -> "${BS}0"
        else -> c.toChar().toString()
    }

    fun type(t: Type): String {
        if (t is ConstTypeArg) {
            return t.value.value.toString()
        }
        val head = (if (t.isMutParam) "mut " else "") + expr(t.identifier, 0)
        val args = if (t.children.isEmpty()) "" else t.children.joinToString(", ", "<", ">") { type(it) }
        val bound = t.constraint?.let { ": ${type(it)}" } ?: ""
        return head + args + bound
    }

    private fun args(call: FunctionCallExpr): String {
        val positional = call.positionalParameters.map { (if (it.isMut) "mut " else "") + expr(it.value, 0) }
        val named = call.namedParameters.map { "${it.name.value} = " + (if (it.isMut) "mut " else "") + expr(it.value, 0) }
        return (positional + named).joinToString(", ")
    }

    private fun params(def: FunctionDefExpr): String = def.parameters.joinToString(", ") { p ->
        (if (net.exoad.kira.compiler.frontend.parser.ast.elements.Modifier.MUTABLE in p.modifiers) "mut " else "") +
            "${p.name.value}: ${type(p.typeSpecifier)}" + (p.defaultValue?.let { " = ${expr(it, 0)}" } ?: "")
    }

    private fun wrap(inner: String, prec: Int, parent: Int): String = if (prec < parent) "($inner)" else inner

    private const val POSTFIX = 16

    private val CAST = BinaryOp.TYPE_CAST.precedence

    /** [e] as the operand of an operator of precedence [parent], parenthesized where that needs it. */
    fun operand(e: Expr, parent: Int): String = expr(e, parent)

    private fun precedenceOf(e: Expr): Int = when (e) {
        is BinaryExpr -> e.operator.precedence
        is UnaryExpr -> e.operator.precedence
        is TypeCastExpr -> CAST
        is TypeCheckExpr -> BinaryOp.EQUALS.precedence
        is RangeExpr -> BinaryOp.RANGE.precedence
        else -> POSTFIX
    }

    private fun endsInType(e: Expr): Boolean = when (e) {
        is TypeCastExpr -> true
        is TypeCheckExpr -> e.checks == null
        is BinaryExpr -> precedenceOf(e.rightExpr) >= e.operator.precedence + 1 && endsInType(e.rightExpr)
        else -> false
    }

    private fun expr(e: Expr, parent: Int): String = when (e) {
        is ConstTypeArg -> e.value.value.toString()
        is Type -> type(e)
        is IntegerLiteral -> e.value.toString()
        is FloatLiteral -> e.value.toString()
        is StringLiteral -> quote(e.value)
        is CharLiteral -> "'${charText(e.value)}'"
        is NullLiteral -> "null"
        is BuilderExpr ->
            "@${e.kind.intrinsic}${if (e.typeArgs.isEmpty()) "" else e.typeArgs.joinToString(", ", "<", ">") { type(it) }}" +
                e.elements.joinToString(", ", "(", ")") { expr(it, 0) }
        is InterpolatedStringLiteral -> e.parts.joinToString("", "\"", "\"") { part ->
            when (part) {
                is InterpolationPart.Text -> quote(part.text).removeSurrounding("\"")
                is InterpolationPart.Hole -> "\${" + expr(part.expr, 0) + "}"
            }
        }
        is IntrinsicExpr -> "@${e.intrinsicKey.name}" + (e.parameters?.let { ps ->
            (ps.map { expr(it, 0) } + e.namedParameters.map { (k, v) -> "$k = ${expr(v, 0)}" }).joinToString(", ", "(", ")")
        } ?: "")
        AnonymousIdentifier -> "<anonymous>"
        is net.exoad.kira.compiler.frontend.parser.ast.elements.QualifiedIdentifier -> e.text
        is Identifier -> e.value
        is ThisExpr -> "this"
        is BinaryExpr -> {
            val p = e.operator.precedence
            val left = expr(e.leftExpr, p).let {
                // A '<' right after a type would open its type arguments.
                if (e.operator == BinaryOp.LESS_THAN && precedenceOf(e.leftExpr) >= p && endsInType(e.leftExpr)) "($it)" else it
            }
            wrap("$left ${op(e.operator)} ${expr(e.rightExpr, p + 1)}", p, parent)
        }
        is UnaryExpr -> {
            val p = e.operator.precedence
            wrap("${e.operator.symbol.rep}${expr(e.operand, p + 1)}", p, parent)
        }
        is TypeCastExpr -> wrap("${expr(e.value, CAST)} as ${type(e.type)}", CAST, parent)
        is TypeCheckExpr -> wrap(
            "${expr(e.value, 8)} ${if (e.negated) "!=" else "=="} ${type(e.type)}" + (e.checks?.joinToString(", ", " { ", " }") { expr(it, 0) } ?: ""),
            8, parent,
        )
        is RangeExpr -> wrap("${expr(e.begin, 15)}${if (e.exclusive) "..<" else ".."}${expr(e.end, 15)}", 14, parent)
        is FunctionCallExpr -> {
            val targs = if (e.typeArguments.isEmpty()) "" else e.typeArguments.joinToString(", ", "<", ">") { type(it) }
            "${expr(e.name, POSTFIX)}$targs(${args(e)})"
        }
        is MemberAccessExpr -> "${expr(e.origin, POSTFIX)}.${expr(e.member, POSTFIX)}"
        is ArrayIndexExpr -> "${expr(e.originExpr, POSTFIX)}[${expr(e.indexExpr, 0)}]"
        is ObjectInitExpr -> {
            val all = e.positionalArgs.map { expr(it, 0) } +
                e.namedArgs.map { "${it.name.value} = " + (if (it.isMut) "mut " else "") + expr(it.value, 0) }
            if (all.isEmpty()) "${type(e.typeName)} { }" else "${type(e.typeName)} { ${all.joinToString(", ")} }"
        }
        is AssignmentExpr -> "${e.target.value} = ${expr(e.value, 0)}"
        is CompoundAssignmentExpr -> "${expr(e.left, 0)} ${op(e.operator)}= ${expr(e.right, 0)}"
        is PlaceAssignmentExpr -> "${expr(e.target, 0)} ${e.operator?.let { op(it) } ?: ""}= ${expr(e.value, 0)}"
        // `?:` binds below `||` (3): its condition and first arm above it, its second arm a `?:` again.
        is TernaryExpr -> wrap("${expr(e.condition, 2)} ? ${expr(e.yes, 2)} : ${expr(e.no, 1)}", 1, parent)
        is IfExpr -> {
            val thenValue = e.thenBranch.lastOrNull()?.let { statement(it) } ?: ""
            val nested = e.elseBranch.singleOrNull()?.expr as? IfExpr
            val elseText = nested?.let { expr(it, 0) } ?: "{ ${e.elseBranch.lastOrNull()?.let { statement(it) } ?: ""} }"
            "if ${expr(e.condition, 0)} { $thenValue } else $elseText"
        }
        is LambdaExpr -> "(${params(e.def)}) ${type(e.def.returnTypeSpecifier)} { ... }"
        is FunctionDefExpr -> "(${params(e)}) ${type(e.returnTypeSpecifier)} { ... }"
        is ThrowExpr -> "throw ${expr(e.value, 0)}"
        is TryExpr -> "try { ... }"
        is WithExpr -> "${expr(e.receiver, 0)} with { ... }"
        is InIterationExpr -> {
            val declared = e.declaredType?.let { ": ${type(it)}" } ?: ""
            "${e.initializer.value}$declared in ${expr(e.target, 0)}"
        }
        is FunctionCallPositionalParameterExpr -> (if (e.isMut) "mut " else "") + expr(e.value, parent)
        is FunctionCallNamedParameterExpr -> "${e.name.value} = " + (if (e.isMut) "mut " else "") + expr(e.value, 0)
        is ModuleDecl -> "module \"${e.uri.value}\""
        NoExpr -> ""
        is Decl -> "<${e.javaClass.simpleName} ${expr(e.name, 0)}>"
        else -> "<${e.javaClass.simpleName}>"
    }
}
