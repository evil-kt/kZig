// Compiler-verified immutable tables. A direct reference keeps this data
// outside the allocator and both heaps. The only allowed consumers are
// reads through a read-only view, including calls with a read-only effect.
fn kzt_int_table(comptime data: []const i32) kzt_Ref {
    const Storage = struct {
        const view: kzt_Seq(i32) = .{
            .allocator = undefined,
            .items = @constCast(data),
            .len = data.len,
        };
    };
    return kzt_Ref.direct(&Storage.view);
}

// A mutable backing buffer, or a reversed List view. Only fixed arrays can
// expose an element address. Views and lists use the owner's current buffer.
fn kzt_Seq(comptime T: type) type {
    return struct {
        const Self = @This();
        const projected = @typeInfo(T) == .@"struct" and @hasDecl(T, "kzt_erased");
        const Projection = struct {
            owner: kzt_Ref,
            length: *const fn (kzt_Ref) i32,
            item: *const fn (kzt_Ref, i32, kzt_std.mem.Allocator) anyerror!T,
        };
        projection: if (projected) ?Projection else void = if (projected) null else {},
        allocator: kzt_std.mem.Allocator,
        items: []T,
        len: usize,
        reverse_of: ?*Self = null,

        pub fn kztVisit(self: *const Self, tracer: anytype) void {
            if (projected) {
                if (self.projection) |view| tracer.value(&view.owner);
            }
            if (self.reverse_of) |other| tracer.mark(@intFromPtr(other));
            if (self.items.len > 0) tracer.mark(@intFromPtr(self.items.ptr));
            for (self.items[0..self.len]) |*item| tracer.value(item);
        }

        fn init(allocator: kzt_std.mem.Allocator, capacity: i32, _: bool) !*Self {
            if (capacity < 0) return error.NegativeLength;
            const items = try allocator.alloc(T, @intCast(capacity));
            return kzt_new(Self, allocator, .{
                .allocator = allocator,
                .items = items,
                .len = 0,
            });
        }

        fn reverse(self: *Self, allocator: kzt_std.mem.Allocator) !*Self {
            if (self.reverse_of) |other| return other;
            return kzt_new(Self, allocator, .{
                .allocator = allocator,
                .items = &.{},
                .len = 0,
                .reverse_of = self,
            });
        }

        fn size(self: *const Self) i32 {
            if (self.reverse_of) |owner| return owner.size();
            if (projected) {
                if (self.projection) |view| return view.length(view.owner);
            }
            return @intCast(self.len);
        }

        fn slot(self: *Self, index: i32) *T {
            if (index < 0 or index >= self.size()) @trap();
            const i: usize = @intCast(index);
            if (self.reverse_of) |owner| return &owner.items[owner.len - 1 - i];
            return &self.items[i];
        }

        fn projectedGet(self: *Self, index: i32, allocator: kzt_std.mem.Allocator) anyerror!T {
            if (self.reverse_of) |other| return other.projectedGet(other.size() - index - 1, allocator);
            if (self.projection) |view| return view.item(view.owner, index, allocator);
            return self.get(index);
        }

        fn get(self: *Self, index: i32) T {
            return self.slot(index).*;
        }

        fn set(self: *Self, index: i32, value: T) void {
            self.slot(index).* = value;
        }

        fn replace(self: *Self, index: i32, value: T) T {
            const dest = self.slot(index);
            const old = dest.*;
            dest.* = value;
            return old;
        }

        fn add(self: *Self, value: T) !bool {
            if (self.reverse_of != null or self.len >= 0x7fffffff) @trap();
            if (self.len == self.items.len) {
                const cap = @min(@as(usize, 0x7fffffff), @max(4, self.len * 2));
                const buffer = try self.allocator.alloc(T, cap);
                @memcpy(buffer[0..self.len], self.items[0..self.len]);
                self.allocator.free(self.items);
                self.items = buffer;
            }
            self.items[self.len] = value;
            self.len += 1;
            return true;
        }

        fn duplicate(self: *Self, allocator: kzt_std.mem.Allocator) !*Self {
            const clone = try init(allocator, self.size(), true);
            for (clone.items, 0..) |*dest, i| dest.* = self.get(@intCast(i));
            clone.len = clone.items.len;
            return clone;
        }
    };
}
