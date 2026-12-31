// The standalone tests can supply a native observer in the root module.
// When absent Zig removes the hook at compile time.
pub fn kzt_trace(event: u32) void {
    const root = @import("root");
    if (@hasDecl(root, "kzig_trace")) root.kzig_trace(event);
}
