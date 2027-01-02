package org.kzig.zig

import org.kzig.ir.Program
import org.kzig.ir.hasOverloads
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.*
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption.*
import java.security.MessageDigest

/** Runtime composition depends only on selected services and TLS, never on
 * application declarations, layouts, file names or type numbers. */
internal class RuntimePlan(val threads: Boolean, val units: List<String>) {
    val key get() = (if (threads) "mt:" else "st:") + units.joinToString(",")
    fun source(): String = units.joinToString("\n") { path ->
        val single = if (threads) null else javaClass.getResource("/runtime-st/$path.zig")
        val source = requireNotNull(single ?: javaClass.getResource("/runtime/$path.zig")).readText().trimEnd()
        if (path.startsWith("zig/")) "pub const kzt_${path.replace('/', '_')} = struct {\n$source\n};" else source
    }

    companion object {
        private val allowed = setOf(
            "stdlib/overload", "stdlib/closure", "stdlib/zig_closure", "stdlib/c_callback", "memory/context", "platform/allocator", "gc/heap", "gc/entry", "gc/handles", "gc/shared", "gc/weak", "gc/weak_entry",
            "gc/shared_entry", "gc/worker_entry", "memory/optional", "stdlib/string", "stdlib/integer",
            "platform/hosted", "platform/lines", "stdlib/sequence", "platform/arguments", "experimental/workers",
            "experimental/task", "exception/trace", "exception/sdk", "exception/cause", "exception/flow", "memory/ref", "memory/header",
            "memory/object", "memory/region", "memory/manual", "memory/monitor", "memory/dynamic", "stdlib/list_view",
            "stdlib/display", "memory/snapshot", "memory/repack", "stdlib/interop", "stdlib/zig_values", "zig/utf16",
        )
        fun decode(key: String): RuntimePlan {
            require(key.startsWith("mt:") || key.startsWith("st:")) { "unknown Runtime profile" }
            val units = key.drop(3).takeIf(String::isNotEmpty)?.split(',').orEmpty()
            require(units.distinct() == units && units.all { it in allowed }) { "unknown or duplicate Runtime unit" }
            return RuntimePlan(key.startsWith("mt:"), units)
        }
    }
}

internal fun Program.runtimePlan() = RuntimePlan(profile.threads, buildList {
    if (kotlinModules.values.any { it.functions.hasOverloads() || it.classes.any { c -> c.members.hasOverloads() } })
        add("stdlib/overload")
    if (functions.any { it.cLambda }) add("stdlib/c_callback")
    if (functions.any { it.captures.isNotEmpty() && !it.persistentCallback }) add("stdlib/closure")
    if ("zig-closures" in capabilities) add("stdlib/zig_closure")
    val objects = records.any { it.identity }
    val transfers = functions.any { it.zigImport?.transfers != null }
    if (localGc || entry != null || allocatorUsers.isNotEmpty() || usesSequences || usesManual || usesRegions ||
        usesText || usesDynamic || monitorTypes.isNotEmpty() || transfers) {
        add("memory/context")
        add("platform/allocator")
    }
    if (localGc) {
        add("gc/heap")
        add("gc/entry")
        if ("managed-exports" in capabilities || "zig-closures" in capabilities) add("gc/handles")
    }
    if (sharedGc) {
        add("gc/shared")
        if ("weak-roots" in capabilities) {
            add("gc/weak")
            add("gc/weak_entry")
        }
        add("gc/shared_entry")
        if ("workers" in capabilities) add("gc/worker_entry")
    }
    val imports = functions.mapNotNull { it.zigImport }
    if (imports.any { it.hasStorage || it.projected && usesSequences }) add("stdlib/interop")
    if (transfers) add("stdlib/zig_values")
    addAll(imports.filter { it.bundled }.map { it.file }.distinct().sorted())
    if (usesOptional) add("memory/optional")
    if (usesText || entry != null) add("stdlib/string")
    if ("integer-parsing" in capabilities) add("stdlib/integer")
    if (entry != null) {
        add("platform/hosted")
        if ("process-input" in capabilities) add("platform/lines")
    }
    if (usesSequences) add("stdlib/sequence")
    if ("process-arguments" in capabilities) add("platform/arguments")
    if ("workers" in capabilities) add("experimental/workers")
    if ("experimental-tasks" in capabilities) add("experimental/task")
    if (throwing.isNotEmpty() || "exceptions" in capabilities) {
        if (traces) add("exception/trace")
        if ("sdk-diagnostics" in capabilities) add("exception/sdk")
        if ("exception-causes" in capabilities) add("exception/cause")
        add("exception/flow")
    }
    if (usesRefs || objects || sharedGc || usesSequences || usesDynamic || transfers) add("memory/ref")
    if (objects || usesSequences || usesDynamic || usesManual || sharedGc) add("memory/header")
    if (usesSequences || usesDynamic || objects && (allocatorUsers.isNotEmpty() || snapshotTypes.isNotEmpty()))
        add("memory/object")
    if (usesManual || usesRegions) add("memory/region")
    if (usesManual) add("memory/manual")
    if (monitorTypes.isNotEmpty()) add("memory/monitor")
    if (usesDynamic) {
        add("memory/dynamic")
        if (usesSequences) add("stdlib/list_view")
    }
    if ("erased-text" in capabilities) add("stdlib/display")
    if (snapshotTypes.isNotEmpty()) add("memory/snapshot")
    if (implementations.isNotEmpty()) add("memory/repack")
})

