const kzt_std = @import("std");
const kzt_mod = @This();

fn kzt_new(comptime T: type, allocator: kzt_std.mem.Allocator, value: T) !*T {
    if (comptime @hasDecl(kzt_mod, "kzt_GC")) {
        if (kzt_mod.kzt_GC.Heap.fromAllocator(allocator)) |heap| return heap.make(T, value);
    }
    const obj = try allocator.create(T);
    obj.* = value;
    return obj;
}

// Alignment always leaves two low address bits for kzt_Ref. A monitor, if
// needed, follows the payload and cannot change field offsets or C structs.
fn kzt_Payload(comptime T: type) type {
    if (comptime @hasDecl(kzt_mod, "kzt_monitored") and kzt_mod.kzt_monitored(T)) {
        return extern struct {
            data: T align(@max(4, @alignOf(T))),
            monitor: kzt_std.atomic.Mutex = .unlocked,
        };
    }
    return struct { data: T align(@max(4, @alignOf(T))) };
}
