// A measuring pass permits one exact-size allocation even for nested
// boxes. The fill pass checks the length again before every write.
pub const kzt_Display = struct {
    destination: ?[]u16 = null,
    used: usize = 0,

    pub fn units(self: *kzt_Display, value: []const u16) !void {
        if (value.len > 0x7fffffff - self.used) return error.OutOfMemory;
        const end = self.used + value.len;
        if (self.destination) |dest| {
            if (end > dest.len) return error.DisplayChanged;
            @memcpy(dest[self.used..end], value);
        }
        self.used = end;
    }

    pub fn ascii(self: *kzt_Display, value: []const u8) !void {
        if (value.len > 0x7fffffff - self.used) return error.OutOfMemory;
        const end = self.used + value.len;
        if (self.destination) |dest| {
            if (end > dest.len) return error.DisplayChanged;
            for (value, dest[self.used..end]) |b, *out| out.* = b;
        }
        self.used = end;
    }

    pub fn scalar(self: *kzt_Display, value: anytype) !void {
        if (@TypeOf(value) == u16) return self.units(&.{value});
        var buf: [64]u8 = undefined;
        const bytes = if (comptime @typeInfo(@TypeOf(value)) == .float)
            kzt_Text.floatText(&buf, value)
        else
            kzt_std.fmt.bufPrint(&buf, "{any}", .{value}) catch unreachable;
        try self.ascii(bytes);
    }

    pub fn render(allocator: kzt_std.mem.Allocator, value: kzt_Dyn) !kzt_Text {
        var pass = kzt_Display{};
        try @import("root").kzt_display_dynamic(&pass, value, 0);
        const output = try allocator.alloc(u16, pass.used);
        errdefer allocator.free(output);
        pass = .{ .destination = output };
        try @import("root").kzt_display_dynamic(&pass, value, 0);
        if (output.len != pass.used) return error.DisplayChanged;
        return kzt_Text.owned(allocator, output);
    }
};

pub fn kzt_unsupported_display(_: anytype) anyerror!void {
    return error.UnsupportedDisplay;
}
