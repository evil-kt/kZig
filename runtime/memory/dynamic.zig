// Any and interface slots are exactly one reference. Values without an
// identity get one typed box. Its header guarantees four-byte alignment
// even for Byte/Boolean and keeps GC marking anchored to the allocation.
const kzt_dynamic_module = @This();
pub fn kzt_Box(comptime T: type) type {
    const Box = struct {
        head: kzt_Header align(@max(4, @alignOf(T))),
        data: T,
    };
    if (@offsetOf(Box, "head") != 0) @compileError("invalid kZig box prefix");
    return Box;
}

pub const kzt_Dyn = extern struct {
    ref: kzt_Ref,

    pub const kzt_erased = true;
    pub const none: kzt_Dyn = .{ .ref = .none };

    pub fn reference(value: kzt_Ref) kzt_Dyn {
        // Widening an already live object copies its handle. Reads from
        // fields and collections perform their own transfer barrier.
        return .{ .ref = value };
    }

    pub fn boxed(comptime T: type, allocator: kzt_std.mem.Allocator, value: T, comptime id: u32) !kzt_Dyn {
        const box = try kzt_new(kzt_Box(T), allocator, .{ .head = .{ .type_id = id }, .data = value });
        return .{ .ref = kzt_object_handle(box, allocator) };
    }

    pub fn typeId(self: kzt_Dyn) u32 {
        if (self.ref.bits == 0) return 0;
        return self.ref.ptr(kzt_Header).type_id;
    }

    pub fn kztTransfer(self: kzt_Dyn) void {
        if (comptime @hasDecl(kzt_dynamic_module, "kzt_touch")) {
            if (self.ref.domain() == .shared) kzt_dynamic_module.kzt_touch(self.ref.owner());
        }
    }

    pub fn kztVisit(self: *const kzt_Dyn, tracer: anytype) void {
        self.ref.kztVisit(tracer);
    }
};

comptime {
    if (@sizeOf(kzt_Dyn) != @sizeOf(usize) or @alignOf(kzt_Dyn) != @alignOf(usize))
        @compileError("kZig dynamic references must fit in one word");
}

pub fn kzt_cast(comptime T: type, value: kzt_Dyn, comptime tag: u32) T {
    if (value.typeId() != tag) @trap();
    return &value.ref.ptr(kzt_Box(@typeInfo(T).pointer.child)).data;
}
