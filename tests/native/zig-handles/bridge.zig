const objects = @import("kotlin.demo.objects");

pub fn roundtrip(n: i32) i32 {
    const obj = objects.create(n) catch return -1;
    defer obj.release() catch @trap();
    objects.add(obj, 2) catch return -2;
    _ = objects.create(11) catch return -3;
    // The nested entry owns only a borrowed attachment. Its unreturned
    // handle is retired by the enclosing entry when that heap is detached.
    return objects.read(obj) catch -4;
}
