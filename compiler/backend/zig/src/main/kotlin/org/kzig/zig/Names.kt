package org.kzig.zig

private val keywords = """
    addrspace align allowzero and anyframe anytype asm async await break callconv catch
    comptime const continue defer else enum errdefer error export extern fn for if inline
    linksection noalias noinline nosuspend opaque or orelse packed pub resume return
    struct suspend switch test threadlocal try union unreachable usingnamespace var
    volatile while true false null undefined void bool type anyerror anyopaque noreturn usize isize
    comptime_int comptime_float c_char c_short c_int c_long c_longlong c_ushort c_uint c_ulong c_ulonglong
    f16 f32 f64 f80 f128
""".trim().split(Regex("\\s+")).toSet()
private val integerType = Regex("[ui][0-9]+")
private val identifier = Regex("[a-zA-Z_][a-zA-Z_0-9]*")

internal fun name(raw: String): String {
    if (raw.matches(identifier) && !raw.matches(integerType) && raw !in keywords && raw != "_") return raw
    return "@\"" + raw.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""
}

/** Zig string literal for diagnostic metadata. */
internal fun quoted(text: String): String = buildString {
    append('"')
    text.forEach {
        when (it) {
            '\\', '"' -> append('\\').append(it)
            in '\u0000'..'\u001f', '\u007f' -> append("\\x").append(it.code.toString(16).padStart(2, '0'))
            else -> append(it)
        }
    }
    append('"')
}
