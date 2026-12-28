const std = @import("std");
const GC = @import("heap.zig").kzt_GC;
const expect = std.testing.expect;
const equal = std.testing.expectEqual;

const Node = struct {
    value: usize,
    link: ?*Node = null,
    other: ?*Node = null,
};

test "L01 partial bitmap word, full page, exact hole reuse and large object" {
    var heap = GC.Heap.init(std.testing.allocator);
    defer heap.deinit();
    heap.budget = 1 << 24;
    const Item = [48]u8;
    const n = comptime GC.page_bytes / GC.Heap.strideFor(@sizeOf(Item));
    try expect(n % 64 != 0);
    var addresses: [n + 1]usize = undefined;
    for (&addresses, 0..) |*addr, i| {
        const obj = try heap.make(Item, @splat(@truncate(i)));
        addr.* = @intFromPtr(obj);
        for (addresses[0..i]) |previous| try expect(previous != addr.*);
    }
    try equal(2, heap.stats.pages);
    const hole = addresses[n - 1];
    addresses[n - 1] = 0;
    try equal(1, heap.collect(&addresses));
    try expect(!heap.contains(hole));
    addresses[n - 1] = @intFromPtr(try heap.make(Item, @splat(0xaa)));
    // Occupied slots may not be reused. The allocator can choose either page.
    for (addresses[0 .. n - 1]) |a| try expect(a != addresses[n - 1]);
    const big = try heap.make([35001]u8, @splat(5));
    try equal(1, heap.stats.large);
    try equal(n + 1, heap.collect(&.{@intFromPtr(&big[31000])}));
    try equal(1, heap.stats.live);
    try equal(1, heap.collect(&.{}));
    try equal(0, heap.stats.pages);
    try equal(0, heap.stats.used_bytes);
}

test "L02 stress nested arguments, frame cleanup and zero integer false positives" {
    var heap = GC.Heap.init(std.testing.allocator);
    defer heap.deinit();
    heap.stress = true;
    const one = try heap.make(Node, .{ .value = 10 });
    var roots: [3]GC.Root = undefined;
    var frame: GC.Frame = undefined;
    frame.enter(&heap, &roots);
    frame.bind(0, &one);
    const two = try heap.make(Node, .{ .value = 32 });
    const pair = try heap.make(Node, .{ .value = 0, .link = one, .other = two });
    frame.bind(1, &pair);
    frame.clear(0);
    const fake = @intFromPtr(try heap.make(Node, .{ .value = 99 }));
    frame.bind(2, &fake);
    try equal(1, heap.collect(&.{}));
    try expect(!heap.contains(fake));
    try equal(42, pair.link.?.value + pair.other.?.value);
    frame.leave();
    try expect(heap.top == null);
    try equal(3, heap.collect(&.{}));
}

test "L03 interior address, inline reference and stable large-object owner" {
    const Child = struct { tag: u8, node: *Node };
    const Envelope = struct { id: usize, child: Child };
    var heap = GC.Heap.init(std.testing.allocator);
    defer heap.deinit();
    const child = try heap.make(Node, .{ .value = 42 });
    const owner = try heap.make(Envelope, .{ .id = 3, .child = .{ .tag = 1, .node = child } });
    const borrowed = @intFromPtr(&owner.child.tag);
    try equal(0, heap.collect(&.{borrowed}));
    try equal(42, owner.child.node.value);
    var frame: GC.Frame = undefined;
    var roots: [1]GC.Root = undefined;
    frame.enter(&heap, &roots);
    const local = owner.child;
    frame.bind(0, &local);
    try equal(1, heap.collect(&.{}));
    try equal(42, local.node.value);
    frame.leave();
    try equal(1, heap.collect(&.{}));
}

test "L04 cycle, detached live node and stable identity" {
    var heap = GC.Heap.init(std.testing.allocator);
    defer heap.deinit();
    const a = try heap.make(Node, .{ .value = 1 });
    const b = try heap.make(Node, .{ .value = 2, .link = a });
    const c = try heap.make(Node, .{ .value = 3 });
    a.link = b;
    b.other = c;
    const roots = [_]usize{ @intFromPtr(a), @intFromPtr(c) };
    try equal(0, heap.collect(&roots));
    try expect(b.link == a);
    try equal(2, heap.collect(roots[1..]));
    try equal(3, c.value);
    try equal(1, heap.collect(&.{}));
    try equal(0, heap.stats.pages);
}

