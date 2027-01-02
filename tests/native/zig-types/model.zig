pub const Item = struct {
    flag: bool = false,
    code: Code,
    pos: Position,
    stamp: i64 = 9,
};
pub const Position = extern struct {
    x: i32,
    y: i32 = 7,
    pub fn total(self: *const @This()) i32 {
        return self.x + self.y;
    }
    pub fn moveX(self: *@This(), dx: i32) void {
        self.x += dx;
    }
    pub fn moved(self: Position, dy: i32) Position {
        return .{ .x = self.x, .y = self.y + dy };
    }
};
pub const Code = enum(u8) {
    low = 2,
    high = 91,
    pub fn next(self: @This()) @This() {
        return if (self == .low) .high else .low;
    }
};
pub const Bits = packed struct { a: u16, b: u16 };
pub fn Duo(comptime T: type) type {
    return struct {
        left: T,
        right: T,
        pub fn pickSide(self: @This(), comptime left: bool) T {
            return if (left) self.left else self.right;
        }
    };
}
pub fn swap(comptime T: type, pair: Duo(T)) Duo(T) {
    return .{ .left = pair.right, .right = pair.left };
}
pub fn pack(x: Bits) Bits {
    return .{ .a = x.b, .b = x.a };
}
pub fn value(x: Code) i32 {
    return @backingInt(x);
}
pub fn pick(x: bool) Code {
    return if (x) .high else .low;
}
pub fn alias(p: *Position, other: *const Position) i32 {
    p.x += 10;
    return other.x;
}
pub fn relocate(p: *Position, delta: i32) *Position {
    p.y += delta;
    return p;
}
pub fn updateAndFail(p: *Position) !void {
    p.x += 1;
    return error.Broken;
}
