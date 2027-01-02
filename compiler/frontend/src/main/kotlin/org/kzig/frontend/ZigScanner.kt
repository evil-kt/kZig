package org.kzig.frontend

import org.kzig.core.*

internal val identifier = Regex("[A-Za-z_][A-Za-z_0-9]*")
internal val zigName = Regex("""\bzig\b""")
internal val scalars = mapOf(
    "i8" to "Byte", "i16" to "Short", "i32" to "Int", "i64" to "Long",
    "u8" to "UByte", "u16" to "UShort", "u32" to "UInt", "u64" to "ULong",
    "bool" to "Boolean", "f32" to "Float", "f64" to "Double",
)

// Concrete overloads let K2 infer T from a primitive array. The generic
// Array<T> form remains available for explicit type arguments.
private val primitiveArrays = mapOf(
    "i8" to "Byte", "i16" to "Short", "i32" to "Int", "i64" to "Long",
    "u16" to "Char", "f32" to "Float", "f64" to "Double", "bool" to "Boolean",
)
private val ZigType.genericBuffer get() = generic != null && carriesStorage && shape != ZigShape.POINTER
private fun ZigType.bindArray(zig: String, scalar: String): ZigType {
    val value = when {
        genericBuffer -> scalar + "Array"
        generic != null && shape == ZigShape.VALUE -> scalar
        else -> kotlin.replace("KzT0", "kotlin.$scalar")
    }
    return copy(kotlin = value, element = if (generic == null) element else zig, generic = null)
}

private val integerTypes = (scalars.keys - setOf("bool", "f32", "f64")) + setOf("usize", "isize", "comptime_int")

internal fun invalid(source: SourceInput, offset: Int, reason: String): Nothing =
    throw CompilationError(Diagnostic(Stage.INPUT, reason, source.span(offset)))

/** Scan declaration boundaries first. A signature can reference a later
 * definition or an imported module, and Zig alone evaluates function bodies. */
internal class ZigScanner(val source: SourceInput, private val pkg: String) {
    private val text = source.text
    private var cursor = 0
    private var begin = 0
    private data class Token(val value: String, val offset: Int, val end: Int)
    private val tokens = buildList {
        while (true) {
            val word = next()
            add(Token(word, begin, cursor))
            if (word.isEmpty()) break
        }
    }
    private var pos = 0
    private val start get() = tokens[pos].offset
    private val token get() = tokens[pos].value
    private fun word(index: Int) = tokens.getOrNull(index)?.value.orEmpty()
    private fun fail(reason: String): Nothing = invalid(source, start, reason)
    private fun take(): String {
        if (token.isEmpty()) fail("unexpected end of Zig declaration")
        return tokens[pos++].value
    }
    private fun accept(value: String): Boolean {
        if (token != value) return false
        take()
        return true
    }
    private fun expect(value: String) {
        if (!accept(value)) fail("expected '$value' in Zig declaration, found '$token'")
    }
    private fun ident(what: String): String {
        if (!identifier.matches(token) || token == "_") fail("expected a plain Zig $what")
        return take()
    }

    private fun next(): String {
        while (cursor < text.length) {
            begin = cursor
            val ch = text[cursor++]
            when {
                ch.isWhitespace() -> continue
                text.startsWith("//", begin) || text.startsWith("\\\\", begin) -> {
                    // Line comments, doc comments and Zig multiline string lines.
                    cursor = text.indexOf('\n', cursor).let { if (it < 0) text.length else it + 1 }
                    continue
                }
                ch == '"' || ch == '\'' -> {
                    while (cursor < text.length) when (text[cursor++]) {
                        ch -> return "<literal>"
                        '\\' -> if (cursor < text.length) cursor++
                        '\n' -> break
                    }
                    invalid(source, begin, "unterminated Zig literal")
                }
                ch.isLetterOrDigit() || ch == '_' ->
                    while (cursor < text.length && (text[cursor].isLetterOrDigit() || text[cursor] == '_')) cursor++
            }
            return text.substring(begin, cursor)
        }
        begin = text.length
        return ""
    }

    val imports = mutableListOf<Pair<IntRange, String>>()
    val kotlinImports = mutableMapOf<IntRange, String>()
    private val kotlinBindings = mutableMapOf<String, String>()
    private val directKotlin = mutableMapOf<Int, String>()

