// Non-moving, single-generation tracing heap. Metadata is outside the object
// payload. The same scanner can walk a private heap or a paused shared heap.
const kzt_gc_module = @This();
pub const kzt_GC = struct {
    const supports_shared = @import("builtin").is_test or @hasDecl(kzt_gc_module, "kzt_SharedRuntime");
    const std = @import("std");
    const Allocator = std.mem.Allocator;
    pub const page_bytes = 16 * 1024;
    pub const small_limit = 2048;
    const quantum = 16;
    const words = page_bytes / quantum / 64;
    const Scan = *const fn (*Tracer, usize) void;
    const Work = struct { address: usize, scan: Scan };
    const Cell = struct { page: *Page, index: usize };

    const Page = struct {
        next: ?*Page = null,
        bytes: []align(16) u8,
        stride: usize,
        slots: usize,
        live: usize = 0,
        cursor: usize = 0,
        allocated: [words]u64 = @splat(0),
        marked: [words]u64 = @splat(0),
        // Most pages hold one shape. Pay for a slot table only if another
        // shape with the same size class actually shares the page.
        common_scan: ?Scan = null,
        scanners: ?[]?Scan = null,

        fn create(backing: Allocator, pool: ?*std.heap.MemoryPool(Page), stride: usize, large: bool, compact: bool) !*Page {
            const page = if (pool) |p| try p.create(backing) else try backing.create(Page);
            errdefer if (pool) |p| p.destroy(page) else backing.destroy(page);
            const n = if (large) 1 else page_bytes / stride;
            const bytes = try backing.alignedAlloc(u8, .@"16", if (large) stride else page_bytes);
            errdefer backing.free(bytes);
            const scans = if (compact) null else try backing.alloc(?Scan, n);
            page.* = .{ .bytes = bytes, .stride = stride, .slots = n, .scanners = scans };
            return page;
        }

        fn destroy(self: *Page, backing: Allocator, pool: ?*std.heap.MemoryPool(Page)) void {
            if (self.scanners) |scans| backing.free(scans);
            backing.free(self.bytes);
            if (pool) |p| p.destroy(self) else backing.destroy(self);
        }

        fn cell(page: *Page, address: usize) ?Cell {
            const offset = address -% @intFromPtr(page.bytes.ptr);
            if (offset >= page.bytes.len) return null;
            const index = offset / page.stride;
            if (index >= page.slots) return null;
            const bit = @as(u64, 1) << @intCast(index % 64);
            if (page.allocated[index / 64] & bit == 0) return null;
            return .{ .page = page, .index = index };
        }

        fn valid(self: *const Page, word: usize) u64 {
            const start = word * 64;
            if (start >= self.slots) return 0;
            if (self.slots - start >= 64) return ~@as(u64, 0);
            return (@as(u64, 1) << @intCast(self.slots - start)) - 1;
        }

        fn claim(self: *Page, backing: Allocator, scan: ?Scan) !?[*]u8 {
            if (self.live == self.slots) return null;
            if (self.live == 0) self.common_scan = scan;
            if (self.scanners == null and self.common_scan != scan) {
                const table = try backing.alloc(?Scan, self.slots);
                @memset(table, self.common_scan);
                self.scanners = table;
            }
            const count = (self.slots + 63) / 64;
            for (0..count) |delta| {
                const word = (self.cursor + delta) % count;
                const free = (~self.allocated[word]) & self.valid(word);
                if (free == 0) continue;
                const index = word * 64 + @ctz(free);
                self.allocated[word] |= free & (0 -% free);
                if (self.scanners) |scans| scans[index] = scan;
                self.live += 1;
                self.cursor = word;
                return self.bytes.ptr + index * self.stride;
            }
            unreachable;
        }

        fn sweep(self: *Page, keep_all: bool) usize {
            var deaths: usize = 0;
            for (0..(self.slots + 63) / 64) |word| {
                const dead = self.allocated[word] & ~self.marked[word] & self.valid(word);
                if (!keep_all) {
                    deaths += @popCount(dead);
                    self.allocated[word] &= ~dead;
                }
                self.marked[word] = 0;
            }
            self.live -= deaths;
            self.cursor = 0;
            return deaths;
        }
    };

    // Optional bridge to a per-thread shared-root table. It only observes
    // typed trace edges that are outside this private heap.
    pub const External = struct {
        ctx: *anyopaque,
        begin: *const fn (*anyopaque) void,
        observe: *const fn (*anyopaque, usize) void,
        finish: *const fn (*anyopaque, bool) void,
    };

    pub const Root = struct { address: usize = 0, scan: ?Scan = null };
    /// Long-lived frame/handle roots can be retired in any order. The
    /// registration and its payload must stay at stable addresses until release.
    pub const Anchor = struct {
        heap: ?*Heap = null,
        prev: ?*Anchor = null,
        next: ?*Anchor = null,
        root: Root = .{},

        pub fn bind(self: *Anchor, heap: *Heap, storage: anytype) !void {
            if (self.heap != null) return error.AlreadyBound;
            if (heap.shared) return error.NotPrivate;
            const T = @typeInfo(@TypeOf(storage)).pointer.child;
            self.* = .{
                .heap = heap,
                .next = heap.anchors,
                .root = .{ .address = @intFromPtr(storage), .scan = scanner(T) },
            };
            if (self.next) |other| other.prev = self;
            heap.anchors = self;
        }

        pub fn release(self: *Anchor) !void {
            const heap = self.heap orelse return error.AlreadyReleased;
            if (self.prev) |older| older.next = self.next else heap.anchors = self.next;
            if (self.next) |newer| newer.prev = self.prev;
            self.* = .{};
        }
    };

    pub const Frame = struct {
        heap: ?*Heap,
        previous: ?*Frame,
        roots: []Root,

        pub fn enter(self: *Frame, heap: ?*Heap, roots: []Root) void {
            @memset(roots, .{});
            self.* = .{ .heap = heap, .previous = null, .roots = roots };
            if (heap) |h| {
                self.previous = h.top;
                h.top = self;
            }
        }

        pub fn leave(self: *Frame) void {
            if (self.heap) |heap| {
                std.debug.assert(heap.top == self);
                heap.top = self.previous;
            }
            self.heap = null;
        }

        pub fn bind(self: *Frame, index: usize, location: anytype) void {
            const T = @typeInfo(@TypeOf(location)).pointer.child;
            self.roots[index] = .{ .address = @intFromPtr(location), .scan = scanner(T) };
        }

        pub fn pin(self: *Frame, index: usize, address: usize) void {
            self.roots[index] = .{ .address = address };
        }

        pub fn clear(self: *Frame, index: usize) void {
            self.roots[index] = .{};
        }
    };

    fn scanner(comptime T: type) Scan {
        return struct {
            fn scan(tracer: *Tracer, address: usize) void {
                const item: *const T = @ptrFromInt(address);
                tracer.value(item);
            }
        }.scan;
    }

    pub const Lookup = enum { linear, sorted, hashed, automatic };

    // The index lives only during a frozen traversal. It never contains freed
    // pages and never probes memory at an untrusted pointer. The allocator may
    // return 16 KiB extents with less than 16 KiB alignment. Each small page
    // intersects at most two buckets and each bucket at most two such pages.
    const PageIndex = struct {
        const Bucket = struct { first: *Page, second: ?*Page = null };
        sorted: std.ArrayList(*Page) = .empty,
        hashed: std.AutoHashMapUnmanaged(usize, Bucket) = .empty,
        recent: ?*Page = null,
        mode: Lookup = .linear,

        fn prepare(index: *PageIndex, heap: *Heap) void {
            const requested = if (heap.lookup_mode == .automatic)
                (if (heap.stats.pages <= 8) Lookup.linear else Lookup.hashed)
            else
                heap.lookup_mode;
            if (requested == .linear) return;
            index.build(heap, requested) catch {
                // Extra metadata is an optimization. Linear lookup is correct
                // even when there is no space for a transient index.
                index.mode = .linear;
            };
        }

        fn deinit(index: *PageIndex, allocator: Allocator) void {
            index.sorted.deinit(allocator);
            index.hashed.deinit(allocator);
        }

        fn less(_: void, a: *Page, b: *Page) bool {
            return @intFromPtr(a.bytes.ptr) < @intFromPtr(b.bytes.ptr);
        }

        fn build(index: *PageIndex, heap: *Heap, requested: Lookup) !void {
            for (heap.heads, 0..) |head, bin| {
                var current = head;
                while (current) |page| : (current = page.next) {
                    if (requested == .sorted or bin == Heap.large_bin) {
                        try index.sorted.append(heap.backing, page);
                        continue;
                    }
                    const start = @intFromPtr(page.bytes.ptr);
                    const end = start + page.bytes.len - 1;
                    for (start / page_bytes..end / page_bytes + 1) |key| {
                        const item = try index.hashed.getOrPut(heap.backing, key);
                        if (!item.found_existing) {
                            item.value_ptr.* = .{ .first = page };
                        } else {
                            std.debug.assert(item.value_ptr.second == null);
                            item.value_ptr.second = page;
                        }
                    }
                }
            }
            std.mem.sort(*Page, index.sorted.items, {}, less);
            index.mode = requested;
        }

        fn locate(index: *PageIndex, heap: *Heap, address: usize) ?Cell {
            if (index.mode == .linear) return heap.lookup(address);
            if (index.recent) |page| {
                if (page.cell(address)) |hit| return hit;
            }
            if (index.mode == .hashed) {
                if (index.hashed.get(address / page_bytes)) |bucket| {
                    if (bucket.first.cell(address)) |hit| {
                        index.recent = hit.page;
                        return hit;
                    }
                    if (bucket.second) |other| {
                        if (other.cell(address)) |hit| {
                            index.recent = hit.page;
                            return hit;
                        }
                    }
                }
            }
            var lower: usize = 0;
            var upper = index.sorted.items.len;
            while (lower < upper) {
                const mid = lower + (upper - lower) / 2;
                if (@intFromPtr(index.sorted.items[mid].bytes.ptr) <= address) lower = mid + 1 else upper = mid;
            }
            if (lower == 0) return null;
            const page = index.sorted.items[lower - 1];
            index.recent = page;
            return page.cell(address);
        }
    };

    pub const Tracer = struct {
        index: PageIndex = .{},
        heap: *Heap,
        pending: std.ArrayList(Work) = .empty,
        failed: bool = false,
        validating: bool = false,
        invalid_edge: bool = false,

        /// Query only after a successful mark, before sweeping any page.
        pub fn contains(self: *Tracer, address: usize) bool {
            const cell = self.index.locate(self.heap, address) orelse return false;
            const word = cell.index / 64;
            const bit = @as(u64, 1) << @intCast(cell.index % 64);
            return cell.page.marked[word] & bit != 0;
        }

        pub fn mark(self: *Tracer, address: usize) void {
            const cell = self.index.locate(self.heap, address) orelse {
                if (self.validating and address != 0) self.invalid_edge = true;
                if (address != 0) {
                    if (self.heap.external) |x| x.observe(x.ctx, address);
                }
                return;
            };
            const page = cell.page;
            const word = cell.index / 64;
            const bit = @as(u64, 1) << @intCast(cell.index % 64);
            if (page.marked[word] & bit != 0) return;
            page.marked[word] |= bit;
            const selected = if (page.scanners) |scans| scans[cell.index] else page.common_scan;
            if (selected) |scan| {
                self.pending.append(self.heap.backing, .{
                    .scan = scan,
                    .address = @intFromPtr(page.bytes.ptr) + page.stride * cell.index,
                }) catch {
                    self.failed = true;
                };
            }
        }

        // Only statically known reference slots are visited. Integer payloads,
        // even those numerically equal to live addresses, never become roots.
        pub fn value(self: *Tracer, location: anytype) void {
            const T = @typeInfo(@TypeOf(location)).pointer.child;
            switch (@typeInfo(T)) {
                .pointer => |ptr| {
                    if (ptr.size == .slice) {
                        if (location.*.len != 0) self.mark(@intFromPtr(location.*.ptr));
                    } else self.mark(@intFromPtr(location.*));
                },
                .optional => if (location.*) |*item| self.value(item),
                .@"struct" => |s| {
                    if (@hasDecl(T, "kztVisit")) return location.kztVisit(self);
                    inline for (s.field_names) |name| self.value(&@field(location.*, name));
                },
                .array => for (location) |*item| self.value(item),
                else => {},
            }
        }

        fn drain(self: *Tracer) void {
            while (self.pending.pop()) |item| item.scan(self, item.address);
        }
    };

    pub const Stats = struct {
        allocations: usize = 0,
        collections: usize = 0,
        aborted: usize = 0,
        reclaimed: usize = 0,
        live: usize = 0,
        used_bytes: usize = 0,
        peak_bytes: usize = 0,
        pages: usize = 0,
        large: usize = 0,
    };

    pub const Heap = struct {
        // Up to 256 bytes use multiples of 16, then powers of two. The last
        // chain holds independently sized large objects with a single slot.
        const bins = 20;
        pub const large_bin = bins - 1;
        backing: Allocator,
        heads: [bins]?*Page = @splat(null),
        top: ?*Frame = null,
        anchors: ?*Anchor = null,
        external: ?External = null,
        stats: Stats = .{},
        lookup_mode: Lookup = .automatic,
        compact_scanners: bool = true,
        pooled_headers: bool = true,
        headers: std.heap.MemoryPool(Page) = .empty,
        stress: bool = false,
        shared: bool = false,
        allocation_lock: std.atomic.Mutex = .unlocked,
        budget: usize = 256 * 1024,
        since_collection: usize = 0,
        pressure: std.atomic.Value(bool) = .init(false),
        no_collect: usize = 0,

        pub fn init(backing: Allocator) Heap {
            return .{ .backing = backing };
        }

        fn headerPool(self: *Heap) ?*std.heap.MemoryPool(Page) {
            return if (self.pooled_headers) &self.headers else null;
        }

        pub fn deinit(self: *Heap) void {
            std.debug.assert(self.top == null and self.anchors == null);
            for (&self.heads) |*head| {
                while (head.*) |page| {
                    head.* = page.next;
                    page.destroy(self.backing, self.headerPool());
                }
            }
            self.headers.deinit(self.backing);
            self.stats.pages = 0;
            self.stats.live = 0;
            self.stats.large = 0;
            self.stats.used_bytes = 0;
        }

        pub fn metadataBytes(self: *const Heap) usize {
            var bytes: usize = 0;
            for (self.heads) |head| {
                var current = head;
                while (current) |page| : (current = page.next) {
                    bytes += @sizeOf(Page);
                    if (page.scanners) |table| bytes += table.len * @sizeOf(?Scan);
                }
            }
            return bytes;
        }

        pub fn classFor(size: usize) usize {
            if (size <= 256) return (@max(1, size) - 1) / 16;
            if (size <= 512) return 16;
            if (size <= 1024) return 17;
            if (size <= small_limit) return 18;
            return large_bin;
        }

        pub fn strideFor(size: usize) usize {
            return switch (classFor(size)) {
                16 => 512,
                17 => 1024,
                18 => small_limit,
                large_bin => size,
                else => |index| (index + 1) * quantum,
            };
        }

        pub fn baseOf(self: *Heap, address: usize) ?usize {
            if (supports_shared and self.shared) while (!self.allocation_lock.tryLock()) std.Thread.yield() catch {};
            defer if (supports_shared and self.shared) self.allocation_lock.unlock();
            const cell = self.lookup(address) orelse return null;
            return @intFromPtr(cell.page.bytes.ptr) + cell.index * cell.page.stride;
        }

        fn lookup(self: *const Heap, address: usize) ?Cell {
            if (address == 0) return null;
            for (self.heads) |head| {
                var current = head;
                while (current) |page| : (current = page.next) {
                    if (page.cell(address)) |found| return found;
                }
            }
            return null;
        }

        /// Caller holds a shared access lease. Do not publish an object graph
        /// containing a pointer to a private or unregistered allocation.
        pub fn shareable(self: *Heap, address: usize) bool {
            if (!self.shared or address == 0) return false;
            while (!self.allocation_lock.tryLock()) std.Thread.yield() catch {};
            defer self.allocation_lock.unlock();
            var tracer = Tracer{ .heap = self, .validating = true };
            tracer.index.prepare(self);
            defer tracer.index.deinit(self.backing);
            defer tracer.pending.deinit(self.backing);
            tracer.mark(address);
            tracer.drain();
            for (self.heads) |head| {
                var current = head;
                while (current) |page| : (current = page.next) @memset(&page.marked, 0);
            }
            return !tracer.invalid_edge and !tracer.failed;
        }

        pub fn contains(self: *const Heap, address: usize) bool {
            return self.lookup(address) != null;
        }

        fn reserve(self: *Heap, length: usize, scan: ?Scan) ![*]u8 {
            if (comptime @hasDecl(@import("root"), "kzig_gc_event")) @import("root").kzig_gc_event(1);
            if (supports_shared and self.shared) while (!self.allocation_lock.tryLock()) std.Thread.yield() catch {};
            defer if (supports_shared and self.shared) self.allocation_lock.unlock();
            if (!self.shared and self.no_collect == 0 and (self.stress or self.since_collection +| length > self.budget)) {
                _ = self.collect(&.{});
            }
            const index = classFor(length);
            const stride = strideFor(length);
            var current = self.heads[index];
            if (index == large_bin) current = null;
            while (current) |page| : (current = page.next) {
                if (try page.claim(self.backing, scan)) |memory| {
                    self.allocated(stride);
                    return memory;
                }
            }
            const page = try Page.create(self.backing, self.headerPool(), stride, index == large_bin, self.compact_scanners);
            page.next = self.heads[index];
            self.heads[index] = page;
            self.stats.pages += 1;
            if (index == large_bin) self.stats.large += 1;
            self.allocated(stride);
            return (try page.claim(self.backing, scan)).?;
        }

        fn allocated(self: *Heap, size: usize) void {
            self.since_collection +|= size;
            if (self.shared and self.since_collection >= self.budget) self.pressure.store(true, .release);
            self.stats.allocations += 1;
            self.stats.live += 1;
            self.stats.used_bytes += size;
            self.stats.peak_bytes = @max(self.stats.peak_bytes, self.stats.used_bytes);
        }

        pub fn make(self: *Heap, comptime T: type, value: T) !*T {
            if (@alignOf(T) > quantum) @compileError("over-aligned GC object");
            // Protect nested constructor arguments across the allocation point.
            var frame: Frame = undefined;
            var roots: [1]Root = undefined;
            frame.enter(if (self.shared) null else self, &roots);
            defer frame.leave();
            frame.bind(0, &value);
            const bytes = try self.reserve(@sizeOf(T), if (hasRefs(T)) scanner(T) else null);
            const object: *T = @ptrCast(@alignCast(bytes));
            object.* = value;
            return object;
        }

        pub fn collect(self: *Heap, extra: []const usize) usize {
            return self.collectObserved(extra, {}, null);
        }

        pub fn collectObserved(
            self: *Heap,
            extra: []const usize,
            ctx: anytype,
            comptime after_mark: ?*const fn (@TypeOf(ctx), *Tracer) void,
        ) usize {
            if (self.no_collect != 0) return 0;
            if (comptime @hasDecl(@import("root"), "kzig_gc_event")) @import("root").kzig_gc_event(2);
            var tracer = Tracer{ .heap = self };
            if (self.external) |x| x.begin(x.ctx);
            tracer.index.prepare(self);
            defer tracer.index.deinit(self.backing);
            defer tracer.pending.deinit(self.backing);
            var frame = self.top;
            while (frame) |f| : (frame = f.previous) {
                for (f.roots) |root| {
                    if (root.address == 0) continue;
                    if (root.scan) |scan| scan(&tracer, root.address) else tracer.mark(root.address);
                }
            }
            var anchor = self.anchors;
            while (anchor) |registered| : (anchor = registered.next) {
                registered.root.scan.?(&tracer, registered.root.address);
            }
            for (extra) |root| tracer.mark(root);
            tracer.drain();
            // Failure to enqueue a marked object invalidates this whole sweep.
            // Keep everything and clear marks for the next attempt.
            if (self.external) |x| x.finish(x.ctx, !tracer.failed);
            if (after_mark) |observer| {
                if (!tracer.failed) observer(ctx, &tracer);
            }
            if (tracer.failed) self.stats.aborted += 1;
            self.stats.collections += 1;
            self.since_collection = 0;
            self.pressure.store(false, .release);
            var count: usize = 0;
            for (&self.heads, 0..) |*head, bin| {
                var link = head;
                while (link.*) |page| {
                    const dead = page.sweep(tracer.failed);
                    count += dead;
                    self.stats.used_bytes -= dead * page.stride;
                    if (page.live == 0) {
                        link.* = page.next;
                        page.destroy(self.backing, self.headerPool());
                        self.stats.pages -= 1;
                        if (bin == large_bin) self.stats.large -= 1;
                    } else link = &page.next;
                }
            }
            self.stats.live -= count;
            if (self.stats.pages == 0 and self.pooled_headers) _ = self.headers.reset(self.backing, .free_all);
            self.stats.reclaimed += count;
            return count;
        }

        const vtable = Allocator.VTable{
            .alloc = allocRaw,
            .resize = Allocator.noResize,
            .remap = remapRaw,
            .free = Allocator.noFree,
        };

        pub fn allocator(self: *Heap) Allocator {
            return .{ .ptr = self, .vtable = &vtable };
        }

        pub fn fromAllocator(a: Allocator) ?*Heap {
            if (a.vtable != &vtable) return null;
            return @ptrCast(@alignCast(a.ptr));
        }

        fn allocRaw(ptr: *anyopaque, len: usize, alignment: std.mem.Alignment, _: usize) ?[*]u8 {
            if (alignment.toByteUnits() > quantum) return null;
            const heap: *Heap = @ptrCast(@alignCast(ptr));
            return heap.reserve(len, null) catch null;
        }

        fn remapRaw(ptr: *anyopaque, bytes: []u8, alignment: std.mem.Alignment, len: usize, ra: usize) ?[*]u8 {
            var roots: [1]Root = undefined;
            var frame: Frame = undefined;
            const owner: *Heap = @ptrCast(@alignCast(ptr));
            frame.enter(if (owner.shared) null else owner, &roots);
            defer frame.leave();
            frame.pin(0, @intFromPtr(bytes.ptr));
            const dest = allocRaw(ptr, len, alignment, ra) orelse return null;
            const count = @min(bytes.len, len);
            @memcpy(dest[0..count], bytes[0..count]);
            return dest;
        }
    };

    pub fn hasRefs(comptime T: type) bool {
        return switch (@typeInfo(T)) {
            .pointer => true,
            .optional => |optional| hasRefs(optional.child),
            .array => |array| hasRefs(array.child),
            .@"struct" => |s| blk: {
                if (@hasDecl(T, "kztVisit")) break :blk true;
                inline for (s.field_types) |Field| if (hasRefs(Field)) break :blk true;
                break :blk false;
            },
            else => false,
        };
    }
};
