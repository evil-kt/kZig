const math = @import("kotlin.demo.math");

pub fn runCounter() !i32 {
    const counter = try math.Counter.init(40);
    defer counter.release() catch @trap();
    try counter.increment();
    try counter.setValue(try counter.getValue() + 1);

    const box = try math.Box(i32).init(try counter.getValue());
    defer box.release() catch @trap();
    return math.choose(i32, 0, try box.getItem(), true);
}