    /** Use the same token stream as signature discovery. Only definite
     * package-qualified calls are hints. K2 still checks every substitution. */
    fun kotlinCalls(): List<Pair<String, List<String>>> = buildList {
        if (kotlinBindings.isEmpty()) return@buildList
        for (i in tokens.indices) {
            val pkg = kotlinBindings[word(i)] ?: continue
            if (word(i + 1) != "." || word(i + 3) != "(") continue
            val args = mutableListOf<String>()
            var j = i + 4
            while (identifier.matches(word(j))) {
                val owner = kotlinBindings[word(j)]
                if (owner != null && word(j + 1) == "." && identifier.matches(word(j + 2))) {
                    args += "$owner.${word(j + 2)}"
                    j += 3
                } else args += word(j++)
                if (word(j++) != ",") break
            }
            add("$pkg.${word(i + 2)}" to args)
        }
    }
    /** Only group calls reached through a Kotlin import, a type alias or
     * a locally constructed receiver. Never rewrite an unrelated Zig method. */
    fun groupOverloads(content: String, shifts: List<Pair<Int, Int>>, tuples: Map<String, Int>): String {
        val scopes = ArrayDeque<MutableMap<String, String>>()
        scopes.addLast(kotlinBindings.toMutableMap())
        fun lookup(key: String) = scopes.asReversed().firstNotNullOfOrNull { it[key] }
        val parameters = mutableMapOf<Int, MutableMap<String, String>>()
        fun bindParameters(open: Int) {
            val end = afterGroup(open)
            var body = end
            while (word(body) !in setOf("{", ";", "")) {
                body = if (word(body) in setOf("(", "[")) afterGroup(body) else body + 1
            }
            if (word(body) != "{") return
            var p = open + 1
            while (p < end - 1) {
                if (word(p) == "noalias" || word(p) == "comptime") p++
                val param = word(p)
                if (word(p + 1) != ":") return
                p += 2
                if (word(p) == "*") p++
                if (word(p) == "const") p++
                var path = lookup(word(p))
                if (path != null) {
                    var j = p + 1
                    while (word(j) == "." && identifier.matches(word(j + 1))) {
                        path += "." + word(j + 1)
                        j += 2
                    }
                    parameters.getOrPut(body) { mutableMapOf() }[param] = requireNotNull(path)
                }
                while (p < end - 1 && word(p) != ",")
                    p = if (word(p) in setOf("(", "[", "{")) afterGroup(p) else p + 1
                p++
            }
        }
        fun shifted(offset: Int) = offset + (shifts.lastOrNull { it.first <= offset }?.second ?: 0)
        val insertions = sortedMapOf<Int, String>()
        fun wrap(open: Int, generic: Int) {
            val end = afterGroup(open) - 1
            var cursor = open + 1
            val args = mutableListOf<Int>()
            while (cursor < end) {
                args += cursor
                while (cursor < end && word(cursor) != ",")
                    cursor = if (word(cursor) in setOf("(", "[", "{")) afterGroup(cursor) else cursor + 1
                cursor++
            }
            if (args.size < generic || args.size == generic + 1) return
            val close = shifted(tokens[end].offset)
            if (args.size == generic) {
                insertions[close] = if (generic == 0 || word(end - 1) == ",") ".{}" else ", .{}"
            } else {
                insertions[shifted(tokens[args[generic]].offset)] = ".{"
                insertions[close] = "}"
            }
        }
        for (i in tokens.indices) {
            when (word(i)) {
                "fn" -> if (identifier.matches(word(i + 1)) && word(i + 2) == "(") bindParameters(i + 2)
                "{" -> { scopes.addLast(parameters.remove(i) ?: mutableMapOf()); continue }
                "}" -> { scopes.removeLast(); continue }
            }
            val direct = directKotlin[i]
            var path = direct ?: lookup(word(i)) ?: continue
            if (word(i - 1) == ".") continue
            var j = if (direct != null) i + 5 else i + 1
            while (word(j) == "." && identifier.matches(word(j + 1))) {
                val member = word(j + 1)
                val key = "$path.$member"
                j += 2
                if (word(j) == "(") {
                    tuples[key]?.let { wrap(j, it) }
                    j = afterGroup(j)
                    if (member !in setOf("init", "initDefault", "persist", "retain") && !member.startsWith("initWith")) path = key
                } else path = key
            }
            if (word(i - 1) == ":" && word(i - 3) in setOf("const", "var") && word(j) == "=")
                scopes.last()[word(i - 2)] = path
            val equals = if (word(i - 1) == "try") i - 2 else i - 1
            if (word(equals) == "=" && word(equals - 2) in setOf("const", "var") &&
                word(j) in setOf(";", "catch")) scopes.last()[word(equals - 1)] = path
        }
        if (insertions.isEmpty()) return content
        return buildString {
            var previous = 0
            for ((at, text) in insertions) {
                append(content, previous, at)
                append(text)
                previous = at
            }
            append(content, previous, content.length)
        }
    }

    val packageName get() = pkg
    private val nativePkg get() = pkg.replaceFirst("zig.", "zig.native.")
    private val aliases = mutableMapOf<IntRange, String>()
    private val modules = mutableMapOf<String, ZigScanner>()
    private val functionSites = mutableListOf<Int>()
    val surface = linkedMapOf<String, SourceSpan>()
    private data class Factory(val at: Int, val count: Int, val lengths: Set<Int>)
    private val factories = linkedMapOf<String, Factory>()
    val specializations = linkedMapOf<String, ZigSpecialization>()

