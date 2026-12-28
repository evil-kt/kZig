const std = @import("std");
const GC = @import("heap.zig").kzt_GC;
const Weak = @import("weak.zig").kzt_WeakSlots;
const Shared = @import("shared.zig").kzt_SharedRuntimeWithWeak(GC, Weak);
const expect = std.testing.expect;
const equal = std.testing.expectEqual;
const fails = std.testing.expectError;
const Node = struct { n: usize, next: ?*Node = null };

test "weak handles retain nothing, promotion publishes a real thread root" {
    var rt = Shared.init(std.testing.allocator);
    defer rt.deinit();
    var t: Shared.Thread = undefined;
    rt.attach(&t);
    defer t.detach();
    try t.enter();
    const a = try t.make(Node, .{ .n = 42 });
    const b = try t.make(Node, .{ .n = 2, .next = a });
    a.next = b;
    const key = try t.weakTyped(@intFromPtr(a), 1);
    const strong = try t.rootTyped(@intFromPtr(b), 1);
    t.leave();
    try fails(error.WrongType, t.promoteWeak(key, 2));
    try fails(error.WrongKind, t.promoteWeak(strong, 1));
    try fails(error.Expired, t.acquireTyped(key, 1));
    try expect(!rt.releaseWeak(strong));
    try t.rebuild(&.{});
    try equal(0, (try rt.collect(null, null)).reclaimed);
    try equal(@intFromPtr(a), (try t.promoteWeak(key, 1)).?);
    try rt.release(strong);
    try equal(0, (try rt.collect(null, null)).reclaimed);
    try equal(42, a.n);
    try t.rebuild(&.{});
    try equal(2, (try rt.collect(null, null)).reclaimed);
    try expect(try t.promoteWeak(key, 1) == null);
    try expect(!rt.releaseWeak(key));
    try equal(0, rt.weak.count);
    try t.enter();
    const second = try t.make(Node, .{ .n = 17 });
    const next = try t.weakTyped(@intFromPtr(second), 1);
    t.leave();
    try equal(key.index, next.index);
    try expect(key.version != next.version);
    try expect(try t.promoteWeak(key, 1) == null);
    try expect(rt.releaseWeak(next));
    try expect(!rt.releaseWeak(next));
}

const Race = struct {
    rt: *Shared,
    key: Shared.Handle,
    revoke: ?Shared.Handle,
    signal: std.atomic.Value(bool) = .init(false),
    result: ?usize = null,

    fn accessor(race: *Race) void {
        var t: Shared.Thread = undefined;
        race.rt.attach(&t);
        defer t.detach();
        while (!race.signal.load(.acquire)) std.Thread.yield() catch {};
        race.result = t.promoteWeak(race.key, 7) catch @panic("promotion failed");
    }

    fn frozen(ctx: *anyopaque) void {
        const race: *Race = @ptrCast(@alignCast(ctx));
        if (race.revoke) |strong| race.rt.release(strong) catch @panic("failed strong revocation");
        race.signal.store(true, .release);
        for (0..2_000_000) |_| {
            if (race.rt.snapshot().waiting != 0) return;
            std.Thread.yield() catch {};
        }
        @panic("weak promotion entered a closed epoch");
    }
};

test "a racing promotion sees the completed epoch, including a frozen last strong root" {
    var rt = Shared.init(std.testing.allocator);
    defer rt.deinit();
    for (0..64) |pass| {
        rt.weak.use_marks = pass % 4 >= 2;
        var t: Shared.Thread = undefined;
        rt.attach(&t);
        try t.enter();
        const node = try t.make(Node, .{ .n = pass });
        const address = @intFromPtr(node);
        const weak = try t.weakTyped(address, 7);
        const strong = if (pass % 2 == 0) try t.rootTyped(address, 7) else null;
        t.leave();
        t.detach();
        var race = Race{ .rt = &rt, .key = weak, .revoke = strong };
        const worker = try std.Thread.spawn(.{}, Race.accessor, .{&race});
        const result = try rt.collect(null, .{ .data = &race, .run = Race.frozen });
        worker.join();
        if (strong == null) {
            try equal(1, result.reclaimed);
            try expect(race.result == null);
        } else {
            try equal(0, result.reclaimed);
            try equal(address, race.result.?);
            try equal(1, (try rt.collect(null, null)).reclaimed);
        }
        try equal(0, rt.weak.count);
    }
}

test "version wrap retires the weak slot and failed reservation leaves no visible entry" {
    var weak = Weak{};
    const a = std.testing.allocator;
    defer weak.deinit(a);
    var faulty = std.testing.FailingAllocator.init(a, .{ .fail_index = 0 });
    try fails(error.OutOfMemory, weak.create(Shared.Handle, faulty.allocator(), 32, 1));
    try equal(0, weak.count);
    var key = try weak.create(Shared.Handle, a, 32, 1);
    key.version = std.math.maxInt(u32);
    weak.slots.items[0].version = key.version;
    try expect(weak.release(key));
    const fresh = try weak.create(Shared.Handle, a, 32, 1);
    try expect(key.index != fresh.index);
    try expect(try weak.lookup(key, 1) == null);
    try expect(weak.release(fresh));
}

test "aborted marking leaves weak handles untouched until the next complete collection" {
    var failing = std.testing.FailingAllocator.init(std.testing.allocator, .{});
    var rt = Shared.init(failing.allocator());
    defer rt.deinit();
    var t: Shared.Thread = undefined;
    rt.attach(&t);
    defer t.detach();
    try t.enter();
    const live = try t.make(Node, .{ .n = 1 });
    const dead = try t.make(Node, .{ .n = 42 });
    const weak = try t.weakTyped(@intFromPtr(dead), 1);
    t.leave();
    try t.rebuild(&.{@intFromPtr(live)});
    // Allow one allocation for the frozen root snapshot, then fail the
    // first work-list allocation. A partial mark is not a liveness oracle.
    failing.fail_index = failing.alloc_index + 1;
    try equal(0, (try rt.collect(null, null)).reclaimed);
    try equal(1, rt.heap.stats.aborted);
    try equal(1, rt.weak.count);
    failing.fail_index = std.math.maxInt(usize);
    try equal(1, (try rt.collect(null, null)).reclaimed);
    try expect(try t.promoteWeak(weak, 1) == null);
}
