package org.kzig.zig

import org.kzig.core.*
import org.kzig.ir.*
import org.kzig.ir.Function

class ZigEmitter {
    fun emit(program: Program, outputName: String): GeneratedFile {
        val lines = mutableListOf<String>()
        val mappings = mutableListOf<SourceMapping>()
        val target = program.profile.resolvedTarget
        if (target.name != "native") {
            val checks = buildList {
                if (target.zigArch == "native") add("(kzt_target.cpu.arch != .aarch64 and kzt_target.cpu.arch != .x86_64)")
                else add("kzt_target.cpu.arch != .${target.zigArch}")
                if (target.targetOS != "native") add("kzt_target.os.tag != .${target.targetOS}")
                target.zigAbi?.let { add("kzt_target.abi != .$it") }
            }
            lines += "comptime {"
            lines += "    const kzt_target = @import(\"builtin\").target;"
            lines += "    if (${checks.joinToString(" or ")})"
            lines += "        @compileError(\"kZig expects ${target.name}\");"
            if (target.targetLib == "none") {
                lines += "    if (@import(\"builtin\").link_libc)"
                lines += "        @compileError(\"kZig targetLib=none cannot be compiled with -lc\");"
            }
            if (target.targetArch == "armv8a") {
                lines += "    if (!@import(\"std\").Target.aarch64.featureSetHas(kzt_target.cpu.features, .v8a))"
                lines += "        @compileError(\"kZig expects armv8a, use -mcpu=${target.zigCpu} or a compatible CPU\");"
            }
            lines += "}"
        }
        if (program.entry != null || program.allocatorUsers.isNotEmpty() || program.usesSequences ||
            program.usesManual || program.usesRegions || program.usesText || program.monitorTypes.isNotEmpty()
        ) {
            lines += runtime("memory/context").lines()
            lines += runtime("platform/allocator").lines()
        }
        if (program.localGc) {
            lines += runtime("gc/heap").lines()
            val entry = runtime("gc/entry")
            lines += (if (program.profile.threads) entry else entry.replace("threadlocal var", "var")).lines()
        }
        if (program.sharedGc) {
            lines += runtime("gc/shared").lines()
            if ("weak-roots" in program.capabilities) {
                lines += runtime("gc/weak").lines()
                lines += runtime("gc/weak_entry").lines()
            }
            lines += runtime("gc/shared_entry").lines()
            if ("workers" in program.capabilities) lines += runtime("gc/worker_entry").lines()
        }
        if (program.usesOptional) lines += runtime("memory/optional").lines()
        if (program.usesText || program.entry != null) lines += runtime("stdlib/string").lines()
        if ("integer-parsing" in program.capabilities) lines += runtime("stdlib/integer").lines()
        if (program.entry != null) {
            lines += "const kzt_single_threaded = ${!program.profile.threads};"
            lines += runtime("platform/hosted").lines()
            if ("process-input" in program.capabilities) lines += runtime("platform/lines").lines()
        }
        if (program.usesSequences) lines += runtime("stdlib/sequence").lines()
        if ("process-arguments" in program.capabilities) lines += runtime("platform/arguments").lines()
        if ("workers" in program.capabilities) lines += runtime("experimental/workers").lines()
        if ("experimental-tasks" in program.capabilities) {
            lines += "const kzt_tasks = struct {"
            lines += runtime("experimental/task").prependIndent("    ").lines()
            lines += "};"
        }
        if (program.throwing.isNotEmpty()) {
            if (program.traces) {
                val trace = runtime("exception/trace")
                lines += (if (program.profile.threads) trace else trace.replace("threadlocal var", "var")).lines()
            }
            if ("sdk-diagnostics" in program.capabilities) lines += runtime("exception/sdk").lines()
            val flow = runtime("exception/flow")
            lines += (if (program.profile.threads) flow else flow.replace("threadlocal var", "var")).lines()
        }
        val hasObjects = program.records.any { it.identity }
        if (program.usesRefs || hasObjects || program.sharedGc || program.usesSequences) lines += runtime("memory/ref").lines()
        if (program.usesSequences || hasObjects && (program.allocatorUsers.isNotEmpty() || program.snapshotTypes.isNotEmpty())) lines += runtime("memory/object").lines()
        if (program.usesManual || program.usesRegions) lines += runtime("memory/region").lines()
        if (program.usesManual) lines += runtime("memory/manual").lines()
        if (program.monitorTypes.isNotEmpty()) {
            val types = program.monitorTypes.joinToString(" or ") { "T == ${name(it.name)}" }
            lines += "pub fn kzt_monitored(comptime T: type) bool { return $types; }"
            lines += runtime("memory/monitor").lines()
        }
        if (program.usesDynamic) lines += program.dynamicHelpers()
        if ("erased-text" in program.capabilities) lines += program.displayHelpers()
        for (record in program.records) {
            if (lines.isNotEmpty()) lines += ""
            lines += recordDefinition(record)
        }
        lines += program.snapshotHelpers()
        // Helpers and record definitions share the outer namespace. Source
        // names cannot shadow runtime locals such as "a", "result" or "roots".
        val grouped = lines.isNotEmpty()
        if (grouped) lines += "const kzt_program = struct {"
        val start = lines.size
        for (function in program.functions) {
            for (task in function.tasks) lines += taskFrame(program, function, task)
            if (lines.isNotEmpty()) lines += ""
            val location = function.location
            val path = location.path.replace('\\', '/').replace('\n', '_').replace('\r', '_')
            lines += "// $path:${location.start.line}"
            mappings += SourceMapping(lines.size + 1, location)
            lines += emitFunction(function, program)
        }
        if (grouped) {
            for (i in start until lines.size) if (lines[i].isNotBlank()) lines[i] = "    " + lines[i]
            lines += "};"
            lines += "comptime { _ = kzt_program; }"
        }
        val entry = program.entry
        if (entry != null) {
            if (entry.symbol in program.throwing) lines += program.reportUnhandled()
            lines += ""
            lines += "pub fn main(init: kzt_std.process.Init) u8 {"
            lines += "    kzt_io = init.io;"
            lines += "    kzt_io_allocator = init.gpa;"
            val binding = if (entry.result == Scalar.INT) "const kzt_status = " else ""
            val input = if (entry.parameters.isEmpty()) "" else "init"
            lines += "    ${binding}kzt_program.${entry.symbol}($input);"
            if (entry.symbol in program.throwing) {
                lines += "    if (kzt_error_code != 0) return 1;"
            }
            lines += if (entry.result == Scalar.INT) "    return @truncate(@as(u32, @bitCast(kzt_status)));" else "    return 0;"
            lines += "}"
        }
        return GeneratedFile(outputName, lines.joinToString("\n", postfix = "\n"), mappings)
    }

