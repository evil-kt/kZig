const std = @import("std");
const api = @import("objects.zig").kotlin.demo.objects;

var backing: std.heap.DebugAllocator(.{}) = .{};

pub fn kzig_platform_allocator() std.mem.Allocator {
    return backing.allocator();
}

fn otherThread(c: api.Counter) void {
    if (api.read(c)) |_| @trap() else |e| if (e != error.InvalidKotlinHandle) @trap();
    if (c.release()) |_| @trap() else |e| if (e != error.InvalidKotlinHandle) @trap();
}

pub fn main() !void {
    defer if (backing.deinit() != .ok) @trap();
    if (api.Counter == api.Other) @compileError("lost nominal identity");
    const original: api.Counter = try api.create(40);
    const thread = try std.Thread.spawn(.{}, otherThread, .{original});
    thread.join();
    const copy = try original.retain();
    const another = try api.alias(copy);
    if (try api.maybe(null) != null) @trap();
    const non_null = (try api.maybe(copy)).?;
    try non_null.release();
    try original.release();
    if (api.read(original)) |_| @trap() else |e| if (e != error.InvalidKotlinHandle) @trap();
    try api.add(copy, 2);
    try copy.release();
    const label = try api.label(another);
    const samples = try api.samples(another);
    for (0..80) |i| {
        const temp = try api.create(@intCast(i));
        try temp.release();
    }
    if (try api.read(another) != 42) @trap();
    if (api.divide(another, 0)) |_| @trap() else |e| if (e != error.KotlinException) @trap();
    if (try api.length(label) != 10 or try api.first(samples) != 42) @trap();
    try label.release();
    try samples.release();
    try another.release();
    const fresh = try api.create(7);
    if (another.release()) |_| @trap() else |e| if (e != error.InvalidKotlinHandle) @trap();
    try fresh.release();
}
