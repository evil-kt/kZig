const std = @import("std");
const ZigClosure = @import("kotlin").ZigClosure;
pub const Listener = ZigClosure(fn (i32) i32);
var saved: ?Listener = null;

pub fn save(cb: Listener) void {
    saved = cb.retain() catch @trap();
}

pub fn fire(n: i32) i32 {
    return saved.?.invoke(n) catch @trap();
}

fn worker(result: *i32, n: i32) void {
    result.* = fire(n);
}

pub fn fireOnThread(n: i32) i32 {
    var value: i32 = undefined;
    const thread = std.Thread.spawn(.{}, worker, .{ &value, n }) catch @trap();
    thread.join();
    return value;
}

pub fn drop() bool {
    const stale = saved.?;
    stale.release() catch @trap();
    saved = null;
    if (stale.invoke(999)) |_| return false else |err| return err == error.InvalidKotlinHandle;
}
