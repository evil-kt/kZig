const api = @import("kotlin.demo.lifetime");
var expired: ?api.Counter = null;
var persistent: ?api.Counter = null;

pub fn saveNested(n: i32) void {
    const obj = api.create(n) catch @trap();
    expired = obj;
    persistent = obj.persist() catch @trap();
}

pub fn takeNested() i32 {
    if (api.read(expired.?)) |_| @trap() else |e| if (e != error.InvalidKotlinHandle) @trap();
    const live = persistent.?;
    persistent = null;
    defer live.release() catch @trap();
    return api.read(live) catch @trap();
}

pub fn waitForRelease() void {
    @import("root").blockUntilReleased();
}
