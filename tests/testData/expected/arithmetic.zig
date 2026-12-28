// Arithmetic.kt:7
export fn affine(first: i32, second: i32) i32 {
    return ((first -% second) *% @as(i32, 3));
}
