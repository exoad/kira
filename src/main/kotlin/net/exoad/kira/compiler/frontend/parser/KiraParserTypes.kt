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

/** The root every type has; as a parent it names none. */
internal const val ANY_ROOT = "Any"

/** Marks the one type that names itself as its parent. */
internal const val ROOT_MARK = "_root"

/** The parent that makes a type a value type, a struct: immutable, never Mutable. */
internal const val STRUCT_ROOT = "Struct"

/** The one wrapper (stage 4): `x: Mutable<T>` a binding that changes, `T: Mutable<P>` a type whose values do. */
internal const val MUTABLE_AXIOM = "Mutable"

internal const val MUT_BINDING = "a binding that changes is 'name: Mutable<T>'"
internal const val MUT_FUNCTION = "any function of a Mutable type may change it: declare the type 'Name: Mutable<Parent>'"
internal const val MUT_PARAM = "a parameter is never Mutable, and a Mutable type's value is shared, so its changes reach the caller"
internal const val MUT_ARG = "pass the value itself: a Mutable type's value is shared with the callee"
internal const val MUT_TYPE = "a type whose values change is 'Name: Mutable<Parent>'"
internal const val MUT_TYPE_ARG = "a type argument is never Mutable, and a Mutable type's value is shared wherever it is held"

/** [holdsTypes]: types nested in it, which count as what it adds. */
internal class TypeBody(
    val members: List<FirstClassDecl>,
    val initially: List<Statement>?,
    val holdsTypes: Boolean = false,
)


internal fun KiraParser.parseType(declaresGenerics: Boolean = false) : Type {
        if (!declaresGenerics && at(Token.Type.S_OPEN_PARENTHESIS)) {
            return parseFunctionType()
        }
        val baseLocation = here()
        var baseIdentifier = parseIdentifier()
        if (!declaresGenerics && startsQualifiedType(baseIdentifier)) {
            // `shapes.Impl`: a type of the module the alias `shapes` imports.
            advancePointer()
            val nameAt = here()
            val name = parseIdentifier()
            baseIdentifier = putOrigin(QualifiedIdentifier(baseIdentifier, name.value), nameAt)
        }
        if (!at(Token.Type.S_OPEN_ANGLE)) {
            return putOrigin(Type(baseIdentifier), baseLocation)
        }
        refuseTupleAboveMax(baseIdentifier.value, baseLocation)
        expectThenAdvance(Token.Type.S_OPEN_ANGLE)
        val children = mutableListOf<Type>()
        while (!at(Token.Type.S_CLOSE_ANGLE) && !at(Token.Type.S_EOF)) {
            val param = parseTypeParameter(baseIdentifier.value, declaring = declaresGenerics)
            children.add(param)
            if (!at(Token.Type.S_CLOSE_ANGLE)) {
                expectThenAdvance(Token.Type.S_COMMA)
            }
        }
        expectThenAdvance(Token.Type.S_CLOSE_ANGLE)
        return putOrigin(Type(baseIdentifier, null, children), baseLocation)

    }

