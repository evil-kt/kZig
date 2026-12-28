// The no-GC profile is backed entirely by the embedding program's storage.
var supplied_memory: [65536]u8 align(16) = undefined;
var supplied_pool = kzt_std.heap.FixedBufferAllocator.init(&supplied_memory);
var supplied_calls: u32 = 0;
pub fn kzig_platform_allocator() kzt_std.mem.Allocator {
    supplied_calls += 1;
    return supplied_pool.allocator();
}
export fn backing_calls() u32 {
    return supplied_calls;
}
