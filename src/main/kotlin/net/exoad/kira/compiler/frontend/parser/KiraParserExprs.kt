package net.exoad.kira.compiler.frontend.parser


import net.exoad.kira.compiler.analysis.types.Builtins
import net.exoad.kira.compiler.analysis.diagnostics.Diagnostics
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

internal fun KiraParser.parsePrimaryWithIndexing() : Expr {
        val base = parsePrimaryOrUnaryExpr()
        return parsePostfix(base)
    }

internal fun KiraParser.parseAssignmentExpr() : AssignmentExpr {
        val origin = here()
        val identifier = parseIdentifier()
        expectThenAdvance(Token.Type.S_EQUAL)
        // Full precedence-climbing parse, matching declaration initializers and
        // compound assignment. The old flat parseBinaryExpr() had no precedence
        // and treated '.' as a binary operator, so `n = n + p.get()` built
        // MemberAccess(BinaryExpr(n, p), get), i.e. `(n + p).get()`.
        val value = parseExpr()
//        if (identifier !is Identifier) {
//            Diagnostics.panic(
//                "KiraParser::parseAssignmentExpr",
//                "Assignment expressions can only use identifiers for l-value.",
//                context = context,
//                location = context.astOrigins[identifier] ?: origin,
//            )
//        }
        return putOrigin(AssignmentExpr(identifier, value), origin)
    }

internal fun KiraParser.parseCompoundAssignmentExpr() : CompoundAssignmentExpr {
        val origin = here()
        val left = parseIdentifier() // todo: allow for more than just identifiers for now
        val opTokens: Array<Token.Type> = tryCompoundAssignmentOperators() ?: arrayOf(peek().type)
        val op = CompoundAssignmentExpr.findBinaryOp(opTokens)
        repeat(opTokens.size) { advancePointer() }
        val right = parseExpr()
        return putOrigin(CompoundAssignmentExpr(left, op!!, right), origin)
    }

internal fun KiraParser.parseIdentifierExpr(modifier: Map<Modifier, SourcePosition>?) : Expr {
        // Compound assignment: >>= / >>>= are multi-token (angle brackets are
        // shared with generics), the rest are single OP_ASSIGN_* tokens. All of
        // them must route here; parseExpr would otherwise read `a += b` as a
        // plain BinaryExpr and silently drop the assignment.
        if (tryCompoundAssignmentOperators(1) != null ||
            peek(1).type in compoundAssignmentTokenTypes
        ) {
            return parseCompoundAssignmentExpr()
        }
        return when (peek(1).type) {
            Token.Type.S_EQUAL -> parseAssignmentExpr()
            // In a `?:`'s first arm, `a :` ends the arm (`c ? a : b`).
            Token.Type.S_COLON -> if (ternaryThen > 0) parseIdentifier() else parseDeclaration(modifier)
            else -> parseIdentifier()
        }
    }

