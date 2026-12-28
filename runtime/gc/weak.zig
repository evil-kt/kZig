// The shared coordinator owns synchronization and closes admission until
// retirement finishes. A weak slot never participates in the mark roots.
pub const kzt_WeakSlots = struct {
    const std = @import("std");
    const Self = @This();
    const tag: u32 = 0x80000000;
    const end = std.math.maxInt(u32);
    const Slot = struct {
        address: usize,
        // Free slots use type_id as an intrusive link.
        type_id: u32,
        version: u32,
    };
    slots: std.ArrayList(Slot) = .empty,
    free: u32 = end,
    count: usize = 0,
    use_marks: bool = true,

    pub fn deinit(self: *Self, backing: std.mem.Allocator) void {
        self.slots.deinit(backing);
    }

    pub fn create(self: *Self, comptime Handle: type, backing: std.mem.Allocator, address: usize, id: u32) !Handle {
        const index: u32 = if (self.free != end) reuse: {
            const i = self.free;
            const slot = &self.slots.items[i];
            self.free = slot.type_id;
            slot.address = address;
            slot.type_id = id;
            break :reuse i;
        } else append: {
            if (self.slots.items.len >= tag) return error.TableFull;
            const i: u32 = @intCast(self.slots.items.len);
            try self.slots.append(backing, .{ .address = address, .type_id = id, .version = 1 });
            break :append i;
        };
        self.count += 1;
        return .{ .index = tag | index, .version = self.slots.items[index].version };
    }

    fn slotFor(self: *Self, handle: anytype) ?*Slot {
        if (handle.index & tag == 0) return null;
        const i = handle.index & ~tag;
        if (i >= self.slots.items.len) return null;
        const slot = &self.slots.items[i];
        if (slot.version != handle.version or slot.address == 0) return null;
        return slot;
    }

    pub fn lookup(self: *Self, handle: anytype, id: u32) !?usize {
        if (handle.index & tag == 0 and handle.version != 0) return error.WrongKind;
        const slot = self.slotFor(handle) orelse return null;
        if (slot.type_id != id) return error.WrongType;
        return slot.address;
    }

    fn retire(self: *Self, index: u32, slot: *Slot) void {
        slot.address = 0;
        slot.version +%= 1;
        self.count -= 1;
        if (slot.version == 0) return;
        slot.type_id = self.free;
        self.free = index;
    }

    pub fn release(self: *Self, handle: anytype) bool {
        const slot = self.slotFor(handle) orelse return false;
        self.retire(handle.index & ~tag, slot);
        return true;
    }

    // Called under the gate after marking or after sweeping, always before
    // reuse of a reclaimed slot. No second mark and no extra allocation.
    pub fn purge(self: *Self, heap: anytype) void {
        if (self.count == 0) return;
        for (self.slots.items, 0..) |*slot, i| {
            if (slot.address != 0 and !heap.contains(slot.address)) self.retire(@intCast(i), slot);
        }
    }
};