internal fun KiraParser.parseTypeParameter(enclosing: String? = null, declaring: Boolean = false) : Type {
        val baseLocation = here()
        // An integer literal in a type-argument list is a const argument
        // (design D6): `Arr<UInt8, 32>`. A constant name stays a Type.
        if (!declaring && at(Token.Type.L_INTEGER)) {
            return putOrigin(ConstTypeArg(parseIntegerLiteral()), baseLocation)
        }
        if (!declaring && at(Token.Type.S_OPEN_PARENTHESIS)) {
            return parseFunctionType()
        }
        // `mut T` in a type argument list is refused: an Fx parameter's (inside Tuple*<...>) or any other.
        if (!declaring && at(Token.Type.K_MODIFIER_MUTABLE)) {
            refuseMut(baseLocation, if (enclosing != null && Builtins.tupleArity(enclosing) != null) MUT_PARAM else MUT_TYPE_ARG)
        }
        var bound: Type? = null
        fun acquireTypeBound() {
            if (at(Token.Type.S_COLON)) {
                advancePointer()
                bound = parseType()
            }
        }

        var baseIdentifier = parseIdentifier()
        if (!declaring && startsQualifiedType(baseIdentifier)) {
            advancePointer()
            val nameAt = here()
            baseIdentifier = putOrigin(QualifiedIdentifier(baseIdentifier, parseIdentifier().value), nameAt)
        }
        // In a named type's argument list a constant name (`Arr<UInt8,
        // USER_CMD_BYTES>`, design D6) is an UPPER_SNAKE value, not a type
        // parameter; it stays a Type and the typer resolves it. A declared
        // parameter (a declaration's generics) keeps the PascalCase rule.
        if (declaring || enclosing == null || !upperSnakeCase.matches(baseIdentifier.value)) {
            expectConventionalName(baseIdentifier.value, baseLocation, "Type parameter", "PascalCase")
        }
        val children = mutableListOf<Type>()
        if (at(Token.Type.S_OPEN_ANGLE)) {
            expectThenAdvance(Token.Type.S_OPEN_ANGLE)
            while (!at(Token.Type.S_CLOSE_ANGLE) && !at(Token.Type.S_EOF)) {
                val param = parseTypeParameter(baseIdentifier.value, declaring)
                children.add(param)
                if (!at(Token.Type.S_CLOSE_ANGLE)) {
                    expectThenAdvance(Token.Type.S_COMMA)
                }
            }
            expectThenAdvance(Token.Type.S_CLOSE_ANGLE)
        } else {
            acquireTypeBound()
        }

        return putOrigin(Type(baseIdentifier, bound, children), baseLocation)
    }

internal fun KiraParser.parseTypeArgumentList() : List<Type> {
        expectThenAdvance(Token.Type.S_OPEN_ANGLE)
        val args = mutableListOf<Type>()
        while (!at(Token.Type.S_CLOSE_ANGLE) && !at(Token.Type.S_EOF)) {
            args.add(parseType())
            if (!at(Token.Type.S_CLOSE_ANGLE)) {
                expectThenAdvance(Token.Type.S_COMMA)
            }
        }
        expectThenAdvance(Token.Type.S_CLOSE_ANGLE)
        return args
    }

internal fun KiraParser.typeArgumentsEnd(start: Int) : Int? {
        if (peek(start).type != Token.Type.S_OPEN_ANGLE) {
            return null
        }
        var depth = 0
        var i = start
        while (true) {
            when (peek(i).type) {
                Token.Type.S_OPEN_ANGLE -> depth++
                Token.Type.S_CLOSE_ANGLE -> if (--depth == 0) return i
                in typeArgumentTokens -> {}
                else -> return null
            }
            i++
        }
    }

internal fun KiraParser.parseTypeBody() : TypeBody {
        expectThenAdvance(Token.Type.S_OPEN_BRACE)
        val members = mutableListOf<FirstClassDecl>()
        var initially: List<Statement>? = null
        var holdsTypes = false
        typeBodyDepth++
        val savedFunctionDepth = functionDepth
        functionDepth = 0
        try {
            while (!at(Token.Type.S_CLOSE_BRACE) && !at(Token.Type.S_EOF)) {
                if (at(Token.Type.K_INITIALLY)) {
                    val keyword = peek()
                    advancePointer()
                    if (initially != null) {
                        Diagnostics.panic(
                            "KiraParser::parseTypeBody",
                            "A type may have only one 'initially' block.",
                            location = keyword.canonicalLocation,
                            selectorLength = keyword.content.length,
                            context = context
                        )
                    }
                    initially = parseStatementBlock()
                    expectOptionalThenAdvance(Token.Type.S_SEMICOLON)
                    continue
                }
                refuseRemovedForm()
                val memberAt = peek().canonicalLocation.column
                val memberModifiers = parseModifiers()
                expectModifiers(memberModifiers, WrappingContext.CLASS_MEMBER)
                refuseRemovedForm()
                if (memberModifiers.isEmpty()) {
                    refuseNestedImport()
                }
                if (!startsDeclaration()) {
                    Diagnostics.panic(
                        "KiraParser::parseTypeBody",
                        "A type body holds fields and functions: 'name: Type', 'name: Type { value }' or 'name: (a: T) R { }'.",
                        location = peek().canonicalLocation,
                        selectorLength = max(1, peek().content.length),
                        context = context
                    )
                }
                val memberOrigin = here()
                val member = statementAt(memberAt) { parseDeclaration(memberModifiers) }
                expectOptionalThenAdvance(Token.Type.S_SEMICOLON)
                if (member is ClassDecl || member is StructDecl) {
                    // A nested type: a top-level declaration of its own, before the type that holds it.
                    hoisted += putOrigin(Statement(member), memberOrigin)
                    holdsTypes = true
                    continue
                }
                members.add(member as FirstClassDecl)
            }
        } finally {
            typeBodyDepth--
            functionDepth = savedFunctionDepth
        }
        expectThenAdvance(Token.Type.S_CLOSE_BRACE)
        return TypeBody(members, initially, holdsTypes)
    }

