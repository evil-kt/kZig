pub const Failure = error{ Negative, Empty };
pub const Payload = union(enum) { number: i32, flag: bool, missing };
pub const Raw = extern union { i: i32, f: f32 };
pub const Packet = extern struct { samples: [3]i32, tag: u32 };
pub fn sum(a: [3]i32) i32 {
    return a[0] + a[1] + a[2];
}
pub fn reverse(a: [3]i32) [3]i32 {
    return .{ a[2], a[1], a[0] };
}
pub fn size(comptime N: usize, a: [N]i32) usize {
    return a.len;
}
pub fn packet(p: Packet) Packet {
    return p;
}
pub fn plus(n: u24) u24 {
    return n +% 1;
}
pub fn wide(n: u128) u128 {
    return n * 2;
}
pub fn floating(n: f16) f16 {
    return n;
}
pub fn load(x: i32) Failure!i32 {
    if (x < 0) return error.Negative;
    if (x == 0) return error.Empty;
    return x;
}
pub fn inferred(x: i32) !i32 {
    if (x == 0) return error.Empty;
    return x;
}
pub fn echo(x: Payload) Payload {
    return x;
}
pub fn raw(x: Raw) Raw {
    return x;
}
var counter: i32 = 39;
var pointer: *i32 = &counter;
var bytes = [_]u8{ 1, 2, 3 };
pub fn address() *i32 {
    return &counter;
}
pub fn nested() **i32 {
    return &pointer;
}
pub fn bump(x: *i32) void {
    x.* += 1;
}
pub fn get(x: *const i32) i32 {
    return x.*;
}
pub fn maybe(ok: bool) ?*i32 {
    return if (ok) &counter else null;
}
pub fn items() []u8 {
    return &bytes;
}
pub fn label() [:0]const u8 {
    return "hello";
}
pub fn read(s: []const u8) i32 {
    return s[1];
}
pub fn apply(f: *const fn (i32) i32, x: i32) i32 {
    return f(x);
}
fn double(x: i32) i32 {
    return x * 2;
}
pub fn callback() *const fn (i32) i32 {
    return &double;
}
pub fn forward(r: Failure!i32) Failure!i32 {
    return r;
}
pub fn required(s: [*:0]const u8) i32 {
    return s[0];
}
pub fn title() [*:0]const u8 {
    return "Hi";
}
var aligned: i32 align(16) = 17;
pub fn alignPtr() *align(16) i32 {
    return &aligned;
}
pub fn volatilePtr() *volatile i32 {
    return &counter;
}
pub fn zeroPtr() *allowzero i32 {
    return @ptrFromInt(0);
}
pub fn step(a: *[3]i32) void {
    a[0] += 1;
}
pub fn select(f: *const fn (i32) callconv(.c) i32, x: i32) i32 {
    return f(x);
}
pub fn same(n: i24) i24 {
    return n;
}
pub fn bigF(n: f128) f128 {
    return n;
}
pub fn id(comptime T: type, x: T) T {
    return x;
}
pub fn simple() !void {}
pub fn checkedNumber(x: i32) error{ Invalid, Large }!i32 {
    if (x < 0) return error.Invalid;
    if (x > 100) return error.Large;
    return x;
}
pub fn lookup(n: i32) Failure!?*i32 {
    if (n < 0) return error.Negative;
    return if (n > 0) &counter else null;
}