internal fun KiraParser.parseFunctionCallParameter() : Pair<List<FunctionCallNamedParameterExpr>, List<FunctionCallPositionalParameterExpr>> {
        val named = mutableListOf<FunctionCallNamedParameterExpr>()
        val positional = mutableListOf<FunctionCallPositionalParameterExpr>()
        var positionalIndex = 0
        var seenNamed = false
        expectThenAdvance(Token.Type.S_OPEN_PARENTHESIS)
        withNoObjectInit(false) {
            while (!at(Token.Type.S_CLOSE_PARENTHESIS) && !at(Token.Type.S_EOF)) {
                if (positional.isNotEmpty() || named.isNotEmpty()) {
                    expectThenAdvance(Token.Type.S_COMMA)
                }
                val startToken = peek()
                // The old call-site `mut` (design D4), `f(x, mut y)` or `f(out = mut y)`, is refused.
                if (at(Token.Type.K_MODIFIER_MUTABLE)) {
                    refuseMut(here(), MUT_ARG)
                }
                if (at(Token.Type.IDENTIFIER) && peek(1).type == Token.Type.S_EQUAL) {
                    seenNamed = true
                    val origin = here()
                    val identifier = parseIdentifier()
                    expectThenAdvance(Token.Type.S_EQUAL)
                    if (at(Token.Type.K_MODIFIER_MUTABLE)) {
                        refuseMut(here(), MUT_ARG)
                    }
                    val expr = parseExpr()
                    if (expr is CompoundAssignmentExpr || expr is AssignmentExpr || expr is PlaceAssignmentExpr) {
                        Diagnostics.panic(
                            "KiraParser::parseFunctionCallParameter",
                            "Cannot use assignment expressions in function call parameters",
                            context = context,
                            location = startToken.canonicalLocation,
                            selectorLength = startToken.content.length
                        )
                    }
                    named.add(putOrigin(FunctionCallNamedParameterExpr(identifier, expr), origin))
                } else {
                    if (seenNamed) {
                        Diagnostics.panic(
                            "KiraParser::parseFunctionCallParameter",
                            "Positional arguments must come before named arguments",
                            context = context,
                            location = startToken.canonicalLocation,
                            selectorLength = startToken.content.length
                        )
                    }
                    val origin = here()
                    // Full expression, matching the named-argument branch above.
                    // parsePrimaryWithIndexing() stops at the first operator, which
                    // made `abs(a - 1)` a parse error while `abs(x = a - 1)` worked.
                    val expr = parseExpr()
                    if (expr is CompoundAssignmentExpr || expr is AssignmentExpr || expr is PlaceAssignmentExpr) {
                        Diagnostics.panic(
                            "KiraParser::parseFunctionCallParameter",
                            "Cannot use assignment expressions in function call parameters",
                            context = context,
                            location = startToken.canonicalLocation,
                            selectorLength = startToken.content.length
                        )
                    }
                    positional.add(putOrigin(FunctionCallPositionalParameterExpr(positionalIndex++, expr), origin))
                }
            }
        }
        expectThenAdvance(Token.Type.S_CLOSE_PARENTHESIS)
        return named to positional
    }

internal fun KiraParser.parseIntrinsicExpr(isFunctionContext: Boolean = false) : Expr {
        val startLoc = peek().canonicalLocation
        val identifier = peek().content
        // intrinsic identifiers are lexed as INTRINSIC_IDENTIFIER by the lexer
        expectThenAdvance(Token.Type.INTRINSIC_IDENTIFIER)
        val findVal = IntrinsicRegistry.find(identifier)
        return when (findVal != null) {
            true -> putOrigin(
                IntrinsicExpr(
                    findVal,
                    startLoc.toLocationFromContext(context),
                    null
                ), startLoc
            )

            else -> Diagnostics.panic(
                "KiraParser::parseIntrinsicExpr",
                "An intrinsic named '@$identifier' does not exist.",
                location = startLoc,
                selectorLength = identifier.length,
                context = context
            )
        }
    }

internal fun KiraParser.parseFunctionCallExpr() : FunctionCallExpr {
        val origin = here()
        var identifier by Delegates.notNull<Expr>()
        if (at(Token.Type.INTRINSIC_IDENTIFIER)) {
            identifier = parseIntrinsicExpr()
        } else {
            identifier = parseIdentifier()
        }
        val parameters = parseFunctionCallParameter()
        return putOrigin(FunctionCallExpr(identifier, parameters.second, parameters.first), location = origin)
    }

internal fun KiraParser.parseWithExpr(receiver: Expr) : Expr {
        val origin = context.astOrigins[receiver] ?: here()
        if (noObjectInit) {
            Diagnostics.panic(
                "parse.with.condition",
                "A `with` cannot stand in a condition or a loop header: bind it to a local first.",
                location = here(),
                selectorLength = 4,
                context = context
            )
        }
        advancePointer()
        if (!at(Token.Type.S_OPEN_BRACE)) {
            expectThenAdvance(Token.Type.S_OPEN_BRACE)
        }
        val braceLine = peek().canonicalLocation.lineNumber
        if (peek(1).canonicalLocation.lineNumber == braceLine) {
            oneLineWith(1)
        }
        advancePointer()
        val statements = mutableListOf<Statement>()
        functionDepth++
        try {
            withNoObjectInit(false) {
                while (!at(Token.Type.S_CLOSE_BRACE) && !at(Token.Type.S_EOF)) {
                    val s = parseStatement(null)
                    if (s.javaClass == Statement::class.java) refuseTestInBuild(s.expr, "A `with` block", "assign a member with 'x = value'")
                    statements.add(s)
                }
            }
        } finally {
            functionDepth--
        }
        if (at(Token.Type.S_CLOSE_BRACE) && !startsOnNewLine()) {
            oneLineWith(0)
        }
        expectThenAdvance(Token.Type.S_CLOSE_BRACE)
        return putOrigin(WithExpr(receiver, statements), origin)
    }

