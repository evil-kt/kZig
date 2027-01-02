pub const Axis = enum(u8) { x = 7, y = 42 };

pub const Point = struct {
    x: i32,
    y: i32,
};

pub fn shift(point: Point, comptime axis: Axis, amount: i32) Point {
    var moved = point;
    switch (axis) {
        .x => moved.x += amount,
        .y => moved.y += amount,
    }
    return moved;
}

pub fn bigger(comptime T: type, a: T, b: T) T {
    return if (a > b) a else b;
}

pub fn twice(value: anytype) @TypeOf(value) {
    return value + value;
}
