const std = @import("std");
const lib = @import("lifetime.zig");
pub const kotlin = lib.kotlin;
const api = kotlin.demo.lifetime;
const Callback = lib.ZigClosure(fn (i32) i32);
var waiting = std.atomic.Value(bool).init(false);
var resume_thread = std.atomic.Value(bool).init(false);

pub fn blockUntilReleased() void {
    waiting.store(true, .release);
    while (!resume_thread.load(.acquire)) std.Thread.yield() catch {};
}

fn makeOnWorker(result: *api.Counter) void {
    const local = api.create(40) catch @trap();
    result.* = local.persist() catch @trap();
    local.release() catch @trap();
}

fn concurrent(c: api.Counter, cb: Callback) void {
    for (0..100) |_| {
        const handle = c.retain() catch @trap();
        api.add(handle, 1) catch @trap();
        handle.release() catch @trap();
        const copy = cb.retain() catch @trap();
        _ = copy.invoke(1) catch @trap();
        copy.release() catch @trap();
    }
}

fn inFlight(cb: Callback, result: *i32) void {
    result.* = cb.invoke(2) catch @trap();
}

fn readInFlight(c: api.Counter, result: *i32) void {
    result.* = api.parked(c) catch @trap();
}

fn waitForWorker() void {
    while (!waiting.load(.acquire)) std.Thread.yield() catch {};
}

pub fn main() !void {
    var c: api.Counter = undefined;
    const creator = try std.Thread.spawn(.{}, makeOnWorker, .{&c});
    creator.join();
    const saved = try c.retain();
    try c.release();
    if (api.read(c)) |_| @trap() else |e| if (e != error.InvalidKotlinHandle) @trap();
    if (try api.forceCollection(saved) != 40) @trap();

    try api.saveFromNestedCall(saved);
    _ = try api.forceCollection(saved);
    if (try api.readAfterDetach(saved) != 80) @trap();

    const blocked = try api.delayed(saved);
    var result: i32 = 0;
    const worker = try std.Thread.spawn(.{}, inFlight, .{ blocked, &result });
    waitForWorker();
    try blocked.release();
    if (blocked.retain()) |_| @trap() else |e| if (e != error.InvalidKotlinHandle) @trap();
    _ = try api.forceCollection(saved);
    resume_thread.store(true, .release);
    worker.join();
    if (result != 42) @trap();

    waiting.store(false, .release);
    resume_thread.store(false, .release);
    const fresh = try api.create(91);
    const retired = try fresh.persist();
    try fresh.release();
    const reader = try std.Thread.spawn(.{}, readInFlight, .{ retired, &result });
    waitForWorker();
    try retired.release();
    if (api.read(retired)) |_| @trap() else |e| if (e != error.InvalidKotlinHandle) @trap();
    _ = try api.forceCollection(saved);
    resume_thread.store(true, .release);
    reader.join();
    if (result != 91) @trap();

    const cb = try api.increment(saved);
    var threads: [4]std.Thread = undefined;
    for (&threads) |*thread| thread.* = try std.Thread.spawn(.{}, concurrent, .{ saved, cb });
    // Collect from a thread outside Kotlin while callbacks are active,
    // as well as from a registered mutator with a private shadow stack.
    for (0..40) |_| {
        _ = try lib.kzt_world.collect(null, null);
        _ = try api.forceCollection(saved);
    }
    for (threads) |thread| thread.join();
    if (try api.read(saved) != 840) @trap();
    try saved.release();
    if (try cb.invoke(2) != 842) @trap();
    try cb.release();

    const a = try api.accumulator(1);
    const b = try api.accumulator(40);
    const another = try b.retain();
    try b.release();
    if (try a.invoke(2) != 3 or try another.invoke(2) != 42) @trap();
    if (b.invoke(2)) |_| @trap() else |e| if (e != error.InvalidKotlinHandle) @trap();
    try another.release();
    try a.release();

    const divide = try api.divide(84);
    if (divide.invoke(0)) |_| @trap() else |e| if (e != error.KotlinException) @trap();
    if (try divide.call(.{2}) != 42) @trap();
    try divide.release();
    const two = try api.combine();
    if (try two.invoke(.{ 40, 2 }) != 42) @trap();
    try two.release();
    const zero = try api.answer();
    if (try zero.invoke() != 42) @trap();
    try zero.release();
    _ = try lib.kzt_world.collect(null, null);
    if (lib.kzt_world.heap.stats.live != 0 or lib.kzt_world.snapshot().threads != 0) @trap();
}