internal fun KiraParser.parseUnaryExpr() : Expr {
        val origin = here()
        val operatorToken = peek()
        expectAnyOfThenAdvance(UnaryOp.entries.map { it.tokenType }.toTypedArray())
        val parenthesized = at(Token.Type.S_OPEN_PARENTHESIS)
        // `as` shares this precedence but binds looser: -x as T is (-x) as T.
        val operand = parseExpr(UnaryOp.NEG.precedence + 1)
        val op = UnaryOp.byTokenTypeMaybe(operatorToken.type) {
            Diagnostics.panic(
                "UnaryOperator::byTokenTypeMaybe",
                "$operatorToken is not an unary operator!",
                context = context,
                location = operatorToken.canonicalLocation,
                selectorLength = operatorToken.content.length
            )
        }!!
        // `..` binds looser than a sign too: -5..5 is (-5)..5, never the negation of a range.
        if (operand is RangeExpr && !parenthesized) {
            return putOrigin(RangeExpr(putOrigin(UnaryExpr(op, operand.begin), origin), operand.end, operand.exclusive), origin)
        }
        return putOrigin(UnaryExpr(op, operand), origin)
    }

internal fun KiraParser.parseLambdaExpr() : Expr {
        val origin = here()
        val params = parseFunctionDeclParameters()
        val returnType = parseType()
        val body = parseStatementBlock().let { if (isVoid(returnType)) it else bodyTail(it) }
        return putOrigin(LambdaExpr(putOrigin(FunctionDefExpr(returnType, params, body), origin)), origin)
    }

internal fun KiraParser.parseTryValue() : Expr {
        val origin = here()
        val e = (parseTryStatement().expr as TryExpr)
        if (e.exceptionName == null) {
            Diagnostics.panic(
                "parse.try.value",
                "A `try` used as a value needs its `on e: Str { ... }`: the value when the block throws.",
                location = origin,
                selectorLength = 3,
                context = context
            )
        }
        return tryValueOf(e)
    }

internal fun KiraParser.parseIfExpr(nested: Boolean = false) : Expr {
        val origin = here()
        expectThenAdvance(Token.Type.K_IF)
        val condition = parseConditionHead()
        val thenBranch = valueTail(parseStatementBlock())
        if (!at(Token.Type.K_ELSE)) {
            Diagnostics.panic(
                "KiraParser::parseIfExpr",
                "An if-expression needs an 'else' branch: it must have a value for both outcomes.\n\n" +
                    "Help: write 'if c { a } else { b }', or use an if statement when no value is needed.",
                location = here(),
                selectorLength = max(1, peek().content.length),
                context = context
            )
        }
        advancePointer()
        val elseBranch = if (at(Token.Type.K_IF)) {
            val nestedOrigin = here()
            listOf(putOrigin(Statement(parseIfExpr(nested = true)), nestedOrigin))
        } else {
            valueTail(parseStatementBlock())
        }
        val e = putOrigin(IfExpr(condition, thenBranch, elseBranch), origin)
        if (!nested && ternaryShaped(e)) refuseTernaryShapedIf(e)
        return e
    }

