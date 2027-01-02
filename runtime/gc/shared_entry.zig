const kzt_Shared = if (@hasDecl(kzt_mod, "kzt_WeakSlots"))
    kzt_SharedRuntimeWithWeak(kzt_GC, kzt_mod.kzt_WeakSlots)
else
    kzt_SharedRuntime(kzt_GC);
pub var kzt_world = kzt_Shared.init(kzt_std.heap.page_allocator);
pub threadlocal var kzt_thread: ?*kzt_Shared.Thread = null;
threadlocal var kzt_auto_access = false;

pub const kzt_Registration = struct {
    thread: kzt_Shared.Thread = undefined,
    attached: bool = false,
    reentry: bool = false,

    pub fn enter(self: *kzt_Registration) void {
        if (kzt_thread) |t| {
            if (t.state == .parked) {
                t.resumeAccess(0);
                self.reentry = true;
            }
            return;
        }
        kzt_world.attach(&self.thread);
        kzt_thread = &self.thread;
        self.attached = true;
    }

    pub fn leave(self: *kzt_Registration) void {
        kzt_checkpoint();
        if (self.reentry) _ = kzt_thread.?.suspendAccess();
        if (!self.attached) return;
        self.thread.detach();
        kzt_thread = null;
        // Request a round only after this invocation's roots have retired.
        if (kzt_world.heap.pressure.load(.acquire)) _ = kzt_world.collect(null, null) catch return;
    }
};

fn kzt_enter() void {
    const t = kzt_thread.?;
    if (t.state == .shared) return;
    t.enter() catch @trap();
    kzt_auto_access = true;
}

pub fn kzt_touch(address: usize) void {
    if (address == 0) @trap();
    kzt_enter();
    kzt_thread.?.protectImplicit(address);
}

pub fn kzt_checkpoint() void {
    const t = kzt_thread orelse return;
    if (t.state != .shared) return;
    if (kzt_auto_access and t.depth == 1) {
        kzt_auto_access = false;
        t.leave();
    } else t.poll();
}

fn kzt_shared_allocator() kzt_std.mem.Allocator {
    kzt_enter();
    return kzt_world.heap.allocator();
}

fn kzt_wrap_root(handle: kzt_Shared.Handle, address: usize) !kzt_Ref {
    var roots: [1]kzt_GC.Root = undefined;
    var frame: kzt_GC.Frame = undefined;
    frame.enter(kzt_current, &roots);
    defer frame.leave();
    frame.pin(0, address);
    const descriptor = try kzt_current.?.allocator().create(kzt_Ref.Descriptor);
    descriptor.* = .{
        .address = @intFromPtr(&descriptor.cached),
        .owner = address,
        .domain = .shared,
        .stable = @bitCast(handle),
        .cached = .{ .bits = address | 2 },
    };
    return .{ .bits = @intFromPtr(descriptor) | 3 };
}

// Registration records the identity object's actual ID. Open operations
// check the requested type against that ID before exposing the address.
fn kzt_protect_class(ref: kzt_Ref) !u32 {
    if (ref.bits == 0 or ref.domain() != .shared) return error.PrivateEdge;
    kzt_enter();
    try kzt_thread.?.protect(ref.addressOf());
    return ref.ptr(kzt_Header).type_id;
}

pub fn kzt_register_root(ref: kzt_Ref) !kzt_Ref {
    const type_id = try kzt_protect_class(ref);
    const address = ref.addressOf();
    const handle = try kzt_thread.?.rootTyped(address, type_id);
    errdefer kzt_world.release(handle) catch {};
    return kzt_wrap_root(handle, address);
}

pub fn kzt_open_root(token: i64, type_id: usize) !kzt_Ref {
    const handle: kzt_Shared.Handle = @bitCast(token);
    const address = try kzt_thread.?.acquireTyped(handle, type_id);
    defer kzt_thread.?.leave();
    return kzt_wrap_root(handle, address);
}

pub fn kzt_release_root(ref: kzt_Ref) bool {
    kzt_world.release(@bitCast(ref.token())) catch return false;
    return true;
}

pub fn kzt_shared_collect() !i32 {
    const round = try kzt_world.collect(kzt_thread, null);
    return @intCast(round.reclaimed);
}

pub fn kzt_shared_live() i32 {
    kzt_enter();
    const heap = &kzt_world.heap;
    while (!heap.allocation_lock.tryLock()) kzt_std.Thread.yield() catch {};
    defer heap.allocation_lock.unlock();
    return @intCast(heap.stats.live);
}

// Reading a shared field can transfer the last strong reference to this thread.
pub fn kzt_transfer(value: anytype) @TypeOf(value) {
    const T = @TypeOf(value);
    if (T == kzt_Ref) {
        if (value.domain() == .shared) kzt_touch(value.owner());
    } else if (comptime @typeInfo(T) == .@"struct" and @hasDecl(T, "kztTransfer")) {
        value.kztTransfer();
    } else if (comptime @typeInfo(T) == .@"struct" and @hasDecl(T, "kzt_optional")) {
        if (value.has) _ = kzt_transfer(value.payload);
    } else switch (@typeInfo(T)) {
        .@"struct" => |s| inline for (s.field_names) |field| {
            _ = kzt_transfer(@field(value, field));
        },
        else => {},
    }
    return value;
}

pub const kzt_Pause = struct {
    depth: ?usize = null,
    managed_depth: usize = 0,
    auto: bool = false,

    pub fn begin(isolated: bool) kzt_Pause {
        const t = kzt_thread orelse return .{};
        if (t.state == .isolated) return .{};
        const token = kzt_Pause{
            .depth = if (isolated) t.isolate() else t.suspendAccess(),
            .auto = kzt_auto_access,
            .managed_depth = if (comptime @hasDecl(kzt_mod, "kzt_Managed")) kzt_mod.kzt_Managed.suspendCalls() else 0,
        };
        kzt_auto_access = false;
        return token;
    }

    pub fn end(self: kzt_Pause) void {
        if (self.depth) |previous| {
            if (comptime @hasDecl(kzt_mod, "kzt_Managed")) kzt_mod.kzt_Managed.resumeCalls(self.managed_depth);
            kzt_thread.?.resumeAccess(previous);
            kzt_auto_access = self.auto;
        }
    }
};

pub fn kzt_shared_owner(address: usize) ?usize {
    const t = kzt_thread orelse return null;
    if (t.state != .shared) return null;
    const owner = kzt_world.heap.baseOf(address) orelse return null;
    kzt_touch(owner);
    return owner;
}

pub fn kzt_wait_monitor(mutex: *kzt_std.atomic.Mutex) void {
    if (kzt_thread) |thread| {
        thread.acquireLock(mutex) catch @trap();
    } else {
        while (!mutex.tryLock()) kzt_std.Thread.yield() catch {};
    }
}

// A borrow is thread-confined even if the referent is in the shared heap.
// Its descriptor therefore follows the caller's local root stack.
pub fn kzt_descriptor_allocator(allocator: kzt_std.mem.Allocator) kzt_std.mem.Allocator {
    if (kzt_GC.Heap.fromAllocator(allocator)) |heap| {
        if (heap.shared) return kzt_current.?.allocator();
    }
    return allocator;
}
