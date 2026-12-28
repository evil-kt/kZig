fn kzt_object(comptime T: type, allocator: kzt_std.mem.Allocator, value: T) !kzt_Ref {
    const Payload = kzt_Payload(T);
    const cell = try kzt_new(Payload, allocator, .{ .data = value });
    var ref = kzt_Ref.direct(&cell.data);
    if (comptime @hasDecl(kzt_mod, "kzt_GC")) {
        if (kzt_mod.kzt_GC.Heap.fromAllocator(allocator)) |heap| {
            if (heap.shared) {
                ref.bits |= 2;
                if (comptime @hasDecl(kzt_mod, "kzt_touch")) kzt_mod.kzt_touch(ref.addressOf());
            } else ref.bits |= 1;
        }
    }
    return ref;
}

fn kzt_sequence_handle(pointer: anytype) kzt_Ref {
    const allocator = pointer.allocator;
    var handle = kzt_Ref.direct(pointer);
    if (comptime @hasDecl(kzt_mod, "kzt_GC")) {
        if (kzt_mod.kzt_GC.Heap.fromAllocator(allocator)) |heap| {
            handle.bits |= if (heap.shared) @as(usize, 2) else 1;
            if (comptime @hasDecl(kzt_mod, "kzt_touch")) {
                if (heap.shared) kzt_mod.kzt_touch(handle.addressOf());
            }
        }
    }
    return handle;
}
