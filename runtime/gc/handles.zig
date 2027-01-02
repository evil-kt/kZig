// The shared collector owns all published payloads. A local ticket follows
// the originating attachment. persist() creates an independent strong slot
// which any registered thread may open, even after that attachment ends.
pub const kzt_Managed = struct {
    const Slot = kzt_Shared.Handle;
    const Heap = kzt_GC.Heap;
    const Local = struct {
        owner: ?*Heap,
        slot: Slot,
        tag: usize,
        next: ?*Local,
        allocator: kzt_std.mem.Allocator,
    };
    threadlocal var locals: ?*Local = null;

    // Serialize Kotlin sections of foreign calls, including read-modify-write
    // on captured variables. A foreign call can block waiting for a callback
    // on another thread, so kzt_Pause releases both privileges together.
    var gate: kzt_std.atomic.Mutex = .unlocked;
    threadlocal var depth: usize = 0;

    pub fn suspendCalls() usize {
        const previous = depth;
        depth = 0;
        if (previous != 0) gate.unlock();
        return previous;
    }

    pub fn resumeCalls(previous: usize) void {
        if (previous != 0) {
            while (!gate.tryLock()) kzt_std.Thread.yield() catch {};
            depth = previous;
        }
    }

    pub fn retainSlot(token: u64, from: usize, to: usize) !Slot {
        return kzt_world.retainTyped(@bitCast(token), from, to) catch |failure| switch (failure) {
            error.Expired, error.WrongType => error.InvalidKotlinHandle,
            else => failure,
        };
    }

    pub fn releaseSlot(token: u64, tag: usize) !void {
        kzt_world.releaseTyped(@bitCast(token), tag) catch return error.InvalidKotlinHandle;
    }

    fn link(slot: Slot, tag: usize, owner: ?*Heap) !void {
        const allocator = kzt_backing();
        const ticket = try allocator.create(Local);
        ticket.* = .{ .owner = owner, .slot = slot, .tag = tag, .allocator = allocator, .next = locals };
        locals = ticket;
    }

    fn unlink(p: *?*Local) void {
        const entry = p.*.?;
        p.* = entry.next;
        kzt_world.releaseTyped(entry.slot, entry.tag) catch unreachable;
        entry.allocator.destroy(entry);
    }

    pub fn detach(heap: *Heap) void {
        var next = &locals;
        while (next.*) |ticket| {
            if (ticket.owner == heap) unlink(next) else next = &ticket.next;
        }
    }

    pub fn Handle(comptime T: type, comptime kotlin_name: []const u8) type {
        return struct {
            const Self = @This();
            const Value = T;
            const class_name = kotlin_name;
            var local_key: u8 = 0;
            var public_key: u8 = 0;
            token: u64,
            persistent: bool = false,

            fn tag(self: Self) usize {
                return @intFromPtr(if (self.persistent) &public_key else &local_key);
            }

            fn find(self: Self) !*?*Local {
                var p = &locals;
                while (p.*) |ticket| : (p = &ticket.next) {
                    if (@as(u64, @bitCast(ticket.slot)) == self.token and ticket.tag == self.tag()) return p;
                }
                return error.InvalidKotlinHandle;
            }

            pub fn persist(self: Self) !Self {
                if (!self.persistent) _ = try self.find();
                const slot = try retainSlot(self.token, self.tag(), @intFromPtr(&public_key));
                return .{ .token = @bitCast(slot), .persistent = true };
            }

            pub fn retain(self: Self) !Self {
                if (self.persistent) return self.persist();
                const local = (try self.find()).*.?;
                const slot = try retainSlot(self.token, self.tag(), self.tag());
                errdefer kzt_world.release(slot) catch unreachable;
                try link(slot, self.tag(), local.owner);
                return .{ .token = @bitCast(slot) };
            }

            pub fn release(self: Self) !void {
                if (self.persistent) return releaseSlot(self.token, self.tag());
                unlink(try self.find());
            }
        };
    }

    pub fn publish(comptime T: type, value: T, tag: usize) !u64 {
        const thread = kzt_thread.?;
        const payload = try thread.make(T, value);
        return @bitCast(try thread.rootTyped(@intFromPtr(payload), tag));
    }

    pub fn cell(comptime T: type, value: T) !*T {
        const thread = kzt_thread.?;
        try thread.enter();
        defer thread.leave();
        return thread.make(T, value);
    }

    pub const Scope = struct {
        registration: kzt_Registration = .{},
        attachment: kzt_Attachment = .{},
        heap: Heap = undefined,
        pins: kzt_std.ArrayList(Slot) = .empty,
        previous_auto: bool = false,

        pub fn enter(self: *Scope, stress: bool) void {
            self.registration.enter();
            const thread = kzt_thread.?;
            if (depth == 0) thread.acquireLock(&gate) catch @trap();
            depth += 1;
            self.previous_auto = kzt_auto_access;
            kzt_auto_access = false;
            thread.enter() catch @trap();
            self.attachment.attach(&self.heap, stress);
            thread.observeLocal(kzt_current.?);
        }

        pub fn leave(self: *Scope) void {
            for (self.pins.items) |lease| kzt_world.release(lease) catch unreachable;
            self.pins.deinit(kzt_world.heap.backing);
            self.attachment.detach();
            kzt_thread.?.leave();
            kzt_auto_access = self.previous_auto;
            depth -= 1;
            if (depth == 0) gate.unlock();
            self.registration.leave();
        }

        pub fn allocator(_: *Scope) kzt_std.mem.Allocator {
            return kzt_world.heap.allocator();
        }

        // A separate strong slot spans the entire call, even if a local GC
        // rebuilds the thread root table or the caller revokes the ticket.
        pub fn pin(self: *Scope, token: u64, tag: usize) !usize {
            try self.pins.ensureUnusedCapacity(kzt_world.heap.backing, 1);
            const lease = try retainSlot(token, tag, tag);
            self.pins.appendAssumeCapacity(lease);
            const thread = kzt_thread.?;
            const address = try thread.acquireTyped(lease, tag);
            thread.leave();
            return address;
        }

        pub fn borrow(self: *Scope, handle: anytype) !*@TypeOf(handle).Value {
            if (!handle.persistent) _ = try handle.find();
            return @ptrFromInt(try self.pin(handle.token, handle.tag()));
        }

        pub fn open(self: *Scope, handle: anytype) !@TypeOf(handle).Value {
            return kzt_transfer((try self.borrow(handle)).*);
        }

        pub fn keep(self: *Scope, comptime H: type, value: H.Value) !H {
            const key = @intFromPtr(&H.local_key);
            const token = try publish(H.Value, value, key);
            errdefer releaseSlot(token, key) catch unreachable;
            try link(@bitCast(token), key, if (self.attachment.owned == null) kzt_current else null);
            return .{ .token = token };
        }
    };
};
