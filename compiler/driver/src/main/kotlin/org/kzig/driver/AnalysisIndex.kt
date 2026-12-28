package org.kzig.driver

import com.google.gson.GsonBuilder
import org.kzig.core.*
import org.kzig.ir.*
import org.kzig.analysis.escapeTraces
import java.security.MessageDigest

/** Portable build snapshot. Never put source texts, host paths or K2 objects in it. */
internal fun analysisIndex(program: Program, request: CompilationRequest, bindings: List<SdkBinding>, fingerprint: String?): GeneratedFile {
    val target = program.profile.resolvedTarget
    val hints = mutableListOf<Map<String, Any?>>()
    fun hint(span: SourceSpan, kind: String, label: String, detail: String, before: Boolean = false) {
        hints += linkedMapOf(
            "source" to span.path, "module" to span.module, "line" to span.start.line, "column" to span.start.column,
            "kind" to kind, "label" to label, "detail" to detail, "before" to before,
        )
    }
    val classes = program.records.map { record ->
        val layout = record.layout
        val implicit = record.cLayout && !record.explicitC
        val kind = if (record.enumeration) "enum" else if (record.identity) "identity" else "value"
        val mode = if (record.cLayout) "C" else "adaptive"
        val fields = record.fields.map {
            linkedMapOf("name" to it.name, "type" to it.type.name, "offset" to layout.offsets.getValue(it))
        }
        val label = "$kind · $mode · ${layout.size} B"
        val detail = buildString {
            appendLine("${record.qualifiedName} · ${target.name}")
            appendLine("Size ${layout.size}, alignment ${layout.alignment}, stride ${layout.size}")
            if (record in program.monitorTypes) appendLine("Per-object monitor after the payload")
            record.cReason?.let { appendLine(it) }
            record.fields.forEach { appendLine("${it.name} @ ${layout.offsets.getValue(it)}") }
            append("GC reference offsets ${layout.scan}")
        }
        if (implicit) hint(record.source, "constraint", "@CStruct", detail, before = true)
        if (record.atomic == null) hint(record.source, "layout", label, detail)
        linkedMapOf(
            "name" to record.qualifiedName, "kind" to kind, "layout" to mode, "implicitCStruct" to implicit,
            "cause" to record.cReason, "size" to layout.size, "alignment" to layout.alignment, "fields" to fields,
            "scan" to layout.scan, "location" to record.source, "monitor" to (record in program.monitorTypes),
            "atomic" to record.atomic?.name,
        )
    }
    val witnesses = program.escapeTraces()
    val functions = program.functions.map { fn ->
        val witness = witnesses[fn.symbol]
        val effects = program.effects.getValue(fn.symbol)
        val storage = buildList {
            if (fn.stackSlots.isNotEmpty()) add("stack")
            if (effects.promoted.isNotEmpty()) add("caller storage")
            if (fn.temporary) add("temporary region")
            else if (fn.symbol in program.allocatorUsers) add("context allocator")
        }
        val label = (listOf(effects.escape.name) + storage).joinToString(" · ")
        hint(fn.location, "effects", label, buildString {
            appendLine(fn.sourceName)
            witness?.let { appendLine("via ${it.render()}") }
            appendLine(effects.describe())
            appendLine("Stack slots ${fn.stackSlots}")
            append("Calls ${fn.calls.sorted().joinToString()}")
        })
        linkedMapOf(
            "name" to fn.sourceName, "escapePath" to witness?.steps,
            "symbol" to fn.symbol, "location" to fn.location, "effects" to effects, "calls" to fn.calls.sorted(),
            "storage" to storage, "stackSlots" to fn.stackSlots, "fallible" to (fn.symbol in program.throwing),
        )
    }
    val sources = request.sources.sortedWith(compareBy(SourceInput::module, SourceInput::path)).map {
        linkedMapOf(
            "path" to it.path, "module" to it.module, "projectPath" to it.projectPath,
            "sha256" to MessageDigest.getInstance("SHA-256").digest(it.text.toByteArray()).toHexString(),
        )
    }
    val index = linkedMapOf(
        "schema" to 1, "target" to target.name, "targetArch" to target.targetArch,
        "targetOS" to target.targetOS, "targetLib" to target.targetLib,
        "zigTarget" to target.zigTarget, "zigCpu" to target.zigCpu, "sources" to sources, "hints" to hints,
        "records" to classes, "functions" to functions, "capabilities" to program.capabilities,
        "sdk" to program.profile.sdkName, "coreFingerprint" to fingerprint, "sdkBindings" to bindings,
    )
    val json = GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create().toJson(index)
    return GeneratedFile(request.options.outputName.removeSuffix(".zig") + ".kzig.json", json + "\n")
}
