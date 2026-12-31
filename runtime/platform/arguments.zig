// The host owns argv. Decode once into the active allocation context and
// expose just the program arguments. Each completed string is a strong root
// through the live prefix of the array, even under per-allocation GC.
pub fn kzt_arguments(init: kzt_std.process.Init, comptime id: u32, allocator: kzt_std.mem.Allocator) !kzt_Ref {
    const all = try init.minimal.args.toSlice(init.arena.allocator());
    const args = if (all.len > 0) all[1..] else all;
    if (args.len > 0x7fffffff) return error.TooManyArguments;
    const seq = try kzt_Seq(kzt_Text).init(allocator, @intCast(args.len), id);
    if (comptime @hasDecl(kzt_mod, "kzt_GC")) {
        const GC = kzt_mod.kzt_GC;
        var roots: [1]GC.Root = undefined;
        var frame: GC.Frame = undefined;
        frame.enter(GC.Heap.fromAllocator(allocator), &roots);
        defer frame.leave();
        frame.bind(0, &seq);
        return kzt_fillArguments(seq, args);
    }
    return kzt_fillArguments(seq, args);
}

fn kzt_fillArguments(seq: *kzt_Seq(kzt_Text), args: []const [:0]const u8) !kzt_Ref {
    for (args, seq.items) |arg, *slot| {
        if (arg.len > 0x7fffffff) return error.ArgumentTooLong;
        slot.* = kzt_Text.owned(seq.allocator, try kzt_std.unicode.utf8ToUtf16LeAlloc(seq.allocator, arg));
        seq.meta.len += 1;
    }
    return kzt_sequence_handle(seq);
}
