package org.kzig.zig

import org.kzig.core.*
import org.kzig.ir.*
import org.kzig.zig.ZigNode.*

/** Source inspection and direct native builds consume exactly the same typed tree. */
class ZigEmitter {
    fun emit(program: Program, outputName: String): GeneratedFile =
        module(program, outputName, direct = false, inspect = false).single()
}

class ZigAstEmitter {
    fun direct(program: Program, outputName: String): GeneratedFile =
        module(program, outputName, direct = true, inspect = false).single()
    fun emit(program: Program, outputName: String): List<GeneratedFile> =
        module(program, outputName, direct = false, inspect = true)
}

private fun module(program: Program, name: String, direct: Boolean, inspect: Boolean): List<GeneratedFile> {
    val runtime = program.runtimePlan()
    val roots = program.declarations(runtime.units.isNotEmpty())
    return ZigTree(runtime, direct, inspect).emit(name, roots)
}

private fun Program.declarations(hasRuntime: Boolean): List<Z> = buildList {
    val target = profile.resolvedTarget
    if (target.name != "native") add(targetChecks(target))
    if (records.any { it.identity } || usesDynamic) addAll(typeTable())
    if (monitorTypes.isNotEmpty()) {
        val matches = monitorTypes.map { id("T").eq(id(name(it.name))) }.joined("or", false)
        add(ZFn("", "kzt_monitored", listOf("T" to id("type")), id("bool"), block(ret(matches)),
            comptime = setOf(0), public = true))
    }
    if (usesDynamic) addAll(dynamicHelpers())
    if ("erased-text" in capabilities) addAll(displayHelpers())
    for (record in records) addAll(recordDefinition(record))
    addAll(snapshotHelpers())
    addAll(zigValueAdapters())

    // Isolate user symbols from Runtime names and generated helper locals.
    val grouped = hasRuntime || isNotEmpty() || kotlinModules.isNotEmpty()
    val members = buildList<Z> {
        if (packageFields.isNotEmpty()) {
            val writer = AstBody(this@declarations, functions.first())
            for ((slot, initializer) in packageFields)
                add(Binding(slot.mutable, name(slot.name), ty(slot.type), writer.expression(requireNotNull(initializer))))
        }
        for (function in functions) {
            if (function.linkage == Linkage.ZIG) continue
            if (function.persistentCallback) {
                val fields = buildList {
                    // A nonzero payload gives even a capture-free closure a distinct GC identity.
                    add(FieldDecl("alive", id("bool"), bool(true)))
                    function.captures.forEachIndexed { i, slot ->
                        val type = ty(slot.type)
                        add(FieldDecl("p$i", if (slot.closureCell) ZPtr(type) else type))
                    }
                }
                add(letZ(environment(function.symbol), Container(fields)))
            } else if (function.captures.isNotEmpty()) {
                val fields = buildList {
                    function.captures.forEachIndexed { i, slot ->
                        add(FieldDecl("p$i", ZPtr(ty(slot.type), readOnly = !slot.written)))
                    }
                    if (function.symbol in throwing) add(FieldDecl("failure", ZPtr(id("kzt_MaybeThrowable"))))
                    if (function.symbol in allocatorArguments) add(FieldDecl("allocator", allocatorType()))
                }
                add(letZ(environment(function.symbol), Container(fields)))
                if (function.symbol in throwing) add(callbackEntry(function))
            }
            for (task in function.tasks) add(taskFrame(this@declarations, function, task))
            fun emit(view: ProjectedMethod?) {
                val emitted = lowerFunction(function, view)
                add(Located(emitted.first(), function.location, view == null))
                addAll(emitted.drop(1))
            }
            emit(null)
            for (view in projectedMethods.keys) if (view.symbol == function.symbol) emit(view)
        }
    }
    if (grouped) {
        add(letZ("kzt_program", Container(members)))
        add(Prefix("comptime", block(id("_").assign(id("kzt_program")))))
    } else addAll(members)
    if ("zig-closures" in capabilities) add(letZ("ZigClosure", id("kzt_ZigClosure")).copy(public = true))
    if (kotlinModules.isNotEmpty()) {
        for (module in kotlinModules.values) for (klass in module.classes)
            if (klass.record.zigHandle()) add(managedClass(klass))
        add(kotlinNamespace(grouped))
    }
    entry?.let {
        if (it.symbol in throwing) add(reportUnhandled())
        add(mainFunction(it))
    }
}