test "L05 independent heaps dispose on thread exit" {
    const Worker = struct {
        fn run(progress: *std.atomic.Value(usize)) void {
            var heap = GC.Heap.init(std.heap.page_allocator);
            defer heap.deinit();
            heap.stress = true;
            for (0..200) |i| {
                const obj = heap.make(Node, .{ .value = i }) catch unreachable;
                std.debug.assert(obj.value == i);
                _ = progress.fetchAdd(1, .monotonic);
            }
            std.debug.assert(heap.stats.live == 1);
        }
    };
    var counter = std.atomic.Value(usize).init(0);
    const worker = try std.Thread.spawn(.{}, Worker.run, .{&counter});
    Worker.run(&counter);
    worker.join();
    try equal(400, counter.load(.monotonic));
}

test "mark stack OOM cancels sweeping instead of reclaiming a live child" {
    var failing = std.testing.FailingAllocator.init(std.testing.allocator, .{});
    var heap = GC.Heap.init(failing.allocator());
    defer heap.deinit();
    const b = try heap.make(Node, .{ .value = 42 });
    const a = try heap.make(Node, .{ .value = 1, .link = b });
    failing.fail_index = failing.alloc_index;
    try equal(0, heap.collect(&.{@intFromPtr(a)}));
    try equal(1, heap.stats.aborted);
    try expect(heap.contains(@intFromPtr(b)));
    failing.fail_index = std.math.maxInt(usize);
    try equal(0, heap.collect(&.{@intFromPtr(a)}));
    try equal(42, a.link.?.value);
    try equal(2, heap.collect(&.{}));
}

test "local marking does not stop allocation on a second thread" {
    const Probe = struct {
        phase: *std.atomic.Value(u32),
        pub fn kztVisit(self: *const @This(), _: anytype) void {
            if (self.phase.load(.acquire) != 0) return;
            self.phase.store(1, .release);
            for (0..2_000_000) |_| {
                if (self.phase.load(.acquire) == 2) return;
                std.Thread.yield() catch {};
            }
            @panic("timed out waiting for independent heap");
        }

        fn progress(phase: *std.atomic.Value(u32)) void {
            for (0..2_000_000) |_| {
                if (phase.load(.acquire) == 1) break;
                std.Thread.yield() catch {};
            } else @panic("local marking did not begin");
            var heap = GC.Heap.init(std.heap.page_allocator);
            defer heap.deinit();
            for (0..100) |i| _ = heap.make(Node, .{ .value = i }) catch unreachable;
            std.debug.assert(heap.stats.live == 100);
            phase.store(2, .release);
        }
    };
    var heap = GC.Heap.init(std.testing.allocator);
    defer heap.deinit();
    var phase = std.atomic.Value(u32).init(0);
    const root = try heap.make(Probe, .{ .phase = &phase });
    const worker = try std.Thread.spawn(.{}, Probe.progress, .{&phase});
    try equal(0, heap.collect(&.{@intFromPtr(root)}));
    worker.join();
    try equal(2, phase.load(.acquire));
}

test "per-page scanner expands only for mixed slots; failed expansion is atomic" {
    const Link = struct { n: usize, child: *usize };
    var failing = std.testing.FailingAllocator.init(std.testing.allocator, .{});
    var heap = GC.Heap.init(failing.allocator());
    defer heap.deinit();
    const child = try heap.make(usize, 42);
    const initial = heap.metadataBytes();
    _ = try heap.make(usize, 3);
    try equal(initial, heap.metadataBytes());
    failing.fail_index = failing.alloc_index;
    try std.testing.expectError(error.OutOfMemory, heap.make(Link, .{ .n = 0, .child = child }));
    try equal(2, heap.stats.live);
    try equal(initial, heap.metadataBytes());
    failing.fail_index = std.math.maxInt(usize);
    const parent = try heap.make(Link, .{ .n = 1, .child = child });
    try expect(heap.metadataBytes() > initial);
    try equal(1, heap.collect(&.{@intFromPtr(parent)}));
    try equal(42, parent.child.*);
    try equal(2, heap.collect(&.{}));
}

test "index OOM falls back to linear marking for small and large allocations" {
    var failing = std.testing.FailingAllocator.init(std.testing.allocator, .{});
    var heap = GC.Heap.init(failing.allocator());
    defer heap.deinit();
    heap.lookup_mode = .hashed;
    const scalar = try heap.make(usize, 42);
    const block = try heap.make([5000]u8, @splat(12));
    _ = try heap.make(usize, 4);
    failing.fail_index = failing.alloc_index;
    try equal(1, heap.collect(&.{ @intFromPtr(scalar), @intFromPtr(&block[4021]) }));
    try equal(42, scalar.*);
    try equal(12, block[4021]);
    try equal(0, heap.stats.aborted);
}
