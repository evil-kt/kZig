const std = @import("std");
const GC = @import("heap.zig").kzt_GC;

// Each measurement runs in a separate process. The caller records peak RSS
// with getrusage so OS-level page rounding is counted.
export fn fill_heap(mode: i32, count: usize, metadata: *usize) i32 {
    var heap = GC.Heap.init(std.heap.page_allocator);
    defer heap.deinit();
    heap.budget = std.math.maxInt(usize);
    heap.compact_scanners = mode >= 1;
    heap.pooled_headers = mode >= 2;
    const Node = struct { n: usize, link: ?*@This() };
    var head: ?*Node = null;
    for (0..count) |i| head = heap.make(Node, .{ .n = i, .link = head }) catch return 1;
    if (heap.collect(&.{@intFromPtr(head.?)}) != 0 or heap.stats.live != count) return 2;
    metadata.* = heap.metadataBytes();
    if (heap.collect(&.{}) != count or heap.stats.pages != 0) return 3;
    return 0;
}
