package net.exoad.kira.compiler.frontend.parser


import net.exoad.kira.compiler.analysis.types.Builtins
import net.exoad.kira.compiler.diagnostics.Diagnostics
import net.exoad.kira.compiler.frontend.lexer.Token
import net.exoad.kira.compiler.frontend.parser.ast.ASTNode
import net.exoad.kira.compiler.frontend.parser.ast.RootASTNode
import net.exoad.kira.compiler.frontend.parser.ast.declarations.*
import net.exoad.kira.compiler.frontend.parser.ast.elements.*
import net.exoad.kira.compiler.frontend.parser.ast.expressions.*
import net.exoad.kira.compiler.frontend.parser.ast.literals.*
import net.exoad.kira.compiler.frontend.parser.ast.statements.*
import net.exoad.kira.core.IntrinsicRegistry
import net.exoad.kira.compiler.fix.ForFix
import net.exoad.kira.core.Keywords
import net.exoad.kira.core.OperatorIntrinsics
import net.exoad.kira.core.Symbols
import net.exoad.kira.source.SourceContext
import net.exoad.kira.source.SourcePosition
import net.exoad.kira.utils.EnglishUtils
import java.util.*
import kotlin.math.max
import kotlin.properties.Delegates

internal fun KiraParser.parseTryStatement() : Statement {
        val origin = here()
        if (at(Token.Type.K_TRY)) {
            expectThenAdvance(Token.Type.K_TRY)
        } else if (at(Token.Type.IDENTIFIER) && peek().content == "try") {
            advancePointer()
        } else {
            Diagnostics.panic(
                "KiraParser::parseTryStatement",
                "Expected 'try' here.",
                location = here(),
                context = context
            )
        }
        val tryBlock = parseStatementBlock()
        if (at(Token.Type.K_ON) || (at(Token.Type.IDENTIFIER) && peek().content == "on")) {
            if (at(Token.Type.K_ON)) expectThenAdvance(Token.Type.K_ON) else advancePointer()
            val name = parseIdentifier()
            expectThenAdvance(Token.Type.S_COLON)
            val type = parseType()
            val handlerBlock = parseStatementBlock()
            val tryNode = putOrigin(
                TryExpr(
                    tryBlock,
                    name,
                    type,
                    handlerBlock
                ), origin
            )
            return putOrigin(Statement(tryNode), origin)
        }
        val tryNode = putOrigin(
            TryExpr(
                tryBlock,
                null,
                null,
                emptyList()
            ), origin
        )
        return putOrigin(Statement(tryNode), origin)
    }

internal fun KiraParser.parseThrowStatement() : Statement {
        val origin = here()
        if (at(Token.Type.K_THROW)) {
            expectThenAdvance(Token.Type.K_THROW)
        } else if (at(Token.Type.IDENTIFIER) && peek().content == "throw") {
            advancePointer()
        } else {
            Diagnostics.panic(
                "KiraParser::parseThrowStatement",
                "Expected 'throw' here.",
                location = here(),
                context = context
            )
        }
        val expr = parseExpr()
        expectOptionalThenAdvance(Token.Type.S_SEMICOLON)
        val throwNode = putOrigin(ThrowExpr(expr), origin)
        return putOrigin(Statement(throwNode), origin)
    }

internal fun KiraParser.parseIfSelectionStatement() : Statement {
        val origin = here()
        val condition = parseParentheticalConditionExpr(Token.Type.K_IF)
        val thenStatements = parseStatementBlock()
        val branches = mutableListOf<IfElseBranchStatementNode>()
        while (at(Token.Type.K_ELSE)) {
            advancePointer() // consume "else" part: not useful
            when (peek().type) // before i started with always making that "else-if" part was just "elif" which made parsing a lot easier, but i can see why it really isnt that necessary LOL
            {
                Token.Type.K_IF -> // "else-if" part
                {
                    val subOrigin = peek().canonicalLocation
                    advancePointer()
                    val deepCondition = parseConditionHead()
                    branches.add(putOrigin(ElseIfBranchStatement(deepCondition, parseStatementBlock()), subOrigin))
                }

                else -> branches.add(putOrigin(ElseBranchStatement(parseStatementBlock())))
            }
        }
        return putOrigin(IfSelectionStatement(condition, thenStatements, branches), origin)
    }

