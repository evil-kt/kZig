const std = @import("std");
const GC = @import("heap.zig").kzt_GC;
const Shared = @import("shared.zig").kzt_SharedRuntime(GC);
const expect = std.testing.expect;
const equal = std.testing.expectEqual;
const fails = std.testing.expectError;
const Atomic = std.atomic.Value(usize);

const Node = struct {
    n: usize,
    next: ?*Node = null,
};

fn waitFor(signal: *Atomic, threshold: usize, rt: *Shared) void {
    for (0..2_000_000) |_| {
        if (signal.load(.acquire) >= threshold) return;
        std.Thread.yield() catch {};
    }
    std.debug.panic("timeout: need {d}, observed {d}, state {any}", .{ threshold, signal.load(.acquire), rt.snapshot() });
}

test "H04 versioned aliases, global roots, nested access, collection from a mutator" {
    var rt = Shared.init(std.testing.allocator);
    defer rt.deinit();
    var t: Shared.Thread = undefined;
    rt.attach(&t);
    defer t.detach();
    try fails(error.NotAdmitted, t.make(Node, .{ .n = 9 }));
    try t.enter();
    try t.enter();
    const a = try t.make(Node, .{ .n = 10 });
    const b = try t.make(Node, .{ .n = 32, .next = a });
    a.next = b;
    const first = try t.root(@intFromPtr(a));
    const second = try t.root(@intFromPtr(b));
    try rt.release(first);
    try fails(error.Expired, rt.release(first));
    try fails(error.Expired, t.acquire(first));
    const reused = try t.root(@intFromPtr(b));
    try equal(first.index, reused.index);
    try expect(first.version != reused.version);
    try t.rebuild(&.{});
    const live = try rt.collect(&t, null);
    try equal(0, live.reclaimed);
    try equal(2, t.depth);
    try equal(42, a.n + b.n);
    t.leave();
    t.leave();
    try rt.release(reused);
    try equal(0, (try rt.collect(null, null)).reclaimed);
    try rt.release(second);
    try equal(2, (try rt.collect(null, null)).reclaimed);
    try equal(0, rt.heap.stats.live);
}

test "H02 frozen snapshot survives revocation and local table rebuild" {
    var rt = Shared.init(std.testing.allocator);
    defer rt.deinit();
    var owner: Shared.Thread = undefined;
    var reader: Shared.Thread = undefined;
    rt.attach(&owner);
    rt.attach(&reader);
    try owner.enter();
    const x = try owner.make(Node, .{ .n = 42 });
    const handle = try owner.root(@intFromPtr(x));
    owner.leave();
    owner.detach();
    try equal(@intFromPtr(x), try reader.acquire(handle));
    reader.leave();
    try rt.release(handle);
    try equal(0, (try rt.collect(null, null)).reclaimed);
    try equal(42, x.n);
    const Hook = struct {
        fn during(data: *anyopaque) void {
            const t: *Shared.Thread = @ptrCast(@alignCast(data));
            t.rebuild(&.{}) catch unreachable;
        }
    };
    try equal(0, (try rt.collect(null, .{ .data = &reader, .run = Hook.during })).reclaimed);
    try equal(1, (try rt.collect(null, null)).reclaimed);
    reader.detach();
    try equal(0, rt.snapshot().threads);
}