internal fun KiraParser.parsePrimaryExpr(modifier: Map<Modifier, SourcePosition>?) : Expr {
        return when (peek().type) {
            // lowkey this hard coded switch statement seems like the best approach, but i get that
            // itch that it will be like redundancy and edge case hell
            Token.Type.L_FLOAT -> parseFloatLiteral()
            Token.Type.L_INTEGER -> parseIntegerLiteral()
            Token.Type.L_STRING -> parseStringLiteral()
            Token.Type.L_STRING_HEAD -> parseInterpolatedStringLiteral()
            Token.Type.L_CHAR -> parseCharLiteral()
            Token.Type.S_OPEN_BRACKET -> parseArrayLiteral()
            Token.Type.S_OPEN_BRACE -> Diagnostics.panic(
                "parse.brace.type",
                "A value of a type is written with the type: `Obj { }`, never `{ }` alone.",
                location = here(),
                selectorLength = 1,
                context = context
            )
            Token.Type.INTRINSIC_IDENTIFIER -> {
                // intrinsic tokens are lexed as a single token by the lexer
                val startLoc = peek().canonicalLocation
                val identifier = peek().content
                Builder.byIntrinsic(identifier)?.let { return parseBuilder(it) }
                advancePointer()
                // if followed by '(' parse call-like parameters for intrinsics
                var parameters: List<Expr>? = null
                if (at(Token.Type.S_OPEN_PARENTHESIS)) {
                    parameters = mutableListOf()
                    expectThenAdvance(Token.Type.S_OPEN_PARENTHESIS)
                    while (!at(Token.Type.S_CLOSE_PARENTHESIS) && !at(Token.Type.S_EOF)) {
                        if (parameters.isNotEmpty()) {
                            expectThenAdvance(Token.Type.S_COMMA)
                        }
                        // A full expression (design 2.5). Measured before:
                        // `@_trace_(LIMIT == 10)` failed with "Expected ','",
                        // because parsePrimaryWithIndexing stops at the operator.
                        parameters.add(withNoObjectInit(false) { parseExpr() })
                    }
                    expectThenAdvance(Token.Type.S_CLOSE_PARENTHESIS)
                }
                val findVal = IntrinsicRegistry.find(identifier)
                return when (findVal != null) {
                    true -> putOrigin(
                        IntrinsicExpr(
                            findVal,
                            startLoc.toLocationFromContext(context),
                            parameters
                        ), startLoc
                    )

                    else -> Diagnostics.panic(
                        "KiraParser::parsePrimaryExpr",
                        "An intrinsic named '@$identifier' does not exist.",
                        location = startLoc,
                        selectorLength = identifier.length,
                        context = context
                    )
                }
            }

            Token.Type.K_WITH -> Diagnostics.panic(
                "parse.with.receiver",
                "A `with` follows the value it builds: `value with {\n    field = ...\n}`.",
                location = here(),
                selectorLength = 4,
                context = context
            )
            Token.Type.K_IF -> parseIfExpr()
            Token.Type.K_TRY -> parseTryValue()
            Token.Type.K_THIS -> {
                // A fresh node per use: the typed model keys nodes by identity.
                val origin = here()
                advancePointer()
                putOrigin(ThisExpr(), origin)
            }

            Token.Type.IDENTIFIER -> {
                refuseRemovedForm()
                if (startsQualifiedConstruction()) {
                    return parseObjectInit()
                }
                when (peek(1).type) {
                    // A '(' that opens a line where the statement starts begins the next statement, never a call of this name.
                    Token.Type.S_OPEN_PARENTHESIS -> if (endsStatementAt(1)) parseIdentifierExpr(modifier) else {
                        if (modifier?.isNotEmpty() ?: false) {
                            Diagnostics.panic(
                                "KiraParser::parseFunctionCallExpr",
                                "Modifiers are not expected on function calls.",
                                location = here(),
                                selectorLength = 1,
                                context = context
                            )
                        }
                        parseFunctionCallExpr()
                    }

                    Token.Type.S_OPEN_BRACE -> {
                        // Type initialization: only treat as object init if the
                        // identifier looks like a type (PascalCase, no `_`) and
                        // we are not in a bare condition head (rule D36).
                        val ident = peek().content
                        return if (looksLikeTypeName(ident) && !noObjectInit) {
                            parseObjectInit()
                        } else {
                            parseIdentifierExpr(modifier)
                        }
                    }

                    Token.Type.S_OPEN_ANGLE -> {
                        val ident = peek().content
                        if (looksLikeTypeName(ident) && !noObjectInit) {
                            var depth = 0
                            var i = 1
                            var foundBrace = false
                            while (i < 100) { // reasonable lookahead limit
                                val t = peek(i).type
                                if (t == Token.Type.S_OPEN_ANGLE) depth++
                                else if (t == Token.Type.S_CLOSE_ANGLE) {
                                    depth--
                                    if (depth == 0) {
                                        if (peek(i + 1).type == Token.Type.S_OPEN_BRACE) {
                                            foundBrace = true
                                        }
                                        break
                                    }
                                } else if (t == Token.Type.S_EOF) break
                                i++
                            }

                            return if (foundBrace) {
                                parseObjectInit()
                            } else {
                                parseIdentifierExpr(modifier)
                            }
                        } else {
                            parseIdentifierExpr(modifier)
                        }
                    }

                    else -> parseIdentifierExpr(modifier)
                }
            }

            Token.Type.OP_SUB, Token.Type.OP_ADD, Token.Type.S_BANG, Token.Type.S_TILDE -> parseUnaryExpr()
            Token.Type.S_OPEN_PARENTHESIS -> {
                if (startsLambda()) {
                    return parseLambdaExpr()
                }
                advancePointer()
                val expr = withNoObjectInit(false) { parseExpr() }
                expectThenAdvance(Token.Type.S_CLOSE_PARENTHESIS)
                context.astParenthesized.add(expr)
                expr
            }

            // Loops stay statements (stage 3): their answer goes through a local.
            Token.Type.K_WHILE, Token.Type.K_FOR -> Diagnostics.panic(
                "parse.loop.value",
                "A loop is a statement, not a value: put its answer in a Mutable local before the loop, assign it inside, then `break`.",
                location = here(),
                selectorLength = peek().content.length,
                context = context
            )

            else ->
                Diagnostics.panic(
                    "KiraParser::parsePrimaryExpr",
                    "${EnglishUtils.prependIndefiniteArticle(peek().type.diagnosticsName())} is not allowed here.",
                    location = peek().canonicalLocation,
                    selectorLength = peek().content.length,
                    context = context
                )
        }
    }