    private fun emitFunction(fn: Function, program: Program): List<String> = buildList {
        val writer = BodyWriter(program, fn)
        val throwing = fn.symbol in program.throwing
        val wrapped = throwing && fn.linkage == Linkage.EXPORT
        val body = writer.statements(fn.body)
        val prologue = writer.frame(fn.parameters)
        val usesRoot = writer.usesRootAllocator || fn.parameters.any { it.promoted }
        val allocator = fn.symbol in program.allocatorArguments
        check(!usesRoot || allocator) { "missing caller allocator for ${fn.symbol}" }
        val args = mutableListOf<String>()
        if (allocator && (fn.linkage == Linkage.INTERNAL || wrapped)) {
            val binding = if (usesRoot) "kzt_ctx" else "_"
            args += "$binding: kzt_std.mem.Allocator"
        }
        args += fn.parameters.mapIndexed { index, it ->
            val binding = when {
                fn.linkage != Linkage.EXTERNAL && !it.read -> "_"
                it.promoted -> "kzt_arg_$index"
                else -> name(it.name)
            }
            val pointer = if (it.receiver && it.written) "*" else ""
            val repr = if (it.cBuffer) "${abiType(it)}, kzt_count_$index: i32"
                else if (fn.linkage == Linkage.EXTERNAL) abiType(it) else type(it.type)
            "$binding: $pointer$repr"
        }
        val target = if (wrapped) "kzt_body_${fn.symbol}" else fn.symbol
        val result = if (throwing) "kzt_Result(${if (fn.result == Scalar.NEVER) "void" else type(fn.result)})" else type(fn.result)
        val signature = "fn ${name(target)}(${args.joinToString()}) $result"
        if (fn.linkage == Linkage.EXTERNAL) {
            add("extern $signature;")
            return@buildList
        }
        if (wrapped) addAll(wrapper(fn, allocator, program))
        val modifier = if (fn.linkage == Linkage.EXPORT && !wrapped && !fn.entry) "export " else ""
        add("$modifier$signature {")
        if (usesRoot && fn.linkage == Linkage.EXPORT && !wrapped && !fn.entry) {
            add("    var kzt_heap = kzt_std.heap.ArenaAllocator.init(kzt_backing());")
            add("    defer kzt_heap.deinit();")
            add("    const kzt_ctx = kzt_heap.allocator();")
        }
        addAll(prologue.map { "    $it" })
        fn.parameters.forEachIndexed { index, p ->
            if (p.promoted) add("    const ${name(p.name)} = kzt_new(${type(p.type)}, kzt_ctx, kzt_arg_$index) catch return .{ .failure = kzt_error(10, null) };")
        }
        addAll(body.lines().filter { it.isNotEmpty() }.map { "    $it" })
        if (throwing && fn.result == Scalar.UNIT && !fn.body.terminates()) add("    return .{ .value = {} };")
        add("}")
    }