internal fun KiraParser.parseTypeDecl(
        origin: SourcePosition,
        name: Identifier,
        generics: List<Type>,
        first: Type,
        modifier: Map<Modifier, SourcePosition>?,
        marks: List<IntrinsicExpr>?,
    ) : Expr {
        val nested = typeBodyDepth > 0 && functionDepth == 0
        if (!atTopLevel() && !nested) {
            Diagnostics.panic(
                "parse.type.nested",
                "'${name.value}' is a type, and a type is declared at the top level of a file or in a type's body.",
                location = origin,
                selectorLength = name.value.length,
                context = context
            )
        }
        expectModifiers(modifier, WrappingContext.CLASS)
        expectConventionalName(name.value, origin, "Type", "PascalCase")
        if (name.value == MUTABLE_AXIOM) {
            Diagnostics.panic(
                "parse.mutable.axiom",
                "'Mutable' is the language's own wrapper and names no other type.",
                location = origin,
                selectorLength = name.value.length,
                context = context
            )
        }
        // A nested type's own name is its enclosing type's and its: Outer_Inner (pass 2 has renamed it already).
        val renamed = name.value in nestedTypeNames
        val own = if (nested && !renamed) "${openTypes.last()}${Symbols.UNDERSCORE.rep}${name.value}" else name.value
        if (nested && !renamed) foundNested.getOrPut(openTypes.last()) { linkedMapOf() }[name.value] = own
        val nameType = putOrigin(Type(name, null, generics), origin)
        val written = mutableListOf(first)
        while (at(Token.Type.S_COMMA)) {
            advancePointer()
            written.add(parseType())
        }
        // `Name: Mutable<P>`: a type whose values change, held by reference; P is its parent.
        val wrapped = written.filter { mutableInner(it) != null }
        if (wrapped.size > 1) {
            Diagnostics.panic(
                "parse.mutable.shape",
                "'${name.value}' says Mutable twice: one parent is 'Mutable<P>', and the type is Mutable.",
                location = originOf(wrapped[1]),
                selectorLength = MUTABLE_AXIOM.length,
                context = context
            )
        }
        val parents = written.map { mutableInner(it) ?: it }.toMutableList()
        if (wrapped.isNotEmpty() && parents.any { isRoot(it, STRUCT_ROOT) }) {
            Diagnostics.panic(
                "parse.mutable.struct",
                "'${name.value}' is a value type (Struct) and Mutable: a Mutable type is held by reference, so drop 'Struct' ('${name.value}: Mutable<Any>').",
                location = origin,
                selectorLength = name.value.length,
                context = context
            )
        }
        val typeIntrinsics = marks ?: pendingIntrinsicExprs
        pendingIntrinsicExprs = null
        openTypes.addLast(own)
        val body = try {
            if (at(Token.Type.S_OPEN_BRACE)) parseTypeBody() else TypeBody(emptyList(), null)
        } finally {
            openTypes.removeLast()
        }
        val isStruct = parents.any { isRoot(it, STRUCT_ROOT) }
        val namesItself = parents.any { isRoot(it, name.value) }
        val rooted = typeIntrinsics.orEmpty().any { it.intrinsicKey.name == ROOT_MARK }
        if (namesItself && !rooted) {
            Diagnostics.panic(
                "parse.type.self-parent",
                "'${name.value}' names itself as its parent. Only the root does, and it says so with @_root.",
                location = origin,
                selectorLength = name.value.length,
                context = context
            )
        }
        if (rooted && !(namesItself && name.value == ANY_ROOT)) {
            Diagnostics.panic(
                "parse.type.root",
                "@_root marks the root, which names itself as its parent; '${name.value}' names no parent of its own.",
                location = origin,
                selectorLength = name.value.length,
                context = context
            )
        }
        val named = parents.filterNot { isRoot(it, ANY_ROOT) || isRoot(it, STRUCT_ROOT) }
        if (named.isEmpty() && body.members.isEmpty() && body.initially == null && !body.holdsTypes && typeIntrinsics.isNullOrEmpty()) {
            // A type adds at least one member, so a dropped `=` never declares one; the host's is marked.
            Diagnostics.panic(
                "parse.type.empty",
                "'${name.value}' adds no member, and a type adds at least one (a field, a function or 'initially'), " +
                    "so a dropped '=' never declares one; a type the host supplies says so with @_opaque or @_extern.",
                location = origin,
                selectorLength = name.value.length,
                context = context
            )
        }
        val mods = (modifier?.keys?.toList() ?: emptyList()).let { if (wrapped.isNotEmpty() && Modifier.MUTABLE !in it) it + Modifier.MUTABLE else it }
        val decl: Decl = if (isStruct) {
            StructDecl(nameType, mods, body.members, named, body.initially)
        } else {
            ClassDecl(nameType, mods, body.members, named, body.initially)
        }
        markIntrinsics(decl, typeIntrinsics)
        attachIntrinsics(decl)
        return putOrigin(decl, origin)
    }

