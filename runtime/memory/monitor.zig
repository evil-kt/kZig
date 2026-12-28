// Reentrancy follows identity on the currently executing thread, including
// nested C callbacks. The owning reference is rooted by the generated caller.
threadlocal var kzt_held_monitor: ?*kzt_Guard = null;

const kzt_Guard = struct {
    mutex: *kzt_std.atomic.Mutex,
    previous: ?*kzt_Guard,
    acquired: bool,

    fn enter(self: *kzt_Guard, comptime T: type, object: kzt_Ref) void {
        const cell: *kzt_Payload(T) = @alignCast(@fieldParentPtr("data", object.ptr(T)));
        self.* = .{ .mutex = &cell.monitor, .previous = kzt_held_monitor, .acquired = true };
        var current = self.previous;
        while (current) |holder| : (current = holder.previous) {
            if (holder.mutex == self.mutex) {
                self.acquired = false;
                break;
            }
        }
        if (self.acquired and !self.mutex.tryLock()) {
            const root = @import("root");
            if (comptime @hasDecl(root, "kzig_monitor_event")) root.kzig_monitor_event(1);
            if (comptime @hasDecl(kzt_mod, "kzt_wait_monitor")) {
                kzt_mod.kzt_wait_monitor(self.mutex);
            } else {
                while (!self.mutex.tryLock()) kzt_std.Thread.yield() catch {};
            }
        }
        kzt_held_monitor = self;
    }

    fn leave(self: *kzt_Guard) void {
        kzt_std.debug.assert(kzt_held_monitor == self);
        kzt_held_monitor = self.previous;
        if (self.acquired) self.mutex.unlock();
    }
};

pub fn kzt_holds_monitor() bool {
    return kzt_held_monitor != null;
}
