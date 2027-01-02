pub fn increment(values: []i32) void {
    for (values) |*value| value.* +%= 1;
}

pub fn reverse(pair: [2]i32) [2]i32 {
    return .{ pair[1], pair[0] };
}

pub fn double(value: *i32) void {
    value.* *%= 2;
}

pub fn byteCount(text: []const u8) usize {
    return text.len;
}

pub fn prefix(text: []const u16, n: usize) ![]const u16 {
    if (n > text.len) return error.Bounds;
    return text[0..n];
}