internal fun KiraParser.parsePrimaryOrUnaryExpr() : Expr {
        return when {
            UnaryOp.byTokenTypeMaybe(peek().type) != null -> parseUnaryExpr()
            else -> parsePrimaryExpr(null)
        }
    }

internal fun KiraParser.parsePostfix(baseExpr: Expr) : Expr {
        var expr = baseExpr
        while (true) {
            if (endsStatementHere()) break
            when {
                at(Token.Type.S_OPEN_BRACKET) -> {
                    // array index
                    expectThenAdvance(Token.Type.S_OPEN_BRACKET)
                    val idx = withNoObjectInit(false) { parseExpr() }
                    expectThenAdvance(Token.Type.S_CLOSE_BRACKET)
                    expr = putOrigin(
                        ArrayIndexExpr(expr, idx),
                        here()
                    )
                }

                at(Token.Type.S_DOT) -> {
                    advancePointer()
                    // `a.@_op_get_(i)` / `a.@op_add(b)` (1.3.2, [M5]): an operator intrinsic
                    // (member or free) is a member name here, so it parses as a
                    // MemberAccessExpr; the S_OPEN_PARENTHESIS branch below then wraps it as
                    // a call, the same as `p.dist()`. Any other intrinsic after '.' falls
                    // through to parseIdentifier's ordinary "expected an identifier" error.
                    val member: Expr = if (at(Token.Type.INTRINSIC_IDENTIFIER) && OperatorIntrinsics.isOperatorName(peek().content)) {
                        parseIntrinsicExpr()
                    } else {
                        parseIdentifier()
                    }
                    expr = putOrigin(MemberAccessExpr(expr, member), here())
                }

                // Explicit generic call: name<T, U>(...), not a comparison.
                // Disambiguate by requiring '(' immediately after the matching '>'.
                at(Token.Type.S_OPEN_ANGLE) && looksLikeGenericCall() -> {
                    val typeArgs = parseTypeArgumentList()
                    val params = parseFunctionCallParameter()
                    expr = putOrigin(
                        FunctionCallExpr(expr, params.second, params.first, typeArgs),
                        here()
                    )
                }

                // A call's '(' is on the line of what it calls: one that starts a line starts a lambda.
                at(Token.Type.S_OPEN_PARENTHESIS) && !(startsOnNewLine() && startsLambda()) -> {
                    // function call on arbitrary expression (e.g., p.dist())
                    val params = parseFunctionCallParameter()
                    expr = putOrigin(FunctionCallExpr(expr, params.second, params.first), here())
                }

                at(Token.Type.K_WITH) -> expr = parseWithExpr(expr)

                else -> break
            }
        }
        return expr
    }