internal fun KiraParser.parseFunctionType(namesOptional: Boolean = false) : Type {
        val at = here()
        expectThenAdvance(Token.Type.S_OPEN_PARENTHESIS)
        val args = mutableListOf<Type>()
        while (!at(Token.Type.S_CLOSE_PARENTHESIS) && !at(Token.Type.S_EOF)) {
            if (args.isNotEmpty()) {
                expectThenAdvance(Token.Type.S_COMMA)
            }
            if (at(Token.Type.K_MODIFIER_MUTABLE)) {
                refuseMut(here(), MUT_PARAM)
            }
            // A function shape after `==` may leave its parameters unnamed: `(Int32) Int32`.
            if (!namesOptional || peek(1).type == Token.Type.S_COLON) {
                parseIdentifier()
                expectThenAdvance(Token.Type.S_COLON)
            }
            val paramAt = here()
            val t = parseType()
            refuseMutableParam(t, paramAt)
            args += t
        }
        expectThenAdvance(Token.Type.S_CLOSE_PARENTHESIS)
        val ret = parseType()
        val tuple = putOrigin(Type(putOrigin(Identifier("T${args.size}"), at), null, args), at)
        return putOrigin(Type(putOrigin(Identifier("Fx"), at), null, listOf(tuple, ret)), at)
    }

internal fun KiraParser.mutableInner(t: Type) : Type? {
        val id = t.identifier as? Identifier ?: return null
        if (id is QualifiedIdentifier || id is IntrinsicExpr || id.value != MUTABLE_AXIOM) return null
        if (t.children.size != 1 || t.constraint != null) {
            Diagnostics.panic(
                "parse.mutable.shape",
                "'Mutable' wraps one type: 'Mutable<T>'.",
                location = context.astOrigins[t] ?: here(),
                selectorLength = MUTABLE_AXIOM.length,
                context = context
            )
        }
        val inner = t.children[0]
        if (mutableInner(inner) != null) {
            Diagnostics.panic(
                "parse.mutable.shape",
                "'Mutable<Mutable<T>>' says it twice: 'Mutable<T>'.",
                location = context.astOrigins[inner] ?: here(),
                selectorLength = MUTABLE_AXIOM.length,
                context = context
            )
        }
        return inner
    }

internal fun KiraParser.looksLikeTypeName(ident: String) : Boolean {
        return ident.isNotEmpty() && ident[0].isUpperCase() && !ident.contains(Symbols.UNDERSCORE.rep) || ident in nestedTypeNames
    }