/** Save the first exception while a foreign function owns control. A
 * scalar zero is the ABI fallback until the synchronous call returns. */
private fun Program.callbackEntry(fn: PhysicalFunction): Z {
    val params = fn.parameters.mapIndexed { i, slot -> "x$i" to ty(slot.type) }
    val scope = closure(fn.symbol).call("get")
    val failure = scope.dot("failure")
    val fallback = ret(when (fn.result) {
        Scalar.UNIT -> null
        Scalar.BOOL -> bool(false)
        else -> num(0)
    })
    val args = buildList {
        if (fn.symbol in allocatorArguments) add(scope.dot("allocator"))
        params.forEach { add(id(it.first)) }
    }
    val save = failure.deref().assign(id("kzt_MaybeThrowable").call("some", id("ex")))
    val body = block(
        ZIf(failure.dot("has"), fallback),
        Switch(Invoke(name(fn.symbol), args), listOf(Case("value", "ok", ret(id("ok"))),
            Case("failure", "ex", block(save, fallback))), true),
    )
    return ZFn("", callbackName(fn.symbol), params, ty(fn.result), body)
}

private fun targetChecks(target: CompilationTarget): Z {
    val builtin = invoke("@import", string("builtin"))
    val actual = id("kzt_target")
    val cpu = actual.dot("cpu")
    val arch = cpu.dot("arch")
    val checks = buildList<Z> {
        if (target.zigArch == "native") add(arch.ne(tag("aarch64")).op("and", arch.ne(tag("x86_64"))).group())
        else add(arch.ne(tag(target.zigArch)))
        if (target.targetOS != "native") add(actual.dot("os").dot("tag").ne(tag(target.targetOS)))
        target.zigAbi?.let { add(actual.dot("abi").ne(tag(it))) }
    }
    return Prefix("comptime", ZBlock(buildList {
        add(letZ("kzt_target", builtin.dot("target")))
        add(checkLayout(checks.joined("or", false), "kZig expects ${target.name}"))
        if (target.targetLib == "none")
            add(checkLayout(builtin.dot("link_libc"), "kZig targetLib=none cannot be compiled with -lc"))
        if (target.targetArch == "armv8a") {
            val arm = invoke("@import", string("std")).dot("Target").dot("aarch64")
            add(checkLayout(arm.call("featureSetHas", cpu.dot("features"), tag("v8a")).not(),
                "kZig expects armv8a, use -mcpu=${target.zigCpu} or a compatible CPU"))
        }
    }))
}