internal fun KiraParser.tryParsePlaceAssignment(left: Expr, origin: SourcePosition) : Expr? {
        if (left !is MemberAccessExpr && left !is ArrayIndexExpr) {
            return null
        }
        if (at(Token.Type.S_EQUAL)) {
            advancePointer()
            val value = parseExpr()
            return putOrigin(PlaceAssignmentExpr(left, null, value), origin)
        }
        val opTokens = tryCompoundAssignmentOperators()
            ?: if (peek().type in compoundAssignmentTokenTypes) arrayOf(peek().type) else return null
        val op = CompoundAssignmentExpr.findBinaryOp(opTokens) ?: return null
        repeat(opTokens.size) { advancePointer() }
        val value = parseExpr()
        return putOrigin(PlaceAssignmentExpr(left, op, value), origin)
    }

internal fun KiraParser.conditionGoesOn() : Boolean {
        var depth = 0
        var i = 0
        while (true) {
            when (peek(i).type) {
                Token.Type.S_OPEN_BRACE -> depth++
                Token.Type.S_CLOSE_BRACE -> if (--depth == 0) return peek(i + 1).type in conditionTokens
                Token.Type.S_EOF -> return false
                else -> {}
            }
            i++
        }
    }

internal fun KiraParser.parseTestBlock() : List<Expr>? {
        if (!at(Token.Type.S_OPEN_BRACE) || (noObjectInit && !conditionGoesOn())) return null
        val open = here()
        advancePointer()
        val checks = mutableListOf<Expr>()
        withNoObjectInit(false) {
            while (!at(Token.Type.S_CLOSE_BRACE) && !at(Token.Type.S_EOF)) {
                if (checks.isNotEmpty()) {
                    expectThenAdvance(Token.Type.S_COMMA)
                }
                val checkAt = here()
                if (at(Token.Type.IDENTIFIER) && peek(1).type == Token.Type.S_EQUAL) refuseAssignInTest(peek(1).canonicalLocation, peek().content)
                val check = parseExpr()
                if (check is AssignmentExpr || check is CompoundAssignmentExpr || check is PlaceAssignmentExpr) refuseAssignInTest(checkAt, null)
                checks.add(putOrigin(check, checkAt))
            }
        }
        expectThenAdvance(Token.Type.S_CLOSE_BRACE)
        if (checks.isEmpty()) {
            Diagnostics.panic(
                "parse.test.empty",
                "A test block holds at least one check, 'x == T { field == value }'; 'x == T' alone tests the identity.",
                location = open,
                selectorLength = 1,
                context = context
            )
        }
        return checks
    }