    /** A dependent generic signature is a type expression in its own lexical
     * Zig module. Instantiate the signature alone, with no synthetic runtime
     * implementation or evaluation of argument values. */
    fun specialize(uses: Map<String, List<List<String>>>): String = buildString {
        for (at in functionSites) {
            val member = word(at)
            val candidates = uses[member] ?: continue
            val end = afterGroup(at + 1)
            if ((at + 2 until end).none { word(it) == "comptime" }) continue
            try {
                nativeHeader("", setOf(member))
                continue // ordinary generics can be inferred by K2
            } catch (_: CompilationError) {
                // A type expression cannot be represented by a Kotlin template.
            }
            val params = mutableListOf<IntRange>()
            var i = at + 2
            while (i < end - 1) {
                val from = i
                while (i < end - 1 && word(i) != ",")
                    i = if (word(i) in setOf("(", "[", "{")) afterGroup(i) else i + 1
                params += from until i
                i++
            }
            var body = end
            while (word(body) !in setOf("{", "")) body =
                if (word(body) in setOf("[", "(")) afterGroup(body) else body + 1
            if (word(body) != "{") continue
            val result = text.substring(tokens[end].offset, tokens[body].offset).trim()
            val hidden = params.indices.filter { word(params[it].first) == "comptime" }
            val ordinary = params.filterIndexed { index, _ -> index !in hidden }
            val names = parameterNames(member).filterIndexed { index, _ -> index !in hidden }
            val arguments = ordinary.joinToString { text.substring(tokens[it.first].offset, tokens[it.last].end) }
            for (candidate in candidates.distinct()) {
                if (candidate.size != hidden.size) continue
                val bounds = mutableListOf<String>()
                val lengths = mutableSetOf<Int>()
                val bindings = StringBuilder()
                for ((index, arg) in candidate.withIndex()) {
                    val range = params[hidden[index]]
                    if (range.last != range.first + 3 || word(range.first + 2) != ":") break
                    val key = word(range.first + 1)
                    val kind = word(range.last)
                    val literal = if (kind == "type") {
                        val scalar = scalars.entries.firstOrNull { it.value == arg }?.key
                        if (scalar != null) {
                            bounds += "kotlin.$arg"
                            scalar
                        } else if (arg in declarations && identifier.matches(arg)) {
                            bounds += "$nativePkg.$arg"
                            arg
                        } else break
                    } else if (kind in integerTypes && arg.matches(Regex("N(0|[1-9][0-9]*)"))) {
                        val number = arg.drop(1).toIntOrNull() ?: break
                        bounds += "zig.types.$arg"
                        lengths += index
                        number.toString()
                    } else break
                    bindings.appendLine("    const $key: $kind = $literal;")
                }
                if (bounds.size != hidden.size) continue
                val guard = specializations.size
                val symbol = "kzt_comptime_${member}_$guard"
                if (symbol in surface) invalid(source, tokens[at].offset, "reserved Zig type name '$symbol'")
                val positions = hidden.withIndex().associate { it.value to it.index }
                specializations[symbol] = ZigSpecialization(member, bounds, positions, lengths, names, guard)
                surface[symbol] = surface.getValue(member)
                computed = true
                appendLine()
                appendLine("pub const $symbol = struct {")
                append(bindings)
                appendLine("    const Signature = fn ($arguments) $result;")
                appendLine("}.Signature;")
            }
        }
    }

    fun factoryTypes(file: String) = factories.map { (name, factory) ->
        val at = tokens[factory.at]
        ZigDeclaration(file, name, source.span(at.offset, at.end), emptyList(), emptyList(),
            typeCount = factory.count, nativeKind = ZigNominal.FACTORY, lengths = factory.lengths)
    }

    // Only type and natural-number inputs need Kotlin markers. Factories
    // taking arbitrary Zig values can still be specialized by a Zig alias.
    private fun factory(at: Int, end: Int) {
        var i = at + 2
        var count = 0
        val lengths = mutableSetOf<Int>()
        while (i < end - 1) {
            if (word(i) != "comptime" || word(i + 2) != ":") return
            val arg = word(i + 3)
            if (arg in integerTypes) lengths += count else if (arg != "type") return
            count++
            i += 4
            if (word(i) == ",") i++ else if (word(i) != ")") return
        }
        factories[word(at)] = Factory(at, count, lengths)
    }
    var computed = false
        private set

    fun parameterNames(name: String): List<String> {
        val at = functionSites.firstOrNull { word(it) == name } ?: return emptyList()
        var index = at + 2
        val result = mutableListOf<String>()
        while (index < afterGroup(at + 1) - 1) {
            if (word(index) in setOf("noalias", "comptime")) index++
            result += word(index).takeIf { it != "_" } ?: "_arg${result.size}"
            while (word(index) !in setOf(",", ")", "")) {
                index = if (word(index) in setOf("(", "{", "[")) afterGroup(index) else index + 1
            }
            index++
        }
        return result
    }
    private val methods = mutableListOf<Pair<String, Int>>()
    private data class Decl(val at: Int, val body: Int, val params: List<String>)
    private val declarations = linkedMapOf<String, Decl>()

    fun bindImport(range: IntRange, other: ZigScanner) {
        aliases[range]?.let { modules[it] = other }
    }

    private fun afterGroup(at: Int): Int {
        val close = when (word(at)) {
            "(" -> ")"
            "[" -> "]"
            "{" -> "}"
            else -> invalid(source, tokens[at].offset, "expected a Zig group")
        }
        var depth = 1
        var i = at + 1
        while (word(i).isNotEmpty()) {
            if (word(i) == word(at)) depth++
            if (word(i) == close && --depth == 0) return i + 1
            i++
        }
        invalid(source, tokens[at].offset, "unclosed Zig '${word(at)}'")
    }

