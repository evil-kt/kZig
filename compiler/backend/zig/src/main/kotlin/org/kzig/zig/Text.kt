package org.kzig.zig

import org.kzig.ir.*
import org.kzig.zig.ZigNode.*

internal fun AstBody.exception(e: NewException): Z {
    e.format?.let { format ->
        val parts = tuple(format.fragments.map(::utf16)).addr()
        return ordered(format.values, true) { args ->
            invoke("kzt_sdk_error", num(e.type.code), parts, tuple(args))
        }
    }
    val message = e.message
    fun text(input: Z) = if (message?.type == TextType) input
        else ZIf(input.dot("has"), input.dot("payload"), id("null")).group()
    val link = e.cause
    if (link != null) {
        return ordered(listOfNotNull(message, link.value), true) { args ->
            val error = invoke("kzt_error", num(e.type.code), if (message == null) id("null") else text(args.first()))
            flow.allocate(invoke("kzt_with_cause", error, args.last(), allocator))
        }
    }
    val detail = when {
        message == null -> id("null")
        message.type == TextType -> expression(message)
        else -> ordered(listOf(message), true) { text(it.single()) }
    }
    return invoke("kzt_error", num(e.type.code), detail)
}

internal fun AstBody.exceptionName(e: ExceptionName): Z {
    val labels = program.exceptions.map {
        val name = if (it in ThrowableTypes.builtins) "kotlin.${it.name}" else it.name
        arm(num(it.code), expression(Literal(if (e.separator) "$name: " else name, TextType)))
    }
    return Switch(expression(e.throwable).group().dot("code"), labels + arm(null, id("unreachable")), true)
}

internal fun AstBody.message(e: ExceptionMessage) = ordered(listOf(e.throwable), true) { (ex) ->
    val slice = temp()
    val t = ty(e.type)
    val message = if (e.materializeAt == null) ex.dot("message") else flow.allocate(invoke("kzt_sdk_message", ex, allocator))
    ZIf(message, t.call("some", id(slice)), t.dot("none"), slice).group()
}

internal fun AstBody.io(code: Z, kind: ExceptionType = ThrowableTypes.state): Z {
    val failure = temp()
    return code.catching(Switch(id(failure), listOf(
        arm(err("OutOfMemory"), flow.fault(ThrowableTypes.memory)), arm(null, flow.fault(kind)),
    )), failure).group()
}

internal fun AstBody.readLine(e: ReadLine): Z {
    val input = io(invoke("kzt_readLine", allocator))
    val value = temp()
    return if (!e.nullable) input.op("orelse", flow.fault(ThrowableTypes.eof)).group()
    else ZIf(input, ty(e.type).call("some", id(value)), ty(e.type).dot("none"), value).group()
}

internal fun AstBody.text(e: TextCall): Z =
    ordered(e.args, e.op == TextOp.PART || managed && e.args.any { it.type.tracked() }) { args ->
        val first = args.first().group()
        when (e.op) {
            TextOp.LENGTH -> first.call("size")
            TextOp.EMPTY -> first.call("size").eq(num(0)).group()
            TextOp.BLANK -> first.call("blank")
            TextOp.COMPARE -> first.call("compare", args[1])
            TextOp.DYNAMIC -> io(id("kzt_Display").call("render", allocator, first))
            TextOp.TRIM -> flow.allocate(first.call("trimmed", allocator))
            TextOp.PARSE -> {
                val target = e.type
                val scalar = (target as? OptionalType)?.payload ?: target
                val radix = args.getOrNull(1)
                val parse = invoke("kzt_parseInteger", ty(scalar), first, radix ?: num(10))
                val result = if (target is OptionalType) {
                    val v = temp()
                    ZIf(parse, ty(target).call("some", id(v)), ty(target).dot("none"), v).group()
                } else parse.op("orelse", flow.fault(ThrowableTypes.numberFormat)).group()
                if (radix == null) result else ZIf(radix.op("<", num(2)).op("or", radix.op(">", num(36))),
                    flow.fault(ThrowableTypes.argument), result).group()
            }
            TextOp.GET -> checkedIndex(first, args[1], first.call("get", args[1]))
            TextOp.CONCAT -> flow.allocate(first.call("concat", allocator, args[1]))
            TextOp.SCALAR -> {
                val value = if (e.args[0].type == Scalar.USHORT) cast("u32", first) else first
                flow.allocate(id("kzt_Text").call("scalar", value, allocator))
            }
            TextOp.PART -> io(first.call("part", allocator, args[1], args.getOrNull(2) ?: first.call("size")), ThrowableTypes.bounds)
            TextOp.CHARS -> invoke("kzt_sequence_handle", flow.allocate(
                first.call("chars", invoke("kzt_Seq", id("u16")), num(program.tag(e.type)), allocator)))
            TextOp.FROM_CHARS -> {
                val chars = first.call("ptr", invoke("kzt_Seq", id("u16")))
                flow.allocate(id("kzt_Text").call("fromChars", chars, allocator))
            }
            TextOp.READ_UTF8 -> io(id("kzt_Text").call("read", allocator, first, args[1]), ThrowableTypes.argument)
            TextOp.WRITE_UTF8 -> io(first.call("write", allocator, args[1], args[2]), ThrowableTypes.argument)
        }
    }
