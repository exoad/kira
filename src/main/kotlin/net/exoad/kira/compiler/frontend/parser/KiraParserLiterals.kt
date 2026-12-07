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

internal fun KiraParser.parseFloatLiteral() : FloatLiteral {
        var value by Delegates.notNull<Double>()
        val origin = here()
        try {
            value = peek().content.toDouble()
        } catch (e: Exception) {
            Diagnostics.panic(
                "KiraParser::parseIntegerLiteral",
                "Unable to read '${peek().content}' as an integer literal",
                cause = e,
                location = peek().canonicalLocation,
                selectorLength = peek().content.length,
                context = context
            )
        }
        expectThenAdvance(Token.Type.L_FLOAT)
        return putOrigin(FloatLiteral(value), origin)
    }

internal fun KiraParser.parseIntegerLiteral() : IntegerLiteral {
        var value by Delegates.notNull<Long>()
        val origin = here()
        try {
            value = peek().content.toLong()
        } catch (e: Exception) {
            Diagnostics.panic(
                "KiraParser::parseIntegerLiteral",
                "Unable to read '${peek().content}' as an integer literal",
                cause = e,
                location = origin,
                selectorLength = peek().content.length,
                context = context
            )
        }
        expectThenAdvance(Token.Type.L_INTEGER)
        return putOrigin(IntegerLiteral(value), origin)
    }

internal fun KiraParser.parseBuilder(kind: Builder) : BuilderExpr {
        val origin = here()
        advancePointer()
        val typeArgs = if (at(Token.Type.S_OPEN_ANGLE)) parseTypeArgumentList() else emptyList()
        if (!at(Token.Type.S_OPEN_PARENTHESIS)) {
            Diagnostics.panic(
                "parse.builder.call",
                "@${kind.intrinsic} takes its elements in parentheses: @${kind.intrinsic}(a, b), or @${kind.intrinsic}<T>() for none.",
                location = here(),
                selectorLength = max(1, peek().content.length),
                context = context
            )
        }
        advancePointer()
        val elements = mutableListOf<Expr>()
        withNoObjectInit(false) {
            while (!at(Token.Type.S_CLOSE_PARENTHESIS) && !at(Token.Type.S_EOF)) {
                elements.add(parseExpr())
                if (!at(Token.Type.S_CLOSE_PARENTHESIS)) {
                    expectThenAdvance(Token.Type.S_COMMA)
                }
            }
        }
        expectThenAdvance(Token.Type.S_CLOSE_PARENTHESIS)
        return putOrigin(BuilderExpr(kind, typeArgs, elements), origin)
    }

internal fun KiraParser.parseArrayLiteral() : Nothing {
        Diagnostics.panic(
            "parse.removed",
            "`[...]` literals are not part of Kira any more: write @listOf(a, b) for a List, @arrOf(a, b) for an Arr, " +
                "@setOf(a, b) for a Set or @mapOf(k1, v1, k2, v2) for a Map.",
            location = here(),
            selectorLength = 1,
            context = context
        )
    }

internal fun KiraParser.decodeStringEscapes(token: Token) : String {
        val raw = token.content
        if (!raw.contains('\\')) {
            return raw
        }
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c != '\\') {
                sb.append(c)
                i++
                continue
            }
            val next = raw.getOrNull(i + 1)
            if (next == 'u') {
                // `\uXXXX`: four hex digits of a code point of the Basic Multilingual Plane, never half a
                // surrogate pair, nor U+0000, which would end a C++ Str's text.
                val hex = raw.substring(i + 2, minOf(i + 6, raw.length))
                val code = hex.takeIf { it.length == 4 && it.all { h -> h in '0'..'9' || h.lowercaseChar() in 'a'..'f' } }?.toInt(16)
                if (code == null || code == 0 || code in 0xD800..0xDFFF) {
                    Diagnostics.panic(
                        "KiraParser::parseStringLiteral",
                        "The escape '\\u' in a string literal takes four hex digits of a code point other than 0000 and D800..DFFF, as in \\u00e9.",
                        location = token.canonicalLocation,
                        selectorLength = raw.length + 2,
                        context = context
                    )
                }
                sb.append(code.toChar())
                i += 6
                continue
            }
            val decoded = when (next) {
                'n' -> '\n'
                't' -> '\t'
                'r' -> '\r'
                '\\' -> '\\'
                '"' -> '"'
                '$' -> '$'
                else -> Diagnostics.panic(
                    "KiraParser::parseStringLiteral",
                    "Unknown escape sequence '\\${next ?: ""}' in string literal. " +
                        "Kira knows \\n, \\t, \\r, \\\\, \\\", \\$ and \\uXXXX.",
                    location = token.canonicalLocation,
                    selectorLength = raw.length + 2,
                    context = context
                )
            }
            sb.append(decoded)
            i += 2
        }
        return sb.toString()
    }

internal fun KiraParser.parseCharLiteral() : CharLiteral {
        val token = peek()
        val origin = here()
        expectThenAdvance(Token.Type.L_CHAR)
        val raw = token.content
        val value = if (raw.startsWith("\\")) {
            when (raw.getOrNull(1)) {
                'n' -> '\n'.code
                't' -> '\t'.code
                'r' -> '\r'.code
                '\\' -> '\\'.code
                '\'' -> '\''.code
                '0' -> 0
                else -> Diagnostics.panic(
                    "KiraParser::parseCharLiteral",
                    "Unknown escape sequence '$raw' in a Char literal. Kira knows \\n, \\t, \\r, \\\\, \\' and \\0.",
                    location = token.canonicalLocation,
                    selectorLength = raw.length + 2,
                    context = context
                )
            }
        } else {
            raw.single().code
        }
        if (value > 255) {
            Diagnostics.panic(
                "KiraParser::parseCharLiteral",
                "A Char is one byte (0..255); '$raw' is code point $value.",
                location = token.canonicalLocation,
                selectorLength = raw.length + 2,
                context = context
            )
        }
        return putOrigin(CharLiteral(value), origin)
    }

internal fun KiraParser.parseInterpolatedStringLiteral() : InterpolatedStringLiteral {
        val origin = here()
        val parts = mutableListOf<InterpolationPart>()
        fun addText(token: Token) {
            val text = decodeStringEscapes(token)
            if (text.isNotEmpty()) {
                parts.add(InterpolationPart.Text(text))
            }
        }
        val head = peek()
        expectThenAdvance(Token.Type.L_STRING_HEAD)
        addText(head)
        while (true) {
            parts.add(InterpolationPart.Hole(withNoObjectInit(false) { parseExpr() }))
            val piece = peek()
            when (piece.type) {
                Token.Type.L_STRING_PART -> {
                    advancePointer()
                    addText(piece)
                }

                Token.Type.L_STRING_TAIL -> {
                    advancePointer()
                    addText(piece)
                    break
                }

                else -> Diagnostics.panic(
                    "KiraParser::parseInterpolatedStringLiteral",
                    "Expected the string to continue after the '\${' hole, but got " +
                        "${EnglishUtils.prependIndefiniteArticle(piece.type.diagnosticsName())}.\n\n" +
                        "Help: a hole holds one expression; close it with '}'.",
                    location = piece.canonicalLocation,
                    selectorLength = max(1, piece.content.length),
                    context = context
                )
            }
        }
        return putOrigin(InterpolatedStringLiteral(parts), origin)
    }

internal fun KiraParser.parseStringLiteral() : StringLiteral {
        val token = peek()
        val origin = here()
        expectThenAdvance(Token.Type.L_STRING)
        return putOrigin(StringLiteral(decodeStringEscapes(token)), origin)
    }
