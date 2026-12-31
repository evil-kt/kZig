pub fn kzt_manualAllocator() kzt_std.mem.Allocator {
    const root = @import("root");
    if (@hasDecl(root, "kzig_manual_allocator")) return root.kzig_manual_allocator();
    return kzt_std.heap.page_allocator;
}

pub fn kzt_buffer(ref: kzt_Ref, capacity: usize) ![]u8 {
    if (ref.bits == 0 or ref.bits & 3 != 3 or ref.owner() != 1) return error.NotAttached;
    const bytes: [*]u8 = @ptrFromInt(ref.addressOf());
    return bytes[0..capacity];
}

fn kzt_Cell(comptime T: type) type {
    return struct { value: T align(8) };
}

pub fn kzt_manualAlloc(comptime T: type, initial: T) !kzt_Ref {
    const cell = try kzt_manualAllocator().create(kzt_Cell(T));
    cell.value = initial;
    kzt_trace(5);
    return kzt_Ref.direct(&cell.value);
}

pub fn kzt_attach(comptime T: type, allocator: kzt_std.mem.Allocator, raw: i64) !kzt_Ref {
    if (raw <= 0) return error.InvalidAddress;
    const address: usize = @intCast(raw);
    if (address % @alignOf(T) != 0) return error.InvalidAddress;
    // An attached pointer never confers release authority. The handle is
    // scoped to the invocation, while the foreign bytes remain caller-owned.
    const p: *T = @ptrFromInt(address);
    return kzt_Ref.init(allocator, p, .direct, 1);
}

pub fn kzt_manualFree(comptime T: type, handle: kzt_Ref) void {
    if (handle.bits & 3 != 0) @trap();
    const cell: *kzt_Cell(T) = @alignCast(@fieldParentPtr("value", handle.ptr(T)));
    kzt_manualAllocator().destroy(cell);
    kzt_trace(6);
}

fn kzt_OwnedObject(comptime T: type) type {
    return struct { handle: kzt_Ref, payload: kzt_Payload(T) };
}

pub fn kzt_manualObject(comptime T: type, initial: T) !kzt_Ref {
    const owner = try kzt_manualAllocator().create(kzt_OwnedObject(T));
    owner.payload = .{ .data = initial };
    owner.handle = kzt_Ref.direct(&owner.payload);
    kzt_trace(5);
    return kzt_Ref.direct(&owner.handle);
}

pub fn kzt_manualObjectFree(comptime T: type, handle: kzt_Ref) void {
    if (handle.bits & 3 != 0) @trap();
    const owner: *kzt_OwnedObject(T) = @alignCast(@fieldParentPtr("handle", handle.ptr(kzt_Ref)));
    kzt_manualAllocator().destroy(owner);
    kzt_trace(6);
}
