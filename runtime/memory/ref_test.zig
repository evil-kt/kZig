const std = @import("std");
const Ref = @import("ref.zig").kzt_Ref;
const expect = std.testing.expect;

test "G01 tagged round trip covers alignment and interior addresses" {
    var arena = std.heap.ArenaAllocator.init(std.testing.allocator);
    defer arena.deinit();
    const allocator = arena.allocator();
    const V = extern struct { x: f32, y: f32, z: f32 };
    var vectors: [4]V align(16) = @splat(.{ .x = 1, .y = 2, .z = 3 });
    try expect(@sizeOf(Ref) == @sizeOf(usize));
    try expect(@sizeOf(V) == 12);
    for (&vectors, 0..) |*v, i| {
        try expect((@intFromPtr(v) & 7) == (i % 2) * 4);
        inline for (.{ Ref.Domain.direct, Ref.Domain.local, Ref.Domain.shared }) |kind| {
            const ref = try Ref.init(allocator, v, kind, 0);
            try expect((ref.bits & 3) == @backingInt(kind));
            try expect(ref.domain() == kind);
            try expect(ref.ptr(V) == v);
        }
    }
    var bytes: [4]u8 align(16) = .{ 1, 2, 3, 4 };
    const interior = try Ref.init(allocator, &bytes[1], .shared, @intFromPtr(&bytes));
    try expect((interior.bits & 3) == 3);
    try expect(interior.domain() == .shared);
    try expect(interior.owner() == @intFromPtr(&bytes));
    try expect(interior.addressOf() == @intFromPtr(&bytes[1]));
    interior.ptr(u8).* += 1;
    try expect(bytes[1] == 3);
    const aligned = try Ref.init(allocator, &vectors[0].y, .local, @intFromPtr(&vectors[0]));
    try expect(aligned.domain() == .local and aligned.owner() == @intFromPtr(&vectors[0]));
    try expect(aligned.ptr(f32) == &vectors[0].y);
    try expect(Ref.none.bits == 0 and Ref.none.addressOf() == 0);
}
