// A structured group owns all worker lifetimes. Only copied values cross
// into it. Published shared data is opened from a typed token by user code.
threadlocal var kzt_worker_active = false;

pub fn kzt_parallel(
    comptime entry: anytype,
    allocator: kzt_std.mem.Allocator,
    count: i32,
    inputs: anytype,
    comptime stress: bool,
    comptime result_id: u32,
) kzt_Result(kzt_Ref) {
    if (kzt_worker_active) return .{ .failure = kzt_error(5, null) };
    if (comptime @hasDecl(kzt_mod, "kzt_holds_monitor")) {
        if (kzt_mod.kzt_holds_monitor()) return .{ .failure = kzt_error(5, null) };
    }
    if (count < 0 or count > 64) return .{ .failure = kzt_error(4, null) };
    const size: usize = @intCast(count);
    const seq = kzt_Seq(i32).init(allocator, count, result_id) catch return .{ .failure = kzt_error(10, null) };
    if (size == 0) return .{ .value = kzt_sequence_handle(seq) };
    var roots: [1]kzt_GC.Root = undefined;
    var frame: kzt_GC.Frame = undefined;
    frame.enter(kzt_current, &roots);
    defer frame.leave();
    frame.bind(0, &seq);

    const Job = struct {
        const Self = @This();
        index: i32,
        values: @TypeOf(inputs),
        result: kzt_Result(i32) = undefined,
        message: ?[]u16 = null,

        fn run(job: *Self) void {
            kzt_worker_active = true;
            defer kzt_worker_active = false;
            if (comptime @hasDecl(kzt_mod, "kzt_WorkerRegistration")) {
                var registration = kzt_mod.kzt_WorkerRegistration{};
                registration.enter();
                defer registration.leave();
                return job.execute();
            }
            job.execute();
        }

        fn execute(job: *Self) void {
            var heap: kzt_GC.Heap = undefined;
            var attachment = kzt_Attachment{};
            attachment.attach(&heap, stress);
            defer attachment.detach();
            if (comptime @hasDecl(kzt_mod, "kzt_observe_worker")) kzt_mod.kzt_observe_worker(&heap);
            job.result = @call(.auto, entry, .{ heap.allocator(), job.index } ++ job.values);
            // Copy the error payload before dropping private pages. Recreate
            // its exception identity on the calling thread after all joins.
            if (comptime @hasDecl(kzt_mod, "kzt_Text")) {
                if (job.result == .failure) {
                    if (job.result.failure.message) |text| {
                        job.message = kzt_std.heap.page_allocator.dupe(u16, text.slice()) catch {
                            job.result = .{ .failure = kzt_error(10, null) };
                            return;
                        };
                        job.result.failure.message = null;
                    }
                }
            }
        }
    };

    const backing = kzt_std.heap.page_allocator;
    const jobs = backing.alloc(Job, size) catch return .{ .failure = kzt_error(10, null) };
    var started: usize = 0;
    defer {
        for (jobs[0..started]) |job| {
            if (job.message) |message| backing.free(message);
        }
        backing.free(jobs);
    }
    var handles: [64]kzt_std.Thread = undefined;
    {
        const prior = if (comptime @hasDecl(kzt_mod, "kzt_Pause")) kzt_mod.kzt_Pause.begin(false) else {};
        defer if (comptime @hasDecl(kzt_mod, "kzt_Pause")) prior.end();
        for (jobs, 0..) |*job, i| {
            job.* = .{ .index = @intCast(i), .values = inputs };
            const root = @import("root");
            if (comptime @hasDecl(root, "kzig_fail_worker_start")) {
                if (root.kzig_fail_worker_start(i)) break;
            }
            handles[i] = kzt_std.Thread.spawn(.{}, Job.run, .{job}) catch break;
            started += 1;
        }
        for (handles[0..started]) |thread| thread.join();
    }
    if (started != size) return .{ .failure = kzt_error(5, null) };
    for (jobs, seq.items) |job, *dest| {
        switch (job.result) {
            .value => |value| dest.* = value,
            .failure => |problem| {
                var failure = kzt_error(problem.code, null);
                failure.trace = problem.trace;
                if (comptime @hasDecl(kzt_mod, "kzt_Text")) {
                    if (job.message) |units| {
                        const copy = allocator.dupe(u16, units) catch return .{ .failure = kzt_error(10, null) };
                        failure.message = kzt_mod.kzt_Text.owned(allocator, copy);
                    }
                }
                return .{ .failure = failure };
            },
        }
    }
    seq.meta.len = @intCast(size);
    return .{ .value = kzt_sequence_handle(seq) };
}
