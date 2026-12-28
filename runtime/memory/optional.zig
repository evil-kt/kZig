// A nullable inline value keeps T at offset zero. The absent payload must
// never be read or traced. In particular it may contain undefined pointers.
pub fn kzt_Optional(comptime T: type) type {
    return extern struct {
        const Self = @This();
        pub const kzt_optional = true;
        pub const none: Self = .{ .payload = undefined, .has = false };

        payload: T,
        has: bool,

        pub fn some(value: T) Self {
            return .{ .payload = value, .has = true };
        }

        pub fn kztVisit(self: *const Self, tracer: anytype) void {
            if (self.has) tracer.value(&self.payload);
        }
    };
}
