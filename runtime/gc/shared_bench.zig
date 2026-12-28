// Run separately from functional tests: zig test runtime/gc/shared_bench.zig -O ReleaseFast
const std = @import("std");
const Shared = @import("shared.zig").kzt_SharedRuntime(@import("heap.zig").kzt_GC);
const Node = struct { n: usize, next: ?*Node = null };
const Atomic = std.atomic.Value(usize);
const threads = 4;
const samples = 201;

fn now() u64 {
    return @intCast(std.Io.Timestamp.now(std.testing.io, .awake).nanoseconds);
}

const Trial = struct {
    rt: *Shared,
    handle: Shared.Handle,
    ready: Atomic = .init(0),
    done: Atomic = .init(0),
    operations: Atomic = .init(0),
    begin_scan: u64 = 0,

    fn checkpoint(data: *anyopaque) void {
        const trial: *Trial = @ptrCast(@alignCast(data));
        trial.begin_scan = now();
    }

    fn run(t: *Trial, shared: bool) void {
        var worker: Shared.Thread = undefined;
        t.rt.attach(&worker);
        defer worker.detach();
        var local = Node{ .n = 42 };
        const object: *Node = if (shared) @ptrFromInt(worker.acquire(t.handle) catch unreachable) else &local;
        defer if (shared) worker.leave();
        _ = t.ready.fetchAdd(1, .release);
        var count: usize = 0;
        var checksum: usize = 0;
        while (t.done.load(.acquire) == 0) {
            for (0..64) |_| {
                const read: *volatile usize = &object.n;
                checksum +%= read.*;
            }
            count += 64;
            if (shared) worker.poll();
        }
        std.mem.doNotOptimizeAway(checksum);
        _ = t.operations.fetchAdd(count, .monotonic);
    }
};

fn bench(mode: enum { yield, condition, spin }, active: usize) !void {
    var rt = Shared.init(std.heap.page_allocator);
    if (mode == .condition) rt.wait_io = std.testing.io;
    if (mode == .spin) rt.spin_count = 64;
    defer rt.deinit();
    var source: Shared.Thread = undefined;
    rt.attach(&source);
    try source.enter();
    var head: ?*Node = null;
    for (0..128) |i| head = try source.make(Node, .{ .n = i + 1, .next = head });
    const key = try source.root(@intFromPtr(head.?));
    source.leave();
    source.detach();
    var trial = Trial{ .rt = &rt, .handle = key };
    var pool: [threads]std.Thread = undefined;
    for (&pool, 0..) |*thread, i| thread.* = try std.Thread.spawn(.{}, Trial.run, .{ &trial, i < active });
    while (trial.ready.load(.acquire) != threads) std.Thread.yield() catch {};
    var handshake: [samples]u64 = undefined;
    var elapsed: [samples]u64 = undefined;
    var total: usize = 0;
    const start = now();
    for (0..samples) |i| {
        const before = now();
        const result = try rt.collect(null, .{ .data = &trial, .run = Trial.checkpoint });
        const after = now();
        handshake[i] = trial.begin_scan - before;
        elapsed[i] = after - before;
        total += result.participants;
        if (result.reclaimed != 0) return error.UnexpectedReclaim;
        // Keep a mutator interval between consecutive requests.
        while (now() - after < 100_000) std.atomic.spinLoopHint();
    }
    trial.done.store(1, .release);
    const end = now();
    for (pool) |thread| thread.join();
    std.mem.sort(u64, &elapsed, {}, std.sort.asc(u64));
    std.mem.sort(u64, &handshake, {}, std.sort.asc(u64));
    std.debug.print("{s},{d},{d},{d},{d},{d},{d},{d},{d},{d},{d}\n", .{
        @tagName(mode),           active,       total,        threads * samples, handshake[100],
        handshake[198],           elapsed[100], elapsed[190], elapsed[198],      trial.operations.load(.acquire) * 1000 / (end - start),
        rt.heap.stats.peak_bytes,
    });
    try rt.release(key);
    try std.testing.expectEqual(128, (try rt.collect(null, null)).reclaimed);
}

test "H08 access fraction and wait policy" {
    std.debug.print("\npolicy,accessors,handovers,registered,gate_p50_ns,gate_p99_ns,p50_ns,p95_ns,p99_ns,reads_per_us,peak_payload_bytes\n", .{});
    for ([_]usize{ 0, 1, 2, 4 }) |active| {
        try bench(.yield, active);
        try bench(.condition, active);
        try bench(.spin, active);
    }
}
