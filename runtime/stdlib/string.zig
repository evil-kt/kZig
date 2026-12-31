// String length and indexing use UTF-16 code units, including unpaired units.
// Only the explicit UTF-8 boundary requires well-formed Unicode.
pub const kzt_Text = extern struct {
    const Domain = enum(u32) { literal, scoped, local, shared };
    data: [*]const u16,
    len: u32,
    storage: Domain,

    pub fn from(units: []const u16) kzt_Text {
        return .{ .data = units.ptr, .len = @intCast(units.len), .storage = .literal };
    }

    pub fn owned(allocator: kzt_std.mem.Allocator, units: []const u16) kzt_Text {
        if (units.len == 0) return from(&.{});
        var text = from(units);
        text.storage = .scoped;
        if (comptime @hasDecl(kzt_mod, "kzt_GC")) {
            if (kzt_mod.kzt_GC.Heap.fromAllocator(allocator)) |heap| {
                text.storage = if (heap.shared) .shared else .local;
            }
        }
        text.kztTransfer();
        return text;
    }

    pub fn kztTransfer(self: kzt_Text) void {
        if (comptime @hasDecl(kzt_mod, "kzt_touch")) {
            if (self.storage == .shared) kzt_mod.kzt_touch(@intFromPtr(self.data));
        }
    }

    pub fn kztVisit(self: *const kzt_Text, tracer: anytype) void {
        if (self.storage != .literal and self.len != 0) tracer.mark(@intFromPtr(self.data));
    }

    pub fn slice(self: kzt_Text) []const u16 {
        self.kztTransfer();
        return self.data[0..self.len];
    }

    pub fn size(self: kzt_Text) i32 {
        return @intCast(self.len);
    }

    pub fn hashCode(self: kzt_Text) i32 {
        var hash: i32 = 0;
        for (self.slice()) |c| hash = hash *% 31 +% @as(i32, c);
        return hash;
    }

    pub fn equals(self: kzt_Text, other: kzt_Text) bool {
        return kzt_std.mem.eql(u16, self.slice(), other.slice());
    }

    fn isSpace(c: u16) bool {
        return switch (c) {
            9...13, 28...32, 0x00a0, 0x1680, 0x2000...0x200a, 0x2028, 0x2029, 0x202f, 0x205f, 0x3000 => true,
            else => false,
        };
    }

    pub fn compare(self: kzt_Text, other: kzt_Text) i32 {
        const n = @min(self.len, other.len);
        for (self.slice()[0..n], other.slice()[0..n]) |a, b| {
            if (a != b) return @as(i32, a) - @as(i32, b);
        }
        return self.size() - other.size();
    }

    pub fn blank(self: kzt_Text) bool {
        for (self.slice()) |unit| if (!isSpace(unit)) return false;
        return true;
    }

    pub fn trimmed(self: kzt_Text, allocator: kzt_std.mem.Allocator) !kzt_Text {
        self.kztTransfer();
        var begin: usize = 0;
        var end = self.len;
        while (begin < end and isSpace(self.data[begin])) begin += 1;
        while (end > begin and isSpace(self.data[end - 1])) end -= 1;
        // Copy even an unchanged slice. This can be the escape copy in complete().
        return owned(allocator, try allocator.dupe(u16, self.data[begin..end]));
    }

    pub fn get(self: kzt_Text, index: i32) u16 {
        return self.slice()[@intCast(index)];
    }

    pub fn concat(a: kzt_Text, allocator: kzt_std.mem.Allocator, b: kzt_Text) !kzt_Text {
        if (a.len + b.len > 0x7fffffff) return error.OutOfMemory;
        const units = try allocator.alloc(u16, a.len + b.len);
        @memcpy(units[0..a.len], a.slice());
        @memcpy(units[a.len..], b.slice());
        return owned(allocator, units);
    }

    pub fn part(self: kzt_Text, allocator: kzt_std.mem.Allocator, start: i32, end: i32) !kzt_Text {
        if (start < 0 or end < start or end > self.size()) return error.Bounds;
        return owned(allocator, try allocator.dupe(u16, self.slice()[@intCast(start)..@intCast(end)]));
    }

    pub fn chars(self: kzt_Text, comptime Seq: type, comptime id: u32, allocator: kzt_std.mem.Allocator) !*Seq {
        const dest = try Seq.init(allocator, self.size(), id);
        @memcpy(dest.items, self.slice());
        dest.meta.len = @intCast(dest.items.len);
        return dest;
    }

    pub fn fromChars(seq: anytype, allocator: kzt_std.mem.Allocator) !kzt_Text {
        return owned(allocator, try allocator.dupe(u16, seq.items[0..seq.meta.len]));
    }

    pub fn fromCharRange(seq: anytype, allocator: kzt_std.mem.Allocator, start: i32, count: i32) !kzt_Text {
        if (start < 0 or count < 0) return error.Bounds;
        const begin: usize = @intCast(start);
        const n: usize = @intCast(count);
        if (begin > seq.meta.len or n > seq.meta.len - begin) return error.Bounds;
        return owned(allocator, try allocator.dupe(u16, seq.items[begin..][0..n]));
    }

    pub fn scalar(value: anytype, allocator: kzt_std.mem.Allocator) !kzt_Text {
        if (@TypeOf(value) == u16) return owned(allocator, try allocator.dupe(u16, &.{value}));
        var buf: [64]u8 = undefined;
        const bytes = if (comptime @typeInfo(@TypeOf(value)) == .float)
            floatText(&buf, value)
        else
            kzt_std.fmt.bufPrint(&buf, "{any}", .{value}) catch unreachable;
        const units = try allocator.alloc(u16, bytes.len);
        for (bytes, units) |byte, *unit| unit.* = byte;
        return owned(allocator, units);
    }

    fn floatText(buffer: []u8, value: anytype) []const u8 {
        if (kzt_std.math.isNan(value)) return "NaN";
        if (kzt_std.math.isInf(value)) return if (value < 0) "-Infinity" else "Infinity";
        if (value == 0) return if (kzt_std.math.signbit(value)) "-0.0" else "0.0";
        const magnitude = @abs(value);
        var tmp: [64]u8 = undefined;
        const raw = if (magnitude < 0.001 or magnitude >= 10000000.0)
            kzt_std.fmt.bufPrint(&tmp, "{e}", .{value}) catch unreachable
        else
            kzt_std.fmt.bufPrint(&tmp, "{d}", .{value}) catch unreachable;
        const split = kzt_std.mem.indexOfScalar(u8, raw, 'e') orelse raw.len;
        @memcpy(buffer[0..split], raw[0..split]);
        var end = split;
        if (kzt_std.mem.indexOfScalar(u8, raw[0..split], '.') == null) {
            @memcpy(buffer[end..][0..2], ".0");
            end += 2;
        }
        if (split != raw.len) {
            buffer[end] = 'E';
            end += 1;
            const exponent = raw[split + 1 ..];
            const digits = if (exponent[0] == '+') exponent[1..] else exponent;
            @memcpy(buffer[end..][0..digits.len], digits);
            end += digits.len;
        }
        return buffer[0..end];
    }

    pub fn read(allocator: kzt_std.mem.Allocator, address: i64, length: i32) !kzt_Text {
        if (length == 0) return from(&.{});
        if (address <= 0 or length < 0) return error.InvalidSlice;
        const bytes: [*]const u8 = @ptrFromInt(@as(usize, @intCast(address)));
        return owned(allocator, try kzt_std.unicode.utf8ToUtf16LeAlloc(allocator, bytes[0..@intCast(length)]));
    }

    pub fn write(self: kzt_Text, allocator: kzt_std.mem.Allocator, address: i64, capacity: i32) !i32 {
        if (capacity < 0) return error.InvalidSlice;
        const bytes = try kzt_std.unicode.utf16LeToUtf8Alloc(allocator, self.slice());
        defer allocator.free(bytes);
        if (bytes.len > capacity) return error.Bounds;
        if (bytes.len == 0) return 0;
        if (address <= 0) return error.InvalidSlice;
        const dest: [*]u8 = @ptrFromInt(@as(usize, @intCast(address)));
        @memcpy(dest[0..bytes.len], bytes);
        return @intCast(bytes.len);
    }
};
