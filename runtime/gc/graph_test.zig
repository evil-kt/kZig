const std = @import("std");
const GC = @import("heap.zig").kzt_GC;
const expect = std.testing.expect;
const equal = std.testing.expectEqual;

const nodes = 257;
const roots = 23;
const missing = nodes;
const Node = struct {
    key: usize,
    edge: ?*Node = null,
    nested: struct { edge: ?*Node = null, offset: u8 = 19 } = .{},
    fake_pointer: usize = 0,
};

/// The oracle stores only integer ids and edges, independently of any heap or
/// address representation. No traversal follows native pointers here.
const Model = struct {
    live: [nodes]bool = @splat(false),
    links: [nodes][2]usize = @splat(.{ missing, missing }),
    held: [roots]usize = @splat(missing),

    fn reachable(self: *const Model) [nodes]bool {
        var seen: [nodes]bool = @splat(false);
        for (self.held) |id| {
            if (id != missing) seen[id] = true;
        }
        var changed = true;
        while (changed) {
            changed = false;
            for (self.links, 0..) |edges, id| {
                if (!seen[id]) continue;
                for (edges) |child| {
                    if (child != missing and !seen[child]) {
                        changed = true;
                        seen[child] = true;
                    }
                }
            }
        }
        return seen;
    }
};

const Run = struct {
    seed: u64,
    graph: Model = .{},
    addresses: [nodes]?*Node = @splat(null),
    heap: GC.Heap,

    fn pick(run: *Run, limit: usize) usize {
        run.seed ^= run.seed << 13;
        run.seed ^= run.seed >> 7;
        run.seed ^= run.seed << 17;
        return @intCast(run.seed % limit);
    }

    fn new(run: *Run, index: usize) !void {
        if (run.graph.live[index]) return;
        const item = try run.heap.make(Node, .{ .key = index });
        run.graph.live[index] = true;
        run.graph.links[index] = .{ missing, missing };
        run.addresses[index] = item;
    }

    fn mutate(run: *Run) !void {
        const index = run.pick(nodes);
        const other = run.pick(nodes);
        try run.new(index);
        const origin = run.addresses[index].?;
        switch (run.pick(9)) {
            0, 1 => run.graph.held[run.pick(roots)] = index,
            2 => run.graph.held[run.pick(roots)] = missing,
            3, 4, 5, 6 => {
                try run.new(other);
                const branch = run.pick(2);
                const child = if (run.pick(5) == 0) missing else other;
                run.graph.links[index][branch] = child;
                const ptr = if (child == missing) null else run.addresses[child];
                if (branch == 0) origin.edge = ptr else origin.nested.edge = ptr;
            },
            7 => {
                try run.new(other);
                origin.fake_pointer = @intFromPtr(run.addresses[other].?);
            },
            else => {
                run.graph.links[index] = .{ missing, missing };
                origin.edge = null;
                origin.nested.edge = null;
            },
        }
    }

    fn compare(run: *Run) !void {
        var native: [roots]usize = @splat(0);
        for (run.graph.held, 0..) |index, i| {
            if (index == missing) continue;
            const ptr = run.addresses[index].?;
            native[i] = if (i % 2 == 0) @intFromPtr(ptr) else @intFromPtr(&ptr.nested.offset);
        }
        const expected = run.graph.reachable();
        const before = run.heap.stats.live;
        const removed = run.heap.collect(&native);
        var count: usize = 0;
        for (&run.addresses, 0..) |*entry, id| {
            if (entry.*) |ptr| {
                try equal(expected[id], run.heap.contains(@intFromPtr(ptr)));
                if (expected[id]) {
                    count += 1;
                    try equal(id, ptr.key);
                    try equal(19, ptr.nested.offset);
                    try expect(ptr.edge == (if (run.graph.links[id][0] == missing) null else run.addresses[run.graph.links[id][0]]));
                    try expect(ptr.nested.edge == (if (run.graph.links[id][1] == missing) null else run.addresses[run.graph.links[id][1]]));
                } else entry.* = null;
            } else try expect(!expected[id]);
        }
        try equal(count, run.heap.stats.live);
        try equal(before - count, removed);
        run.graph.live = expected;
    }
};

test "exact reachability across 240,000 seeded mutations and three lookup modes" {
    for ([_]GC.Lookup{ .linear, .sorted, .hashed }) |mode| for (1..9) |seed| {
        var run = Run{ .seed = seed * 0x1547a951, .heap = GC.Heap.init(std.testing.allocator) };
        defer run.heap.deinit();
        run.heap.lookup_mode = mode;
        run.heap.budget = std.math.maxInt(usize);
        for (0..10_000) |step| {
            try run.mutate();
            if (step % 29 == 0) try run.compare();
        }
        try run.compare();
        @memset(&run.graph.held, missing);
        try run.compare();
        try equal(0, run.heap.stats.pages);
        try equal(run.heap.stats.reclaimed, run.heap.stats.allocations);
    };
}