internal fun KiraParser.parseWhileIterationStatement() : Statement {
        val origin = here()
        if (peek(1).type == Token.Type.IDENTIFIER && peek(2).type == Token.Type.S_COLON) {
            return parseInIteration(origin, Token.Type.K_WHILE)
        }
        if (peek(1).type == Token.Type.K_MODIFIER_MUTABLE && peek(2).type == Token.Type.IDENTIFIER && peek(3).type == Token.Type.S_COLON) {
            refuseMut(peek(1).canonicalLocation, "a loop variable is never Mutable: 'while i: Int32 in a..b { }' is this loop, and it holds b")
        }
        val condition = parseParentheticalConditionExpr(Token.Type.K_WHILE)
        return putOrigin(WhileIterationStatement(condition, parseStatementBlock()), origin)
    }

internal fun KiraParser.parseParentheticalConditionExpr(leading: Token.Type) : Expr {
        expectThenAdvance(leading)
        return parseConditionHead()
    }

internal fun KiraParser.parseConditionHead() : Expr {
        return withNoObjectInit(true) { parseExpr() }
    }

internal fun KiraParser.parseInIteration(origin: SourcePosition, leading: Token.Type) : Statement {
        expectThenAdvance(leading)
        val hasParens = leading == Token.Type.K_FOR && at(Token.Type.S_OPEN_PARENTHESIS)
        if (hasParens) expectThenAdvance(Token.Type.S_OPEN_PARENTHESIS)
        val identifier = parseIdentifier()
        expectThenAdvance(Token.Type.S_COLON)
        val declaredType = parseType()
        expectThenAdvance(Token.Type.K_IN)
        // The iterable is a condition head (D36): a `{` after it opens the body.
        val target = withNoObjectInit(!hasParens) { parseExpr() }
        val head = InIterationExpr(identifier, target, emptyList(), declaredType)
        if (hasParens) expectThenAdvance(Token.Type.S_CLOSE_PARENTHESIS)
        val body = parseStatementBlock()
        return putOrigin(InIterationStatement(putOrigin(head, origin), body), origin)
    }

internal fun KiraParser.parseForStatement() : Statement {
        val origin = here()
        val forToken = peek()
        if (!context.lenientFor) {
            // The head runs to the body's `{`: the first brace outside parentheses and brackets.
            var depth = 0
            var k = 1
            while (peek(k).type != Token.Type.S_EOF) {
                val t = peek(k).type
                if (t == Token.Type.S_OPEN_PARENTHESIS || t == Token.Type.S_OPEN_BRACKET) depth++
                else if (t == Token.Type.S_CLOSE_PARENTHESIS || t == Token.Type.S_CLOSE_BRACKET) depth--
                else if (t == Token.Type.S_OPEN_BRACE && depth <= 0) break
                k++
            }
            val open = peek(k)
            val head = if (open.type == Token.Type.S_OPEN_BRACE) {
                context.content.substring(forToken.pointerPosition + forToken.content.length, minOf(open.pointerPosition, context.content.length))
            } else ""
            Diagnostics.panic(
                "parse.for.removed",
                ForFix.message(head),
                location = origin,
                selectorLength = forToken.content.length,
                context = context
            )
        }
        return parseInIteration(origin, Token.Type.K_FOR)
    }

internal fun KiraParser.parseContinueStatement() : Statement {
        val origin = here()
        expectThenAdvance(Token.Type.K_CONTINUE)
        return putOrigin(ContinueStatement(), origin)
    }

