fn kzt_make_weak(value: kzt_Ref, id: u32) !i64 {
    if (value.domain() != .shared or value.bits == 0) return error.PrivateEdge;
    const address = value.addressOf();
    kzt_enter();
    try kzt_thread.?.protect(address);
    return @bitCast(try kzt_thread.?.weakTyped(address, id));
}

fn kzt_open_weak(token: i64, id: u32) !kzt_Ref {
    const address = (try kzt_thread.?.promoteWeak(@bitCast(token), id)) orelse return .none;
    return .{ .bits = address | 2 };
}

fn kzt_release_weak(token: i64) bool {
    return kzt_world.releaseWeak(@bitCast(token));
}
