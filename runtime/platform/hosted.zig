const kzt_single_threaded = false;
pub var kzt_io: kzt_std.Io = undefined;
pub var kzt_io_allocator: kzt_std.mem.Allocator = undefined;
var kzt_stdout_lock: kzt_std.atomic.Mutex = .unlocked;

pub fn kzt_write(text: kzt_Text, newline: bool) !void {
    // Keep any system call's buffer independent of both heaps. No read of
    // managed memory is required between parking and resuming this thread.
    var stack: [2048]u8 = undefined;
    const max = @as(usize, text.len) * 3 + @as(usize, @intFromBool(newline));
    const bytes = if (max <= stack.len) stack[0..] else try kzt_io_allocator.alloc(u8, max);
    defer if (max > stack.len) kzt_io_allocator.free(bytes);
    var used = try kzt_std.unicode.utf16LeToUtf8(bytes, text.slice());
    if (newline) {
        bytes[used] = '\n';
        used += 1;
    }
    const prior = if (comptime @hasDecl(kzt_mod, "kzt_Pause")) kzt_mod.kzt_Pause.begin(false) else {};
    defer if (comptime @hasDecl(kzt_mod, "kzt_Pause")) prior.end();
    if (!kzt_single_threaded) {
        while (!kzt_stdout_lock.tryLock()) kzt_std.Thread.yield() catch {};
    }
    defer if (!kzt_single_threaded) kzt_stdout_lock.unlock();
    try kzt_std.Io.File.stdout().writeStreamingAll(kzt_io, bytes[0..used]);
}

pub fn kzt_nanos() i64 {
    return @intCast(kzt_std.Io.Timestamp.now(kzt_io, .awake).nanoseconds);
}