internal fun KiraParser.parseBreakStatement() : Statement {
        val origin = here()
        expectThenAdvance(Token.Type.K_BREAK)
        return putOrigin(BreakStatement(), origin)
    }

internal fun KiraParser.parseReturnStatement() : Nothing {
        Diagnostics.panic(
            "parse.removed",
            "'return' is not part of Kira any more: a block's last expression is its value (`if c { a } else { b }`, `c ? a : b`); a loop's answer goes in a Mutable local, then `break`.",
            location = here(),
            selectorLength = 6,
            context = context
        )
    }

internal fun KiraParser.parseFunctionRest(
        origin: SourcePosition,
        name: Expr,
        generics: List<Type>,
        modifier: Map<Modifier, SourcePosition>?,
        marks: List<IntrinsicExpr>?,
    ) : Expr {
        val signatureAt = here()
        val params = parseFunctionDeclParameters()
        val returnType = parseType()
        if (at(Token.Type.S_EQUAL) && name is Identifier && name !is IntrinsicExpr) {
            // `cb: (x: Int32) Void = value`: a variable whose type is the function type.
            refuseMut(modifier, "$MUT_BINDING, here 'name: Mutable<Fx<..>> { value }'")
            expectModifiers(modifier, WrappingContext.VARIABLE)
            val type = functionTypeOf(params, returnType, signatureAt)
            val typeLast = buffer.previous()
            val eq = peek()
            advancePointer()
            val decl = VariableDecl(name, type, parseExpr(), modifier?.keys?.toList() ?: emptyList())
            attachIntrinsics(decl)
            putOrigin(decl, origin)
            refuseOldInit(decl, name, type, typeLast, eq, signatureAt)
            return decl
        }
        refuseMut(modifier, MUT_FUNCTION)
        expectModifiers(modifier, WrappingContext.FUNCTION)
        if (modifier?.containsKey(Modifier.OVERRIDE) == true && typeBodyDepth == 0) {
            Diagnostics.panic(
                "KiraParser::parseFunctionDecl",
                "'override' marks a method of a type; a function outside a type body overrides nothing.",
                location = modifier[Modifier.OVERRIDE],
                selectorLength = "override".length,
                context = context
            )
        }
        if (name is Identifier && name !is IntrinsicExpr) {
            expectConventionalName(name.value, origin, "Function", "camelCase")
        }
        val functionIntrinsics = marks ?: pendingIntrinsicExprs
        pendingIntrinsicExprs = null
        val body = if (at(Token.Type.S_OPEN_BRACE)) parseStatementBlock().let { if (isVoid(returnType)) it else bodyTail(it) } else null
        val decl = FunctionDecl(name, FunctionDefExpr(returnType, params, body), modifier?.keys?.toList() ?: emptyList(), generics)
        markIntrinsics(decl, functionIntrinsics)
        attachIntrinsics(decl)
        return putOrigin(decl, origin)
    }

