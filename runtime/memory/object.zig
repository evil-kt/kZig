pub fn kzt_object(comptime T: type, allocator: kzt_std.mem.Allocator, value: T) !kzt_Ref {
    const cell = try kzt_new(kzt_Payload(T), allocator, .{ .data = value });
    return kzt_object_handle(cell, allocator);
}

// The low bits describe the owner, independently of the type ID in memory.
pub fn kzt_object_handle(pointer: anytype, allocator: kzt_std.mem.Allocator) kzt_Ref {
    var ref = kzt_Ref.direct(pointer);
    if (comptime @hasDecl(kzt_mod, "kzt_GC")) {
        if (kzt_mod.kzt_GC.Heap.fromAllocator(allocator)) |heap| {
            ref.bits |= if (heap.shared) @as(usize, 2) else 1;
            if (comptime @hasDecl(kzt_mod, "kzt_touch")) {
                if (heap.shared) kzt_mod.kzt_touch(ref.addressOf());
            }
        }
    }
    return ref;
}

pub fn kzt_sequence_handle(pointer: anytype) kzt_Ref {
    return kzt_object_handle(pointer, pointer.allocator);
}