    private fun wrapper(fn: Function, allocator: Boolean, program: Program): List<String> = buildList {
        val processArgs = fn.entry && fn.parameters.isNotEmpty()
        val arguments = if (processArgs) "kzt_init: kzt_std.process.Init"
            else fn.parameters.joinToString { "${name(it.name)}: ${abiType(it)}" }
        val args = mutableListOf<String>()
        val public = if (fn.entry) "" else "export "
        add("${public}fn ${name(fn.symbol)}($arguments) ${type(fn.result)} {")
        add("    kzt_error_code = 0;")
        if (program.traces) add("    kzt_last_trace = .{};")
        if (program.sharedGc && allocator) {
            add("    var kzt_registration = kzt_Registration{};")
            add("    kzt_registration.enter();")
            add("    defer kzt_registration.leave();")
        }
        if (allocator && program.localGc && !fn.temporary) {
            add("    var kzt_heap: kzt_GC.Heap = undefined;")
            add("    var kzt_owner = kzt_Attachment{};")
            add("    kzt_owner.attach(&kzt_heap, ${program.profile.gcStress});")
            add("    defer kzt_owner.detach();")
            if (program.sharedGc) add("    kzt_thread.?.observeLocal(kzt_current.?);")
            args += "kzt_current.?.allocator()"
        } else if (allocator) {
            add("    var kzt_heap = kzt_std.heap.ArenaAllocator.init(kzt_backing());")
            add("    defer kzt_heap.deinit();")
            args += "kzt_heap.allocator()"
        }
        val fallback = when (fn.result) {
            Scalar.UNIT -> ""
            Scalar.BOOL -> " false"
            is RecordType -> " @import(\"std\").mem.zeroes(${type(fn.result)})"
            else -> " 0"
        }
        if (processArgs) {
            add("    const kzt_args = kzt_arguments(kzt_init, ${args.single()}) catch |kzt_failure| {")
            add("        kzt_error_code = if (kzt_failure == error.OutOfMemory) 10 else 4;")
            add("        kzt_report(kzt_error(kzt_error_code, null));")
            add("        return$fallback;")
            add("    };")
            args += "kzt_args"
        } else args += fn.parameters.mapIndexed { index, slot ->
            val ref = slot.type as? RefType ?: return@mapIndexed name(slot.name)
            val local = "kzt_foreign_$index"
            add("    var ${local}_storage: kzt_Ref.Descriptor = undefined;")
            add("    const $local = kzt_Ref.foreign(${type(ref.value)}, ${name(slot.name)}, ${ref.nullable}, &${local}_storage) catch {")
            add("        kzt_error_code = 4;")
            add("        return$fallback;")
            add("    };")
            local
        }
        add("    switch (${name("kzt_body_${fn.symbol}")}(${args.joinToString()})) {")
        add("        .value => |kzt_ok| { kzt_error_code = 0; return kzt_ok; },")
        add("        .failure => |kzt_ex| {")
        add("            kzt_error_code = kzt_ex.code;")
        if (program.traces) add("            kzt_last_trace = kzt_ex.trace;")
        if (fn.entry) add("            kzt_report(kzt_ex);")
        add("            return$fallback;")
        add("        },")
        add("    }")
        add("}")
        add("")
    }
}