internal fun KiraParser.parseDeclaration(modifiers: Map<Modifier, SourcePosition>?) : Expr {
        val origin = here()
        val marks = pendingIntrinsicExprs
        val isOperator = at(Token.Type.INTRINSIC_IDENTIFIER)
        val name: Expr = if (isOperator) parseIntrinsicExpr(isFunctionContext = true) else parseIdentifier()
        val generics = mutableListOf<Type>()
        if (at(Token.Type.S_OPEN_ANGLE)) {
            expectThenAdvance(Token.Type.S_OPEN_ANGLE)
            while (!at(Token.Type.S_CLOSE_ANGLE) && !at(Token.Type.S_EOF)) {
                generics.add(parseTypeParameter((name as? Identifier)?.value, declaring = true))
                if (!at(Token.Type.S_CLOSE_ANGLE)) expectThenAdvance(Token.Type.S_COMMA)
            }
            expectThenAdvance(Token.Type.S_CLOSE_ANGLE)
        }
        expectThenAdvance(Token.Type.S_COLON)
        if (at(Token.Type.S_OPEN_PARENTHESIS)) {
            return parseFunctionRest(origin, name, generics, modifiers, marks)
        }
        val ident = name as Identifier
        val typeStart = buffer.createCheckpoint().position
        val written = parseType()
        val typeLast = buffer.previous()
        if (isTypeName(ident.value) && !at(Token.Type.S_EQUAL) && !holdsValueInBraces()) {
            refuseMut(modifiers, MUT_TYPE)
            return parseTypeDecl(origin, ident, generics, written, modifiers, marks)
        }
        // `x: T { .. }` with the brace on the type's line holds a lone value, or the arguments that construct T; a brace that starts a line is refused as before.
        val shortForm = at(Token.Type.S_OPEN_BRACE) && !startsOnNewLine() && !opensMembers()
        if (at(Token.Type.S_COMMA) || (at(Token.Type.S_OPEN_BRACE) && !shortForm)) {
            refuseValueShapedType(ident, written, origin)
        }
        refuseMut(modifiers, MUT_BINDING)
        // `x: Mutable<T>` is a binding that changes: the tree `mut x: T` was.
        val inner = mutableInner(written)
        val first = inner ?: written
        val modifiers = if (inner == null) modifiers else LinkedHashMap(modifiers.orEmpty()).also { it.putIfAbsent(Modifier.MUTABLE, originOf(written)) }
        if (generics.isNotEmpty()) {
            Diagnostics.panic(
                "parse.variable.generic",
                "'${ident.value}' is a variable, and a variable takes no type parameters.",
                location = origin,
                selectorLength = ident.value.length,
                context = context
            )
        }
        expectModifiers(modifiers, WrappingContext.VARIABLE)
        var value: Expr? = null
        var oldEqual: Token? = null
        if (shortForm) {
            // The braces hold the value (`x: Foo { f() }` is `x: Foo = f()`, for `Mutable<U>` a U), or, with a name or several values, the construction's arguments.
            val again = reparseType(typeStart).let { mutableInner(it) ?: it }
            val body = parseObjectInitBody(context.astOrigins[again] ?: origin, again, declaration = true)
            // (A List, Set or Map keeps its one value in the construction: an element or a collection to copy is for the typer to tell. An old
            // collection value, a `with`, or a collection construction as the one value stays the declaration value it was.)
            val only = body.positionalArgs.singleOrNull()
            val lone = only != null && body.namedArgs.isEmpty() && (!namesCollection(again) || keepsLoneValue(only))
            value = if (lone) only else body
            while (at(Token.Type.K_WITH)) value = parseWithExpr(value!!)
        } else if (at(Token.Type.S_EQUAL)) {
            oldEqual = peek()
            advancePointer()
            value = parseExpr()
        }
        val decl = VariableDecl(ident, first, value, modifiers?.keys?.toList() ?: emptyList())
        attachIntrinsics(decl)
        putOrigin(decl, origin)
        if (oldEqual != null) refuseOldInit(decl, ident, first, typeLast, oldEqual, null)
        return decl
    }

