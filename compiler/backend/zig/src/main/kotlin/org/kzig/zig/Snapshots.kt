package org.kzig.zig

import org.kzig.ir.*
import org.kzig.zig.ZigNode.*

internal fun Program.snapshotName(type: KType): String {
    val index = snapshotTypes.indexOf(type)
    check(index >= 0) { "missing snapshot plan for $type" }
    return "kzt_snapshot_$index"
}

internal fun Program.snapshotHelpers(): List<Z> = buildList {
    val plan = id("plan")
    val src = id("src")
    val dst = id("dst")
    val input = id("input")
    val dest = plan.dot("destination")
    val result = id("result")
    val ref = id("kzt_Ref")
    val snapshot = ZPtr(id("kzt_Snapshot"))
    fun copy(t: KType, raw: Z) = if (t.tracked()) invoke(snapshotName(t), plan, raw).tried() else raw
    fun record(t: RecordType, from: Z, to: Z) = t.layout.physical.map { field ->
        val n = name(field.name)
        to.dot(n).assign(copy(field.type, from.dot(n)))
    }
    for ((i, t) in snapshotTypes.withIndex()) {
        val repr = ty(t)
        val lines = mutableListOf<Z>()
        val fill = mutableListOf<Z>()
        var binding = "plan"
        when {
            t == TextType -> lines += ret(id("kzt_Text").call("owned", dest, dest.call("dupe", id("u16"), input.call("slice")).tried()))
            t is OptionalType -> {
                lines += ZIf(input.dot("has").not(), ret(tag("none")))
                lines += ret(tag("some")(copy(t.payload, input.dot("payload"))))
            }
            t is RecordType && !t.identity -> {
                lines += repr.undefinedVar("result")
                lines += record(t, input, result)
                lines += ret(result)
            }
            else -> {
                val target = when (t) {
                    is RecordType -> id(name(t.name))
                    is SequenceType -> seqType(t)
                    else -> error("invalid snapshot target $t")
                }
                lines += ZIf(input.dot("bits").eq(num(0)), ret(tag("none")))
                lines += ZIf(plan.dot("reuse_shared").op("and", input.call("domain").eq(tag("shared"))), ret(input))
                lines += ZIf(plan.call("previous", input.call("addressOf")), ret(id("known")), capture = "known")
                if (t is RecordType) {
                    lines += letZ("result", invoke("kzt_object", target, dest, id("undefined")).tried())
                } else {
                    lines += letZ("size", input.call("ptr", target).call("size"))
                    lines += letZ("result", invoke("kzt_sequence_handle", target.call("init", dest, id("size"), num(tag(t))).tried()))
                }
                lines += plan.call("schedule", fields("source" to input, "result" to result, "fill" to id("kzt_fill_$i"))).tried()
                lines += ret(result)
                val nested = if (t is RecordType) t.layout.scan.isNotEmpty() else (t as SequenceType).element.tracked()
                if (!nested) binding = "_"
                if (t is RecordType) {
                    fill += letZ("src", invoke("kzt_data", target, id("source")))
                    fill += letZ("dst", invoke("kzt_data", target, result))
                    if (nested) fill += record(t, src, dst) else fill += dst.deref().assign(src.deref())
                } else {
                    fill += letZ("src", id("source").call("ptr", target))
                    fill += letZ("dst", result.call("ptr", target))
                    val len = src.dot("meta").dot("len")
                    if (nested) {
                        val elem = copy((t as SequenceType).element, src.dot("items").at(id("index")))
                        fill += ForEach(dst.dot("items"), "*item", block(id("item").deref().assign(elem)), "index")
                    } else fill += invoke("@memcpy", dst.dot("items"), Index(src.dot("items"), num(0), len))
                    fill += dst.dot("meta").dot("len").assign(len)
                }
            }
        }
        add(ZFn("", snapshotName(t), listOf("plan" to snapshot, "input" to repr), id("anyerror").op("!", repr), ZBlock(lines)))
        if (fill.isNotEmpty()) add(ZFn("", "kzt_fill_$i", listOf(binding to snapshot, "source" to ref, "result" to ref),
            id("anyerror").op("!", id("void")), ZBlock(fill)))
    }
}
