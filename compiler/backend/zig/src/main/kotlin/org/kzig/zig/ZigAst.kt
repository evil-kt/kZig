package org.kzig.zig

import org.kzig.core.SourceSpan

/** Target syntax. Only leaf spellings are strings. There is intentionally no
 * verbatim, expression fragment or statement fragment node. */
internal sealed interface ZigNode {
    data class Atom(val text: String, val number: Boolean = false) : ZigNode
    data class Prefix(val symbol: String, val value: ZigNode) : ZigNode
    data class Infix(val left: ZigNode, val symbol: String, val right: ZigNode, val payload: String? = null) : ZigNode
    data class Group(val value: ZigNode) : ZigNode
    data class Member(val owner: ZigNode, val field: String) : ZigNode
    data class Index(val owner: ZigNode, val index: ZigNode, val end: ZigNode? = null) : ZigNode
    data class ArrayType(val length: ZigNode, val element: ZigNode) : ZigNode
    data class Pointer(val element: ZigNode, val kind: String = "*", val readOnly: Boolean = false,
                       val alignment: ZigNode? = null) : ZigNode
    data class Init(val type: ZigNode?, val values: List<ZigNode>, val fields: List<String>? = null,
                    val multiline: Boolean = false) : ZigNode {
        init { require(fields == null || fields.size == values.size) }
    }
    data class Container(val members: List<ZigNode>, val external: Boolean = false) : ZigNode
    data class FieldDecl(val name: String, val type: ZigNode, val default: ZigNode? = null) : ZigNode
    data class Invoke(val callee: ZigNode, val arguments: List<ZigNode>) : ZigNode {
        constructor(name: String, arguments: List<ZigNode>) : this(Atom(name), arguments)
    }
    data class Switch(val subject: ZigNode, val arms: List<Case>, val multiline: Boolean = false) : ZigNode
    data class Case(val labels: List<ZigNode>, val binding: String?, val value: ZigNode) : ZigNode {
        constructor(field: String, binding: String?, value: ZigNode) : this(listOf(EnumValue(field)), binding, value)
    }
    data class EnumValue(val field: String) : ZigNode
    data class ErrorValue(val field: String) : ZigNode
    data class Conditional(val condition: ZigNode, val yes: ZigNode, val no: ZigNode? = null,
                           val capture: String? = null, val failure: String? = null) : ZigNode
    data class While(val condition: ZigNode, val step: ZigNode?, val body: Block) : ZigNode
    data class ForEach(val iterable: ZigNode, val binding: String, val body: ZigNode, val index: String? = null) : ZigNode
    data class Range(val start: ZigNode) : ZigNode
    data class Block(val items: List<ZigNode>, val label: String? = null) : ZigNode
    data object UnitLiteral : ZigNode
    data class Binding(val mutable: Boolean, val name: String, val type: ZigNode?, val value: ZigNode,
                       val alignment: ZigNode? = null, val public: Boolean = false) : ZigNode
    data class Exit(val keyword: String, val value: ZigNode? = null, val label: String? = null) : ZigNode
    data class Function(
        val modifier: String, val name: String, val params: List<Pair<String, ZigNode>>,
        val result: ZigNode, val body: Block?, val comptime: Set<Int> = emptySet(),
        val inferredError: Boolean = false, val public: Boolean = false,
    ) : ZigNode
    /** Presentation and mapping only. Not a child of a Zig node. */
    data class Located(val value: ZigNode, val source: SourceSpan, val comment: Boolean) : ZigNode
}

internal typealias Z = ZigNode
internal typealias ZBlock = ZigNode.Block
internal typealias ZFn = ZigNode.Function
internal typealias ZExit = ZigNode.Exit
internal typealias ZCase = ZigNode.Case
internal typealias ZInit = ZigNode.Init
internal typealias ZPtr = ZigNode.Pointer
internal typealias ZIf = ZigNode.Conditional
internal typealias ZSwitch = ZigNode.Switch

internal fun id(text: String) = ZigNode.Atom(text)
internal fun num(n: Number) = number(n.toString())
internal fun number(text: String): Z = if (text.startsWith('-')) ZigNode.Prefix("-", ZigNode.Atom(text.drop(1), true))
    else ZigNode.Atom(text, true)
internal fun bool(value: Boolean) = id(value.toString())
internal fun string(value: String) = id(quoted(value))
internal fun invoke(name: String, vararg args: Z) = ZigNode.Invoke(name, args.toList())
internal operator fun ZigNode.invoke(vararg args: Z) = ZigNode.Invoke(this, args.toList())
internal fun Z.dot(field: String) = ZigNode.Member(this, field)
internal fun Z.call(method: String, vararg args: Z) = dot(method)(*args)
internal fun Z.deref() = dot("*")
internal fun Z.present() = dot("?")
internal fun Z.group() = ZigNode.Group(this)
internal fun Z.addr() = ZigNode.Prefix("&", this)
internal fun Z.not() = ZigNode.Prefix("!", this)
internal fun Z.at(index: Z) = ZigNode.Index(this, index)
internal fun Z.op(op: String, rhs: Z) = ZigNode.Infix(this, op, rhs)
internal fun Z.eq(rhs: Z) = op("==", rhs)
internal fun Z.ne(rhs: Z) = op("!=", rhs)
internal fun Z.assign(value: Z) = op("=", value)
internal fun Z.catching(onError: Z, binding: String? = null) = ZigNode.Infix(this, "catch", onError, binding)
internal fun Z.tried() = ZigNode.Prefix("try", this)
internal fun defer(value: Z) = ZigNode.Prefix("defer", value)
internal fun letZ(name: String, value: Z, type: Z? = null) = ZigNode.Binding(false, name, type, value)
internal fun varZ(name: String, value: Z, type: Z? = null) = ZigNode.Binding(true, name, type, value)
internal fun ret(value: Z? = null) = ZExit("return", value)
internal fun leave(label: String, value: Z? = null) = ZExit("break", value, label)
internal fun tag(value: String) = ZigNode.EnumValue(value)
internal fun err(value: String) = ZigNode.ErrorValue(value)
internal fun arm(label: Z?, value: Z, payload: String? = null) = ZCase(listOfNotNull(label), payload, value)
internal fun record(type: Z?, fields: List<Pair<String,Z>>) = ZInit(type, fields.map { it.second }, fields.map { it.first })
internal fun fields(vararg items: Pair<String,Z>) = record(null, items.toList())
internal fun result(field: String, value: Z) = fields(field to value)
internal fun tuple(values: List<Z>) = ZInit(null, values)
internal fun arrayOfZ(type: Z, items: List<Z>) = ZInit(ZigNode.ArrayType(id("_"), type), items)
internal fun utf16(text: String) = arrayOfZ(id("u16"), text.map { num(it.code) }).addr()
internal fun cast(type: Z, value: Z) = invoke("@as", type, value)
internal fun cast(type: String, value: Z) = cast(id(type), value)
internal fun block(vararg items: Z) = ZBlock(items.toList())
internal fun Z.undefinedVar(name: String) = varZ(name, id("undefined"), this)
internal fun List<Z>.joined(op: String, empty: Boolean): Z =
    reduceOrNull { a, b -> a.op(op, b) } ?: bool(empty)
