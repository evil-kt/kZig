pub const kzt_std = @import("std");
const kzt_mod = @This();

pub fn kzt_new(comptime T: type, allocator: kzt_std.mem.Allocator, value: T) !*T {
    if (comptime @hasDecl(kzt_mod, "kzt_GC")) {
        if (kzt_mod.kzt_GC.Heap.fromAllocator(allocator)) |heap| return heap.make(T, value);
    }
    const obj = try allocator.create(T);
    obj.* = value;
    return obj;
}