    init {
        var depth = 0
        for (i in tokens.indices) {
            val w = word(i)
            if (w == "@" && word(i + 1) == "import" && word(i + 2) == "(" && word(i + 3) == "<literal>") {
                val literal = tokens[i + 3]
                val range = literal.offset + 1 until literal.end - 1
                val path = text.substring(range)
                if (path == "kotlin" && word(i + 4) == ")") {
                    val key = tokens[i].offset until tokens[i + 4].end
                    kotlinImports[key] = ""
                    imports += key to path
                } else if (path.startsWith("kotlin.") && !path.endsWith(".zig") && word(i + 4) == ")") {
                    val pathParts = path.removePrefix("kotlin.").split('.')
                    if (pathParts.any { !identifier.matches(it) }) invalid(source, literal.offset, "invalid Kotlin package import")
                    val key = tokens[i].offset until tokens[i + 4].end
                    kotlinImports[key] = pathParts.joinToString(".")
                    directKotlin[i] = kotlinImports.getValue(key)
                    if (word(i - 3) == "const" && word(i - 1) == "=" && word(i + 5) == ";")
                        kotlinBindings[word(i - 2)] = kotlinImports.getValue(key)
                    imports += key to path
                } else if (path.endsWith(".zig")) {
                    imports += range to path
                    if (depth == 0 && word(i - 3) == "const" && word(i - 1) == "=") aliases[range] = word(i - 2)
                }
            }
            if (depth == 0 && w == "pub") {
                val at = i + 2
                when (word(i + 1)) {
                    "const" -> if (word(i + 3) == "=" || word(i + 3) == ":") {
                        var body = if (word(i + 3) == ":") i + 6 else i + 4
                        if (word(body) == "extern" || word(body) == "packed") body++
                        if (word(body) != "@" || word(body + 1) != "import") {
                            surface[word(at)] = source.span(tokens[at].offset, tokens[at].end)
                            if (word(body) in setOf("struct", "enum", "union", "error")) register(at, body, emptyList())
                            else computed = true
                        }
                    }
                    "fn" -> {
                        if (word(i + 3) != "(") invalid(source, tokens[at].offset, "expected a plain Zig function name")
                        val result = afterGroup(i + 3)
                        if (word(result) == "type") {
                            // Keep the lightweight generic data-class view when possible.
                            // The native view delegates all type factory bodies to Zig.
                            computed = true
                            factory(at, result)
                            pos = i + 4
                            val params = mutableListOf<String>()
                            while (pos < result - 1 && token == "comptime" && word(pos + 2) == ":" && word(pos + 3) == "type") {
                                take()
                                params += ident("type parameter")
                                pos += 2
                                if (!accept(",")) break
                            }
                            if (pos == result - 1 && params.isNotEmpty() && word(result + 2) == "return" &&
                                word(result + 3) == "struct") register(at, result + 3, params)
                            if (word(i + 4) !in setOf(")", "comptime"))
                                invalid(source, tokens[at].offset, "type factory arguments must be comptime")
                        } else {
                            functionSites += at
                            surface[word(at)] = source.span(tokens[at].offset, tokens[at].end)
                        }
                    }
                }
            }
            when (w) {
                "{" -> depth++
                "}" -> if (--depth < 0) invalid(source, tokens[i].offset, "unmatched '}' in Zig source")
            }
        }
        if (depth != 0) invalid(source, text.length, "unclosed block in Zig source")
    }

    private fun register(at: Int, body: Int, params: List<String>) {
        val name = word(at)
        if (!identifier.matches(name) || name == "_" || declarations.put(name, Decl(at, body, params)) != null)
            invalid(source, tokens[at].offset, "invalid or duplicate Zig type '$name'")
    }

