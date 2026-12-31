// A word carries either a suitably aligned address and a domain or the
// address of a descriptor. The descriptor is owned by the borrow's scope.
const kzt_ref_module = @This();
pub const kzt_Ref = extern struct {
    bits: usize,
    pub const Domain = enum(u2) { direct, local, shared, descriptor };
    pub const Descriptor = struct {
        address: usize,
        owner: usize,
        domain: Domain,
        stable: u64 = 0,
        cached: kzt_Ref = .none,
    };

    pub const none: kzt_Ref = .{ .bits = 0 };

    pub fn foreign(comptime T: type, input: anytype, nullable: bool, storage: *Descriptor) !kzt_Ref {
        const pointer = input orelse {
            if (nullable) return .none;
            return error.NullBorrow;
        };
        const address = @intFromPtr(pointer);
        if (address % @alignOf(T) != 0) return error.Misaligned;
        // Keep the descriptor on the C wrapper's stack. It never transfers ownership.
        storage.* = .{ .address = address, .owner = 1, .domain = .direct };
        return .{ .bits = @intFromPtr(storage) | 3 };
    }

    pub fn raw(self: kzt_Ref, comptime T: type) ?*align(1) T {
        return @ptrFromInt(self.addressOf());
    }

    pub fn direct(pointer: anytype) kzt_Ref {
        const address = @intFromPtr(pointer);
        if ((address & 3) != 0) @trap();
        return .{ .bits = address };
    }

    pub fn init(allocator: @import("std").mem.Allocator, pointer: anytype, domain_tag: Domain, owner_address: usize) !kzt_Ref {
        const address = @intFromPtr(pointer);
        if (domain_tag == .descriptor or address == 0) @trap();
        if ((address & 3) == 0 and (owner_address == 0 or owner_address == address)) {
            return .{ .bits = address | @as(usize, @backingInt(domain_tag)) };
        }
        const backing = if (comptime @hasDecl(kzt_ref_module, "kzt_descriptor_allocator"))
            kzt_ref_module.kzt_descriptor_allocator(allocator)
        else
            allocator;
        const info = if (comptime @hasDecl(kzt_ref_module, "kzt_GC")) blk: {
            const GC = kzt_ref_module.kzt_GC;
            var frame: GC.Frame = undefined;
            var roots: [1]GC.Root = undefined;
            frame.enter(GC.Heap.fromAllocator(backing), &roots);
            defer frame.leave();
            frame.pin(0, if (owner_address == 0) address else owner_address);
            break :blk try backing.create(Descriptor);
        } else try backing.create(Descriptor);
        info.* = .{ .address = address, .owner = owner_address, .domain = domain_tag };
        return .{ .bits = @intFromPtr(info) | 3 };
    }

    fn low(self: kzt_Ref) Domain {
        return @fromBackingInt(@intCast(@as(u2, @truncate(self.bits))));
    }

    fn descriptor(self: kzt_Ref) *const Descriptor {
        return @ptrFromInt(self.bits & ~@as(usize, 3));
    }

    pub fn domain(self: kzt_Ref) Domain {
        return if (self.low() == .descriptor) self.descriptor().domain else self.low();
    }

    pub fn addressOf(self: kzt_Ref) usize {
        if (self.low() == .descriptor) return self.descriptor().address;
        return self.bits & ~@as(usize, 3);
    }

    pub fn owner(self: kzt_Ref) usize {
        if (self.low() == .descriptor) return self.descriptor().owner;
        return self.addressOf();
    }

    pub fn token(self: kzt_Ref) u64 {
        return if (self.low() == .descriptor) self.descriptor().stable else 0;
    }

    pub fn kztVisit(self: *const kzt_Ref, tracer: anytype) void {
        if (self.bits == 0) return;
        if (self.low() == .descriptor) tracer.mark(self.bits & ~@as(usize, 3));
        tracer.mark(self.addressOf());
        tracer.mark(self.owner());
    }

    pub fn ptr(self: kzt_Ref, comptime T: type) *T {
        if (self.bits == 0) @trap();
        const module = kzt_ref_module;
        if (comptime @hasDecl(module, "kzt_touch")) {
            if (self.domain() == .shared) module.kzt_touch(self.owner());
        }
        return @ptrFromInt(self.addressOf());
    }
};

pub fn kzt_borrow(allocator: @import("std").mem.Allocator, target: anytype) !kzt_Ref {
    const module = kzt_ref_module;
    const address = @intFromPtr(target);
    if (comptime @hasDecl(module, "kzt_shared_owner")) {
        if (module.kzt_shared_owner(address)) |owner| return kzt_Ref.init(allocator, target, .shared, owner);
    }
    if (comptime @hasDecl(module, "kzt_local_owner")) {
        if (module.kzt_local_owner(address)) |owner| {
            // The private heap maps an aligned interior pointer back to its
            // own slot. A sequence buffer (separate scanner owner) bypasses
            // this path. Shared users still publish the exact base address.
            const root = if (address & 3 == 0) 0 else owner;
            return kzt_Ref.init(allocator, target, .local, root);
        }
    }
    return kzt_Ref.init(allocator, target, .direct, 0);
}
