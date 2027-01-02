// Per-call native storage. Inputs remain rooted in the caller. Nothing from
// this scratch arena is ever installed as a Kotlin address or a GC descriptor.
const kzt_value_module = @This();
pub const kzt_ZigValues = struct {
    const Self = @This();
    const Key = struct { address: usize, tag: u32 };
    const Alias = struct { original: kzt_Ref, writable: bool };
    const Work = struct {
        source: usize,
        native: usize,
        count: usize,
        writable: bool,
        encode: *const fn (*Self, Work) anyerror!void,
        decode: *const fn (*Self, Work, bool) anyerror!void,
    };
    const Buffer = struct { tag: u32, handle: kzt_Ref, native: usize, len: usize, writable: bool, index: ?usize };
    arena: kzt_std.heap.ArenaAllocator,
    work: kzt_std.ArrayList(Work) = .empty,
    buffers: kzt_std.ArrayList(Buffer) = .empty,
    addresses: kzt_std.AutoHashMapUnmanaged(Key, usize) = .empty,
    handles: kzt_std.AutoHashMapUnmanaged(Key, Alias) = .empty,

    pub fn init() Self {
        return .{ .arena = kzt_std.heap.ArenaAllocator.init(kzt_backing()) };
    }

    // Copyback can remove the last edge to an old field before allocation
    // of a returned array. Keep the original handles visible during that gap.
    pub fn kztVisit(self: *const Self, tracer: anytype) void {
        var aliases = self.handles.valueIterator();
        while (aliases.next()) |alias| tracer.value(&alias.original);
        for (self.buffers.items) |*item| tracer.value(&item.handle);
    }

    pub fn deinit(self: *Self) void {
        self.arena.deinit();
    }

    // Work items are copied before conversion. Converting a field can add new
    // work and reallocate the queue, including for cycles and shared tails.
    fn adapters(comptime K: type, comptime N: type, comptime into: anytype, comptime out: anytype) type {
        return struct {
            fn encode(ctx: *Self, job: Work) anyerror!void {
                const src: [*]const K = @ptrFromInt(job.source);
                const dst: [*]N = @ptrFromInt(job.native);
                for (0..job.count) |i| dst[i] = try into(ctx, src[i]);
            }

            fn decode(ctx: *Self, job: Work, check: bool) anyerror!void {
                const src: [*]const N = @ptrFromInt(job.native);
                const dst: [*]K = @ptrFromInt(job.source);
                for (0..job.count) |i| {
                    const value = try out(ctx, src[i]);
                    if (!check) dst[i] = value;
                }
            }
        };
    }

    pub fn buffer(self: *Self, comptime K: type, comptime N: type, comptime tag: u32, ref: kzt_Ref, writable: bool, comptime into: anytype, comptime out: anytype) anyerror![]N {
        const seq = ref.ptr(kzt_value_module.kzt_Seq(K));
        const len = seq.meta.len;
        for (self.buffers.items) |*item| {
            if (item.tag != tag or item.handle.addressOf() != ref.addressOf()) continue;
            item.writable = item.writable or writable;
            if (item.index) |index| {
                const job = &self.work.items[index];
                job.writable = job.writable or writable;
            }
            const base: [*]N = @ptrFromInt(item.native);
            return base[0..len];
        }
        const scratch = self.arena.allocator();
        // Distinct zero-length buffers still need distinct identities when
        // they are embedded in returned pointer or slice fields.
        var index: ?usize = null;
        const data: []N = if (len == 0) (try scratch.alloc(N, 1))[0..0] else if (comptime @TypeOf(into) == @TypeOf(null))
            @ptrCast(seq.items[0..len])
        else blk: {
            const native = try scratch.alloc(N, len);
            const Adapter = adapters(K, N, into, out);
            index = self.work.items.len;
            try self.work.append(scratch, .{ .source = @intFromPtr(seq.items.ptr), .native = @intFromPtr(native.ptr), .count = len, .writable = writable, .encode = Adapter.encode, .decode = Adapter.decode });
            break :blk native;
        };
        try self.buffers.append(scratch, .{ .tag = tag, .handle = ref, .native = @intFromPtr(data.ptr), .len = len, .writable = writable, .index = index });
        return data;
    }

    pub fn recoverBuffer(self: *Self, comptime tag: u32, ptr: anytype, len: ?usize, writable: bool) !kzt_Ref {
        for (self.buffers.items) |item| {
            if (item.tag != tag or item.native != @intFromPtr(ptr)) continue;
            if ((writable and !item.writable) or (len != null and len.? != item.len)) return error.InvalidBorrow;
            return item.handle;
        }
        return error.InvalidBorrow;
    }

    pub fn fixed(comptime N: type, comptime count: usize, data: []N) !*[count]N {
        if (data.len != count) return error.Length;
        return data[0..count];
    }

    fn remember(self: *Self, comptime tag: u32, pointer: anytype, ref: kzt_Ref, writable: bool) !void {
        const entry = try self.handles.getOrPut(self.arena.allocator(), .{ .tag = tag, .address = @intFromPtr(pointer) });
        if (!entry.found_existing or writable) entry.value_ptr.* = .{ .original = ref, .writable = writable };
    }

    pub fn borrow(self: *Self, comptime K: type, comptime N: type, comptime tag: u32, ref: kzt_Ref, comptime writable: bool, comptime nullable: bool, comptime into: anytype, comptime out: anytype) anyerror!(if (nullable) ?*N else *N) {
        if (ref.bits == 0) {
            if (nullable) return null;
            return error.InvalidBorrow;
        }
        const source = ref.ptr(K);
        if (comptime K == N) {
            try self.remember(tag, source, ref, writable);
            return source;
        }
        const address = @intFromPtr(source);
        // A Ref to an element of an array parameter must observe the same
        // native cell as a slice indexing that element.
        for (self.buffers.items) |item| {
            if (item.tag != tag) continue;
            const job = &self.work.items[item.index orelse continue];
            if (address < job.source) continue;
            const delta = address - job.source;
            if (delta % @sizeOf(K) != 0 or delta / @sizeOf(K) >= job.count) continue;
            const ptr: *N = @ptrFromInt(job.native + delta / @sizeOf(K) * @sizeOf(N));
            job.writable = job.writable or writable;
            try self.remember(tag, ptr, ref, writable);
            return ptr;
        }
        const scratch = self.arena.allocator();
        const key = Key{ .address = address, .tag = tag };
        if (self.addresses.get(key)) |index| {
            const job = &self.work.items[index];
            job.writable = job.writable or writable;
            const ptr: *N = @ptrFromInt(job.native);
            try self.remember(tag, ptr, ref, writable);
            return ptr;
        }
        const ptr = try scratch.create(N);
        const Adapter = adapters(K, N, into, out);
        try self.addresses.put(scratch, key, self.work.items.len);
        try self.work.append(scratch, .{ .source = address, .native = @intFromPtr(ptr), .count = 1, .writable = writable, .encode = Adapter.encode, .decode = Adapter.decode });
        try self.remember(tag, ptr, ref, writable);
        return ptr;
    }

    pub fn recover(self: *Self, comptime tag: u32, ptr: anytype, writable: bool, nullable: bool) !kzt_Ref {
        const address = @intFromPtr(ptr);
        if (address == 0 and nullable) return .none;
        const alias = self.handles.get(.{ .address = address, .tag = tag }) orelse return error.InvalidBorrow;
        if (writable and !alias.writable) return error.InvalidBorrow;
        return alias.original;
    }

    pub fn prepare(self: *Self) anyerror!void {
        var i: usize = 0;
        while (i < self.work.items.len) : (i += 1) {
            const job = self.work.items[i];
            try job.encode(self, job);
        }
    }

    pub fn commit(self: *Self) anyerror!void {
        // Check every returned pointer before replacing any structured
        // Kotlin value. Decoding does not allocate or mutate the maps.
        for ([_]bool{ true, false }) |check| {
            for (self.work.items) |job| {
                if (job.writable) try job.decode(self, job, check);
            }
        }
    }

    pub fn copy(self: *Self, comptime Seq: type, comptime N: type, comptime tag: u32, allocator: kzt_std.mem.Allocator, data: []const N, comptime out: anytype) anyerror!kzt_Ref {
        if (data.len > 0x7fffffff) return error.OutOfMemory;
        const seq = try Seq.init(allocator, @intCast(data.len), tag);
        for (data, 0..) |value, i| {
            seq.items[i] = try out(self, value);
            seq.meta.len += 1;
        }
        return kzt_value_module.kzt_sequence_handle(seq);
    }
};
