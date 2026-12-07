package net.exoad.kira.compiler.frontend.lexer

import net.exoad.kira.compiler.diagnostics.Diagnostics
import net.exoad.kira.core.Keywords
import net.exoad.kira.core.Symbols
import net.exoad.kira.core.isHexChar
import net.exoad.kira.source.SourceContext
import net.exoad.kira.source.SourcePosition
import kotlin.properties.Delegates

/**
 * The lexers turns the input string received from [net.exoad.kira.compiler.frontend.preprocessor.KiraPreprocessor] into [Token]s
 * and assigns them based on the symbol.
 *
 * It passes this list of symbols onto the [net.exoad.kira.compiler.frontend.parser.KiraParser]
 */
class KiraLexer(
    private val context: SourceContext,
    /** The fixer's scan reads a `;` as a token; a program's own lexing refuses it. */
    private val allowSemicolons: Boolean = false,
) {
    private val buffer = CharacterBuffer(context.content)

    // it is ill-advised to modify any of these on their owns
    private var pointer = 0
    private var lineNumber = 1
    private var column = 1

    /**
     * Advances [pointer] to the next character in [context] and updates [lineNumber] and [column]
     */
    fun advancePointer() {
        when (peek()) {
            Symbols.NEWLINE.rep -> {
                lineNumber++
                column = 1
            }

            else -> column++
        }
        pointer++
        buffer.advance()
    }

    fun skipWhitespace() {
        while (peek() != Symbols.NULL.rep && peek().isWhitespace()) {
            advancePointer()
        }
    }

    /**
     * Grabs the [k]th token away from [pointer] as a relative offset.
     */
    fun peek(k: Int = 0): Char {
        return buffer.peek(k)
    }

    /**
     * The digits of a `0x` / `0b` literal, whose prefix [start] already
     * consumed. The token carries the value in decimal so the parser reads
     * every integer literal the same way. The full 64-bit range is accepted:
     * `0xFFFFFFFFFFFFFFFF` is the bit pattern of -1, as in C.
     */
    private fun lexRadixIntegerLiteral(radix: Int, radixName: String, start: Int, startLoc: SourcePosition): Token {
        val digitsStart = pointer
        while (peek().isRadixDigit(radix)) {
            advancePointer()
        }
        val text = context.content.substring(start, pointer)
        val digits = context.content.substring(digitsStart, pointer)
        if (digits.isEmpty()) {
            Diagnostics.panic(
                "KiraLexer::lexRadixIntegerLiteral",
                "'$text' needs at least one $radixName digit after the prefix.",
                location = startLoc,
                selectorLength = text.length,
                context = context
            )
        }
        val value = try {
            digits.toULong(radix).toLong()
        } catch (_: NumberFormatException) {
            Diagnostics.panic(
                "KiraLexer::lexRadixIntegerLiteral",
                "'$text' does not fit in 64 bits.",
                location = startLoc,
                selectorLength = text.length,
                context = context
            )
        }
        return Token.Raw(Token.Type.L_INTEGER, value.toString(), start, startLoc)
    }

    private fun Char.isRadixDigit(radix: Int): Boolean {
        return when (radix) {
            16 -> isHexChar()
            2 -> this == '0' || this == '1'
            else -> isDigit()
        }
    }

    /**
     * Maximal Munch approach to reading floating point and integer types by preferring
     * reading floating point first. Forms: `42`, `0xFF` / `0XFF`, `0b101` / `0B101`,
     * `1.5`, and floats with an exponent (`1e-3`, `2.5E6`). No digit separators,
     * no suffixes: the spec defines none.
     */
    fun lexNumberLiteral(): Token {
        val start = pointer
        val startLoc = SourcePosition(lineNumber, column)
        if (peek() == '0' && (peek(1) == 'x' || peek(1) == 'X')) {
            advancePointer()
            advancePointer()
            return lexRadixIntegerLiteral(16, "hex", start, startLoc)
        }
        if (peek() == '0' && (peek(1) == 'b' || peek(1) == 'B')) {
            advancePointer()
            advancePointer()
            return lexRadixIntegerLiteral(2, "binary", start, startLoc)
        }
        var isFloat = false
        while (peek().isDigit()) {
            advancePointer()
        }
        if (peek() == Symbols.PERIOD.rep) {
            val afterDot = peek(1)
            if (afterDot.isDigit()) {
                isFloat = true
                advancePointer()
                while (peek().isDigit()) {
                    advancePointer()
                }
            }
        }
        // Exponent: e/E, optional sign, at least one digit. Anything else
        // after the `e` is not part of the number.
        if (peek() == 'e' || peek() == 'E') {
            val signLength = if (peek(1) == '+' || peek(1) == '-') 1 else 0
            if (peek(1 + signLength).isDigit()) {
                isFloat = true
                repeat(1 + signLength) { advancePointer() }
                while (peek().isDigit()) {
                    advancePointer()
                }
            }
        }
        val content = context.content.substring(start, pointer)
        return when {
            isFloat -> Token.Raw(Token.Type.L_FLOAT, content, start, startLoc)
            else -> Token.Raw(Token.Type.L_INTEGER, content, start, startLoc)
        }
    }

    fun lexStringLiteral(): Token {
        val start = pointer
        val startLoc = SourcePosition(lineNumber, column)
        advancePointer() // skip opening "
        return lexStringBody(start, startLoc, first = true)
    }

    /**
     * The brace depth inside each open `${ }` hole, innermost last. Empty
     * outside of any interpolated string. A `{` inside a hole deepens it; the
     * `}` that brings the depth back to 0 closes the hole and resumes the
     * string's text in [lexStringBody].
     */
    private val holeDepths: ArrayDeque<Int> = ArrayDeque()

    /**
     * The text of a string from [pointer] (just past `"` or `}`) up to the
     * closing `"` or the next `${`. A string with no hole is one L_STRING as
     * before; with holes it lexes as HEAD expr (PART expr)* TAIL, the holes'
     * tokens coming from ordinary [nextToken] calls in between.
     *
     * Escape sequences are passed "as is" to the parser, which decodes them.
     * A backslash owns the character after it, so `\"` does not terminate the
     * string and `\$` never opens a hole.
     */
    private fun lexStringBody(start: Int, startLoc: SourcePosition, first: Boolean): Token {
        val contentStart = pointer
        while (peek() != Symbols.NULL.rep && peek() != Symbols.DOUBLE_QUOTE.rep && peek() != '\n') {
            if (peek() == '\\' && peek(1) != Symbols.NULL.rep && peek(1) != '\n') {
                advancePointer()
                advancePointer()
                continue
            }
            if (peek() == '$' && peek(1) == Symbols.OPEN_BRACE.rep) {
                val content = context.content.substring(contentStart, pointer)
                advancePointer() // $
                advancePointer() // {
                holeDepths.addLast(0)
                return Token.Raw(
                    if (first) Token.Type.L_STRING_HEAD else Token.Type.L_STRING_PART,
                    content,
                    start,
                    startLoc
                )
            }
            advancePointer()
        }
        if (peek() != Symbols.DOUBLE_QUOTE.rep) {
            Diagnostics.panic(
                "KiraLexer::lexStringLiteral",
                buildString {
                    append("Unterminated string at ")
                    append(pointer)
                    append(". Insert '")
                    append(Symbols.DOUBLE_QUOTE.rep)
                    append("' to terminate it")
                },
                location = startLoc,
                context = context
            )
        }
        val content = context.content.substring(contentStart, pointer)
        advancePointer()
        return Token.Raw(
            if (first) Token.Type.L_STRING else Token.Type.L_STRING_TAIL,
            content,
            start,
            startLoc
        )
    }

    /**
     * `'c'` (design D3). The token carries the raw text between the quotes,
     * one character or one escape (`\n \t \r \\ \' \0`); the parser decodes
     * it and checks the byte range.
     */
    fun lexCharLiteral(): Token {
        val start = pointer
        val startLoc = SourcePosition(lineNumber, column)
        advancePointer() // opening '
        val contentStart = pointer
        if (peek() == '\\' && peek(1) != Symbols.NULL.rep && peek(1) != '\n') {
            advancePointer()
            advancePointer()
        } else if (peek() != Symbols.NULL.rep && peek() != '\n' && peek() != '\'') {
            advancePointer()
        }
        if (pointer == contentStart || peek() != '\'') {
            val shown = context.content.substring(start, pointer)
            Diagnostics.panic(
                "KiraLexer::lexCharLiteral",
                "A Char literal holds exactly one character between single quotes, like 'a' or '\\n'; '$shown' does not.",
                location = startLoc,
                selectorLength = maxOf(1, pointer - start),
                context = context
            )
        }
        val content = context.content.substring(contentStart, pointer)
        advancePointer() // closing '
        return Token.Raw(Token.Type.L_CHAR, content, start, startLoc)
    }

    /**
     * The spec's constant shape, `^[A-Z][A-Z0-9_]*$`: the only ordinary
     * identifiers that may contain an underscore. Everything else is
     * camelCase / PascalCase, and intrinsics (`@snake_case`) are lexed
     * separately.
     */
    private val upperSnakeCase = Regex("[A-Z][A-Z0-9_]*")

    fun lexIdentifier(): Token {
        val start = pointer
        val startLoc = SourcePosition(lineNumber, column)
        while (peek() != Symbols.NULL.rep && (peek().isLetterOrDigit() || peek() == Symbols.UNDERSCORE.rep)) {
            advancePointer()
        }
        val text = context.content.substring(start, pointer)
        if (text.contains(Symbols.UNDERSCORE.rep) && !upperSnakeCase.matches(text) && !onImportLine(start)) {
            Diagnostics.panic(
                "KiraLexer::lexIdentifier",
                "Underscores are not allowed in '$text'. Only UPPER_SNAKE_CASE constants (MAX_SIZE) and " +
                    "@intrinsics may contain underscores; use camelCase or PascalCase for other identifiers.",
                location = startLoc,
                selectorLength = text.length,
                context = context
            )
        }
        return Token.Raw(Token.Type.IDENTIFIER, text, start, startLoc)
    }

    /** `a.b_c.d as name`: a module path names files, and a file's name may be snake_case. */
    private val importLine = Regex("""\s*[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+(\s+as\s+)[A-Za-z][A-Za-z0-9_]*\s*;?\s*""")

    /** How many `{` are open outside string holes: a top-level import line is at 0. */
    private var braceDepth = 0

    /** Whether the identifier at [at] is in the path of a top-level import, before its `as`. */
    private fun onImportLine(at: Int): Boolean {
        if (braceDepth != 0) return false
        val from = context.content.lastIndexOf('\n', at - 1) + 1
        val to = context.content.indexOf('\n', at).let { if (it < 0) context.content.length else it }
        val m = importLine.matchEntire(context.content.substring(from, to).trimEnd('\r')) ?: return false
        return at - from < m.groups[2]!!.range.first
    }

    private val pendingClosingAngleBrackets: ArrayDeque<Token> = ArrayDeque()

    fun nextToken(): Token {
        if (pendingClosingAngleBrackets.isNotEmpty()) {
            return pendingClosingAngleBrackets.removeFirst()
        }
        while (peek() != Symbols.NULL.rep) {
            skipWhitespace()
            if (peek() == Symbols.NULL.rep) {
                break
            }
            val char = peek()
            return when {
                char.isLetter() -> lexWord()
                char.isDigit() -> lexNumberLiteral()
                char == Symbols.DOUBLE_QUOTE.rep -> lexStringLiteral()
                char == '\'' -> lexCharLiteral()
                else -> lexSymbol()
            }
        }
        expectNoOpenHole()
        return eof()
    }

    /** An identifier, or the keyword it spells. */
    private fun lexWord(): Token {
        val identifier = lexIdentifier()
        val keyword = Keywords.reserved[identifier.content] ?: return identifier
        return Token.Raw(keyword, identifier.content, identifier.pointerPosition, identifier.canonicalLocation)
    }

    private fun eof(): Token =
        Token.Symbol(Token.Type.S_EOF, Symbols.NULL, pointer, SourcePosition(lineNumber, column))

    /**
     * The character [offset] past the current pointer. A symbol that needs lookahead
     * at EOF keeps the bounds panic this lexer has always raised, so a malformed
     * trailing operator still fails here rather than in the parser.
     */
    private fun charAfter(offset: Int): Char {
        val index = pointer + offset
        return if (index < context.content.length) {
            context.content[index]
        } else {
            Diagnostics.panic(
                "KiraLexer::nextToken::localPeek",
                "Read pointer went out of content bounds ${context.content.length}",
                context = context
            )
        }
    }

    /**
     * One punctuation token, the current character consumed. A two- or three-character
     * operator is one [Token.LinkedSymbols]; `@`, `{` and `}` carry the side effects they
     * had when this was one long `when` in [nextToken].
     */
    private fun lexSymbol(): Token {
        val start = pointer
        val startLoc = SourcePosition(lineNumber, column)
        val char = peek()
        advancePointer()

        fun single(type: Token.Type, symbol: Symbols): Token =
            Token.Symbol(type, symbol, start, startLoc)

        fun linked(type: Token.Type, vararg symbols: Symbols): Token {
            repeat(symbols.size - 1) { advancePointer() }
            return Token.LinkedSymbols(type, arrayOf(*symbols), start, startLoc)
        }

        return when (char) {
            Symbols.OPEN_ANGLE.rep -> when (charAfter(0)) {
                Symbols.EQUALS.rep -> linked(Token.Type.OP_CMP_LEQ, Symbols.OPEN_ANGLE, Symbols.EQUALS)
                Symbols.OPEN_ANGLE.rep -> when (charAfter(1)) {
                    Symbols.EQUALS.rep ->
                        linked(Token.Type.OP_ASSIGN_BIT_SHL, Symbols.OPEN_ANGLE, Symbols.OPEN_ANGLE, Symbols.EQUALS)
                    else -> linked(Token.Type.OP_BIT_SHL, Symbols.OPEN_ANGLE, Symbols.OPEN_ANGLE)
                }
                else -> single(Token.Type.S_OPEN_ANGLE, Symbols.OPEN_ANGLE)
            }

            Symbols.CLOSE_ANGLE.rep -> single(Token.Type.S_CLOSE_ANGLE, Symbols.CLOSE_ANGLE)
            Symbols.HASH_MARK.rep -> single(Token.Type.OP_HASH_MARK, Symbols.HASH_MARK)

            Symbols.COLON.rep -> when (charAfter(0)) {
                Symbols.COLON.rep -> linked(Token.Type.OP_SCOPE, Symbols.COLON, Symbols.COLON)
                else -> single(Token.Type.S_COLON, Symbols.COLON)
            }

            Symbols.QUESTION_MARK.rep -> single(Token.Type.S_QUESTION_MARK, Symbols.QUESTION_MARK)
            Symbols.UNDERSCORE.rep -> single(Token.Type.S_UNDERSCORE, Symbols.UNDERSCORE)

            Symbols.EXCLAMATION.rep -> when (charAfter(0)) {
                Symbols.EQUALS.rep -> linked(Token.Type.OP_CMP_NEQ, Symbols.EXCLAMATION, Symbols.EQUALS)
                else -> single(Token.Type.S_BANG, Symbols.EXCLAMATION)
            }

            Symbols.PLUS.rep -> when (charAfter(0)) {
                Symbols.EQUALS.rep -> linked(Token.Type.OP_ASSIGN_ADD, Symbols.PLUS, Symbols.EQUALS)
                else -> single(Token.Type.OP_ADD, Symbols.PLUS)
            }

            Symbols.HYPHEN.rep -> when (charAfter(0)) {
                Symbols.EQUALS.rep -> linked(Token.Type.OP_ASSIGN_SUB, Symbols.HYPHEN, Symbols.EQUALS)
                else -> single(Token.Type.OP_SUB, Symbols.HYPHEN)
            }

            Symbols.ASTERISK.rep -> when (charAfter(0)) {
                Symbols.EQUALS.rep -> linked(Token.Type.OP_ASSIGN_MUL, Symbols.ASTERISK, Symbols.EQUALS)
                else -> single(Token.Type.OP_MUL, Symbols.ASTERISK)
            }

            Symbols.SLASH.rep -> when (charAfter(0)) {
                Symbols.EQUALS.rep -> linked(Token.Type.OP_ASSIGN_DIV, Symbols.SLASH, Symbols.EQUALS)
                else -> single(Token.Type.OP_DIV, Symbols.SLASH)
            }

            Symbols.PERCENT.rep -> when (charAfter(0)) {
                Symbols.EQUALS.rep -> linked(Token.Type.OP_ASSIGN_MOD, Symbols.PERCENT, Symbols.EQUALS)
                else -> single(Token.Type.OP_MOD, Symbols.PERCENT)
            }

            Symbols.OPEN_BRACE.rep -> {
                if (holeDepths.isNotEmpty()) {
                    holeDepths[holeDepths.lastIndex] = holeDepths.last() + 1
                }
                braceDepth++
                single(Token.Type.S_OPEN_BRACE, Symbols.OPEN_BRACE)
            }

            Symbols.PERIOD.rep -> when (charAfter(0)) {
                Symbols.PERIOD.rep -> if (charAfter(1) == Symbols.OPEN_ANGLE.rep) {
                    linked(Token.Type.OP_RANGE_OPEN, Symbols.PERIOD, Symbols.PERIOD, Symbols.OPEN_ANGLE)
                } else {
                    linked(Token.Type.OP_RANGE, Symbols.PERIOD, Symbols.PERIOD)
                }
                else -> single(Token.Type.S_DOT, Symbols.PERIOD)
            }

            Symbols.COMMA.rep -> single(Token.Type.S_COMMA, Symbols.COMMA)

            Symbols.CARET.rep -> when (charAfter(0)) {
                Symbols.EQUALS.rep -> linked(Token.Type.OP_ASSIGN_BIT_XOR, Symbols.CARET, Symbols.EQUALS)
                else -> single(Token.Type.OP_BIT_XOR, Symbols.CARET)
            }

            Symbols.PIPE.rep -> when (charAfter(0)) {
                Symbols.PIPE.rep -> linked(Token.Type.OP_CMP_OR, Symbols.PIPE, Symbols.PIPE)
                Symbols.EQUALS.rep -> linked(Token.Type.OP_ASSIGN_BIT_OR, Symbols.PIPE, Symbols.EQUALS)
                else -> single(Token.Type.S_PIPE, Symbols.PIPE)
            }

            Symbols.AMPERSAND.rep -> when (charAfter(0)) {
                Symbols.AMPERSAND.rep -> linked(Token.Type.OP_CMP_AND, Symbols.AMPERSAND, Symbols.AMPERSAND)
                Symbols.EQUALS.rep -> linked(Token.Type.OP_ASSIGN_BIT_AND, Symbols.AMPERSAND, Symbols.EQUALS)
                else -> single(Token.Type.S_AND, Symbols.AMPERSAND)
            }

            Symbols.CLOSE_BRACE.rep -> {
                if (holeDepths.isNotEmpty()) {
                    val depth = holeDepths.last()
                    if (depth == 0) {
                        holeDepths.removeLast()
                        return lexStringBody(pointer, SourcePosition(lineNumber, column), first = false)
                    }
                    holeDepths[holeDepths.lastIndex] = depth - 1
                }
                braceDepth--
                single(Token.Type.S_CLOSE_BRACE, Symbols.CLOSE_BRACE)
            }

            Symbols.OPEN_BRACKET.rep -> single(Token.Type.S_OPEN_BRACKET, Symbols.OPEN_BRACKET)
            Symbols.CLOSE_BRACKET.rep -> single(Token.Type.S_CLOSE_BRACKET, Symbols.CLOSE_BRACKET)
            Symbols.TILDE.rep -> single(Token.Type.S_TILDE, Symbols.TILDE)
            Symbols.OPEN_PARENTHESIS.rep -> single(Token.Type.S_OPEN_PARENTHESIS, Symbols.OPEN_PARENTHESIS)
            Symbols.CLOSE_PARENTHESIS.rep -> single(Token.Type.S_CLOSE_PARENTHESIS, Symbols.CLOSE_PARENTHESIS)

            Symbols.NEWLINE.rep -> single(Token.Type.S_SEMICOLON, Symbols.NEWLINE)
            Symbols.STATEMENT_DELIMITER.rep -> if (allowSemicolons) {
                single(Token.Type.S_SEMICOLON, Symbols.STATEMENT_DELIMITER)
            } else {
                Diagnostics.panic(
                    "parse.removed",
                    "';' is not part of Kira any more: a statement ends at its newline. Remove it.",
                    location = startLoc,
                    selectorLength = 1,
                    context = context
                )
            }

            Symbols.EQUALS.rep -> when (charAfter(0)) {
                Symbols.EQUALS.rep -> linked(Token.Type.OP_CMP_EQL, Symbols.EQUALS, Symbols.EQUALS)
                else -> single(Token.Type.S_EQUAL, Symbols.EQUALS)
            }

            Symbols.AT.rep -> lexAtIntrinsic(startLoc)

            else -> Diagnostics.panic(
                "KiraLexer::nextToken",
                "Symbol '$char' is not known at Line $lineNumber, Column $column",
                location = startLoc,
                context = context
            )
        }
    }

    /** `@name`: an intrinsic's name. The token points at the name, not the `@`. */
    private fun lexAtIntrinsic(startLoc: SourcePosition): Token {
        if (!charAfter(0).isLetter() && charAfter(0) != Symbols.UNDERSCORE.rep) {
            Diagnostics.panic(
                "KiraLexer::nextToken",
                "Expected identifier after '@' for intrinsic marking.",
                location = startLoc,
                context = context
            )
        }
        val identStart = pointer
        val identStartLoc = SourcePosition(lineNumber, column)
        while (peek().isLetterOrDigit() || peek() == Symbols.UNDERSCORE.rep) {
            advancePointer()
        }
        val content = context.content.substring(identStart, pointer)
        return Token.Raw(Token.Type.INTRINSIC_IDENTIFIER, content, identStart, identStartLoc)
    }

    /** The input ended inside a `${ }` hole: the string was never closed. */
    private fun expectNoOpenHole() {
        if (holeDepths.isEmpty()) {
            return
        }
        Diagnostics.panic(
            "KiraLexer::lexStringLiteral",
            "Unterminated '\${' in a string literal: insert '}' to close the hole and '\"' to close the string.",
            location = SourcePosition(lineNumber, column),
            context = context
        )
    }

    fun tokenize(): List<Token> {
        val res = mutableListOf<Token>()
        var token by Delegates.notNull<Token>()
        do {
            token = nextToken()
            res.add(token)
        } while (token.type != Token.Type.S_EOF)
        return res
    }
}