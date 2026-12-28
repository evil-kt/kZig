// Keep the same two-word ABI for erased values. A tagged object reference
// keeps its original bits. Boxed values can have byte alignment in an arena,
// so their domain is recorded separately in the padding after the type id.
const kzt_dynamic_module = @This();
const kzt_Dyn = extern struct {
    ptr: ?*anyopaque,
    tag: u32,
    shared: bool,

    pub const kzt_erased = true;
    pub const none: kzt_Dyn = .{ .ptr = null, .tag = 0, .shared = false };

    fn reference(value: anytype, tag: u32) kzt_Dyn {
        if (value.bits == 0) return .none;
        const result = kzt_Dyn{
            .ptr = @ptrFromInt(value.bits),
            .tag = tag,
            .shared = value.domain() == .shared,
        };
        result.kztTransfer();
        return result;
    }

    fn boxed(pointer: anytype, allocator: anytype, tag: u32) kzt_Dyn {
        var shared = false;
        if (comptime @hasDecl(kzt_dynamic_module, "kzt_GC")) {
            if (kzt_dynamic_module.kzt_GC.Heap.fromAllocator(allocator)) |heap| shared = heap.shared;
        }
        const result = kzt_Dyn{ .ptr = @ptrCast(pointer), .tag = tag, .shared = shared };
        result.kztTransfer();
        return result;
    }

    pub fn kztTransfer(self: kzt_Dyn) void {
        if (comptime @hasDecl(kzt_dynamic_module, "kzt_touch")) {
            if (self.shared) kzt_dynamic_module.kzt_touch(@intFromPtr(self.ptr) & ~@as(usize, 3));
        }
    }
};
