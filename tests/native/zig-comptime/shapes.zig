fn lanes(comptime count: usize) usize {
    var n: usize = 1;
    for (0..count) |_| n *= 2;
    return n;
}

pub fn Packet(comptime T: type, comptime n: usize) type {
    if (@typeInfo(T) != .int) @compileError("integer packet required");
    const Word = @Int(.unsigned, @bitSizeOf(T) * 3);
    return struct {
        data: [lanes(n)]T,
        flags: Word,
    };
}

pub const Quad = Packet(i32, 2);
pub const Block = @FieldType(Quad, "data");
pub const DoubleWord = if (@sizeOf(usize) == 8) i64 else i32;
pub const Code = @Int(.unsigned, @bitSizeOf(u8) * 3);
pub const Lanes = @Vector(lanes(2), i32);

pub fn create(a: Block) Packet(i32, 2) {
    return .{ .data = a, .flags = 12 };
}

pub fn total(x: Quad) i32 {
    return x.data[0] + x.data[3] + @as(i32, @intCast(x.flags));
}

pub fn asVector(x: Block) Lanes {
    return x;
}

pub fn vectorSum(x: Lanes) i32 {
    return @reduce(.Add, x);
}

pub fn addOne(n: Code) Code {
    return n + 1;
}

pub fn implicit() Packet(i16, 1) {
    return .{ .data = .{ 11, 31 }, .flags = 0 };
}

pub fn genericSize(comptime N: usize, a: [N]i32) usize {
    return a.len;
}

pub fn fill(comptime T: type, comptime N: usize, x: T) Packet(T, N) {
    return .{ .data = @splat(x), .flags = 0 };
}

pub fn last(comptime T: type, comptime N: usize, x: Packet(T, N)) T {
    return x.data[lanes(N) - 1];
}

pub fn grow(comptime T: type, comptime N: usize, value: T) [lanes(N) + 1]T {
    return @splat(value);
}

pub fn widen(comptime T: type, n: T) @Int(.unsigned, @bitSizeOf(T) * 2) {
    return n;
}
