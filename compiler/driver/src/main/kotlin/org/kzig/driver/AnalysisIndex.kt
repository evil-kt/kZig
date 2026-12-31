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
        val instance = if (record.identity) program.objectLayout(record) else null
        val implicit = record.cLayout && !record.explicitC
        val kind = if (record.enumeration) "enum" else if (record.identity) "identity" else "value"
        val mode = if (record.cLayout) "C" else "adaptive"
        val fields = layout.physical.map {
            linkedMapOf("name" to it.name, "type" to it.type.name, "offset" to layout.offsets.getValue(it),
                "path" to it.path.map { f -> f.name })
        }
        val label = "$kind · $mode · ${instance?.size ?: layout.size} B"
        val detail = buildString {
            appendLine("${record.qualifiedName} · ${target.name}")
            if (instance != null) {
                appendLine("Type ID ${instance.typeId}, header ${instance.headerSize} B, payload @ ${instance.payloadOffset}")
                appendLine("Object size ${instance.size}, alignment ${instance.alignment}, GC offsets ${instance.scan}")
                append("Payload ")
            }
            appendLine("Size ${layout.size}, alignment ${layout.alignment}, stride ${layout.size}")
            if (record in program.monitorTypes) appendLine("Per-object monitor after the payload")
            record.cReason?.let { appendLine(it) }
            layout.physical.forEach { appendLine("${it.name} @ ${layout.offsets.getValue(it)}") }
            append("GC reference offsets ${layout.scan}")
        }
        if (implicit) hint(record.source, "constraint", "@CStruct", detail, before = true)
        if (record.atomic == null) hint(record.source, "layout", label, detail)
        linkedMapOf(
            "name" to record.qualifiedName, "kind" to kind, "layout" to mode, "implicitCStruct" to implicit,
            "cause" to record.cReason, "size" to layout.size, "alignment" to layout.alignment, "fields" to fields,
            "scan" to layout.scan, "location" to record.source, "monitor" to (record in program.monitorTypes),
            "atomic" to record.atomic?.name, "objectLayout" to instance, "mustAuto" to record.mustAuto,
            "inlineDepths" to record.fields.filter { it.inlineDepth != null }.associate { it.name to it.inlineDepth },
        )
    }
    val witnesses = program.escapeTraces()
    for (summary in program.genericSummaries) {
        val declaration = summary.declaration
        val count = summary.implementations?.let { "$it implementations" }
            ?: summary.layouts?.let { "$it layouts" } ?: "expanded at call sites"
        val detail = buildString {
            appendLine(declaration.name)
            for (p in declaration.parameters) {
                appendLine("${p.lower ?: "Nothing"} <: ${p.name} <: ${p.upper.joinToString(" & ")} (${p.policy})")
                summary.ranges[p.name]?.let { appendLine("Size ${it.minSize}..${it.maxSize}, alignment ${it.minAlign}..${it.maxAlign}") }
            }
            summary.storage?.let { appendLine("Record size ${it.minSize}..${it.maxSize}") }
            append(count)
        }
        hint(declaration.source, "effects", "${summary.instances} instances · $count", detail)
    }
    val signatures = program.logicalFunctions.distinctBy { it.symbol }.groupBy { it.implementation }
    val functions = program.functions.flatMap { fn ->
        (signatures[fn.symbol] ?: listOf(null)).map { logical -> fn to logical }
    }.map { (fn, logical) ->
        val witness = witnesses[fn.symbol]
        val effects = program.effects.getValue(fn.symbol)
        val implementation = fn.symbol
        val storage = buildList {
            if (fn.stackSlots.isNotEmpty()) add("stack")
            if (effects.promoted.isNotEmpty()) add("caller storage")
            if (fn.temporary) add("temporary region")
            else if (fn.symbol in program.allocatorUsers) add("context allocator")
        }
        val label = (listOf(effects.escape.name) + storage).joinToString(" · ")
        hint(fn.location, "effects", label, buildString {
            appendLine(fn.sourceName)
            if (fn.instance != null) appendLine("Implementation $implementation")
            witness?.let { appendLine("via ${it.render()}") }
            appendLine(effects.describe())
            if (fn.constraints.isNotEmpty()) appendLine("Constraints ${fn.constraints.map { it.kind.annotation }}")
            if (fn.requiresNonGc.isNotEmpty()) appendLine("Requires non-GC storage ${fn.requiresNonGc}")
            if (fn.requiresNonShared.isNotEmpty()) appendLine("Requires non-shared storage ${fn.requiresNonShared}")
            if (fn.requiresNonRoot.isNotEmpty()) appendLine("Requires non-root references ${fn.requiresNonRoot}")
            appendLine("Stack slots ${fn.stackSlots}")
            append("Calls ${fn.calls.sorted().joinToString()}")
        })
        linkedMapOf(
            "name" to fn.sourceName, "escapePath" to witness?.steps,
            "symbol" to (logical?.symbol ?: fn.symbol), "location" to fn.location, "effects" to effects, "calls" to fn.calls.sorted(),
            "implementation" to implementation,
            "typeArguments" to (logical?.instance ?: fn.instance)?.arguments?.map { it.describeType() },
            "readOffset" to program.fieldReaders[implementation],
            "constraints" to fn.constraints.map { it.kind.annotation }, "requiresNonGc" to fn.requiresNonGc,
            "requiresNonShared" to fn.requiresNonShared,
            "requiresNonRoot" to fn.requiresNonRoot,
            "storage" to storage, "stackSlots" to fn.stackSlots, "fallible" to (fn.symbol in program.throwing),
        )
    }
    val sources = request.sources.sortedWith(compareBy(SourceInput::module, SourceInput::path)).map {
        linkedMapOf(
            "path" to it.path, "module" to it.module, "projectPath" to it.projectPath,
            "sha256" to MessageDigest.getInstance("SHA-256").digest(it.text.toByteArray()).toHexString(),
        )
    }
    val runtimeTypes = program.typeIds.map { (type, id) ->
        linkedMapOf("id" to id, "type" to if (type is RecordType) type.qualifiedName else type.name,
            "interfaces" to (type as? RecordType)?.interfaces?.map { it.name }?.sorted())
    }
    val index = linkedMapOf(
        "schema" to 1, "target" to target.name, "targetArch" to target.targetArch,
        "targetOS" to target.targetOS, "targetLib" to target.targetLib,
        "zigTarget" to target.zigTarget, "zigCpu" to target.zigCpu, "sources" to sources, "hints" to hints,
        "records" to classes, "functions" to functions, "capabilities" to program.capabilities,
        "runtimeTypes" to runtimeTypes, "interfaceIds" to program.interfaceIds.mapKeys { it.key.name },
        "generics" to program.genericSummaries,
        "genericDependencies" to program.genericDependencies,
        "specializationRegions" to program.specializationRegions,
        "regionSelection" to program.regionSelection?.takeIf { it.demand },
        "extractedRegions" to program.extractedRegions,
        "genericUses" to program.genericUses.map { use ->
            linkedMapOf("name" to use.declaration.name, "at" to use.at, "source" to use.declaration.source,
                "arguments" to use.arguments.map { it.describeType() }, "record" to use.record?.qualifiedName,
                "symbol" to use.symbol, "implementation" to use.symbol?.let { program.implementations[it] ?: it })
        },
        "specializations" to program.stats,
        "genericIR" to program.instantiations.takeIf { it.signatures > 0 },
        "sdk" to program.profile.sdkName, "coreFingerprint" to fingerprint, "sdkBindings" to bindings,
    )
    val json = GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create().toJson(index)
    return GeneratedFile(request.options.outputStem + ".kzig.json", json + "\n")
}
