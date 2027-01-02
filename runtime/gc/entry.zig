// An outer native entry attaches the current thread for its duration. A
// nested callback reuses the active heap and its published shadow stack.
pub threadlocal var kzt_current: ?*kzt_GC.Heap = null;

pub const kzt_Attachment = struct {
    owned: ?*kzt_GC.Heap = null,

    pub fn attach(self: *kzt_Attachment, storage: *kzt_GC.Heap, stress: bool) void {
        if (kzt_current != null) return;
        storage.* = kzt_GC.Heap.init(kzt_backing());
        storage.stress = stress;
        self.owned = storage;
        kzt_current = storage;
    }

    pub fn detach(self: *kzt_Attachment) void {
        if (self.owned) |heap| {
            if (comptime @hasDecl(kzt_gc_module, "kzt_Managed")) kzt_gc_module.kzt_Managed.detach(heap);
            heap.deinit();
            kzt_current = null;
        }
    }
};

pub fn kzt_local_owner(address: usize) ?usize {
    const heap = kzt_current orelse return null;
    return heap.baseOf(address);
}
