pub fn kzt_make_weak(value: kzt_Ref) !i64 {
    const id = try kzt_protect_class(value);
    return @bitCast(try kzt_thread.?.weakTyped(value.addressOf(), id));
}

pub fn kzt_open_weak(token: i64, id: u32) !kzt_Ref {
    const address = (try kzt_thread.?.promoteWeak(@bitCast(token), id)) orelse return .none;
    return .{ .bits = address | 2 };
}

pub fn kzt_release_weak(token: i64) bool {
    return kzt_world.releaseWeak(@bitCast(token));
}