const Schedule = struct {
    rt: *Shared,
    handle: Shared.Handle,
    ready: Atomic = .init(0),
    phase: Atomic = .init(0),
    progress: Atomic = .init(0),
    admitted: Atomic = .init(0),
    resumed: Atomic = .init(0),

    fn local(s: *Schedule) void {
        var t: Shared.Thread = undefined;
        s.rt.attach(&t);
        defer t.detach();
        _ = s.ready.fetchAdd(1, .release);
        waitFor(&s.phase, 1, s.rt);
        for (0..1000) |_| _ = s.progress.fetchAdd(1, .monotonic);
        waitFor(&s.phase, 2, s.rt);
    }

    fn reader(s: *Schedule) void {
        var t: Shared.Thread = undefined;
        s.rt.attach(&t);
        defer t.detach();
        const x: *Node = @ptrFromInt(t.acquire(s.handle) catch unreachable);
        defer t.leave();
        std.debug.assert(x.n == 42);
        _ = s.ready.fetchAdd(1, .release);
        for (0..2_000_000) |_| {
            if (s.rt.snapshot().closed) break;
            std.Thread.yield() catch {};
        } else @panic("reader did not see collection request");
        t.poll();
        std.debug.assert(x.n == 42 and s.phase.load(.acquire) == 2);
        s.resumed.store(1, .release);
    }

    fn newcomer(s: *Schedule) void {
        var t: Shared.Thread = undefined;
        s.rt.attach(&t);
        defer t.detach();
        _ = s.ready.fetchAdd(1, .release);
        for (0..2_000_000) |_| {
            if (s.rt.snapshot().closed) break;
            std.Thread.yield() catch {};
        } else @panic("new accessor did not see closed gate");
        // The table retains x before waiting. No dereference precedes admission.
        const x: *Node = @ptrFromInt(t.acquire(s.handle) catch unreachable);
        defer t.leave();
        std.debug.assert(x.n == 42 and s.phase.load(.acquire) == 2);
        s.admitted.store(1, .release);
    }

    fn scan(data: *anyopaque) void {
        const s: *Schedule = @ptrCast(@alignCast(data));
        s.phase.store(1, .release);
        waitFor(&s.progress, 1000, s.rt);
        for (0..2_000_000) |_| {
            const snap = s.rt.snapshot();
            if (snap.parked == 2 and snap.waiting == 2 and snap.roots >= 2) break;
            std.Thread.yield() catch {};
        } else std.debug.panic("expected two parked readers: {any}", .{s.rt.snapshot()});
        std.debug.assert(s.resumed.load(.acquire) == 0 and s.admitted.load(.acquire) == 0);
        s.rt.release(s.handle) catch unreachable;
        s.phase.store(2, .release);
    }
};

test "H01 local progress, read-only handover and first access during a closed round" {
    var rt = Shared.init(std.testing.allocator);
    defer rt.deinit();
    var collector: Shared.Thread = undefined;
    rt.attach(&collector);
    defer collector.detach();
    try collector.enter();
    const x = try collector.make(Node, .{ .n = 42 });
    var s = Schedule{ .rt = &rt, .handle = try collector.root(@intFromPtr(x)) };
    collector.leave();
    try collector.rebuild(&.{});
    const a = try std.Thread.spawn(.{}, Schedule.local, .{&s});
    const b = try std.Thread.spawn(.{}, Schedule.reader, .{&s});
    const d = try std.Thread.spawn(.{}, Schedule.newcomer, .{&s});
    waitFor(&s.ready, 3, &rt);
    const round = try rt.collect(&collector, .{ .data = &s, .run = Schedule.scan });
    a.join();
    b.join();
    d.join();
    try equal(4, round.eligible);
    try equal(1, round.participants);
    try equal(1, round.handovers);
    try equal(0, round.reclaimed);
    try equal(1, s.admitted.load(.acquire));
    try equal(1, s.resumed.load(.acquire));
    try equal(1, (try rt.collect(&collector, null)).reclaimed);
}

const Isolation = struct {
    rt: *Shared,
    phase: Atomic = .init(0),

    fn run(testing: *Isolation) void {
        var t: Shared.Thread = undefined;
        testing.rt.attach(&t);
        defer t.detach();
        t.enter() catch unreachable;
        const depth = t.isolate();
        std.debug.assert(t.state == .isolated);
        if (t.enter()) |_| @panic("access admitted during isolation") else |err| std.debug.assert(err == error.Isolated);
        testing.phase.store(1, .release);
        waitFor(&testing.phase, 2, testing.rt);
        // The first collection has completed without this thread leaving.
        waitFor(&testing.phase, 3, testing.rt);
        var value: usize = 0;
        for (0..42) |_| value += 1;
        testing.phase.store(value, .release);
        t.resumeAccess(depth);
        std.debug.assert(t.state == .shared and t.depth == 1);
        t.leave();
    }

    fn scan(data: *anyopaque) void {
        const testing: *Isolation = @ptrCast(@alignCast(data));
        std.debug.assert(testing.rt.snapshot().isolated == 1);
        testing.phase.store(3, .release);
        waitFor(&testing.phase, 42, testing.rt);
    }
};

