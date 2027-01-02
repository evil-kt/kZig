pub const Failure = error{ Empty, Negative };

var total: i32 = 0;

pub fn counter() *i32 {
    return &total;
}

pub fn add(values: [3]i32, output: *i32) Failure!i32 {
    var sum: i32 = 0;
    for (values) |n| {
        if (n < 0) return error.Negative;
        sum +%= n;
    }
    if (sum == 0) return error.Empty;
    output.* +%= sum;
    return output.*;
}
