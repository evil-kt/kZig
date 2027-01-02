// The caller keeps each Kotlin owner rooted until result conversion completes.
// Never store an incoming Zig slice or pointer in a managed result.
const kzt_interop = @This();
pub const kzt_Zig = struct {
    const std = @import("std");

    pub fn slice(comptime T: type, seq: anytype) []T {
        const data = seq.items[0..seq.meta.len];
        if (@sizeOf(@TypeOf(data[0])) != @sizeOf(T)) @compileError("invalid Zig element size");
        return @ptrCast(data);
    }

    pub fn fixed(comptime T: type, comptime n: usize, seq: anytype) !*[n]T {
        const data = slice(T, seq);
        if (data.len != n) return error.Length;
        return data[0..n];
    }

    pub fn optional(comptime T: type, ref: anytype) ?*T {
        return if (ref.bits == 0) null else ref.ptr(T);
    }

    pub fn encode(allocator: std.mem.Allocator, text: anytype) ![]u8 {
        return std.unicode.utf16LeToUtf8Alloc(allocator, text.slice());
    }

    pub fn string(comptime T: type, allocator: std.mem.Allocator, data: []const T) !kzt_interop.kzt_Text {
        if (data.len > 0x7fffffff) return error.OutOfMemory;
        const units = if (T == u16)
            try allocator.dupe(u16, data)
        else
            try std.unicode.utf8ToUtf16LeAlloc(allocator, data);
        return kzt_interop.kzt_Text.owned(allocator, units);
    }

    pub fn array(comptime T: type, comptime Seq: type, comptime id: u32, allocator: std.mem.Allocator, data: []const T) !kzt_interop.kzt_Ref {
        if (data.len > 0x7fffffff) return error.OutOfMemory;
        const seq = try Seq.init(allocator, @intCast(data.len), id);
        const dest: []T = @ptrCast(seq.items);
        @memcpy(dest, data);
        seq.meta.len = @intCast(data.len);
        return kzt_interop.kzt_sequence_handle(seq);
    }
};