internal fun KiraParser.parseImportOrAlias(modifiers: Map<Modifier, SourcePosition>, origin: SourcePosition) : Statement {
        var i = 0
        val segments = mutableListOf(peek().content)
        while (peek(i + 1).type == Token.Type.S_DOT && peek(i + 2).type == Token.Type.IDENTIFIER) {
            segments += peek(i + 2).content
            i += 2
        }
        val generic = peek(i + 1).type == Token.Type.S_OPEN_ANGLE
        if (segments.size == 1 || generic) {
            if (segments.size > 1) {
                Diagnostics.panic(
                    "parse.alias.qualified",
                    "An alias names a type this file sees; import '${segments.joinToString(".")}' first, then alias it.",
                    location = here(),
                    selectorLength = max(1, peek().content.length),
                    context = context
                )
            }
            expectModifiers(modifiers, WrappingContext.TYPE_ALIAS)
            val target = parseType()
            expectThenAdvance(Token.Type.K_AS)
            val aliasLocation = here()
            val aliasType = parseType(declaresGenerics = true)
            expectConventionalTypeName(aliasType, aliasLocation, "Type alias")
            val decl = TypeAliasDecl(modifiers.keys.toList(), aliasType, target)
            attachIntrinsics(decl)
            putOrigin(decl, origin)
            return putOrigin(Statement(decl), origin)
        }
        if (modifiers.isNotEmpty() || pendingIntrinsicExprs != null) {
            Diagnostics.panic(
                "parse.import.modifier",
                "An import takes no modifier: write '${segments.joinToString(".")} as ${peek(i + 2).content}'.",
                location = origin,
                selectorLength = 1,
                context = context
            )
        }
        val pathLocation = here()
        advancePointer(i + 1)
        expectThenAdvance(Token.Type.K_AS)
        val alias = parseIdentifier()
        return putOrigin(UseStatement(putOrigin(StringLiteral(segments.joinToString(".")), pathLocation), alias), origin)
    }

internal fun KiraParser.startsImportOrAlias() : Boolean {
        if (!at(Token.Type.IDENTIFIER)) return false
        var i = 0
        while (peek(i + 1).type == Token.Type.S_DOT && peek(i + 2).type == Token.Type.IDENTIFIER) {
            i += 2
        }
        return when (peek(i + 1).type) {
            Token.Type.K_AS -> true
            Token.Type.S_OPEN_ANGLE -> typeArgumentsEnd(i + 1)?.let { peek(it + 1).type == Token.Type.K_AS } ?: false
            else -> false
        }
    }

/** The containers whose braces take their elements (`List<T> { a, b }`), so a lone value in them is for the typer to place. */
private val COLLECTION_NAMES = setOf("List", "Set", "Map")

/** Whether [t] is a correctly shaped `List`, `Set` or `Map` (the types whose braces take elements), qualified or not. */
private fun namesCollection(t: Type): Boolean {
    val id = t.identifier as? Identifier ?: return false
    if (id is IntrinsicExpr) return false
    val name = id.value.substringAfterLast('.')
    if (name !in COLLECTION_NAMES) return false
    return t.children.size == if (name == "Map") 2 else 1
}

/** A lone value that was the declaration's value before collections took their braces' elements: an old builder, a `with`, or a collection construction. */
private fun keepsLoneValue(e: Expr): Boolean = e is WithExpr || e is BuilderExpr || (e is ObjectInitExpr && namesCollection(e.typeName))

internal fun KiraParser.startsDeclaration() : Boolean {
        val named = at(Token.Type.IDENTIFIER) ||
            (at(Token.Type.INTRINSIC_IDENTIFIER) && OperatorIntrinsics.isOperatorName(peek().content))
        if (!named) return false
        return when (peek(1).type) {
            Token.Type.S_COLON -> true
            Token.Type.S_OPEN_ANGLE -> typeArgumentsEnd(1)?.let { peek(it + 1).type == Token.Type.S_COLON } ?: false
            else -> false
        }
    }

internal fun KiraParser.startsOldLambda() : Boolean {
        if (peek(1).type != Token.Type.S_OPEN_PARENTHESIS) return false
        return when (peek(2).type) {
            Token.Type.S_CLOSE_PARENTHESIS -> peek(3).type == Token.Type.IDENTIFIER
            Token.Type.IDENTIFIER -> peek(3).type == Token.Type.S_COLON
            Token.Type.K_MODIFIER_MUTABLE -> true
            else -> false
        }
    }

