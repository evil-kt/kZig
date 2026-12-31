const kzt_Input = struct {
    lock: kzt_std.atomic.Mutex = .unlocked,
    buf: [8192]u8 = undefined,
    start: usize = 0,
    end: usize = 0,
    eof: bool = false,

    // A single read may contain many lines, part of a UTF-8 sequence, or
    // only the CR of a CRLF pair. Decode only after the full line is owned.
    fn next(self: *kzt_Input, dest: *kzt_std.ArrayList(u8)) !bool {
        const prior = if (comptime @hasDecl(kzt_mod, "kzt_Pause")) kzt_mod.kzt_Pause.begin(false) else {};
        defer if (comptime @hasDecl(kzt_mod, "kzt_Pause")) prior.end();
        if (!kzt_single_threaded) {
            while (!self.lock.tryLock()) kzt_std.Thread.yield() catch {};
        }
        defer if (!kzt_single_threaded) self.lock.unlock();
        while (!self.eof) {
            if (self.start == self.end) {
                self.start = 0;
                const root = @import("root");
                if (comptime @hasDecl(root, "kzig_input_event")) root.kzig_input_event();
                self.end = kzt_std.Io.File.stdin().readStreaming(kzt_io, &.{&self.buf}) catch |err| switch (err) {
                    error.EndOfStream => {
                        self.end = 0;
                        self.eof = true;
                        break;
                    },
                    else => {
                        self.end = 0;
                        return err;
                    },
                };
                if (self.end == 0) continue;
            }
            const avail = self.buf[self.start..self.end];
            const n = kzt_std.mem.indexOfScalar(u8, avail, '\n') orelse avail.len;
            if (dest.items.len + n > 0x7fffffff) return error.OutOfMemory;
            try dest.appendSlice(kzt_io_allocator, avail[0..n]);
            self.start += n;
            if (self.start != self.end) {
                self.start += 1;
                if (dest.items.len != 0 and dest.items[dest.items.len - 1] == '\r') _ = dest.pop();
                return true;
            }
        }
        return dest.items.len != 0;
    }
};

var kzt_stdin = kzt_Input{};

pub fn kzt_readLine(allocator: kzt_std.mem.Allocator) !?kzt_Text {
    var bytes: kzt_std.ArrayList(u8) = .empty;
    defer bytes.deinit(kzt_io_allocator);
    if (!try kzt_stdin.next(&bytes)) return null;
    const units = try kzt_std.unicode.utf8ToUtf16LeAlloc(allocator, bytes.items);
    return kzt_Text.owned(allocator, units);
}
