// Scratch lives only during preparation. The output contains no pointers
// into this map or work list. Memoization precedes filling any child, and
// the explicit stack bounds native recursion independently of graph depth.
pub const kzt_Snapshot = struct {
    // The first few records double as the memo table and the pending queue.
    // The benchmark overrides this constant in a disposable generated file.
    const inline_capacity = 16;
    const Work = struct {
        source: kzt_Ref,
        result: kzt_Ref,
        fill: *const fn (*kzt_Snapshot, kzt_Ref, kzt_Ref) anyerror!void,
    };

    small: [inline_capacity]Work = undefined,
    count: usize = 0,
    next: usize = 0,
    spilled: bool = false,
    destination: kzt_std.mem.Allocator,
    scratch: kzt_std.mem.Allocator,
    seen: kzt_std.AutoHashMapUnmanaged(usize, kzt_Ref) = .empty,
    pending: kzt_std.ArrayList(Work) = .empty,

    // A callback imports several captures as one graph, so aliases and
    // cycles spanning different lexical bindings survive the hand-off.
    reuse_shared: bool = false,

    pub fn finish(self: *kzt_Snapshot) !void {
        while (self.advance()) |work| try work.fill(self, work.source, work.result);
    }

    pub fn deinit(self: *kzt_Snapshot) void {
        self.seen.deinit(self.scratch);
        self.pending.deinit(self.scratch);
    }

    pub fn previous(self: *kzt_Snapshot, address: usize) ?kzt_Ref {
        if (self.spilled) return self.seen.get(address);
        for (self.small[0..self.count]) |entry| {
            if (entry.source.addressOf() == address) return entry.result;
        }
        return null;
    }

    fn advance(self: *kzt_Snapshot) ?Work {
        if (inline_capacity != 0 and self.next < self.count) {
            defer self.next += 1;
            return self.small[self.next];
        }
        return self.pending.pop();
    }

    pub fn schedule(self: *kzt_Snapshot, work: Work) !void {
        if (inline_capacity != 0 and self.count < inline_capacity) {
            self.small[self.count] = work;
            self.count += 1;
            return;
        }
        if (!self.spilled) {
            try self.seen.ensureTotalCapacity(self.scratch, inline_capacity + 1);
            for (self.small[0..self.count]) |entry| {
                self.seen.putAssumeCapacity(entry.source.addressOf(), entry.result);
            }
            self.spilled = true;
        }
        try self.seen.put(self.scratch, work.source.addressOf(), work.result);
        try self.pending.append(self.scratch, work);
    }

    pub fn copy(comptime T: type, source: T, dest: kzt_std.mem.Allocator, comptime start: anytype) !T {
        var scratch = kzt_std.heap.ArenaAllocator.init(kzt_backing());
        defer scratch.deinit();
        var plan = kzt_Snapshot{ .destination = dest, .scratch = scratch.allocator() };
        const result = try start(&plan, source);
        try plan.finish();
        return result;
    }
};
