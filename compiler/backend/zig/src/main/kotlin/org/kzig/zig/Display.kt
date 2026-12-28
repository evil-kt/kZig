package org.kzig.zig

import org.kzig.ir.*

/** Only programs that print through an erased boundary need a dispatcher.
 * Follow actual dynamic types and the primary fields used by data methods. */
internal fun Program.displayHelpers(): List<String> = buildList {
    addAll(runtime("stdlib/display").lines())
    val pending = linkedSetOf<RecordType>()
    fun literal(text: String) = "&[_]u16{ ${text.map { it.code }.joinToString()} }"
    fun show(t: KType, raw: String, indent: String) {
        val statement = when (t) {
            TextType -> "out.units(($raw).slice())"
            Scalar.USHORT -> "out.scalar(@as(u32, $raw))"
            is Scalar -> "out.scalar($raw)"
            is DynamicType -> "kzt_display_dynamic(out, $raw, depth + 1)"
            is RecordType if t.data || t.enumeration -> {
                pending += t
                "${name("kzt_display_${t.name}")}(out, $raw, depth + 1)"
            }
            is OptionalType -> {
                add("${indent}if (($raw).has) {")
                show(t.payload, "($raw).payload", "$indent    ")
                add("$indent} else try out.ascii(\"null\");")
                return
            }
            else -> "kzt_unsupported_display($raw)"
        }
        add("${indent}try $statement;")
    }
    add("fn kzt_unsupported_display(_: anytype) anyerror!void { return error.UnsupportedDisplay; }")
    add("fn kzt_display_dynamic(out: *kzt_Display, item: kzt_Dyn, depth: u8) anyerror!void {")
    add("    if (depth >= 32) return error.RecursiveDisplay;")
    add("    switch (item.tag) {")
    add("        0 => try out.ascii(\"null\"),")
    for (t in dynamicTypes) {
        add("        ${tag(t)} => {")
        show(t, unpack(t, "item"), "            ")
        add("        },")
    }
    add("        else => return error.UnsupportedDisplay,")
    add("    }")
    add("}")
    var index = 0
    while (index < pending.size) {
        val record = pending.elementAt(index++)
        val function = name("kzt_display_${record.name}")
        add("fn $function(out: *kzt_Display, item: ${type(record)}, depth: u8) anyerror!void {")
        add("    if (depth >= 32) return error.RecursiveDisplay;")
        if (record.enumeration) {
            add("    switch (item.ordinal) {")
            record.enumNames.forEachIndexed { i, label -> add("        $i => try out.units(${literal(label)}),") }
            add("        else => return error.UnsupportedDisplay,")
            add("    }")
        } else {
            if (record.identity) add("    if (item.bits == 0) return out.ascii(\"null\");")
            val simple = record.qualifiedName.substringBefore('<').substringAfterLast('.')
            add("    try out.units(${literal("$simple(")});")
            record.dataFields.forEachIndexed { i, field ->
                val prefix = if (i == 0) "" else ", "
                add("    try out.units(${literal("$prefix${field.name}=")});")
                show(field.type, fieldAccess(record, "item", field), "    ")
            }
            add("    try out.ascii(\")\");")
        }
        add("}")
    }
}