private fun Program.lowerFunction(fn: PhysicalFunction, view: ProjectedMethod?): List<Z> = buildList {
    fieldReaders[fn.symbol]?.let { offset ->
        val scalar = ty(fn.result)
        val ptr = ZPtr(scalar, readOnly = true, alignment = num(1))
        val address = invoke("@intFromPtr", id("ref").call("ptr", id("u8"))).op("+", num(offset))
        add(ZFn("", name(fn.symbol), listOf("ref" to id("kzt_Ref")), scalar,
            block(letZ("field", invoke("@ptrFromInt", address), ptr), ret(id("field").deref()))))
        return@buildList
    }
    val writer = AstBody(this@lowerFunction, fn, view = view)
    val throwing = fn.symbol in throwing
    val wrapped = throwing && fn.linkage == Linkage.EXPORT
    val body = writer.statements(fn.body)
    val prologue = writer.frame(fn.parameters)
    val usesRoot = writer.usesRootAllocator || fn.parameters.any { it.promoted }
    val allocator = fn.symbol in allocatorArguments
    check(!usesRoot || allocator) { "missing caller allocator for ${fn.symbol}" }
    val args = mutableListOf<Pair<String, Z>>()
    if (fn.persistentCallback) {
        val parameter = if (fn.captures.isEmpty()) "_" else "kzt_environment"
        args += parameter to ZPtr(id(environment(fn.symbol)))
    }
    if (allocator && (fn.linkage == Linkage.INTERNAL || wrapped))
        args += (if (usesRoot) "kzt_ctx" else "_") to allocatorType()
    val external = fn.linkage == Linkage.EXTERNAL
    fn.parameters.forEachIndexed { index, slot ->
        val binding = when {
            !external && !slot.read -> "_"
            slot.promoted -> "kzt_arg_$index"
            else -> name(slot.name)
        }
        val repr = if (index == 0 && view != null) id(name(view.owner.name))
            else if (slot.cBuffer || external) abiType(slot) else ty(slot.type)
        args += binding to if (slot.receiver && slot.written) ZPtr(repr) else repr
        if (slot.cBuffer) args += "kzt_count_$index" to id("i32")
    }
    val target = if (view != null) projectedMethods.getValue(view)
        else if (wrapped) "kzt_body_${fn.symbol}" else fn.symbol
    val resultType = if (throwing) invoke("kzt_Result", if (fn.result == Scalar.NEVER) id("void") else ty(fn.result)) else ty(fn.result)
    if (wrapped) add(wrapper(fn, allocator))
    val modifier = when {
        external -> "extern"
        fn.extracted != null -> "noinline"
        fn.linkage == Linkage.EXPORT && !wrapped && !fn.entry -> "export"
        else -> ""
    }
    val block = if (external) null else ZBlock(buildList {
        if (usesRoot && fn.linkage == Linkage.EXPORT && !wrapped && !fn.entry) {
            addAll(heapPrologue())
            add(letZ("kzt_ctx", id("kzt_heap").call("allocator")))
        }
        if (sharedGc && fn.captures.isNotEmpty() && !fn.persistentCallback) {
            add(varZ("kzt_registration", record(id("kzt_Registration"), emptyList())))
            add(id("kzt_registration").call("enter"))
            add(defer(id("kzt_registration").call("leave")))
        }
        addAll(prologue)
        fn.parameters.forEachIndexed { index, p ->
            if (p.promoted) add(letZ(name(p.name),
                invoke("kzt_new", ty(p.type), id("kzt_ctx"), id("kzt_arg_$index"))
                    .catching(ret(result("failure", invoke("kzt_error", num(10), id("null")))))))
        }
        addAll(body)
        if (throwing && fn.result == Scalar.UNIT && !fn.body.terminates()) add(ret(result("value", UnitLiteral)))
    })
    add(ZFn(modifier, name(target), args, resultType, block))
}

internal fun allocatorType() = id("kzt_std").dot("mem").dot("Allocator")
private fun initType() = id("kzt_std").dot("process").dot("Init")
private fun heapPrologue() = listOf(
    varZ("kzt_heap", id("kzt_std").dot("heap").dot("ArenaAllocator").call("init", invoke("kzt_backing"))),
    defer(id("kzt_heap").call("deinit")),
)

