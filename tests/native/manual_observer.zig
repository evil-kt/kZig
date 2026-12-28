// A one-cell allocator under the test harness's control. The embedding test
// can release backing storage explicitly even when a kZig alias was lost.
var kztest_bytes: [8]u8 align(8) = undefined;
var kztest_pool = kzt_std.heap.FixedBufferAllocator.init(&kztest_bytes);
pub fn kzig_manual_allocator() kzt_std.mem.Allocator {
    return kztest_pool.allocator();
}
export fn kztest_reset() void {
    kztest_pool.reset();
}
export fn kztest_bytes_used() usize {
    return kztest_pool.end_index;
}
