// Sample.kt:6
extern fn c_twice(x: i32) i32;

// Sample.kt:9
export fn kt_add(a: i32, b: i32) i32 {
    return (a +% b);
}

// Sample.kt:12
export fn kt_call_c(x: i32) i32 {
    return c_twice(x);
}
