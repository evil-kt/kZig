const api = @import("kotlin.demo.dispatch");

pub fn runDemo() !i32 {
    const counter = try api.Counter.init(20, 20);
    defer counter.release() catch @trap();
    try counter.add(true);
    try counter.add(1);

    const cell = try api.Cell(i32).init(try counter.getValue());
    defer cell.release() catch @trap();
    return cell.getValue();
}
