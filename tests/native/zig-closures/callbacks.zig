pub fn twice(cb: *const fn (i32) i32, n: i32) i32 {
    _ = cb(n);
    return cb(n);
}

pub fn once(cb: *const fn (i32) i32, n: i32) i32 {
    return cb(n);
}

pub fn viaC(cb: *const fn (i32) callconv(.c) i32, n: i32) i32 {
    return cb(n);
}
