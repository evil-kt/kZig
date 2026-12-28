//! Compare retiring weak slots by live allocation vs existing mark index.
const std = @import("std");
const GC = @import("heap.zig").kzt_GC;
const Weak = @import("weak.zig").kzt_WeakSlots;
const Runtime = @import("shared.zig").kzt_SharedRuntimeWithWeak(GC, Weak);
const Baseline = @import("shared.zig").kzt_SharedRuntime(GC);
const samples = 21;

fn now() u64 {
    return @intCast(std.Io.Timestamp.now(std.testing.io, .awake).nanoseconds);
}

fn round(n: usize, stride: usize, use_marks: bool) !u64 {
    const a = std.heap.page_allocator;
    var rt = Runtime.init(a);
    defer rt.deinit();
    rt.weak.use_marks = use_marks;
    // No worker is running. Build one stable snapshot with even slots
    // live. Never use unregistered addresses in a concurrent program.
    const roots = try a.alloc(usize, n / 2);
    defer a.free(roots);
    var t: Runtime.Thread = undefined;
    rt.attach(&t);
    defer t.detach();
    for (0..n) |i| {
        const p = try rt.heap.make(usize, i);
        if (i % 2 == 0) roots[i / 2] = @intFromPtr(p);
        if (i % stride == 0) _ = try rt.weak.create(Runtime.Handle, a, @intFromPtr(p), 1);
    }
    try t.roots.appendSlice(a, roots);
    const before = now();
    const result = try rt.collect(null, null);
    const duration = now() - before;
    try std.testing.expectEqual(n / 2, result.reclaimed);
    try std.testing.expectEqual(if (stride == 1) n / 2 else n / stride, rt.weak.count);
    return duration;
}

test "weak retirement" {
    std.debug.print("\nbase_bytes={d},with_weak_bytes={d}\n", .{ @sizeOf(Baseline), @sizeOf(Runtime) });
    std.debug.print("nodes,weak,post_sweep_ns,mark_index_ns\n", .{});
    for ([_]usize{ 1024, 8192, 32768, 131072 }) |n| {
        for ([_]usize{ 64, 1 }) |stride| {
            var times: [2][samples]u64 = undefined;
            for (0..samples + 3) |pass| for (0..2) |j| {
                const mode = (pass + j) % 2;
                const ns = try round(n, stride, mode == 1);
                if (pass >= 3) times[mode][pass - 3] = ns;
            };
            for (&times) |*row| std.mem.sort(u64, row, {}, std.sort.asc(u64));
            std.debug.print("{d},{d},{d},{d}\n", .{ n, n / stride, times[0][samples / 2], times[1][samples / 2] });
        }
    }
}