internal fun KiraParser.parseTernary(condition: Expr) : Expr {
        advancePointer()
        val yesAt = here()
        ternaryThen++
        val yes = try {
            parseExpr(ternaryLevel + 1)
        } finally {
            ternaryThen--
        }
        if (at(Token.Type.S_QUESTION_MARK)) {
            Diagnostics.panic(
                "parse.ternary.nested",
                "A `?:` inside the first arm of another is written in parentheses: a ? (b ? c : d) : e.",
                location = here(),
                selectorLength = 1,
                context = context
            )
        }
        if (!at(Token.Type.S_COLON)) {
            Diagnostics.panic(
                "parse.ternary.colon",
                "A `?` takes two arms: `cond ? a : b`; ${EnglishUtils.prependIndefiniteArticle(peek().type.diagnosticsName())} follows the first.",
                location = here(),
                selectorLength = max(1, peek().content.length),
                context = context
            )
        }
        advancePointer()
        val noAt = here()
        val no = parseExpr(ternaryLevel)
        for ((arm, at) in listOf(yes to yesAt, no to noAt)) {
            if (arm is AssignmentExpr || arm is CompoundAssignmentExpr || arm is PlaceAssignmentExpr) {
                Diagnostics.panic(
                    "parse.ternary.arm",
                    "An arm of `?:` is a value, not an assignment; write an if statement to assign in one branch.",
                    location = at,
                    selectorLength = 1,
                    context = context
                )
            }
        }
        return TernaryExpr(condition, putOrigin(Statement(yes), yesAt), putOrigin(Statement(no), noAt))
    }

internal fun KiraParser.parseExpr(minPrecedence: Int = 0) : Expr {
        val origin = here()
        var left: Expr = parsePrimaryOrUnaryExpr()
        left = parsePostfix(left)
        if (minPrecedence == 0) {
            val place = tryParsePlaceAssignment(left, origin)
            if (place != null) {
                return place
            }
        }
        while (true) {
            val binOpTokens = tryBinaryOps() ?: arrayOf(peek().type).also { refuseIs() }
            val binaryOpType = BinaryOp.byTokenTypeMaybe(binOpTokens)
            if (binaryOpType == null || binaryOpType.precedence < minPrecedence) {
                break
            }
            if (endsStatementHere()) {
                break
            }
            val opAt = here()
            repeat(binOpTokens.size) {
                advancePointer() // consume the operators
            }
            // the following binary operators require special parsing of the right hand side so they are put before the others
            if ((binaryOpType == BinaryOp.EQUALS || binaryOpType == BinaryOp.NOT_EQUAL) && startsIdentity()) {
                val identity = parseIdentity()
                left = putOrigin(TypeCheckExpr(left, identity, binaryOpType == BinaryOp.NOT_EQUAL, parseTestBlock()), origin)
                continue
            }
            if (binaryOpType == BinaryOp.TYPE_CAST) {
                left = castOf(left, origin, opAt)
                continue
            }
            val nextMinPrecedence = binaryOpType.precedence + 1
            val rightOrigin = here()
            var right = parseExpr(nextMinPrecedence)
            // `..` binds looser than `as`: 0..n as Int64 is 0..(n as Int64).
            while ((binaryOpType == BinaryOp.RANGE || binaryOpType == BinaryOp.RANGE_OPEN) && at(Token.Type.K_AS)) {
                val asAt = here()
                advancePointer()
                right = castOf(right, rightOrigin, asAt)
            }
            left = when (binaryOpType) {
                BinaryOp.CONJUNCTIVE_DOT -> MemberAccessExpr(left, right)
                BinaryOp.RANGE -> RangeExpr(left, right)
                BinaryOp.RANGE_OPEN -> RangeExpr(left, right, exclusive = true)
                else -> BinaryExpr(left, right, binaryOpType)
            }
        }
        if (minPrecedence <= ternaryLevel && at(Token.Type.S_QUESTION_MARK)) {
            left = parseTernary(putOrigin(left, origin))
        }
        return putOrigin(left, origin)
    }

internal fun KiraParser.tryBinaryOps(peekOffset: Int = 0) : Array<Token.Type>? {
        return tryInOrder(
            arrayOf(
                arrayOf(Token.Type.S_CLOSE_ANGLE, Token.Type.S_CLOSE_ANGLE, Token.Type.S_CLOSE_ANGLE),
                arrayOf(Token.Type.S_CLOSE_ANGLE, Token.Type.S_CLOSE_ANGLE),
                arrayOf(Token.Type.S_CLOSE_ANGLE, Token.Type.S_EQUAL)
            ),
            peekOffset
        )
    }
