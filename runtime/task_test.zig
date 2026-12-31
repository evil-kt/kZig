const std = @import("std");
const GC = @import("gc/heap.zig").kzt_GC;
const experiment = @import("experimental/task.zig").kzt_tasks;
const Status = experiment.Status;
const expect = std.testing.expect;
const equal = std.testing.expectEqual;
const fails = std.testing.expectError;

const Node = struct { value: i32 };
const Local = struct {
    const Self = @This();
    pub const portable = false;
    local: ?*Node = null,
    result: i32 = 0,
    cleaned: u32 = 0,
    fail: bool = false,
    fail_cleanup: bool = false,

    pub fn advance(self: *Self, heap: *GC.Heap) !bool {
        if (self.local == null) {
            self.local = try heap.make(Node, .{ .value = 40 });
            return false;
        }
        if (self.fail) return error.BodyFailed;
        const another = try heap.make(Node, .{ .value = 2 });
        self.result = self.local.?.value + another.value;
        return true;
    }

    pub fn cleanup(self: *Self, heap: *GC.Heap, _: Status) !void {
        self.cleaned += 1;
        _ = heap.collect(&.{});
        if (self.local) |node| try equal(40, node.value);
        if (self.fail_cleanup) return error.CleanupFailed;
    }
};
const LocalTask = experiment.Task(GC, Local);

const Plain = struct {
    pub const portable = true;
    n: u32 = 40,
    visits: u32 = 0,
    cleaned: u32 = 0,

    pub fn advance(self: *@This(), _: *GC.Heap) !bool {
        self.visits += 1;
        self.n += 1;
        return self.visits == 2;
    }

    pub fn cleanup(self: *@This(), _: *GC.Heap, _: Status) !void {
        self.cleaned += 1;
    }
};
const Portable = experiment.Task(GC, Plain);

test "a suspended object survives pressure and cancellation can retire the older frame first" {
    var heap = GC.Heap.init(std.testing.allocator);
    defer heap.deinit();
    heap.stress = true;
    var a: LocalTask = undefined;
    var b: LocalTask = undefined;
    try a.start(&heap, .{});
    try equal(Status.suspended, try a.step());
    try b.start(&heap, .{});
    try equal(Status.suspended, try b.step());
    var move: LocalTask.Transfer = .{};
    try fails(error.ThreadBound, a.relinquish(&move));
    try equal(0, heap.collect(&.{}));
    try equal(2, heap.stats.live);
    try expect(a.requestCancel());
    try equal(Status.cancelled, try a.step());
    try equal(1, heap.collect(&.{}));
    try equal(1, a.frame.cleaned);
    try fails(error.Terminal, a.step());
    try expect(!a.requestCancel());
    try equal(Status.done, try b.step());
    try equal(42, b.frame.result);
    try equal(1, b.frame.cleaned);
    try expect(heap.anchors == null);
    try equal(1, heap.collect(&.{}));
}

test "failure and a superseding cleanup failure release every root exactly once" {
    var heap = GC.Heap.init(std.testing.allocator);
    defer heap.deinit();
    for ([_]bool{ false, true }) |cleanup_fails| {
        var t: LocalTask = undefined;
        try t.start(&heap, .{ .fail = true, .fail_cleanup = cleanup_fails });
        _ = try t.step();
        if (cleanup_fails) try fails(error.CleanupFailed, t.step()) else try fails(error.BodyFailed, t.step());
        try equal(Status.failed, t.status);
        try equal(1, t.frame.cleaned);
        try fails(error.AlreadyReleased, t.anchor.release());
        try equal(1, heap.collect(&.{}));
    }
}

test "local resume stays thread-bound but cancellation requests are cross-thread" {
    const Remote = struct {
        fn run(t: *LocalTask) void {
            if (t.step()) |_| @panic("resumed local state on wrong thread") else |err| {
                if (err != error.WrongThread) @panic("unexpected status");
            }
            if (!t.requestCancel()) @panic("lost cancellation");
        }
    };
    var heap = GC.Heap.init(std.testing.allocator);
    defer heap.deinit();
    var t: LocalTask = undefined;
    try t.start(&heap, .{});
    _ = try t.step();
    const worker = try std.Thread.spawn(.{}, Remote.run, .{&t});
    worker.join();
    try equal(Status.cancelled, try t.step());
    try equal(1, t.frame.cleaned);
    try equal(1, heap.collect(&.{}));
}

test "pointer-free transfer is claimed by exactly one destination" {
    const Race = struct {
        ticket: Portable.Transfer = .{},
        wins: std.atomic.Value(usize) = .init(0),
        fn run(race: *@This()) void {
            var heap = GC.Heap.init(std.heap.page_allocator);
            defer heap.deinit();
            var destination: Portable = undefined;
            destination.accept(&heap, &race.ticket) catch |err| {
                if (err != error.InvalidTransfer) @panic("unexpected error");
                return;
            };
            const state = destination.step() catch unreachable;
            if (state != .done or destination.frame.n != 42 or destination.frame.cleaned != 1) @panic("broken transfer");
            _ = race.wins.fetchAdd(1, .monotonic);
        }
    };
    var heap = GC.Heap.init(std.testing.allocator);
    defer heap.deinit();
    var source: Portable = undefined;
    try source.start(&heap, .{});
    _ = try source.step();
    var race = Race{};
    try source.relinquish(&race.ticket);
    try fails(error.Terminal, source.step());
    try expect(!source.requestCancel());
    const a = try std.Thread.spawn(.{}, Race.run, .{&race});
    const b = try std.Thread.spawn(.{}, Race.run, .{&race});
    a.join();
    b.join();
    try equal(1, race.wins.load(.acquire));
}

test "accepted cancellation and transfer are mutually exclusive" {
    const Race = struct {
        start: std.atomic.Value(bool) = .init(false),
        job: *Portable,
        accepted: bool = false,
        fn run(race: *@This()) void {
            while (!race.start.load(.acquire)) std.atomic.spinLoopHint();
            race.accepted = race.job.requestCancel();
        }
    };
    var heap = GC.Heap.init(std.testing.allocator);
    defer heap.deinit();
    for (0..128) |i| {
        var job: Portable = undefined;
        try job.start(&heap, .{});
        _ = try job.step();
        var ticket: Portable.Transfer = .{};
        var race = Race{ .job = &job };
        const worker = try std.Thread.spawn(.{}, Race.run, .{&race});
        race.start.store(true, .release);
        if (i % 2 == 0) std.Thread.yield() catch {};
        const moved = if (job.relinquish(&ticket)) |_| true else |err| blk: {
            try equal(error.CancellationPending, err);
            break :blk false;
        };
        worker.join();
        try expect(moved != race.accepted);
        if (moved) {
            var dst: Portable = undefined;
            try dst.accept(&heap, &ticket);
            try equal(Status.done, try dst.step());
            try equal(1, dst.frame.cleaned);
        } else {
            try equal(Status.cancelled, try job.step());
            try equal(1, job.frame.cleaned);
        }
    }
}
