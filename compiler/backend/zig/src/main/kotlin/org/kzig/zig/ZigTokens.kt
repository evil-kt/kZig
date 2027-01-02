package org.kzig.zig

import org.kzig.core.GeneratedFile
import org.kzig.core.SourceMapping
import org.kzig.zig.ZigNode.*

/** Two sinks for the same syntax traversal. Direct mode records token ids,
 * never text chunks. The optional inspection sink also retains UTF-8 offsets. */
internal class ZigTree(private val runtime: RuntimePlan, private val direct: Boolean, private val inspect: Boolean) {
    private val text = StringBuilder()
    private val dictionary = linkedMapOf<String, Int>()
    private val events = StringBuilder(if (direct) "kzig-ast-v3 ${runtime.key}\n" else "kzig-ast-v1\n")
    private val mappings = mutableListOf<SourceMapping>()
    private var cursor = 0
    private var depth = 0
    private var arity = 0
    private var line = 1

    private fun trivia(s: String) {
        if (!direct) {
            text.append(s)
            if (inspect) cursor += s.toByteArray().size
        }
    }

    private fun token(t: String) {
        if (direct) {
            text.append(dictionary.getOrPut(t) { dictionary.size + 1 }).append(' ')
            cursor++
        } else trivia(t)
    }

    private fun space() = trivia(" ")
    private fun word(t: String) { token(t); space() }
    private fun sep() = word(",")
    private fun newline() {
        if (direct) text.append("0\n") else trivia("\n")
        line++
    }
    private fun indent() { if (!direct) trivia("    ".repeat(depth)) }
    private fun next() { newline(); indent() }

    private fun event(tag: String, start: Int, main: Int) {
        if (direct || inspect) {
            check(start <= main && main < cursor) { "empty $tag at $line" }
            events.append(tag).append(' ').append(start).append(' ').append(main)
                .append(' ').append(cursor).append(' ').appendLine(arity)
        }
    }

    fun emit(name: String, roots: List<Z>): List<GeneratedFile> {
        if (!direct && runtime.units.isNotEmpty()) {
            val prefix = runtime.source()
            trivia(prefix)
            line += prefix.count { it == '\n' }
            newline()
        }
        val start = cursor
        if (direct && runtime.units.isNotEmpty()) {
            declaration(letZ("kzt_runtime", invoke("@import", string("kzig_runtime"))))
            newline()
        }
        for (root in roots) {
            declaration(root)
            newline()
        }
        event("root", start, start)
        if (direct) {
            val plan = buildString {
                appendLine(events)
                dictionary.keys.forEach { appendLine(it) }
                appendLine()
                append(text)
            }
            return listOf(GeneratedFile(name, plan, mappings))
        }
        val code = GeneratedFile(name, text.toString(), mappings)
        return if (inspect) listOf(code, GeneratedFile(name.removeSuffix(".zig") + ".kzast", "$events\n$text")) else listOf(code)
    }

    private fun declaration(node: Z) {
        val actual = if (node is Located) node.value else node
        if (node is Located) {
            if (line > 1) newline()
            if (node.comment) {
                val path = node.source.path.replace('\\', '/').replace('\n', '_').replace('\r', '_')
                indent()
                trivia("// $path:${node.source.start.line}")
                newline()
            }
            mappings += SourceMapping(line, node.source)
        }
        indent()
        write(actual)
        when (actual) {
            is Binding -> token(";")
            is FieldDecl -> token(",")
            else -> Unit
        }
    }

    private fun needsSemi(node: Z): Boolean = when (node) {
        UnitLiteral, is Block, is While, is Switch -> false
        is ForEach -> needsSemi(node.body)
        is Conditional -> needsSemi(node.no ?: node.yes)
        is Prefix if node.symbol == "defer" -> needsSemi(node.value)
        else -> true
    }

    private fun capture(name: String?) {
        if (name == null) return
        token("|")
        if (name.startsWith('*')) token("*")
        token(name.removePrefix("*"))
        word("|")
    }

