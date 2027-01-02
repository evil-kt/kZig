const app = @import("kotlin.demo.math");
pub fn sum(x: i32, y: i32) i32 {
    return x + y;
}
pub fn roundtrip(n: i32) i32 {
    const p = app.Point{ .x = app.triple(n), .y = 6 };
    return app.calc(p);
}
