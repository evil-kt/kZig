const api = @import("kotlin.demo.calls");
const Secondary = api.Secondary;

fn throughParameter(counter: api.Counter) !i32 {
    return counter.sum(1, 2);
}

pub fn exercise() !i32 {
    const made = try api.createCounter(30);
    defer made.release() catch @trap();
    if (try made.sum(1, 2) != 42 or try throughParameter(made) != 42) @trap();
    const zero = try Secondary.init();
    defer zero.release() catch @trap();
    const pair = try api.Secondary.init(api.length(30, 10), 2);
    defer pair.release() catch @trap();
    const counter = try api.Counter.init(29, true);
    defer counter.release() catch @trap();
    if (try counter.sum() != 39 or try counter.sum(2, 1) != 42) @trap();
    if (try zero.getValue() != try pair.getValue()) @trap();
    const cell = try api.Cell(i32).init(api.select(@as(i32, 41)));
    defer cell.release() catch @trap();
    if (try api.specific(i32, 42) != 42 or api.specific(41) != 42) @trap();
    if (try api.head(i32, bool, 42, false) != 42) @trap();
    return try api.echo(i32, try cell.getValue());
}