    private fun write(node: Z) {
        if (direct && node is Atom && node.text in runtimeSymbols)
            return write(id("kzt_runtime").dot(node.text))
        val start = cursor
        var main = start
        val siblings = arity
        arity = 0
        val tag = when (node) {
            is Atom -> {
                token(node.text)
                when {
                    node.number -> "number"
                    node.text.startsWith('"') -> "string"
                    node.text == "unreachable" -> "unreachable_literal"
                    else -> "identifier"
                }
            }
            is Prefix -> {
                token(node.symbol)
                if (node.symbol.first().isLetter()) space()
                write(node.value)
                "prefix"
            }
            is Infix -> {
                write(node.left)
                if (node.symbol != "!") space()
                main = cursor
                token(node.symbol)
                if (node.symbol != "!") space()
                capture(node.payload)
                write(node.right)
                "binary"
            }
            is Group -> {
                token("("); write(node.value); token(")")
                "group"
            }
            is Member -> {
                write(node.owner)
                main = cursor
                if (node.field == "*") token(".*") else { token("."); token(node.field) }
                when (node.field) {
                    "*" -> "deref"
                    "?" -> "unwrap"
                    else -> "member"
                }
            }
            is ErrorValue -> {
                token("error"); token("."); token(node.field)
                "error_value"
            }
            is EnumValue -> {
                token("."); main = cursor; token(node.field)
                "enum_value"
            }
            is Invoke -> {
                val name = (node.callee as? Atom)?.text
                val builtin = name != null && name.startsWith('@') && !name.startsWith("@\"")
                if (builtin) token(name) else { write(node.callee); main = cursor }
                token("(")
                node.arguments.forEachIndexed { i, arg -> if (i > 0) sep(); write(arg) }
                token(")")
                if (builtin) "builtin" else "call"
            }
            is Index -> {
                write(node.owner)
                main = cursor
                token("["); write(node.index)
                node.end?.let { token(".."); write(it) }
                token("]")
                if (node.end == null) "index" else "slice"
            }
            is ArrayType -> {
                token("["); write(node.length); token("]"); write(node.element)
                "array_type"
            }
            is Pointer -> {
                if (node.kind == "*") token("*") else {
                    token("[")
                    if (node.kind == "[*]") token("*")
                    token("]")
                }
                node.alignment?.let { token("align"); token("("); write(it); word(")") }
                if (node.readOnly) word("const")
                write(node.element)
                "pointer"
            }
            is Init -> {
                if (node.type == null) token(".") else write(node.type)
                main = cursor
                token("{")
                if (node.multiline) depth++ else if (node.values.isNotEmpty() || node.type is ArrayType) space()
                node.values.forEachIndexed { i, value ->
                    if (node.multiline) next() else if (i > 0) sep()
                    node.fields?.let { token("."); word(it[i]); word("=") }
                    write(value)
                    if (node.multiline) token(",")
                }
                if (node.multiline) { depth--; next() } else if (node.values.isNotEmpty() || node.type is ArrayType) space()
                token("}")
                if (node.fields != null || node.values.isEmpty()) {
                    if (node.type != null) "record" else "result"
                } else if (node.type != null) "array" else "tuple"
            }
            is Container -> {
                if (node.external) word("extern")
                main = cursor
                word("struct"); token("{")
                depth++
                for (member in node.members) { newline(); declaration(member) }
                depth--
                next(); token("}")
                "container"
            }
            is FieldDecl -> {
                token(node.name); word(":"); write(node.type)
                node.default?.let { space(); word("="); write(it) }
                "field"
            }
            is Binding -> {
                if (node.public) word("pub")
                main = cursor
                word(if (node.mutable) "var" else "const")
                token(node.name)
                node.type?.let { word(":"); write(it) }
                node.alignment?.let { space(); token("align"); token("("); write(it); token(")") }
                space(); word("="); write(node.value)
                if (node.alignment == null) "binding" else "local_aligned"
            }
            is ZigNode.Function -> {
                if (node.public) word("pub")
                if (node.modifier.isNotEmpty()) word(node.modifier)
                main = cursor
                word("fn"); token(node.name); token("(")
                node.params.forEachIndexed { i, (param, type) ->
                    if (i > 0) sep()
                    if (i in node.comptime) word("comptime")
                    token(param); word(":")
                    // Zig records anytype in the parameter tokens, with no type node.
                    if (type == id("anytype")) token("anytype") else write(type)
                }
                word(")")
                if (node.inferredError) token("!")
                write(node.result)
                if (node.body != null) { space(); write(node.body); "function" }
                else { token(";"); "prototype" }
            }
            is Switch -> {
                word("switch"); token("("); write(node.subject); word(")"); token("{")
                if (node.multiline) depth++ else space()
                node.arms.forEachIndexed { i, arm ->
                    if (node.multiline) next() else if (i > 0) sep()
                    write(arm)
                    if (node.multiline) token(",")
                }
                if (node.multiline) { depth--; next() } else space()
                token("}")
                "switch"
            }
            is Case -> {
                if (node.labels.isEmpty()) token("else")
                node.labels.forEachIndexed { i, item -> if (i > 0) sep(); write(item) }
                space(); main = cursor; word("=>")
                capture(node.binding)
                write(node.value)
                "case"
            }
            is Conditional -> {
                word("if"); token("("); write(node.condition); word(")")
                capture(node.capture)
                write(node.yes)
                node.no?.let { space(); word("else"); capture(node.failure); write(it) }
                "conditional"
            }
            is While -> {
                word("while"); token("("); write(node.condition); word(")")
                node.step?.let { word(":"); token("("); write(it); word(")") }
                write(node.body)
                "loop"
            }
            is ForEach -> {
                word("for"); token("("); write(node.iterable)
                node.index?.let { sep(); write(Range(num(0))) }
                word(")"); token("|")
                if (node.binding.startsWith('*')) token("*")
                token(node.binding.removePrefix("*"))
                node.index?.let { sep(); token(it) }
                word("|"); write(node.body)
                "foreach"
            }
            is Range -> {
                write(node.start); main = cursor; token("..")
                "range"
            }
            is Exit -> {
                token(node.keyword)
                node.label?.let { space(); token(":"); token(it) }
                node.value?.let { space(); write(it) }
                node.keyword
            }
            UnitLiteral -> { token("{"); token("}"); "block" }
            is Block -> {
                node.label?.let { token(it); word(":") }
                main = cursor
                token("{")
                depth++
                for (item in node.items) {
                    next()
                    write(item)
                    if (needsSemi(item)) token(";")
                }
                depth--
                next(); token("}")
                "block"
            }
            is Located -> error("location outside a declaration")
        }
        event(tag, start, main)
        arity = siblings + 1
    }
}