private fun abiType(slot: Slot): String {
    val qualifier = if (slot.readOnly) "const " else ""
    if (slot.cBuffer) return "?[*]$qualifier${type((slot.type as SequenceType).element)}"
    val value = slot.type as? RefType ?: return type(slot.type)
    return "?*align(1) $qualifier${type(value.value)}"
}

internal fun type(type: KType): String = when (type) {
    TextType -> "kzt_Text"
    is OptionalType -> "kzt_Optional(${type(type.payload)})"
    is ExceptionType -> "kzt_Throwable"
    is RefType -> "kzt_Ref"
    is DynamicType -> "kzt_Dyn"
    is SequenceType -> "kzt_Ref"
    is RecordType -> if (type.identity) "kzt_Ref" else name(type.name)
    Scalar.UBYTE -> "u8"
    Scalar.USHORT -> "u16"
    Scalar.UINT -> "u32"
    Scalar.ULONG -> "u64"
    Scalar.BYTE -> "i8"
    Scalar.SHORT -> "i16"
    Scalar.CHAR -> "u16"
    Scalar.LONG -> "i64"
    Scalar.FLOAT -> "f32"
    Scalar.DOUBLE -> "f64"
    Scalar.INT -> "i32"
    Scalar.BOOL -> "bool"
    Scalar.UNIT -> "void"
    Scalar.NEVER -> "noreturn"
}

/** Print the borrowed message while the outer process frame is still alive. */
private fun Program.reportUnhandled(): List<String> = buildList {
    add("fn kzt_report(failure: kzt_Throwable) void {")
    add("    const kind: []const u8 = switch (failure.code) {")
    for (exception in exceptions) add("        ${exception.code} => ${quoted(exception.name)},")
    add("        else => \"Throwable\",")
    add("    };")
    add("    kzt_std.debug.print(\"uncaught kZig exception {d} ({s})\", .{failure.code, kind});")
    if ("sdk-diagnostics" in capabilities) {
        add("    if (kzt_sdk_message(failure, kzt_io_allocator) catch null) |text| {")
        add("        defer if (failure.detail != null) kzt_io_allocator.free(text.slice());")
    } else add("    if (failure.message) |text| {")
    add("        if (kzt_std.unicode.utf16LeToUtf8Alloc(kzt_io_allocator, text.slice())) |bytes| {")
    add("            defer kzt_io_allocator.free(bytes);")
    add("            kzt_std.debug.print(\" — {s}\", .{bytes});")
    add("        } else |_| {}")
    add("    }")
    add("    kzt_std.debug.print(\"\\n\", .{});")
    if (traces) {
        add("    for (failure.trace.frames[0..failure.trace.len]) |frame| {")
        add("        kzt_std.debug.print(\"    at {s} ({s}:{d}:{d})\\n\", .{frame.function, frame.file, frame.line, frame.column});")
        add("    }")
        add("    if (failure.trace.truncated) kzt_std.debug.print(\"    ... trace truncated\\n\", .{});")
    }
    add("}")
}