    /** Kotlin type parameter names are generated locally, independently of
     * Zig's identifiers. The hidden argument positions are retained for codegen. */
    private inner class Signature(val receiver: String? = null) {
        val generics = linkedMapOf<String, Int>()
        val parameters = linkedMapOf<String, ZigType>()
        val hidden = linkedMapOf<Int, Int>()

        private fun element(): Pair<String, String> {
            val at = start
            if (receiver != null && (token == "Self" || token == "@" && word(pos + 1) == "This")) {
                if (accept("@")) {
                    expect("This")
                    expect("(")
                    expect(")")
                } else take()
                val params = declarations.getValue(receiver).params
                val args = if (params.isEmpty()) "" else params.indices.joinToString(",", "<", ">") { "KzT$it" }
                return receiver to "$pkg.$receiver$args"
            }
            val name = ident("type")
            val index = generics[name]
            if (index != null) return name to "KzT$index"
            scalars[name]?.let { return name to it }
            if (name in setOf("usize", "isize", "comptime_int", "comptime_float")) {
                return name to when (name) {
                    "usize" -> "ULong"
                    "isize" -> "Long"
                    "comptime_int" -> "Int"
                    else -> "Double"
                }
            }
            val owner = if (accept(".")) modules[name] ?: invalid(source, at, "unknown Zig module '$name'") else this@ZigScanner
            val local = if (owner === this@ZigScanner) name else ident("type")
            val decl = owner.declarations[local] ?: invalid(source, at, "unsupported Zig type '$local'")
            val args = if (decl.params.isEmpty()) "" else {
                expect("(")
                val actual = decl.params.indices.map { i ->
                    if (i != 0) expect(",")
                    zigKotlinType(element().second)
                }
                expect(")")
                actual.joinToString(",", "<", ">")
            }
            return local to "${owner.pkg}.$local$args"
        }

        fun type(result: Boolean = false, comptime: Boolean = false): ZigType {
            if (result && accept("void")) return ZigType(ZigShape.VALUE, "void", "Unit")
            if (accept("anytype")) {
                if (result) fail("expected a concrete return type or @TypeOf(parameter)")
                val index = generics.size
                generics["#any$index"] = index
                return ZigType(ZigShape.VALUE, "anytype", "KzT$index", comptime = comptime, generic = index)
            }
            if (token == "@" && word(pos + 1) == "TypeOf") {
                take()
                expect("TypeOf")
                expect("(")
                val name = ident("parameter")
                expect(")")
                val reference = parameters[name] ?: fail("@TypeOf requires a preceding parameter '$name'")
                if (result && reference.readOnly && reference.shape == ZigShape.SLICE &&
                    reference.element in setOf("u8", "u16")) return reference.copy(kotlin = "String", comptime = false)
                return reference.copy(comptime = comptime)
            }
            val nullable = accept("?")
            val pointer = accept("*")
            if (nullable && !pointer) fail("only single Zig pointers can be nullable")
            val constant = pointer && accept("const")
            var length: Int? = null
            var lengthParameter: Int? = null
            val shape = when {
                accept("[") -> when {
                    !pointer && accept("]") -> ZigShape.SLICE
                    !pointer && accept("*") -> { expect("]"); ZigShape.MANY_POINTER }
                    else -> {
                        length = token.toIntOrNull()?.takeIf { it >= 0 }
                        if (length == null) {
                            val size = parameters[token]
                            if (size == null || !size.comptime || size.element !in integerTypes)
                                fail("expected a fixed length or a preceding comptime integer")
                            lengthParameter = parameters.keys.indexOf(token)
                        }
                        take()
                        expect("]")
                        if (pointer) ZigShape.ARRAY_POINTER else ZigShape.ARRAY
                    }
                }
                pointer -> ZigShape.POINTER
                else -> ZigShape.VALUE
            }
            if (nullable && shape != ZigShape.POINTER) fail("nullable array pointer is unsupported")
            if (result && (shape == ZigShape.MANY_POINTER || shape == ZigShape.ARRAY_POINTER))
                fail("return a slice or a fixed array instead of a Zig array pointer")
            val readOnly = constant || (shape == ZigShape.SLICE || shape == ZigShape.MANY_POINTER) && accept("const")
            val (element, scalar) = element()
            val generic = generics[element]
            if (element.startsWith("comptime_") && !comptime) fail("'$element' requires a comptime parameter")
            if (shape != ZigShape.VALUE && shape != ZigShape.POINTER && element !in scalars &&
                generic == null && !scalar.startsWith("zig.")) fail("unsupported Zig buffer element")
            if (comptime && shape != ZigShape.VALUE &&
                !(readOnly && shape == ZigShape.SLICE && element in setOf("u8", "u16"))) {
                fail("unsupported comptime storage parameter")
            }
            val kotlin = when {
                shape == ZigShape.VALUE -> scalar
                shape == ZigShape.POINTER -> {
                    val ref = if (readOnly) "ReadOnlyRef" else "Ref"
                    "kzig.$ref<${zigKotlinType(scalar)}>" + if (nullable) "?" else ""
                }
                (result || comptime) && readOnly && element in setOf("u8", "u16") -> "String"
                generic != null || scalar.startsWith("zig.") -> "Array<$scalar>"
                element == "u8" -> "ByteArray"
                element == "u16" -> "CharArray"
                element == "u32" -> "IntArray"
                element == "u64" -> "LongArray"
                else -> scalar + "Array"
            }
            return ZigType(shape, element, kotlin, readOnly, length, nullable, comptime, lengthParameter, generic)
        }
    }

    private fun defaultField(type: ZigType): String? {
        if (!accept("=")) return null
        val first = pos
        while (token !in setOf(",", "}")) {
            if (token in setOf("(", "{", "[")) pos = afterGroup(pos) else take()
        }
        // Only project literal defaults. More involved Zig expressions still
        // permit a Kotlin constructor with every argument supplied explicitly.
        val raw = tokens.subList(first, pos).joinToString("") { it.value }
        if (type.nullable && raw == "null") return "null"
        if (type.kotlin == "Boolean") return raw.takeIf { it == "true" || it == "false" }
        if (type.kotlin.startsWith("zig.") && raw.startsWith(".") && identifier.matches(raw.drop(1)))
            return type.kotlin + ".`${raw.drop(1)}`"
        if (!raw.matches(Regex("-?[0-9]+(\\.[0-9]+)?"))) return null
        return when (type.kotlin) {
            "Float" -> raw + "f"
            "Double" -> if ('.' in raw) raw else "$raw.0"
            "UByte", "UShort", "UInt" -> raw + "u"
            "ULong" -> raw + "uL"
            "Byte", "Short", "Int", "Long" -> raw
            else -> null
        }
    }