internal fun KiraParser.parseStatementBlock() : List<Statement> {
        expectThenAdvance(Token.Type.S_OPEN_BRACE)
        val statements = mutableListOf<Statement>()
        functionDepth++
        try {
            withNoObjectInit(false) {
                while (!at(Token.Type.S_CLOSE_BRACE) && !at(Token.Type.S_EOF)) {
                    statements.add(parseStatement(null))
                }
            }
        } finally {
            functionDepth--
        }
        expectThenAdvance(Token.Type.S_CLOSE_BRACE)
        return statements
    }

internal fun KiraParser.parseDeclarationStatement() : Statement {
        val baseLocation = here()
        val modifiers = parseModifiers()
        refuseRemovedForm()
        expectMarkedDeclarationFollows()
        if (atTopLevel() && startsImportOrAlias()) {
            val node = parseImportOrAlias(modifiers, baseLocation)
            expectOptionalThenAdvance(Token.Type.S_SEMICOLON)
            return node
        }
        var expr = if (startsDeclaration()) parseDeclaration(modifiers) else parsePrimaryExpr(modifiers)
        expr = attachIntrinsics(expr)
        expectOptionalThenAdvance(Token.Type.S_SEMICOLON)
        return putOrigin(Statement(expr), baseLocation)
    }

internal fun KiraParser.parseExpressionStatement() : Statement {
        val baseLocation = here()
        val expr = parseExpr()
        expectOptionalThenAdvance(Token.Type.S_SEMICOLON)
        return putOrigin(Statement(expr), baseLocation)
    }

internal fun KiraParser.parseStatementHere(modifier: Map<Modifier, SourcePosition>?) : Statement {
        if (modifier != null && modifier.isNotEmpty()) {
            return parseDeclarationStatement()
        }
        refuseRemovedForm()
        // If keywords were lexed as simple identifiers (e.g., 'try' or 'throw'), handle them here too
        if (peek().type == Token.Type.IDENTIFIER) {
            val txt = peek().content
            if (txt == "throw") {
                return parseThrowStatement()
            }
            if (txt == "try") {
                return parseTryStatement()
            }
        }

        return when (peek().type) {
            // parse keywords stuffs first if possible (like keyword first statements)
            Token.Type.K_RETURN -> parseReturnStatement()
            Token.Type.K_IF -> parseIfSelectionStatement()
            Token.Type.K_WHILE -> parseWhileIterationStatement()
            Token.Type.K_FOR -> parseForStatement()
            Token.Type.K_THROW -> parseThrowStatement()
            Token.Type.K_TRY -> parseTryStatement()
            Token.Type.K_BREAK -> parseBreakStatement()
            Token.Type.K_CONTINUE -> parseContinueStatement()
            // A declaration intrinsic with no keyword modifier before it (`@_extern f: () T`), or an
            // operator's name (`@_op_add_: (o: T) T`). Callable intrinsics (@_trace_) are expressions.
            Token.Type.INTRINSIC_IDENTIFIER -> {
                val raw = peek().content.removePrefix("@")
                if (IntrinsicRegistry.isDeclMarker(raw) || startsDeclaration()) {
                    parseDeclarationStatement()
                } else {
                    parseExpressionStatement()
                }
            }
            in Token.Type.modifiers -> parseDeclarationStatement()
            Token.Type.IDENTIFIER -> {
                if (!atTopLevel()) refuseNestedImport()
                if ((atTopLevel() && startsImportOrAlias()) || startsDeclaration()) {
                    parseDeclarationStatement()
                } else {
                    parseExpressionStatement()
                }
            }

            else -> parseExpressionStatement()
        }
    }

internal fun KiraParser.parseStatement(modifier: Map<Modifier, SourcePosition>?) : Statement {
        // A statement in a block inside a `?:`'s first arm (a lambda's body) declares again.
        val ternary = ternaryThen
        ternaryThen = 0
        try {
            return statementAt(peek().canonicalLocation.column) { parseStatementHere(modifier) }
        } finally {
            ternaryThen = ternary
        }
    }