test "H03 isolation and collection each make progress while the other remains active" {
    var rt = Shared.init(std.testing.allocator);
    defer rt.deinit();
    var task = Isolation{ .rt = &rt };
    const worker = try std.Thread.spawn(.{}, Isolation.run, .{&task});
    waitFor(&task.phase, 1, &rt);
    try equal(0, (try rt.collect(null, null)).participants);
    try equal(1, rt.snapshot().isolated);
    task.phase.store(2, .release);
    try equal(0, (try rt.collect(null, .{ .data = &task, .run = Isolation.scan })).participants);
    worker.join();
    try equal(42, task.phase.load(.acquire));
}

test "H05 blocked user lock relinquishes access and restores nested depth" {
    const Race = struct {
        rt: *Shared,
        mutex: std.atomic.Mutex = .unlocked,
        progress: Atomic = .init(0),

        fn holder(r: *@This()) void {
            var t: Shared.Thread = undefined;
            r.rt.attach(&t);
            defer t.detach();
            t.acquireLock(&r.mutex) catch unreachable;
            defer r.mutex.unlock();
            r.progress.store(1, .release);
            waitFor(&r.progress, 3, r.rt);
            t.enter() catch unreachable;
            t.leave();
            r.progress.store(4, .release);
        }

        fn waiter(r: *@This()) void {
            var t: Shared.Thread = undefined;
            r.rt.attach(&t);
            defer t.detach();
            waitFor(&r.progress, 1, r.rt);
            t.enter() catch unreachable;
            t.enter() catch unreachable;
            r.progress.store(2, .release);
            t.acquireLock(&r.mutex) catch unreachable;
            std.debug.assert(t.depth == 2 and r.progress.load(.acquire) == 4);
            r.mutex.unlock();
            t.leave();
            t.leave();
            r.progress.store(5, .release);
        }

        fn scan(data: *anyopaque) void {
            const r: *@This() = @ptrCast(@alignCast(data));
            r.progress.store(3, .release);
            for (0..2_000_000) |_| {
                const snapshot = r.rt.snapshot();
                if (snapshot.parked == 2 and snapshot.waiting == 1) return;
                std.Thread.yield() catch {};
            }
            @panic("lock holder and waiter did not hand over");
        }
    };
    var rt = Shared.init(std.testing.allocator);
    defer rt.deinit();
    var race = Race{ .rt = &rt };
    const a = try std.Thread.spawn(.{}, Race.holder, .{&race});
    const b = try std.Thread.spawn(.{}, Race.waiter, .{&race});
    waitFor(&race.progress, 2, &rt);
    _ = try rt.collect(null, .{ .data = &race, .run = Race.scan });
    a.join();
    b.join();
    try equal(5, race.progress.load(.acquire));
}

test "H06 callback unregister stops admission, drains a foreign thread and releases roots" {
    const Invocation = struct {
        cb: *Shared.Callback,
        progress: Atomic = .init(0),
        fn invoke(data: *anyopaque) callconv(.c) void {
            const call: *@This() = @ptrCast(@alignCast(data));
            var t: Shared.Thread = undefined;
            call.cb.runtime.attach(&t);
            defer t.detach();
            const addr = call.cb.begin(&t) catch unreachable;
            defer call.cb.end(&t);
            call.progress.store(1, .release);
            waitFor(&call.progress, 2, call.cb.runtime);
            const x: *Node = @ptrFromInt(addr);
            std.debug.assert(x.n == 42);
            call.progress.store(3, .release);
        }
    };
    var rt = Shared.init(std.testing.allocator);
    defer rt.deinit();
    var owner: Shared.Thread = undefined;
    rt.attach(&owner);
    defer owner.detach();
    try owner.enter();
    const x = try owner.make(Node, .{ .n = 42 });
    var callback = try Shared.Callback.register(&owner, @intFromPtr(x));
    try fails(error.Unprotected, Shared.Callback.register(&owner, 0));
    try owner.rebuild(&.{});
    owner.leave();
    var call = Invocation{ .cb = &callback };
    const worker = try std.Thread.spawn(.{}, Invocation.invoke, .{@as(*anyopaque, @ptrCast(&call))});
    waitFor(&call.progress, 1, &rt);
    try fails(error.StillOpen, callback.drain());
    try callback.stop();
    try fails(error.Closed, callback.begin(&owner));
    call.progress.store(2, .release);
    try callback.drain();
    worker.join();
    try equal(3, call.progress.load(.acquire));
    try equal(1, (try rt.collect(&owner, null)).reclaimed);
}