    private fun declaration(file: String, name: String, decl: Decl): ZigDeclaration {
        pos = decl.body
        val enumeration = take() == "enum"
        val backing = if (enumeration && token == "(" && word(pos + 2) == ")") word(pos + 1) else null
        var openTag: String? = null
        if (token == "(") pos = afterGroup(pos)
        expect("{")
        val signature = Signature(name)
        decl.params.forEachIndexed { index, param -> signature.generics[param] = index }
        val fields = mutableListOf<ZigField>()
        val entries = mutableListOf<String>()
        val names = mutableSetOf<String>()
        while (!accept("}")) {
            if (token in setOf("pub", "fn", "const", "var", "test", "comptime")) {
                if (token == "pub" && word(pos + 1) == "fn" && word(pos + 4) == "self" && word(pos + 5) == ":")
                    methods += name to (pos + 2)
                while (token != ";" && token != "{") take()
                if (!accept(";")) pos = afterGroup(pos)
                accept(";")
                continue
            }
            if (enumeration && token == "_") {
                if (openTag != null) fail("duplicate non-exhaustive marker in '$name'")
                openTag = scalars[backing]?.takeIf { backing in integerTypes }
                    ?: fail("non-exhaustive Zig enum requires an explicit fixed-width integer tag")
                take()
                if (token != "}") expect(",")
                continue
            }
            if (openTag != null) fail("'_' must follow all named enum tags")
            val key = ident(if (enumeration) "enum tag" else "struct field")
            if (!names.add(key)) fail("duplicate member '$key' in Zig type '$name'")
            if (enumeration) {
                entries += key
                // Numeric tag values need not match the Kotlin ordinal.
                if (accept("=")) while (token != "," && token != "}") {
                    if (token == "(") pos = afterGroup(pos) else take()
                }
            } else {
                expect(":")
                val type = signature.type()
                if (type.shape == ZigShape.ARRAY)
                    fail("inline array fields are unsupported, use a pointer to an array or a slice")
                if (type.shape == ZigShape.POINTER && type.element in setOf("usize", "isize"))
                    fail("use a fixed-width integer pointer in a Zig struct field")
                val buffer = type.takeIf { it.carriesStorage && it.shape != ZigShape.POINTER }
                fields += ZigField(key, type.kotlin, defaultField(type), buffer)
            }
            if (token != "}") expect(",")
        }
        if (names.isEmpty() && openTag == null) fail("empty Zig value type '$name'")
        val at = tokens[decl.at]
        return ZigDeclaration(file, name, source.span(at.offset, at.end), fields, entries, decl.params.size, openTag)
    }

    private fun function(file: String, at: Int, receiver: String? = null): List<ZigFunction> {
        pos = at
        val location = source.span(start, tokens[pos].end)
        val name = ident("function name")
        expect("(")
        val sig = Signature(receiver)
        receiver?.let { declarations.getValue(it).params.forEachIndexed { index, p -> sig.generics[p] = index } }
        val used = sig.generics.keys.toMutableSet()
        var position = 0
        while (token != ")") {
            val comptime = accept("comptime")
            val param = if (accept("_")) "_arg$position" else ident("parameter")
            if (!used.add(param)) fail("duplicate Zig parameter '$param'")
            expect(":")
            if (comptime && accept("type")) {
                sig.hidden[position] = sig.generics.size
                sig.generics[param] = sig.generics.size
            } else {
                sig.parameters[param] = sig.type(comptime = comptime)
            }
            position++
            if (!accept(",")) break
        }
        expect(")")
        val fallible = accept("!")
        val result = sig.type(result = true)
        if (token != "{") fail("expected a Zig function body for '$name'")
        if (receiver != null) {
            val self = sig.parameters.getValue("self")
            if (self.element != receiver || self.nullable) fail("expected self of type '$receiver'")
            // A const receiver can borrow a native temporary made from the
            // Kotlin value. Never return a pointer to that temporary.
            if (self.shape == ZigShape.POINTER && self.readOnly && result.shape != ZigShape.POINTER)
                sig.parameters["self"] = self.copy(kotlin = self.kotlin.substringAfter('<').dropLast(1))
        }
        val params = sig.parameters.toList()
        var variants = listOf(emptyList<ZigType>())
        for ((_, param) in params) {
            val choices = buildList {
                add(param)
                if (source.module != STDLIB_MODULE && param.carriesStorage && param.shape != ZigShape.POINTER &&
                    param.generic == null && param.element in scalars && !param.comptime) {
                    add(param.copy(kotlin = "Array<kotlin.${scalars.getValue(param.element)}>"))
                    if (param.readOnly && param.shape == ZigShape.SLICE && param.element in setOf("u8", "u16"))
                        add(param.copy(kotlin = "String"))
                }
            }
            if (variants.size * choices.size > 256) fail("too many array overloads for Zig function '$name'")
            variants = variants.flatMap { prefix -> choices.map { prefix + it } }
        }
        return buildList {
            fun emit(target: ZigImport) {
                if (target.pointerResult && target.aliases.isEmpty() && target.parameters.none {
                        it.generic != null || "zig." in it.kotlin.removePrefix("kzig.")
                    })
                    fail("Zig pointer result must borrow a matching pointer parameter")
                add(ZigFunction(name, params.mapIndexed { i, p -> p.first to target.parameters[i].kotlin },
                    target.result.kotlin, target))
            }
            for (types in variants) {
                val target = ZigImport(file, name, location, types, result, fallible, sig.hidden, sig.generics.size, method = receiver != null)
                emit(target)
                if (target.typeCount == 1 && target.typeArguments.size == 1 && types.any { it.genericBuffer }) {
                    for ((zig, kotlin) in primitiveArrays) {
                        emit(target.copy(parameters = types.map { it.bindArray(zig, kotlin) },
                            result = result.bindArray(zig, kotlin), typeCount = 0, boundElement = zig))
                    }
                }
            }
        }
    }

