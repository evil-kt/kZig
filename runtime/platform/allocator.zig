// Embedders may supply one invocation backing allocator in the Zig root.
// A self-managed handle uses its own explicit allocation protocol.
pub fn kzt_backing() kzt_std.mem.Allocator {
    const root = @import("root");
    if (@hasDecl(root, "kzig_platform_allocator")) return root.kzig_platform_allocator();
    return kzt_std.heap.page_allocator;
}
