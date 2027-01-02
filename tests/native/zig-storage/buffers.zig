pub fn bump(xs: []i32) void {
    for (xs) |*x| {
        x.* += 1;
    }
}
pub fn sum(xs: []const i32) i32 {
    var total: i32 = 0;
    for (xs) |x| {
        total += x;
    }
    return total;
}
pub fn fixed(a: [3]i32) [3]i32 {
    return .{ a[2], a[1], a[0] };
}
pub fn fill(a: *[3]i32) void {
    a[0] = 6;
}
pub fn tail(xs: []i32) []i32 {
    return xs[1..];
}
pub fn word(text: []const u8) []const u8 {
    return text;
}
pub fn size(text: []const u8) i32 {
    return @intCast(text.len);
}
pub fn units(text: []const u16) []const u16 {
    return text;
}
pub fn incr(v: *i32) void {
    v.* += 1;
}
pub fn peek(v: *const i32) i32 {
    return v.*;
}
pub fn optional(v: ?*const i32) i32 {
    return if (v) |p| p.* else -1;
}
pub fn identity(v: *i32) *i32 {
    return v;
}
pub fn first(xs: [*]const u8) u8 {
    return xs[0];
}
pub fn bytes(xs: []u8) []u8 {
    return xs;
}
pub fn checked(xs: []const i32) !i32 {
    if (xs.len == 0) return error.Bounds;
    return xs[0];
}
pub fn reborrow(v: ?*i32) ?*i32 {
    return v;
}
var foreign: i32 = 7;
pub fn unknown(v: *i32) *i32 {
    _ = v;
    return &foreign;
}
pub fn choose(a: []const u8, b: []const u8) []const u8 {
    return if (a.len > b.len) a else b;
}
pub fn fail(mode: i32) !i32 {
    if (mode == 1) return error.OutOfMemory;
    if (mode == 2) return error.Broken;
    return mode;
}
pub fn negate(flags: []bool) void {
    for (flags) |*flag| {
        flag.* = !flag.*;
    }
}
pub fn copy(a: [2]f64) [2]f64 {
    return a;
}
pub fn empty() []const u8 {
    return "";
}
pub fn move(a: *const [3]i32, b: []i32) void {
    b[0] = a[2];
}