    /** Exact Zig shapes use a separate package so the convenient Kotlin
     * overloads and the native ABI never compete on return type alone. */
    private inner class Projection {
        val types = linkedMapOf<String, Int>()
        val hidden = linkedMapOf<Int, Int>()
        val lengths = mutableSetOf<Int>()
        val arguments = linkedMapOf<String, ZigType>()

        fun marker(): String {
            val index = types[token]
            if (index != null && index in lengths) {
                take()
                return "KzT$index"
            }
            val n = token.replace("_", "").toIntOrNull()?.takeIf { it >= 0 }
                ?: fail("expected a non-negative literal or a comptime length")
            take()
            return "zig.types.N$n"
        }

        private fun pointer(base: String): String {
            var spec: String
            var sentinel: String? = null
            if (base != "Single") {
                if (accept(":")) sentinel = marker()
                expect("]")
            }
            val attrs = mutableListOf<String>()
            var constant = false
            while (true) when {
                accept("const") -> constant = true
                accept("volatile") -> attrs += "ZigVolatile<"
                accept("allowzero") -> attrs += "ZigAllowZero<"
                accept("align") -> { expect("("); attrs += "ZigAligned<${marker()},"; expect(")") }
                accept("addrspace") -> {
                    expect("("); expect(".")
                    attrs += "ZigAddressSpace<zig.types.ZigSpace_${ident("address space")},"
                    expect(")")
                }
                else -> break
            }
            if (base == "Single" && constant && accept("fn")) {
                if (attrs.isNotEmpty()) fail("unsupported Zig function pointer attributes")
                expect("(")
                val params = mutableListOf<String>()
                while (!accept(")")) {
                    if (word(pos + 1) == ":") { take(); take() }
                    params += type()
                    if (token != ")") expect(",")
                }
                val c = accept("callconv")
                if (c) { expect("("); expect("."); expect("c"); expect(")") }
                val signature = "kotlin.Function${params.size}" + (params + type()).joinToString(",", "<", ">")
                return "zig.types." + (if (c) "ZigCFunction" else "ZigFunction") + "<$signature>"
            }
            val slice = base == "Slice"
            spec = "zig.types.Zig" + if (slice) {
                if (constant) "ReadOnly" else "Mutable"
            } else base + if (constant) "Const" else "Mutable"
            for (attr in attrs.asReversed()) spec = "zig.types.$attr$spec>"
            if (sentinel != null) spec = "zig.types.ZigSentinel<$sentinel,$spec>"
            val outer = if (slice) "ZigSlice" else "ZigPtr"
            return "zig.types.$outer<${type()},$spec>"
        }

        fun type(): String {
            if (token == "ZigClosure" && word(pos + 1) == "(") {
                take()
                expect("(")
                expect("fn")
                expect("(")
                val params = mutableListOf<String>()
                while (!accept(")")) {
                    if (word(pos + 1) == ":") { take(); take() }
                    params += type()
                    if (token != ")") expect(",")
                }
                val signature = "kotlin.Function${params.size}" + (params + type()).joinToString(",", "<", ">")
                expect(")")
                return "zig.types.ZigClosure<$signature>"
            }
            if (accept("?")) return type() + "?"
            if (accept("!")) return "zig.types.ZigResult<${type()},zig.types.ZigError>"
            if (accept("*")) return pointer("Single")
            if (accept("[")) {
                if (accept("*")) return pointer(if (accept("c")) "C" else "Many")
                if (token == "]" || token == ":") return pointer("Slice")
                val n = marker()
                expect("]")
                return "zig.types.ZigArray<${type()},$n>"
            }
            if (accept("@")) {
                expect("TypeOf"); expect("(")
                val param = ident("parameter")
                expect(")")
                return arguments[param]?.kotlin ?: fail("expected a preceding Zig argument")
            }
            if (accept("anytype")) {
                val i = types.size
                types["#any$i"] = i
                return "KzT$i"
            }
            val key = ident("native type")
            val scalar = scalars[key] ?: when (key) {
                "usize" -> "ULong"
                "isize" -> "Long"
                "void" -> "Unit"
                "comptime_int" -> "Int"
                "comptime_float" -> "Double"
                else -> null
            }
            if (scalar != null) return "kotlin.$scalar"
            if (key == "anyopaque") return "zig.types.ZigOpaque"
            if (key == "anyerror" || key == "error") {
                if (key == "error") { if (token != "{") fail("expected Zig error set"); pos = afterGroup(pos) }
                return if (accept("!")) "zig.types.ZigResult<${type()},zig.types.ZigError>" else "zig.types.ZigError"
            }
            if (key.matches(Regex("[iuf][0-9]+"))) {
                val bits = key.drop(1).toIntOrNull() ?: fail("invalid bit width '$key'")
                if (key.first() == 'f' && bits !in listOf(16, 80, 128) || bits !in 1..65535) fail("invalid Zig width '$key'")
                val family = when (key.first()) { 'i' -> "Int"; 'u' -> "UInt"; else -> "Float" }
                return "zig.types.Zig$family<zig.types.N$bits>"
            }
            types[key]?.let { return "KzT$it" }
            val owner = if (accept(".")) modules[key] ?: fail("unknown Zig module '$key'") else this@ZigScanner
            val name = if (owner === this@ZigScanner) key else ident("native type")
            val result = "${owner.nativePkg}.$name"
            owner.factories[name]?.let { factory ->
                expect("(")
                val arguments = (0 until factory.count).map { i ->
                    if (i != 0) expect(",")
                    if (i in factory.lengths) marker() else type()
                }
                expect(")")
                return result + if (arguments.isEmpty()) "" else arguments.joinToString(",", "<", ">")
            }
            val decl = owner.declarations[name] ?: fail("unsupported Zig native type '$name'")
            if (accept("!")) {
                if (owner.word(decl.body) != "error") fail("expected a Zig error set")
                return "zig.types.ZigResult<${type()},$result>"
            }
            return result
        }
    }