test "H07 no private node hidden inside an inline shared field" {
    const Payload = struct { nested: struct { edge: *Node } };
    var rt = Shared.init(std.testing.allocator);
    defer rt.deinit();
    var t: Shared.Thread = undefined;
    rt.attach(&t);
    defer t.detach();
    try t.enter();
    defer t.leave();
    var outside = Node{ .n = 1 };
    const unsafe = try t.make(Payload, .{ .nested = .{ .edge = &outside } });
    try fails(error.PrivateEdge, t.root(@intFromPtr(unsafe)));
    const shared = try t.make(Node, .{ .n = 2 });
    unsafe.nested.edge = shared;
    const handle = try t.root(@intFromPtr(unsafe));
    try rt.release(handle);
}

test "H02 local trace rebuilds external roots from a nested private object" {
    var rt = Shared.init(std.testing.allocator);
    defer rt.deinit();
    var t: Shared.Thread = undefined;
    rt.attach(&t);
    defer t.detach();
    var local = GC.Heap.init(std.testing.allocator);
    defer local.deinit();
    t.observeLocal(&local);
    try t.enter();
    const shared = try t.make(Node, .{ .n = 42 });
    t.leave();
    const holder = try local.make(Node, .{ .n = 3, .next = shared });
    _ = local.collect(&.{@intFromPtr(holder)});
    try equal(1, rt.snapshot().roots);
    try equal(0, (try rt.collect(&t, null)).reclaimed);
    try equal(42, holder.next.?.n);
    _ = local.collect(&.{});
    try equal(0, rt.snapshot().roots);
    try equal(1, (try rt.collect(&t, null)).reclaimed);
}

test "shared root index preserves protection on OOM and rebuilds after an aborted local scan" {
    var failing = std.testing.FailingAllocator.init(std.testing.allocator, .{});
    const a = failing.allocator();
    var rt = Shared.init(a);
    defer rt.deinit();
    var t: Shared.Thread = undefined;
    rt.attach(&t);
    defer t.detach();
    var local = GC.Heap.init(std.testing.allocator);
    defer local.deinit();
    t.observeLocal(&local);
    t.index_after = 64;
    var addresses: [256]usize = undefined;
    try t.enter();
    try t.roots.ensureTotalCapacity(a, addresses.len);
    for (&addresses, 0..) |*entry, i| {
        entry.* = @intFromPtr(try rt.heap.make(usize, i));
        if (i == t.index_after) failing.fail_index = failing.alloc_index;
        try t.protect(entry.*);
        if (i == t.index_after) {
            try expect(t.index_failed);
            failing.fail_index = std.math.maxInt(usize);
        }
    }
    for (addresses) |address| try t.protect(address);
    t.leave();
    try equal(256, rt.snapshot().roots);
    try equal(0, t.root_index.count());
    try equal(0, (try rt.collect(null, null)).reclaimed);
    try t.rebuild(&addresses);
    try equal(256, t.root_index.count());
    try expect(!t.index_failed);
    try fails(error.Unprotected, t.rebuild(&.{ 0, addresses[1] }));
    try equal(256, rt.snapshot().roots);

    // Shadow-table allocation fails after enumeration starts. No root may
    // disappear just because the observer ran out of scratch storage.
    failing.fail_index = failing.alloc_index;
    _ = local.collect(addresses[0..128]);
    try expect(t.failed_rebuild);
    try equal(256, rt.snapshot().roots);
    failing.fail_index = std.math.maxInt(usize);
    try equal(0, (try rt.collect(null, null)).reclaimed);
    t.enumeration = std.math.maxInt(u32);
    var incoming: [384]usize = undefined;
    for (0..128) |i| {
        incoming[3 * i] = addresses[i] | 2;
        incoming[3 * i + 1] = addresses[i];
        incoming[3 * i + 2] = addresses[i];
    }
    _ = local.collect(&incoming);
    try equal(128, rt.snapshot().roots);
    try equal(128, t.root_index.count());
    try equal(128, (try rt.collect(null, null)).reclaimed);
    for (addresses[0..128]) |address| try expect(rt.heap.contains(address));
    _ = local.collect(addresses[0..16]);
    try equal(16, rt.snapshot().roots);
    try equal(0, t.root_index.count());
    try equal(112, (try rt.collect(null, null)).reclaimed);
}

