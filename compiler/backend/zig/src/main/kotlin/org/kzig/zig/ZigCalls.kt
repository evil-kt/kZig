package org.kzig.zig

import org.kzig.core.ZigImport
import org.kzig.core.ZigShape
import org.kzig.ir.*
import org.kzig.zig.ZigNode.*

/** Keep converted arguments live across the foreign call and any allocation
 * performed while copying its result. Only the Zig call runs in a GC pause. */
internal fun AstBody.zigCall(e: Call, fn: PhysicalFunction, target: ZigImport): Z {
    val runtime = e.arguments.filterIndexed { i, _ -> !target.parameters[i].comptime }
    return ordered(runtime, force = runtime.isNotEmpty()) { staged ->
        val inputs = staged.iterator()
        val values = e.arguments.mapIndexed { i, arg ->
            val param = target.parameters[i]
            when {
                !param.comptime -> inputs.next()
                param.text -> {
                    val text = (arg as Literal).value as String
                    if (param.element == "u8") string(text) else utf16(text)
                }
                else -> expression(arg)
            }
        }
        fun element(type: org.kzig.core.ZigType): Z {
            val arg = type.generic?.let { fn.genericArguments[it] } ?: return id(type.element)
            return if (arg is SequenceType) nativeType(arg.element) else nativeType(arg)
        }
        val bridge = id("kzt_Zig")
        val outer = temp()
        val body = mutableListOf<Z>()
        fun save(value: Z, utf8: Boolean = false): Z {
            val local = temp()
            body += letZ(local, value)
            if (utf8) {
                body += defer(allocator.call("free", id(local)))
                body += protect(local)
            }
            return id(local)
        }

        val transfers = target.transfers?.let {
            val local = temp()
            body += varZ(local, id("kzt_ZigValues").call("init"))
            body += defer(id(local).call("deinit"))
            body += protect(local)
            Transfers(program, id(local).addr().group())
        }
        fun checked(value: Z) = io(value, ThrowableTypes.argument)
        fun length(i: Int): Z {
            val param = target.parameters[i]
            return param.lengthParameter?.let { cast("usize", invoke("@intCast", values[it])) }
                ?: num(requireNotNull(param.length))
        }
        // Reserve all converted arrays before resolving pointers to individual
        // elements. Even a pointer occurring earlier in the source can alias.
        val buffers = mutableMapOf<Int, Z>()
        if (transfers != null) for ((i, slot) in fn.parameters.withIndex()) {
            val seq = slot.type as? SequenceType ?: continue
            val item = seq.element
            val param = target.parameters[i]
            val native = if (item is RecordType) nativeType(item) else element(param)
            val data = save(checked(transfers.buffer(item, native, values[i], param.writable)))
            buffers[i] = when (param.shape) {
                ZigShape.SLICE -> data
                ZigShape.MANY_POINTER -> data.dot("ptr")
                ZigShape.ARRAY, ZigShape.ARRAY_POINTER -> {
                    val fixed = save(id("kzt_ZigValues").call("fixed", native, length(i), data)
                        .catching(flow.fault(ThrowableTypes.argument)).group())
                    // Read the by-value copy only after prepare has filled it.
                    if (param.shape == ZigShape.ARRAY) fixed.deref() else fixed
                }
                else -> error("invalid native array parameter")
            }
        }

        // Pointer parameters to values use temporary native storage. Equal
        // handles must share one address even if one parameter is read-only.
        val pointers = mutableMapOf<RecordType, MutableList<Pair<Z, Z>>>()
        fun valuePointer(type: RecordType, value: Z, nullable: Boolean, writable: Boolean): Z {
            val cell = temp()
            val original = value.call("ptr", ty(type)).deref()
            val exists = value.dot("bits").ne(num(0))
            val converted = toZig(type, original)
            body += varZ(cell, if (nullable) ZIf(exists, converted, id("undefined")) else converted, nativeType(type))
            val aliases = pointers.getOrPut(type) { mutableListOf() }
            val addr = value.call("addressOf")
            val base: Z = id(cell).addr()
            val pointer = save(aliases.fold(base) { previous, (other, storage) ->
                ZIf(addr.eq(other), storage, previous).group()
            })
            aliases += addr to pointer
            if (writable) {
                val write = original.assign(fromZig(type, pointer.deref()))
                body += defer(block(if (nullable) ZIf(exists, block(write)) else write))
            }
            return if (nullable) ZIf(exists, pointer, id("null")).group() else pointer
        }

        val args = target.parameters.mapIndexed { i, param ->
            buffers[i]?.let { return@mapIndexed it }
            val value = values[i]
            val element = element(param)
            val kotlin = fn.parameters[i].type
            if (transfers != null && !param.comptime) {
                if (kotlin is RefType) return@mapIndexed save(checked(transfers.borrow(kotlin, value)))
                if (kotlin is RecordType) {
                    val native = save(checked(Invoke(transfers.encoder(kotlin), listOf(transfers.ctx, value))))
                    return@mapIndexed if (param.shape == ZigShape.POINTER) native.addr() else native
                }
            }
            if (param.comptime && param.text) return@mapIndexed value
            if (param.shape == ZigShape.VALUE) return@mapIndexed toZig(kotlin, value)
            if (kotlin is RecordType && param.shape == ZigShape.POINTER)
                return@mapIndexed save(toZig(kotlin, value)).addr()
            if (kotlin is RefType && kotlin.value is RecordType)
                return@mapIndexed valuePointer(kotlin.value as RecordType, value, param.nullable, param.writable)
            if (param.utf8) return@mapIndexed save(io(bridge.call("encode", allocator, value), ThrowableTypes.argument), true)
            if (param.text) return@mapIndexed save(value.call("slice"))
            if (param.shape == ZigShape.POINTER) return@mapIndexed save(
                if (param.nullable) bridge.call("optional", element, value) else value.call("ptr", element)
            )
            val seq = sequencePointer(e.arguments[i].type, value)
            val converted = when (param.shape) {
                ZigShape.SLICE -> bridge.call("slice", element, seq)
                ZigShape.MANY_POINTER -> bridge.call("slice", element, seq).dot("ptr")
                ZigShape.ARRAY, ZigShape.ARRAY_POINTER -> {
                    val fixed = bridge.call("fixed", element, length(i), seq)
                        .catching(flow.fault(ThrowableTypes.argument)).group()
                    if (param.shape == ZigShape.ARRAY) fixed.deref() else fixed
                }
                else -> error("invalid Zig array shape")
            }
            save(converted)
        }
        val owner = when {
            target.bundled -> id("kzt_" + target.file.replace('/', '_'))
            target.method -> {
                val receiver = fn.parameters.first().type
                nativeType((receiver as? RefType)?.value ?: receiver)
            }
            else -> invoke("@import", string(target.file))
        }
        val actual = args.toMutableList()
        for ((position, index) in target.typeArguments)
            actual.add(position, target.boundElement?.let(::id) ?: nativeType(fn.genericArguments[index]))
        if (transfers != null) body += checked(transfers.ctx.call("prepare"))
        var raw: Z = Invoke(owner.dot(name(target.member)), actual)
        if (program.sharedGc && !target.bundled) {
            val paused = temp()
            val label = temp()
            raw = ZBlock(listOf(
                letZ(paused, id("kzt_Pause").call("begin", bool(false))),
                defer(id(paused).call("end")), leave(label, raw),
            ), label).group()
        }
        if (transfers != null) {
            // End the GC pause before writeback. Preserve writes even when
            // the native result is an error union, just like a direct borrow.
            raw = save(raw)
            body += checked(transfers.ctx.call("commit"))
        }
        if (target.fallible) {
            val failure = temp()
            raw = raw.catching(Switch(cast("anyerror", id(failure)), listOf(
                arm(err("Bounds"), flow.fault(ThrowableTypes.bounds)),
                arm(err("OutOfMemory"), flow.fault(ThrowableTypes.memory)),
                arm(null, flow.fault(ThrowableTypes.state)),
            )), failure).group()
        }
        val result = target.result
        val type = fn.result
        val converted = when {
            transfers != null && type is RefType -> transfers.recover(type, raw)
                .catching(flow.fault(ThrowableTypes.argument)).group()
            transfers != null && type is RecordType ->
                checked(Invoke(transfers.decoder(type), listOf(transfers.ctx, raw)))
            transfers != null && type is SequenceType && type.element is RecordType -> {
                val data = if (result.shape == ZigShape.ARRAY) save(raw).addr() else raw
                checked(transfers.ctx.call("copy", seqType(type), nativeType(type.element),
                    num(program.tag(type)), allocator, data, transfers.decoder(type.element)))
            }
            target.pointerResult -> {
                // Return the original Kotlin handle, including its GC owner and
                // lifetime. A foreign pointer cannot acquire Kotlin ownership.
                val address = save(invoke("@intFromPtr", raw))
                var selected: Z = flow.fault(ThrowableTypes.argument)
                for (i in target.aliases.reversed()) {
                    selected = ZIf(address.eq(invoke("@intFromPtr", args[i])), values[i], selected).group()
                }
                if (result.nullable) ZIf(address.eq(num(0)), id("kzt_Ref").dot("none"), selected).group() else selected
            }
            result.text -> {
                val copy = bridge.call("string", id(result.element), allocator, raw)
                if (result.utf8) io(copy, ThrowableTypes.argument) else flow.allocate(copy)
            }
            target.copiesResult -> {
                val data = if (result.shape == ZigShape.ARRAY) save(raw).addr() else raw
                flow.allocate(bridge.call("array", element(result), seqType(e.type as SequenceType), num(program.tag(e.type)), allocator, data))
            }
            fn.result is RecordType -> fromZig(fn.result, save(raw))
            else -> raw
        }
        body += leave(outer, converted)
        ZBlock(body, outer).group()
    }
}