    private fun nativeDeclaration(file: String, name: String, decl: Decl): ZigDeclaration {
        pos = decl.body
        if (decl.params.isNotEmpty()) fail("type factories use the Kotlin view of $pkg")
        val kind = when (take()) {
            "struct" -> ZigNominal.STRUCT
            "enum" -> ZigNominal.ENUM
            "error" -> ZigNominal.ERROR
            "union" -> if (token == "(") ZigNominal.TAGGED_UNION else ZigNominal.UNION
            else -> fail("unsupported native declaration")
        }
        if (token == "(") pos = afterGroup(pos)
        expect("{")
        val entries = mutableListOf<String>()
        val fields = mutableListOf<ZigField>()
        val projection = Projection()
        while (!accept("}")) {
            if (token in setOf("pub", "const", "fn", "var", "comptime")) {
                while (token != ";" && token != "{") take()
                if (!accept(";")) pos = afterGroup(pos)
                accept(";")
                continue
            }
            val field = take()
            if (field == "_" && kind == ZigNominal.ENUM) {
                if (token != "}") expect(",")
                continue
            }
            if (!identifier.matches(field)) fail("expected Zig native member name")
            if (kind == ZigNominal.ERROR || kind == ZigNominal.ENUM) entries += field
            else fields += ZigField(field, if (accept(":")) projection.type() else "Unit")
            if (accept("=")) while (token != "," && token != "}") {
                if (token in setOf("{", "(", "[")) pos = afterGroup(pos) else take()
            }
            if (token != "}") expect(",")
        }
        val at = tokens[decl.at]
        return ZigDeclaration(file, name, source.span(at.offset, at.end), fields, entries, nativeKind = kind)
    }

    fun nativeHeader(file: String, generics: Set<String>? = null): ZigHeader {
        val declared = if (generics != null) mutableListOf() else
            declarations.map { (name, site) -> nativeDeclaration(file, name, site) }.toMutableList()
        val functions = functionSites.filter { generics == null || word(it) in generics }.map { at ->
            pos = at
            val location = source.span(start, tokens[pos].end)
            val name = ident("function")
            val signature = Projection()
            expect("(")
            val end = afterGroup(at + 1)
            var position = 0
            while (token != ")") {
                val comptime = accept("comptime")
                val param = if (accept("_")) "_arg$position" else ident("parameter")
                expect(":")
                val length = comptime && token in integerTypes && ((pos..end).any {
                    word(it) == "[" && word(it + 1) == param && word(it + 2) == "]"
                } || factories.isNotEmpty() && (pos until tokens.size).asSequence().takeWhile { word(it) != "{" }
                    .any { word(it) == param && word(it - 1) in setOf("(", ",") })
                if (comptime && (token == "type" || length)) {
                    take()
                    val index = signature.types.size
                    if (length) signature.lengths += index
                    signature.hidden[position] = index
                    signature.types[param] = index
                } else {
                    val type = signature.type()
                    signature.arguments[param] = ZigType(ZigShape.VALUE, type, type, comptime = comptime)
                }
                position++
                if (!accept(",")) break
            }
            expect(")")
            val result = if (token == "error" && word(pos + 1) == "{" && signature.types.isEmpty()) {
                val begin = start
                take()
                expect("{")
                val entries = linkedSetOf<String>()
                while (!accept("}")) {
                    val tag = ident("error name")
                    if (!entries.add(tag)) fail("duplicate error '$tag'")
                    if (token != "}") expect(",")
                }
                expect("!")
                val error = "Zig" + name.replaceFirstChar(Char::uppercaseChar) + "Error"
                if (declared.any { it.name == error }) fail("name '$error' conflicts with an inline Zig error set")
                declared += ZigDeclaration(file, error, source.span(begin, start), emptyList(), entries.toList(),
                    nativeKind = ZigNominal.ERROR, errorOf = name)
                "zig.types.ZigResult<${signature.type()},$nativePkg.$error>"
            } else signature.type()
            if (token != "{") fail("expected function body for Zig '$name'")
            val target = ZigImport(file, name, location, signature.arguments.values.toList(),
                ZigType(ZigShape.VALUE, result, result), false, signature.hidden, signature.types.size,
                projected = true, lengths = signature.lengths)
            ZigFunction(name, signature.arguments.map { it.key to it.value.kotlin }, result, target)
        }
        return ZigHeader(nativePkg, functions, declared, projected = true)
    }

    fun header(file: String): ZigHeader {
        val names = declarations.keys.toMutableSet()
        val types = declarations.filterValues { word(it.body) in setOf("struct", "enum") }
            .map { (name, decl) -> declaration(file, name, decl) }
        val functions = functionSites.flatMap { at ->
            val name = word(at)
            if (!names.add(name)) invalid(source, tokens[at].offset, "duplicate Zig function '$name'")
            function(file, at)
        }
        val extensions = methods.flatMap { (owner, at) -> function(file, at, owner) }
        return ZigHeader(pkg, functions + extensions, types)
    }
}