private fun Program.wrapper(fn: PhysicalFunction, allocator: Boolean): Z {
    val processArgs = fn.entry && fn.parameters.isNotEmpty()
    val parameters = if (processArgs) listOf("kzt_init" to initType())
        else fn.parameters.map { name(it.name) to abiType(it) }
    val args = mutableListOf<Z>()
    val status = id("kzt_error_code")
    val trace = id("kzt_last_trace")
    val current = id("kzt_current").present()
    val fallback = ret(when (fn.result) {
        Scalar.UNIT -> null
        is ZigNative -> id("null")
        Scalar.BOOL -> bool(false)
        is RecordType -> invoke("@import", string("std")).dot("mem").call("zeroes", ty(fn.result))
        else -> num(0)
    })
    val items = buildList<Z> {
        add(status.assign(num(0)))
        if (traces) add(trace.assign(fields()))
        if (sharedGc && allocator) {
            val registration = id("kzt_registration")
            add(varZ("kzt_registration", record(id("kzt_Registration"), emptyList())))
            add(registration.call("enter"))
            add(defer(registration.call("leave")))
        }
        if (allocator && localGc && !fn.temporary) {
            add(id("kzt_GC").dot("Heap").undefinedVar("kzt_heap"))
            add(varZ("kzt_owner", record(id("kzt_Attachment"), emptyList())))
            add(id("kzt_owner").call("attach", id("kzt_heap").addr(), bool(profile.gcStress)))
            add(defer(id("kzt_owner").call("detach")))
            if (sharedGc) add(id("kzt_thread").present().call("observeLocal", current))
            args += current.call("allocator")
        } else if (allocator) {
            addAll(heapPrologue())
            args += id("kzt_heap").call("allocator")
        }
        if (processArgs) {
            val failure = block(status.assign(ZIf(id("kzt_failure").eq(err("OutOfMemory")), num(10), num(4))),
                invoke("kzt_report", invoke("kzt_error", status, id("null"))), fallback)
            val get = invoke("kzt_arguments", id("kzt_init"), num(tag(fn.parameters.single().type)), args.single())
            add(letZ("kzt_args", get.catching(failure, "kzt_failure")))
            args += id("kzt_args")
        } else fn.parameters.forEachIndexed { index, slot ->
            val ref = slot.type as? RefType
            if (ref == null) args += id(name(slot.name)) else {
                val local = "kzt_foreign_$index"
                val storage = "${local}_storage"
                add(id("kzt_Ref").dot("Descriptor").undefinedVar(storage))
                val pointer = id("kzt_Ref").call("foreign", ty(ref.value), id(name(slot.name)), bool(ref.nullable), id(storage).addr())
                add(letZ(local, pointer.catching(block(status.assign(num(4)), fallback))))
                args += id(local)
            }
        }
        val ex = id("kzt_ex")
        val failure = ZBlock(buildList {
            add(status.assign(ex.dot("code")))
            if (traces) add(trace.assign(ex.dot("trace")))
            if (fn.entry) add(invoke("kzt_report", ex))
            add(fallback)
        })
        add(Switch(Invoke(name("kzt_body_${fn.symbol}"), args), listOf(
            Case("value", "kzt_ok", block(status.assign(num(0)), ret(id("kzt_ok")))),
            Case("failure", "kzt_ex", failure),
        ), true))
    }
    return ZFn(if (fn.entry) "" else "export", name(fn.symbol), parameters, ty(fn.result), ZBlock(items))
}

internal fun abiType(slot: Slot): Z {
    if (slot.cBuffer) return Prefix("?", ZPtr(ty((slot.type as SequenceType).element), "[*]", slot.readOnly))
    val value = slot.type as? RefType ?: return ty(slot.type)
    return Prefix("?", ZPtr(ty(value.value), readOnly = slot.readOnly, alignment = num(1)))
}

internal fun ty(type: KType): Z = when (type) {
    is ZigNative -> projectionType(type)
    TextType -> id("kzt_Text")
    is OptionalType -> if (type.payload is ExceptionType) id("kzt_MaybeThrowable") else invoke("kzt_Optional", ty(type.payload))
    is ExceptionType -> id("kzt_Throwable")
    is RefType, is SequenceType -> id("kzt_Ref")
    is DynamicType -> id("kzt_Dyn")
    is RecordType -> id(if (type.identity) "kzt_Ref" else name(type.name))
    is Scalar -> id(type(type))
}

