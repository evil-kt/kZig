const std = @import("std");
const GC = @import("heap.zig").kzt_GC;
const Node = struct { id: usize, next: ?*Node };
const repeats = 21;

fn now() u64 {
    return @intCast(std.Io.Timestamp.now(std.testing.io, .awake).nanoseconds);
}

fn random(seed: *u64) usize {
    seed.* ^= seed.* << 13;
    seed.* ^= seed.* >> 7;
    seed.* ^= seed.* << 17;
    return @intCast(seed.*);
}

fn run(count: usize, shuffle: bool, mode: GC.Lookup) !void {
    var heap = GC.Heap.init(std.heap.page_allocator);
    defer heap.deinit();
    heap.lookup_mode = mode;
    heap.budget = std.math.maxInt(usize);
    const values = try std.heap.page_allocator.alloc(*Node, count);
    defer std.heap.page_allocator.free(values);
    const start = now();
    for (values, 0..) |*item, i| {
        item.* = try heap.make(Node, .{ .id = i, .next = null });
    }
    const alloc_ns = now() - start;
    var seed: u64 = 87932101;
    if (shuffle) for (1..count) |i| {
        const other = random(&seed) % (i + 1);
        std.mem.swap(*Node, &values[i], &values[other]);
    };
    for (values[1..], values[0 .. count - 1]) |item, prev| item.next = prev;
    const roots = [_]usize{@intFromPtr(values[count - 1])};
    var times: [repeats]u64 = undefined;
    for (0..repeats + 3) |i| {
        const before = now();
        const deaths = heap.collect(&roots);
        const delta = now() - before;
        try std.testing.expectEqual(0, deaths);
        if (i >= 3) times[i - 3] = delta;
    }
    std.mem.sort(u64, &times, {}, std.sort.asc(u64));
    std.debug.print("{s},{d},{s},{d},{d},{d},{d},{d},{d}\n", .{
        @tagName(mode),
        count,
        if (shuffle) "random" else "chain",
        heap.stats.pages,
        alloc_ns,
        times[repeats / 2],
        times[19],
        heap.stats.used_bytes,
        heap.metadataBytes(),
    });
    try std.testing.expectEqual(count, heap.collect(&.{}));
    try std.testing.expectEqual(0, heap.stats.live);
}

test "page lookup scaling" {
    std.debug.print("\nmode,n,order,pages,alloc_ns,gc_p50_ns,gc_p95_ns,payload_bytes,page_metadata_bytes\n", .{});
    for ([_]usize{ 1024, 4096, 8192, 16384, 32768, 65536, 131072 }) |n| {
        for ([_]GC.Lookup{ .linear, .sorted, .hashed }) |mode| {
            try run(n, false, mode);
            try run(n, true, mode);
        }
    }
}

test "uniform page metadata overhead" {
    for ([_]bool{ false, true }) |compact| {
        var heap = GC.Heap.init(std.heap.page_allocator);
        defer heap.deinit();
        heap.budget = std.math.maxInt(usize);
        heap.compact_scanners = compact;
        for (0..131072) |i| _ = try heap.make(Node, .{ .id = i, .next = null });
        std.debug.print("compact={any},payload={d},metadata={d}\n", .{ compact, heap.stats.used_bytes, heap.metadataBytes() });
    }
}
