// Optional bounded source-site trace. Every site and string is constant
// program data. No allocator, unwinder or symbol lookup on the failure path.
const kzt_Site = struct {
    function: [*:0]const u8,
    file: [*:0]const u8,
    line: u32,
    column: u32,
};

pub const kzt_Trace = struct {
    frames: [16]*const kzt_Site = undefined,
    len: u32 = 0,
    truncated: bool = false,
};

pub threadlocal var kzt_last_trace = kzt_Trace{};

pub fn kzt_note(input: kzt_Throwable, comptime site: kzt_Site, comptime initial: bool) kzt_Throwable {
    if (initial and input.trace.len != 0) return input;
    var output = input;
    const trace = &output.trace;
    if (trace.len == trace.frames.len) {
        trace.truncated = true;
    } else {
        trace.frames[trace.len] = &site;
        trace.len += 1;
    }
    return output;
}

export fn kzig_last_trace_size() u32 {
    return if (kzt_error_code == 0) 0 else kzt_last_trace.len;
}

export fn kzig_last_trace_truncated() bool {
    return kzt_error_code != 0 and kzt_last_trace.truncated;
}

export fn kzig_trace_function(i: u32) ?[*:0]const u8 {
    return if (i < kzig_last_trace_size()) kzt_last_trace.frames[i].function else null;
}

export fn kzig_trace_file(i: u32) ?[*:0]const u8 {
    return if (i < kzig_last_trace_size()) kzt_last_trace.frames[i].file else null;
}

export fn kzig_trace_line(i: u32) u32 {
    return if (i < kzig_last_trace_size()) kzt_last_trace.frames[i].line else 0;
}

export fn kzig_trace_column(i: u32) u32 {
    return if (i < kzig_last_trace_size()) kzt_last_trace.frames[i].column else 0;
}
