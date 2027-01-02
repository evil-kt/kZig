const std = @import("std");
const ZigClosure = @import("kotlin").ZigClosure;
const Listener = ZigClosure(fn (i32) i32);

// Registration and dispatch run on the main thread. Only the retained
// callback is passed to the worker.
var pending: ?Listener = null;

pub fn register(listener: ZigClosure(fn (i32) i32)) !void {
    if (pending != null) return error.AlreadyRegistered;
    pending = try listener.retain();
}

fn run(cb: Listener, n: i32, result: *anyerror!i32) void {
    result.* = cb.invoke(n);
}

pub fn dispatch(n: i32) !i32 {
    const cb = pending orelse return error.NoListener;
    pending = null;
    defer cb.release() catch unreachable;
    var result: anyerror!i32 = undefined;
    const thread = try std.Thread.spawn(.{}, run, .{ cb, n, &result });
    thread.join();
    return result;
}
