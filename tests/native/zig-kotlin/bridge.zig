const api = @import("kotlin.demo.api");

pub fn runApi() !i32 {
    const original = try api.Counter.initDefault();
    defer original.release() catch @trap();
    const box = try api.Box(api.Counter).init(original);
    defer box.release() catch @trap();
    const counter = try box.getValue();
    defer counter.release() catch @trap();
    try counter.setDoubled(80);
    try counter.increment();
    api.setBias(1);
    const result = try counter.echo(i32, try counter.getValue()) + api.getBias();
    return api.first(i32, bool, result, false);
}