/** Publish immutable Runtime source once. Keep its inode and mtime on hits,
 * allowing Zig's ordinary ZIR reader to reopen it directly. */
@Synchronized
fun runtimeModule(key: String, cache: Path): Path? {
    val plan = RuntimePlan.decode(key)
    if (plan.units.isEmpty()) return null
    val bytes = (plan.source() + "\n").toByteArray()
    val hash = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
    val directory = Files.createDirectories(cache.resolve(hash))
    val file = directory.resolve("kzig_runtime.zig")
    fun valid() = Files.isRegularFile(file) && Files.size(file) == bytes.size.toLong() &&
        Files.readAllBytes(file).contentEquals(bytes)
    if (valid()) return file
    FileChannel.open(directory.resolve("publish.lock"), CREATE, WRITE).use { channel ->
        channel.lock().use {
            // A second cold compiler must not replace the winner's inode.
            if (valid()) return file
            val temp = Files.createTempFile(directory, ".runtime-", ".tmp")
            try {
                Files.write(temp, bytes)
                Files.move(temp, file, ATOMIC_MOVE, REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(temp)
            }
        }
    }
    return file
}

// Runtime names are reserved by lowering. Only references to globals are qualified.
internal val runtimeSymbols = setOf(
    "kzt_Overload", "kzt_Managed", "kzt_ZigClosure", "kzt_Closure", "kzt_CClosure", "kzt_std", "kzt_new", "kzt_backing", "kzt_current", "kzt_Attachment",
    "kzt_GC", "kzt_world", "kzt_thread", "kzt_Registration", "kzt_checkpoint",
    "kzt_register_root", "kzt_open_root", "kzt_release_root", "kzt_shared_collect", "kzt_shared_live",
    "kzt_transfer", "kzt_Pause", "kzt_make_weak", "kzt_open_weak", "kzt_release_weak",
    "kzt_Optional", "kzt_Text", "kzt_parseInteger", "kzt_io", "kzt_io_allocator",
    "kzt_write", "kzt_nanos", "kzt_readLine", "kzt_Seq", "kzt_int_table",
    "kzt_arguments", "kzt_parallel", "kzt_last_trace", "kzt_note", "kzt_sdk_error",
    "kzt_sdk_message", "kzt_Throwable", "kzt_error_code", "kzt_error", "kzt_Result",
    "kzt_MaybeThrowable", "kzt_with_cause", "kzt_cause",
    "kzt_Flow", "kzt_Ref", "kzt_borrow", "kzt_Header", "kzt_Payload",
    "kzt_data", "kzt_object", "kzt_object_handle", "kzt_sequence_handle", "kzt_trace",
    "kzt_manualAllocator", "kzt_buffer", "kzt_manualAlloc", "kzt_attach", "kzt_manualFree",
    "kzt_manualObject", "kzt_manualObjectFree", "kzt_Guard", "kzt_Box", "kzt_Dyn",
    "kzt_list_view", "kzt_Display", "kzt_Snapshot", "kzt_repack", "kzt_tasks",
    "kzt_TypeInfo", "kzt_cast", "kzt_unsupported_display", "kzt_Zig", "kzt_ZigValues", "kzt_zig_utf16",
)
