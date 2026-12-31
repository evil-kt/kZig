//! Indexed application input for the standalone kZig driver.
//! Preserve the normal Zcu.File lifetime, including lazy diagnostics and @src.
//! No source rendering, no on-disk ZIR substitution.
const std = @import("std");
const Ast = std.zig.Ast;
const Bridge = @import("AstBridge.zig");

pub fn matches(path: []const u8) bool {
    return std.mem.endsWith(u8, path, ".kza");
}

pub fn runtime(path: []const u8) bool {
    return std.mem.eql(u8, std.fs.path.basename(path), "kzig_runtime.zig");
}

pub fn load(gpa: std.mem.Allocator, io: std.Io, input: std.Io.File, size: u64, file: anytype) !void {
    if (size > std.math.maxInt(u32)) return error.FileTooBig;
    var scratch = std.heap.ArenaAllocator.init(gpa);
    defer scratch.deinit();
    const arena = scratch.allocator();
    const data = try arena.alloc(u8, @intCast(size));
    var reader = input.reader(io, &.{});
    reader.size = size;
    try reader.interface.readSliceAll(data);
    const decoded = try Bridge.buildIndexed(arena, data);
    var tree = try ownTree(gpa, decoded.tree);
    errdefer {
        gpa.free(tree.source);
        tree.deinit(gpa);
    }
    const zir = try std.zig.AstGen.generate(gpa, tree);
    file.source = tree.source;
    file.tree = tree;
    file.zir = zir;
}

// The compiler later frees these four allocations separately. No temporary
// template buffers, synthetic token streams or dictionary entries escape.
fn ownTree(gpa: std.mem.Allocator, tree: Ast) !Ast {
    const backing = try gpa.allocSentinel(u8, tree.source.len, 0);
    errdefer gpa.free(backing);
    @memcpy(backing, tree.source);
    var nodes = try tree.nodes.toMultiArrayList().clone(gpa);
    errdefer nodes.deinit(gpa);
    var tokens = try tree.tokens.toMultiArrayList().clone(gpa);
    errdefer tokens.deinit(gpa);
    const extra = try gpa.dupe(u32, tree.extra_data);
    return .{
        .source = backing,
        .nodes = nodes.toOwnedSlice(),
        .tokens = tokens.toOwnedSlice(),
        .extra_data = extra,
        .errors = &.{},
    };
}
