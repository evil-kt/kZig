const model = @import("model.zig");
pub fn shift(item: model.Item, n: i32) model.Item {
    var result = item;
    result.pos.y += n;
    result.code = .high;
    return result;
}
pub fn identity(comptime T: type, value: T) T {
    return value;
}
pub fn infer(value: anytype) @TypeOf(value) {
    return value;
}
pub fn scale(comptime T: type, x: T, comptime factor: i32) T {
    return x * factor;
}
pub fn sizeOf(comptime T: type) usize {
    return @sizeOf(T);
}
pub fn reorder(comptime n: usize, values: [n]i32) [n]i32 {
    var out = values;
    for (0..n) |i| out[i] = values[n - 1 - i];
    return out;
}
pub fn first(comptime T: type, xs: []const T) T {
    return xs[0];
}
pub fn size(comptime label: []const u8) i32 {
    return @intCast(label.len);
}
pub fn choose(a: i32, comptime T: type, b: T, comptime use_b: bool) T {
    return if (use_b) b else @intCast(a);
}
pub fn set(comptime T: type, ptr: *T, x: T) void {
    ptr.* = x;
}