internal fun type(type: Scalar): String = when (type) {
    Scalar.UBYTE -> "u8"
    Scalar.USHORT, Scalar.CHAR -> "u16"
    Scalar.UINT -> "u32"
    Scalar.ULONG -> "u64"
    Scalar.BYTE -> "i8"
    Scalar.SHORT -> "i16"
    Scalar.LONG -> "i64"
    Scalar.FLOAT -> "f32"
    Scalar.DOUBLE -> "f64"
    Scalar.INT -> "i32"
    Scalar.BOOL -> "bool"
    Scalar.UNIT -> "void"
    Scalar.NEVER -> "noreturn"
}

private fun Program.mainFunction(entry: PhysicalFunction): ZFn {
    val init = id("init")
    val lines = buildList<Z> {
        add(id("kzt_io").assign(init.dot("io")))
        add(id("kzt_io_allocator").assign(init.dot("gpa")))
        val input = if (entry.parameters.isEmpty()) emptyList() else listOf(init)
        val call = Invoke(id("kzt_program").dot(entry.symbol), input)
        if (entry.result == Scalar.INT) add(letZ("kzt_status", call)) else add(call)
        if (entry.symbol in throwing) add(ZIf(id("kzt_error_code").ne(num(0)), ret(num(1))))
        add(ret(if (entry.result == Scalar.INT)
            invoke("@truncate", cast("u32", invoke("@bitCast", id("kzt_status")))) else num(0)))
    }
    return ZFn("", "main", listOf("init" to initType()), id("u8"), ZBlock(lines), public = true)
}

private fun Program.reportUnhandled(): ZFn {
    val hasCauses = "exception-causes" in capabilities
    val failure = id("failure")
    val trace = failure.dot("trace")
    val alloc = id("kzt_io_allocator")
    fun print(format: String, vararg args: Z) = id("kzt_std").dot("debug").call("print", string(format), tuple(args.toList()))
    val arms = exceptions.map { arm(num(it.code), string(it.name)) } + arm(null, string("Throwable"))
    val lines = buildList<Z> {
        add(letZ("kind", Switch(failure.dot("code"), arms, true), ZPtr(id("u8"), "[]", true)))
        val prefix = if (hasCauses) "" else "uncaught kZig exception "
        add(print("${prefix}{d} ({s})", failure.dot("code"), id("kind")))
        val sdk = "sdk-diagnostics" in capabilities
        val message = if (sdk) invoke("kzt_sdk_message", failure, alloc).catching(id("null")) else failure.dot("message")
        val slice = id("text").call("slice")
        val bytes = id("bytes")
        val convert = id("kzt_std").dot("unicode").call("utf16LeToUtf8Alloc", alloc, slice)
        add(ZIf(message, ZBlock(buildList {
            if (sdk) add(defer(ZIf(failure.dot("detail").ne(id("null")), alloc.call("free", slice))))
            add(ZIf(convert, block(defer(alloc.call("free", bytes)), print(" — {s}", bytes)), UnitLiteral, "bytes", "_"))
        }), capture = "text"))
        add(print("\n"))
        if (traces) {
            val frame = id("frame")
            val log = print("    at {s} ({s}:{d}:{d})\n", frame.dot("function"), frame.dot("file"), frame.dot("line"), frame.dot("column"))
            add(ForEach(Index(trace.dot("frames"), num(0), trace.dot("len")), "frame", block(log)))
            add(ZIf(trace.dot("truncated"), print("    ... trace truncated\n")))
        }
    }
    if (!hasCauses) return ZFn("", "kzt_report", listOf("failure" to id("kzt_Throwable")), id("void"), ZBlock(lines))
    // Walk immutable links without consuming a stack frame per nested cause.
    val parent = failure.dot("cause")
    val advance = listOf(
        ZIf(parent.eq(id("null")), ret()),
        failure.assign(parent.present().deref()),
        print("Caused by: "),
    )
    return ZFn("", "kzt_report", listOf("initial" to id("kzt_Throwable")), id("void"), block(
        varZ("failure", id("initial")),
        print("uncaught kZig exception "),
        While(bool(true), null, ZBlock(lines + advance)),
    ))
}
