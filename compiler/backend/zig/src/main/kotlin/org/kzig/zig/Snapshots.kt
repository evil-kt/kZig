package org.kzig.zig

import org.kzig.ir.*

internal fun Program.snapshotName(type: KType): String {
    val index = snapshotTypes.indexOf(type)
    check(index >= 0) { "missing snapshot plan for $type" }
    return "kzt_snapshot_$index"
}

internal fun Program.snapshotHelpers(): List<String> = buildList {
    if (snapshotTypes.isEmpty()) return@buildList
    addAll(runtime("memory/snapshot").lines())

    fun copy(t: KType, raw: String) = if (t.tracked()) "try ${snapshotName(t)}(plan, $raw)" else raw
    fun record(t: RecordType, src: String, dest: String) {
        for (field in t.fields) {
            val id = name(field.name)
            add("    $dest.$id = ${copy(field.type, "$src.$id")};")
        }
    }
    for ((i, t) in snapshotTypes.withIndex()) {
        val repr = type(t)
        add("fn ${snapshotName(t)}(plan: *kzt_Snapshot, input: $repr) anyerror!$repr {")
        when {
            t == TextType -> add("    return kzt_Text.owned(plan.destination, try plan.destination.dupe(u16, input.slice()));")
            t is OptionalType -> {
                add("    if (!input.has) return .none;")
                add("    return .some(${copy(t.payload, "input.payload")});")
            }
            t is RecordType && !t.identity -> {
                add("    var result: $repr = undefined;")
                record(t, "input", "result")
                add("    return result;")
            }
            else -> {
                val target = when (t) {
                    is RecordType -> name(t.name)
                    is SequenceType -> "kzt_Seq(${type(t.element)})"
                    else -> error("invalid snapshot target $t")
                }
                add("    if (input.bits == 0) return .none;")
                add("    if (plan.previous(input.addressOf())) |known| return known;")
                if (t is RecordType) {
                    add("    const result = try kzt_object($target, plan.destination, undefined);")
                } else {
                    add("    const size = input.ptr($target).size();")
                    add("    const result = kzt_sequence_handle(try $target.init(plan.destination, size, true));")
                }
                add("    try plan.schedule(.{ .source = input, .result = result, .fill = kzt_fill_$i });")
                add("    return result;")
                add("}")
                val nested = if (t is RecordType) t.layout.scan.isNotEmpty() else (t as SequenceType).element.tracked()
                val binding = if (nested) "plan" else "_"
                add("fn kzt_fill_$i($binding: *kzt_Snapshot, source: kzt_Ref, result: kzt_Ref) anyerror!void {")
                add("    const src = source.ptr($target);")
                add("    const dst = result.ptr($target);")
                if (t is RecordType) {
                    if (nested) record(t, "src", "dst") else add("    dst.* = src.*;")
                } else {
                    val element = (t as SequenceType).element
                    if (nested) {
                        add("    for (dst.items, 0..) |*item, index| {")
                        add("        item.* = ${copy(element, "src.items[index]")};")
                        add("    }")
                    } else add("    @memcpy(dst.items, src.items[0..src.len]);")
                    add("    dst.len = src.len;")
                }
            }
        }
        add("}")
    }
}
