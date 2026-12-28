package org.kzig.zig

import org.kzig.ir.*

internal fun Program.tag(target: KType): Int {
    val index = dynamicTypes.indexOf(target)
    require(index >= 0) { "missing dynamic type ${target.name}" }
    return index + 1
}

internal fun Program.unpack(target: KType, value: String): String {
    if (target.byReference) return "kzt_Ref{ .bits = @intFromPtr(($value).ptr) }"
    return "kzt_cast(*${type(target)}, $value, ${tag(target)}).*"
}

internal fun Program.test(target: KType, value: String): String {
    if (target == ANY) return "(($value).tag != 0)"
    val tags = if (target is DynamicType) dynamicTypes.filterIsInstance<RecordType>().filter { target in it.interfaces }
    else listOf(target)
    return tags.joinToString(" or ", "(", ")") { "($value).tag == ${tag(it)}" }.takeUnless { tags.isEmpty() }
        ?: "false"
}

internal fun Program.dynamicHelpers(): List<String> = buildList {
    addAll(runtime("memory/dynamic").lines())
    if (usesSequences) addAll(runtime("stdlib/list_view").lines())
    add("fn kzt_cast(comptime T: type, value: kzt_Dyn, tag: usize) T {")
    add("    if (value.tag != tag) @trap();")
    add("    value.kztTransfer();")
    add("    return @ptrCast(@alignCast(value.ptr.?));")
    add("}")
    add("fn kzt_identical(a: kzt_Dyn, b: kzt_Dyn) bool {")
    add("    if (a.tag != b.tag) return false;")
    val enums = dynamicTypes.filterIsInstance<RecordType>().filter { it.enumeration }
    if (enums.isNotEmpty()) {
        val cases = enums.joinToString(" or ") { "a.tag == ${tag(it)}" }
        add("    if ($cases) return kzt_equal(a, b);")
    }
    add("    return a.ptr == b.ptr;")
    add("}")
    add("fn kzt_equal(a: kzt_Dyn, b: kzt_Dyn) bool {")
    add("    if (a.tag != b.tag) return false;")
    add("    if (a.ptr == b.ptr) return true;")
    add("    return switch (a.tag) {")
    for (type in dynamicTypes) {
        val eq = equality(type, unpack(type, "a"), unpack(type, "b"), false)
        add("        ${tag(type)} => $eq,")
    }
    add("        else => false,")
    add("    };")
    add("}")
    add("fn kzt_dynamic_hash(item: kzt_Dyn) i32 {")
    add("    return switch (item.tag) {")
    add("        0 => 0,")
    for (type in dynamicTypes) {
        add("        ${tag(type)} => ${hashCodeOf(type, unpack(type, "item"))},")
    }
    add("        else => unreachable,")
    add("    };")
    add("}")
}
