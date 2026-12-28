//! Compare independent anchors with a pre-sized contiguous slot table for
//! suspended tasks. The latter excludes table growth and free-list allocation.
const std = @import("std");
const GC = @import("gc/heap.zig").kzt_GC;
const Local = struct { item: *usize, total: usize };
const samples = 21;
const max_tasks = 65536;

fn now() u64 {
    return @intCast(std.Io.Timestamp.now(std.testing.io, .awake).nanoseconds);
}

fn run(comptime anchors: bool, count: usize) !void {
    const allocator = std.heap.page_allocator;
    const Root = if (anchors) GC.Anchor else GC.Root;
    const holders = try allocator.alloc(Root, count);
    defer allocator.free(holders);
    const payload = try allocator.alloc(Local, count);
    defer allocator.free(payload);
    var register: [samples]u64 = undefined;
    var collect: [samples]u64 = undefined;
    var retire: [samples]u64 = undefined;
    var heap = GC.Heap.init(allocator);
    defer heap.deinit();
    heap.budget = std.math.maxInt(usize);
    for (0..samples + 3) |pass| {
        for (payload, 0..) |*slot, i| slot.* = .{ .item = try heap.make(usize, i), .total = i };
        var frame: GC.Frame = undefined;
        const begin = now();
        if (anchors) @memset(holders, .{}) else frame.enter(&heap, holders);
        for (payload, 0..) |*slot, i| {
            if (anchors) try holders[i].bind(&heap, slot) else frame.bind(i, slot);
        }
        const attached = now();
        // This permutation visits every slot once for a power-of-two array.
        for (0..count / 2) |i| {
            const index = i * 149 % count;
            if (anchors) try holders[index].release() else frame.clear(index);
        }
        const cleared = now();
        try std.testing.expectEqual(count / 2, heap.collect(&.{}));
        const swept = now();
        for (count / 2..count) |i| {
            const index = i * 149 % count;
            try std.testing.expectEqual(payload[index].total, payload[index].item.*);
            if (anchors) try holders[index].release() else frame.clear(index);
        }
        if (!anchors) frame.leave();
        try std.testing.expectEqual(count / 2, heap.collect(&.{}));
        if (pass >= 3) {
            register[pass - 3] = attached - begin;
            retire[pass - 3] = cleared - attached;
            collect[pass - 3] = swept - cleared;
        }
    }
    std.mem.sort(u64, &register, {}, std.sort.asc(u64));
    std.mem.sort(u64, &retire, {}, std.sort.asc(u64));
    std.mem.sort(u64, &collect, {}, std.sort.asc(u64));
    std.debug.print("{s},{d},{d},{d},{d},{d}\n", .{
        if (anchors) "anchor" else "array", count,               @sizeOf(Root),
        register[samples / 2],              retire[samples / 2], collect[samples / 2],
    });
}

test "suspension roots" {
    std.debug.print("\npolicy,tasks,bytes_per_slot,register_ns,retire_half_ns,collect_ns\n", .{});
    for ([_]usize{ 128, 8192, max_tasks }) |count| {
        try run(false, count);
        try run(true, count);
    }
}
