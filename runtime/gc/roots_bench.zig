//! Time insertion, repeated protection, and an exact private GC rebuilding
//! shared roots. Setup and final liveness validation are not timed.
const std = @import("std");
const gc = @import("heap.zig").kzt_GC;
const shared = @import("shared.zig").kzt_SharedRuntime(gc);
const repeats = 15;

fn now() u64 {
    return @intCast(std.Io.Timestamp.now(std.testing.io, .awake).nanoseconds);
}

fn measure(count: usize, threshold: usize) !void {
    const a = std.heap.page_allocator;
    var world = shared.init(a);
    defer world.deinit();
    const addresses = try a.alloc(usize, count);
    defer a.free(addresses);
    for (addresses, 0..) |*slot, i| slot.* = @intFromPtr(try world.heap.make(usize, i));
    var times: [3][repeats]u64 = undefined;
    var capacity: usize = 0;
    for (0..repeats + 3) |pass| {
        var t: shared.Thread = undefined;
        world.attach(&t);
        defer t.detach();
        var heap = gc.Heap.init(a);
        defer heap.deinit();
        t.observeLocal(&heap);
        if (@hasField(shared.Thread, "index_after")) t.index_after = threshold;
        try t.enter();
        const start = now();
        for (addresses) |address| try t.protect(address);
        const fill = now();
        for (0..count * 4) |i| try t.protect(addresses[(i * 359) % count]);
        const revisit = now();
        if (@hasField(shared.Thread, "root_index")) capacity = t.root_index.capacity();
        t.leave();
        try std.testing.expectEqual(count, world.snapshot().roots);
        const before = now();
        _ = heap.collect(addresses[0 .. count / 2]);
        const after = now();
        try std.testing.expectEqual(count / 2, world.snapshot().roots);
        if (pass == repeats + 2) try std.testing.expectEqual(count / 2, (try world.collect(null, null)).reclaimed);
        if (pass >= 3) {
            times[0][pass - 3] = fill - start;
            times[1][pass - 3] = revisit - fill;
            times[2][pass - 3] = after - before;
        }
    }
    for (&times) |*values| std.mem.sort(u64, values, {}, std.sort.asc(u64));
    std.debug.print("{d},{d},{d},{d},{d},{d}\n", .{
        count, threshold, capacity, times[0][repeats / 2], times[1][repeats / 2], times[2][repeats / 2],
    });
}

test "per-thread shared roots" {
    std.debug.print("\nroots,threshold,buckets,insert_ns,revisit_4x_ns,rebuild_ns\n", .{});
    for ([_]usize{ 16, 64, 128, 256, 512, 2048, 8192, 32768 }) |n| {
        try measure(n, 1000000);
        if (@hasField(shared.Thread, "index_after")) {
            try measure(n, 0);
            try measure(n, 64);
            try measure(n, 256);
        }
    }
}

test "root storage" {
    const a = std.heap.page_allocator;
    std.debug.print("\nroots,threshold,registered_bytes,after_half_rebuild_bytes,after_empty_bytes\n", .{});
    for ([_]usize{ 64, 128, 8192, 32768 }) |n| for ([_]usize{ 1000000, 64 }) |threshold| {
        var bytes = std.testing.FailingAllocator.init(a, .{});
        var world = shared.init(bytes.allocator());
        defer world.deinit();
        const addresses = try a.alloc(usize, n);
        defer a.free(addresses);
        for (addresses, 0..) |*slot, i| slot.* = @intFromPtr(try world.heap.make(usize, i));
        var t: shared.Thread = undefined;
        world.attach(&t);
        defer t.detach();
        var heap = gc.Heap.init(a);
        defer heap.deinit();
        t.observeLocal(&heap);
        t.index_after = threshold;
        const before = bytes.allocated_bytes - bytes.freed_bytes;
        try t.enter();
        for (addresses) |address| try t.protect(address);
        t.leave();
        const full = bytes.allocated_bytes - bytes.freed_bytes - before;
        _ = heap.collect(addresses[0 .. n / 2]);
        const half = bytes.allocated_bytes - bytes.freed_bytes - before;
        _ = heap.collect(&.{});
        const empty = bytes.allocated_bytes - bytes.freed_bytes - before;
        std.debug.print("{d},{d},{d},{d},{d}\n", .{ n, threshold, full, half, empty });
    };
}
