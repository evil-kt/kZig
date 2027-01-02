/// The gate protects registration, admission and root publication. Heap
/// allocation has a separate lock. Never keep the gate across user callbacks,
/// tracing, or waits for a thread to hand over its roots.
pub fn kzt_SharedRuntime(comptime GC: type) type {
    return kzt_SharedRuntimeWithWeak(GC, void);
}

pub fn kzt_SharedRuntimeWithWeak(comptime GC: type, comptime Weak: type) type {
    return struct {
        const std = @import("std");
        const Self = @This();
        const Slot = struct { address: usize, version: u32 = 1, type_id: usize = 0 };
        pub const Handle = packed struct(u64) { index: u32, version: u32 };
        pub const State = enum { local, shared, parked, isolated };
        pub const Snapshot = struct {
            closed: bool,
            epoch: usize,
            threads: usize,
            active: usize,
            parked: usize,
            isolated: usize,
            roots: usize,
            incomplete: usize = 0,
            waiting: usize,
        };
        pub const Round = struct {
            epoch: usize,
            eligible: usize,
            participants: usize,
            handovers: usize,
            reclaimed: usize,
            joined: bool = false,
        };
        pub const Hook = struct {
            data: *anyopaque,
            run: *const fn (*anyopaque) void,
        };
        pub const Thread = struct {
            runtime: *Self,
            next: ?*Thread = null,
            state: State = .local,
            depth: usize = 0,
            roots: std.ArrayList(usize) = .empty,
            seen: std.ArrayList(usize) = .empty,
            // Keep a dense snapshot for collection. A secondary index avoids
            // quadratic membership checks on large per-thread root tables.
            root_index: std.AutoHashMapUnmanaged(usize, u32) = .empty,
            index_after: usize = 64,
            index_failed: bool = false,
            enumeration: u32 = 0,
            failed_rebuild: bool = false,
            incomplete: bool = false,
            registered: bool = true,
            last_epoch: usize = 0,

            pub fn detach(t: *Thread) void {
                const rt = t.runtime;
                rt.lock();
                defer rt.unlock();
                std.debug.assert(t.registered and t.state == .local and t.depth == 0);
                var link = &rt.first;
                while (link.*) |current| : (link = &current.next) {
                    if (current == t) {
                        link.* = current.next;
                        t.registered = false;
                        rt.registered -= 1;
                        t.roots.deinit(rt.heap.backing);
                        t.seen.deinit(rt.heap.backing);
                        t.root_index.deinit(rt.heap.backing);
                        return;
                    }
                }
                unreachable;
            }

            pub fn enter(t: *Thread) !void {
                const rt = t.runtime;
                rt.lock();
                defer rt.unlock();
                if (!t.registered) return error.NotRegistered;
                if (t.state == .isolated) return error.Isolated;
                if (t.state == .parked) return error.Parked;
                if (t.depth != 0) {
                    t.depth += 1;
                    return;
                }
                t.admitLocked(1);
            }

            fn admitLocked(t: *Thread, depth: usize) void {
                const rt = t.runtime;
                if (comptime @hasDecl(@import("root"), "kzig_gc_event")) @import("root").kzig_gc_event(3);
                if (rt.closed) {
                    t.state = .parked;
                    rt.waiting += 1;
                    while (rt.closed) rt.waitLocked();
                    rt.waiting -= 1;
                }
                t.state = .shared;
                t.depth = depth;
                t.last_epoch = rt.epoch;
                rt.active += 1;
            }

            pub fn leave(t: *Thread) void {
                const rt = t.runtime;
                rt.lock();
                defer rt.unlock();
                std.debug.assert(t.state == .shared and t.depth > 0);
                t.depth -= 1;
                if (t.depth == 0) t.handoverLocked(.local);
            }

            fn handoverLocked(t: *Thread, state: State) void {
                const rt = t.runtime;
                if (t.state == .shared) {
                    rt.active -= 1;
                    if (rt.closed) {
                        rt.handovers += 1;
                        // A polling reader proceeds directly to waitLocked. The
                        // condition wait releases the mutex without unlock(), so
                        // notify the coordinator before the last reader parks.
                        if (rt.active == 0) {
                            if (rt.wait_io) |io| rt.condition.broadcast(io);
                        }
                    }
                }
                t.last_epoch = rt.epoch;
                t.state = state;
            }

            pub fn poll(t: *Thread) void {
                if (t.state != .shared) return;
                const rt = t.runtime;
                rt.lock();
                defer rt.unlock();
                if (!rt.closed) return;
                const depth = t.depth;
                t.handoverLocked(.parked);
                t.admitLocked(depth);
            }

            /// A potentially blocking call relinquishes shared access first.
            /// Roots are already in the per-thread table when it becomes visible.
            pub fn suspendAccess(t: *Thread) usize {
                const rt = t.runtime;
                rt.lock();
                defer rt.unlock();
                std.debug.assert(t.state == .local or t.state == .shared);
                const depth = t.depth;
                t.handoverLocked(.parked);
                t.depth = 0;
                return depth;
            }

            pub fn resumeAccess(t: *Thread, depth: usize) void {
                const rt = t.runtime;
                rt.lock();
                defer rt.unlock();
                std.debug.assert(t.state == .parked or t.state == .isolated);
                if (depth != 0) t.admitLocked(depth) else t.state = .local;
            }

            pub fn isolate(t: *Thread) usize {
                const rt = t.runtime;
                rt.lock();
                defer rt.unlock();
                std.debug.assert(t.state == .local or t.state == .shared);
                const depth = t.depth;
                t.handoverLocked(.isolated);
                t.depth = 0;
                return depth;
            }

            fn holds(t: *Thread, address: usize) bool {
                if (t.root_index.count() != 0) return t.root_index.contains(address);
                return std.mem.indexOfScalar(usize, t.roots.items, address) != null;
            }

            fn fallback(t: *Thread) void {
                t.root_index.clearRetainingCapacity();
                t.index_failed = true;
            }

            fn holdLocked(t: *Thread, address: usize) !void {
                if (address == 0 or t.holds(address)) return;
                const backing = t.runtime.heap.backing;
                // Only failure of the dense, authoritative write can fail
                // protection. A failed acceleration structure is disposable.
                try t.roots.append(backing, address);
                if (t.index_failed or t.roots.items.len <= t.index_after) return;
                if (t.root_index.count() != 0) {
                    t.root_index.put(backing, address, 0) catch t.fallback();
                    return;
                }
                const count = std.math.cast(u32, t.roots.items.len) orelse return t.fallback();
                t.root_index.ensureTotalCapacity(backing, count) catch return t.fallback();
                for (t.roots.items) |held| t.root_index.putAssumeCapacity(held, 0);
            }

            /// Some compiler-inserted field reads have no exception channel.
            /// If even the dense table cannot grow, keep this thread marked
            /// incomplete until detachment. An ordinary local scan cannot
            /// prove the missing entry absent from all temporary aliases.
            pub fn protectImplicit(t: *Thread, address: usize) void {
                const rt = t.runtime;
                rt.lock();
                defer rt.unlock();
                if (t.state != .shared) @trap();
                t.holdLocked(address) catch {
                    t.incomplete = true;
                };
            }

            pub fn protect(t: *Thread, address: usize) !void {
                const rt = t.runtime;
                rt.lock();
                defer rt.unlock();
                if (t.state != .shared) return error.NotAdmitted;
                try t.holdLocked(address);
            }

            /// Resolve and protect an existing strong root under one lock.
            /// If a collection has closed admission the original slot or the
            /// frozen snapshot already protects this address before we wait.
            pub fn acquire(t: *Thread, handle: Handle) !usize {
                return t.acquireTyped(handle, 0);
            }

            pub fn acquireTyped(t: *Thread, handle: Handle, type_id: usize) !usize {
                const rt = t.runtime;
                rt.lock();
                defer rt.unlock();
                if (t.state != .local and t.state != .shared) return error.NotAdmitted;
                const slot = try rt.resolveLocked(handle);
                if (slot.type_id != type_id) return error.WrongType;
                const address = slot.address;
                try t.holdLocked(address);
                if (t.depth == 0) t.admitLocked(1) else t.depth += 1;
                return address;
            }

            /// Replace the snapshot only after a complete local enumeration.
            /// Additions must already be protected before a thread leaves SHARED.
            pub fn rebuild(t: *Thread, live: []const usize) !void {
                const rt = t.runtime;
                rt.lock();
                defer rt.unlock();
                if (t.state != .local and t.state != .shared) return error.NotAdmitted;
                for (live) |address| {
                    if (!t.holds(address)) return error.Unprotected;
                }
                // A concurrent collection uses a frozen snapshot. Release
                // oversized work buffers only once the table is empty.
                if (live.len == 0 and (t.roots.capacity >= 1024 or t.seen.capacity >= 1024)) {
                    t.roots.clearAndFree(rt.heap.backing);
                    t.seen.clearAndFree(rt.heap.backing);
                    t.root_index.deinit(rt.heap.backing);
                    t.root_index = .empty;
                    t.index_failed = false;
                    return;
                }
                // For a non-empty replacement the dense array already fits
                // every distinct address, even when the input has duplicates.
                if (t.root_index.capacity() > 2048 and live.len < t.root_index.capacity() / 16) {
                    t.root_index.deinit(rt.heap.backing);
                    t.root_index = .empty;
                } else t.root_index.clearRetainingCapacity();
                t.index_failed = false;
                t.roots.clearRetainingCapacity();
                for (live) |address| try t.holdLocked(address);
            }

            pub fn observeLocal(t: *Thread, heap: *GC.Heap) void {
                std.debug.assert(!heap.shared);
                heap.external = .{ .ctx = t, .begin = beginLocal, .observe = observe, .finish = finishLocal };
            }

            fn beginLocal(ctx: *anyopaque) void {
                const t: *Thread = @ptrCast(@alignCast(ctx));
                t.seen.clearRetainingCapacity();
                t.failed_rebuild = false;
                t.enumeration +%= 1;
                if (t.enumeration == 0) {
                    var it = t.root_index.valueIterator();
                    while (it.next()) |stamp| stamp.* = 0;
                    t.enumeration = 1;
                }
            }

            fn observe(ctx: *anyopaque, address: usize) void {
                const t: *Thread = @ptrCast(@alignCast(ctx));
                // An erased object pointer may carry the shared tag.
                const raw = address & ~@as(usize, 3);
                if (t.root_index.count() != 0) {
                    const entry = t.root_index.getEntry(address) orelse t.root_index.getEntry(raw) orelse return;
                    if (entry.value_ptr.* == t.enumeration) return;
                    entry.value_ptr.* = t.enumeration;
                    t.seen.append(t.runtime.heap.backing, entry.key_ptr.*) catch {
                        t.failed_rebuild = true;
                    };
                    return;
                }
                for (t.roots.items) |held| {
                    if (held != address and held != raw) continue;
                    if (std.mem.indexOfScalar(usize, t.seen.items, held) != null) return;
                    t.seen.append(t.runtime.heap.backing, held) catch {
                        t.failed_rebuild = true;
                    };
                    return;
                }
            }

            fn finishLocal(ctx: *anyopaque, success: bool) void {
                const t: *Thread = @ptrCast(@alignCast(ctx));
                if (success and !t.failed_rebuild) t.rebuild(t.seen.items) catch return;
            }

            pub fn acquireLock(t: *Thread, mutex: *std.atomic.Mutex) !void {
                if (t.state == .isolated) return error.Isolated;
                if (mutex.tryLock()) return;
                const prior = t.suspendAccess();
                while (!mutex.tryLock()) std.Thread.yield() catch {};
                t.resumeAccess(prior);
            }

            pub fn make(t: *Thread, comptime T: type, value: T) !*T {
                if (t.state != .shared) return error.NotAdmitted;
                const object = try t.runtime.heap.make(T, value);
                try t.protect(@intFromPtr(object));
                return object;
            }

            pub fn weakTyped(t: *Thread, address: usize, type_id: u32) !Handle {
                if (t.state != .shared) return error.NotAdmitted;
                const rt = t.runtime;
                rt.lock();
                defer rt.unlock();
                if (address == 0 or !t.holds(address)) {
                    return error.Unprotected;
                }
                if (!rt.heap.shareable(address)) return error.PrivateEdge;
                return rt.weak.create(Handle, rt.heap.backing, address, type_id);
            }

            /// A weak target can disappear during a frozen round. Wait for
            /// admission *before* resolving, then hold it before relinquishing
            /// SHARED. This deliberately differs from a strong slot lookup.
            pub fn promoteWeak(t: *Thread, handle: Handle, type_id: u32) !?usize {
                try t.enter();
                defer t.leave();
                const rt = t.runtime;
                rt.lock();
                defer rt.unlock();
                const address = (try rt.weak.lookup(handle, type_id)) orelse return null;
                try t.holdLocked(address);
                return address;
            }

            pub fn root(t: *Thread, address: usize) !Handle {
                return t.rootTyped(address, 0);
            }

            pub fn rootTyped(t: *Thread, address: usize, type_id: usize) !Handle {
                if (t.state != .shared) return error.NotAdmitted;
                const rt = t.runtime;
                rt.lock();
                defer rt.unlock();
                if (address == 0 or !t.holds(address)) {
                    return error.Unprotected;
                }
                if (!rt.heap.shareable(address)) return error.PrivateEdge;
                return rt.insertLocked(address, type_id);
            }
        };

        fn insertLocked(rt: *Self, address: usize, type_id: usize) !Handle {
            for (rt.slots.items, 0..) |*slot, index| {
                if (slot.address != 0 or slot.version == 0) continue;
                slot.address = address;
                slot.type_id = type_id;
                return .{ .index = @intCast(index), .version = slot.version };
            }
            if (rt.slots.items.len >= 0x80000000) return error.TableFull;
            const index: u32 = @intCast(rt.slots.items.len);
            try rt.slots.append(rt.heap.backing, .{ .address = address, .type_id = type_id });
            return .{ .index = index, .version = 1 };
        }

        /// Copy under the same lock as revocation. The original strong slot
        /// already protects this graph, including during a frozen GC snapshot.
        pub fn retainTyped(rt: *Self, handle: Handle, expected: usize, tag: usize) !Handle {
            rt.lock();
            defer rt.unlock();
            const slot = try rt.resolveLocked(handle);
            if (slot.type_id != expected) return error.WrongType;
            return rt.insertLocked(slot.address, tag);
        }

        /// One strong handle per registration. Stop admitting callbacks
        /// before waiting for in-flight work, then release the context.
        pub const Callback = struct {
            runtime: *Self,
            handle: Handle,
            accepting: bool = true,
            in_flight: usize = 0,

            pub fn register(t: *Thread, address: usize) !Callback {
                const handle = try t.root(address);
                return .{ .runtime = t.runtime, .handle = handle };
            }

            pub fn begin(cb: *Callback, t: *Thread) !usize {
                const rt = cb.runtime;
                rt.lock();
                if (!cb.accepting or t.runtime != rt or !t.registered) {
                    rt.unlock();
                    return error.Closed;
                }
                cb.in_flight += 1;
                rt.unlock();
                errdefer cb.finish();
                return t.acquire(cb.handle);
            }

            fn finish(cb: *Callback) void {
                cb.runtime.lock();
                defer cb.runtime.unlock();
                cb.in_flight -= 1;
            }

            pub fn end(cb: *Callback, t: *Thread) void {
                t.leave();
                cb.finish();
            }

            pub fn stop(cb: *Callback) !void {
                cb.runtime.lock();
                defer cb.runtime.unlock();
                if (!cb.accepting) return error.Closed;
                cb.accepting = false;
            }

            pub fn drain(cb: *Callback) !void {
                const rt = cb.runtime;
                rt.lock();
                if (cb.accepting) {
                    rt.unlock();
                    return error.StillOpen;
                }
                while (cb.in_flight != 0) rt.waitLocked();
                rt.unlock();
                try rt.release(cb.handle);
            }
        };

        heap: GC.Heap,
        gate: std.atomic.Mutex = .unlocked,
        wait_io: ?std.Io = null,
        spin_count: usize = 0,
        mutex: std.Io.Mutex = .init,
        condition: std.Io.Condition = .init,
        sleepers: usize = 0,
        slots: std.ArrayList(Slot) = .empty,
        weak: Weak = if (Weak == void) {} else .{},
        first: ?*Thread = null,
        registered: usize = 0,
        active: usize = 0,
        waiting: usize = 0,
        epoch: usize = 0,
        failed_epoch: usize = 0,
        handovers: usize = 0,
        closed: bool = false,

        pub fn init(backing: std.mem.Allocator) Self {
            var heap = GC.Heap.init(backing);
            heap.shared = true;
            return .{ .heap = heap };
        }

        pub fn deinit(rt: *Self) void {
            std.debug.assert(rt.first == null and !rt.closed);
            rt.slots.deinit(rt.heap.backing);
            if (Weak != void) rt.weak.deinit(rt.heap.backing);
            rt.heap.deinit();
        }

        fn lock(rt: *Self) void {
            if (rt.wait_io) |io| return rt.mutex.lockUncancelable(io);
            while (!rt.gate.tryLock()) std.Thread.yield() catch {};
        }

        fn unlock(rt: *Self) void {
            if (rt.wait_io) |io| {
                if (rt.sleepers > 0) rt.condition.broadcast(io);
                rt.mutex.unlock(io);
            } else rt.gate.unlock();
        }

        fn waitLocked(rt: *Self) void {
            if (comptime @hasDecl(@import("root"), "kzig_gc_event")) @import("root").kzig_gc_event(4);
            if (rt.wait_io) |io| {
                rt.sleepers += 1;
                rt.condition.waitUncancelable(io, &rt.mutex);
                rt.sleepers -= 1;
                return;
            }
            rt.unlock();
            if (rt.spin_count == 0) {
                std.Thread.yield() catch {};
            } else {
                for (0..rt.spin_count) |_| std.atomic.spinLoopHint();
            }
            rt.lock();
        }

        pub fn attach(rt: *Self, thread: *Thread) void {
            rt.lock();
            defer rt.unlock();
            thread.* = .{ .runtime = rt, .next = rt.first, .last_epoch = rt.epoch };
            rt.first = thread;
            rt.registered += 1;
        }

        fn resolveLocked(rt: *Self, handle: Handle) !*Slot {
            if (handle.index >= rt.slots.items.len) return error.Expired;
            const slot = &rt.slots.items[handle.index];
            if (slot.version != handle.version or slot.address == 0) return error.Expired;
            return slot;
        }

        pub fn valid(rt: *Self, handle: Handle) bool {
            rt.lock();
            defer rt.unlock();
            _ = rt.resolveLocked(handle) catch return false;
            return true;
        }

        pub fn releaseWeak(rt: *Self, handle: Handle) bool {
            rt.lock();
            defer rt.unlock();
            return rt.weak.release(handle);
        }

        pub fn release(rt: *Self, handle: Handle) !void {
            return rt.releaseTyped(handle, null);
        }

        pub fn releaseTyped(rt: *Self, handle: Handle, expected: ?usize) !void {
            rt.lock();
            defer rt.unlock();
            const slot = try rt.resolveLocked(handle);
            if (expected) |tag| if (slot.type_id != tag) return error.WrongType;
            slot.address = 0;
            slot.version +%= 1; // retire on wrap; never issue version zero
        }

        pub fn snapshot(rt: *Self) Snapshot {
            rt.lock();
            defer rt.unlock();
            var result = Snapshot{
                .closed = rt.closed,
                .epoch = rt.epoch,
                .threads = rt.registered,
                .active = rt.active,
                .parked = 0,
                .isolated = 0,
                .roots = 0,
                .waiting = rt.waiting,
            };
            var cursor = rt.first;
            while (cursor) |t| : (cursor = t.next) {
                if (t.state == .parked) result.parked += 1;
                if (t.state == .isolated) result.isolated += 1;
                if (t.incomplete) result.incomplete += 1;
                result.roots += t.roots.items.len;
            }
            return result;
        }

        fn purgeMarked(rt: *Self, tracer: *GC.Tracer) void {
            rt.lock();
            defer rt.unlock();
            rt.weak.purge(tracer);
        }

        pub fn collect(rt: *Self, coordinator: ?*Thread, hook: ?Hook) !Round {
            rt.lock();
            const saved = if (coordinator) |t| t.depth else 0;
            if (coordinator) |t| {
                if (t.state == .isolated or t.state == .parked) {
                    rt.unlock();
                    return error.NotAdmitted;
                }
                if (saved != 0) {
                    t.depth = 0;
                    t.handoverLocked(.local);
                }
            }
            defer {
                if (saved != 0) coordinator.?.admitLocked(saved);
                rt.unlock();
            }
            if (rt.closed) {
                const epoch = rt.epoch;
                while (rt.closed and epoch == rt.epoch) rt.waitLocked();
                if (rt.failed_epoch == epoch) return error.OutOfMemory;
                return .{ .epoch = epoch, .joined = true, .eligible = 0, .participants = 0, .handovers = 0, .reclaimed = 0 };
            }
            rt.closed = true;
            rt.epoch += 1;
            rt.handovers = 0;
            defer rt.closed = false;
            errdefer rt.failed_epoch = rt.epoch;
            const participants = rt.active;
            const eligible = rt.registered;
            while (rt.active != 0) rt.waitLocked();

            var roots: std.ArrayList(usize) = .empty;
            defer roots.deinit(rt.heap.backing);
            for (rt.slots.items) |slot| {
                if (slot.address != 0) try roots.append(rt.heap.backing, slot.address);
            }
            var cursor = rt.first;
            while (cursor) |t| : (cursor = t.next) {
                if (t.incomplete) {
                    rt.heap.stats.aborted += 1;
                    return error.OutOfMemory;
                }
                try roots.appendSlice(rt.heap.backing, t.roots.items);
            }
            const use_marks = if (Weak != void) rt.weak.use_marks and rt.weak.count != 0 else false;
            rt.unlock();
            if (hook) |h| h.run(h.data);
            const reclaimed = if (Weak != void and use_marks)
                rt.heap.collectObserved(roots.items, rt, purgeMarked)
            else
                rt.heap.collect(roots.items);
            rt.lock();
            if (Weak != void and !use_marks) rt.weak.purge(&rt.heap);
            return .{
                .epoch = rt.epoch,
                .eligible = eligible,
                .participants = participants,
                .handovers = rt.handovers,
                .reclaimed = reclaimed,
            };
        }
    };
}