test "cold shared roots let go of an oversized auxiliary table" {
    var rt = Shared.init(std.testing.allocator);
    defer rt.deinit();
    var t: Shared.Thread = undefined;
    rt.attach(&t);
    defer t.detach();
    try t.enter();
    for (0..4096) |i| _ = try t.make(usize, i);
    t.leave();
    try expect(t.root_index.capacity() >= 4096);
    try t.rebuild(&.{});
    try equal(0, t.root_index.capacity());
    try equal(0, t.roots.capacity);
    try equal(0, t.seen.capacity);
    try equal(4096, (try rt.collect(null, null)).reclaimed);
}

test "a failed dense implicit root prevents an incomplete sweep and releases admission" {
    var failing = std.testing.FailingAllocator.init(std.testing.allocator, .{});
    var rt = Shared.init(failing.allocator());
    defer rt.deinit();
    var t: Shared.Thread = undefined;
    rt.attach(&t);
    try t.enter();
    const obj = try rt.heap.make(Node, .{ .n = 42 });
    failing.fail_index = failing.alloc_index;
    t.protectImplicit(@intFromPtr(obj));
    failing.fail_index = std.math.maxInt(usize);
    try equal(1, rt.snapshot().incomplete);
    try fails(error.OutOfMemory, rt.collect(&t, null));
    try equal(1, t.depth);
    try expect(!rt.snapshot().closed);
    try equal(42, obj.n);
    t.leave();
    // Pruning the known roots cannot restore proof of the unknown root.
    try t.rebuild(&.{});
    try fails(error.OutOfMemory, rt.collect(null, null));
    try equal(2, rt.heap.stats.aborted);
    t.detach();
    try equal(0, rt.snapshot().incomplete);
    try equal(1, (try rt.collect(null, null)).reclaimed);
}

test "typed persistent slots duplicate atomically and reject stale or mismatched keys" {
    var rt = Shared.init(std.testing.allocator);
    defer rt.deinit();
    var thread: Shared.Thread = undefined;
    rt.attach(&thread);
    try thread.enter();
    const node = try thread.make(Node, .{ .n = 42 });
    const local = try thread.rootTyped(@intFromPtr(node), 101);
    thread.leave();
    thread.detach();

    try fails(error.WrongType, rt.retainTyped(local, 202, 303));
    try fails(error.WrongType, rt.releaseTyped(local, 202));
    const persistent = try rt.retainTyped(local, 101, 202);
    try rt.releaseTyped(local, 101);
    const pin = try rt.retainTyped(persistent, 202, 202);
    try equal(local.index, pin.index);
    try fails(error.Expired, rt.releaseTyped(local, 101));
    try rt.releaseTyped(persistent, 202);
    try fails(error.Expired, rt.retainTyped(persistent, 202, 202));
    try equal(0, (try rt.collect(null, null)).reclaimed);
    try equal(42, node.n);
    try rt.releaseTyped(pin, 202);
    try equal(1, (try rt.collect(null, null)).reclaimed);
}
