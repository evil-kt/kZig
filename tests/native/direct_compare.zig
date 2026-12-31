//! Optional differential oracle. The direct compiler does not need a source
//! artifact. This test reads a separate baseline and never renders a tree.
const std = @import("std");
const Bridge = @import("bridge");
const Ast = std.zig.Ast;

fn next(tree: Ast, index: *u32) u32 {
    while (true) {
        const i = index.*;
        index.* += 1;
        switch (tree.tokenTag(i)) {
            .doc_comment, .container_doc_comment => continue,
            else => return i,
        }
    }
}

fn compare(gpa: std.mem.Allocator, io: std.Io, input: []const u8, baseline: []const u8, start: usize) !void {
    var arena = std.heap.ArenaAllocator.init(gpa);
    defer arena.deinit();
    const a = arena.allocator();
    const data = try std.Io.Dir.cwd().readFileAlloc(io, input, a, .limited(512 * 1024 * 1024));
    const source = try std.Io.Dir.cwd().readFileAllocOptions(io, baseline, a, .limited(512 * 1024 * 1024), .of(u8), 0);
    const decoded = try Bridge.buildIndexed(a, data);
    const direct = decoded.tree;
    // The standalone source inlines the runtime. Compare only the application
    // tokens, allowing exactly the module import and qualified Runtime names.
    const reference = try Ast.parse(a, source[start..], .{});
    if (reference.errors.len != 0) return error.SourceParse;
    if (decoded.runtime_tokens != 0) return error.ParserFallback;
    var i: u32 = 0;
    var j: u32 = 0;
    if (start != 0) {
        const prefix = [_][]const u8{ "const", "kzt_runtime", "=", "@import", "(", "\"kzig_runtime\"", ")", ";" };
        for (prefix) |word| {
            if (!std.mem.eql(u8, word, direct.tokenSlice(next(direct, &i)))) return error.BadRuntimeImport;
        }
    }
    while (true) {
        var it = next(direct, &i);
        if (direct.tokenTag(it) == .identifier and std.mem.eql(u8, direct.tokenSlice(it), "kzt_runtime")) {
            if (direct.tokenTag(next(direct, &i)) != .period) return error.BadQualifier;
            it = next(direct, &i);
            if (!std.mem.startsWith(u8, direct.tokenSlice(it), "kzt_")) return error.BadQualifier;
        }
        const jt = next(reference, &j);
        if (direct.tokenTag(it) != reference.tokenTag(jt)) return error.TagMismatch;
        if (direct.tokenTag(it) == .eof) break;
        if (!std.mem.eql(u8, direct.tokenSlice(it), reference.tokenSlice(jt))) return error.LexemeMismatch;
    }
    const actual = try std.zig.AstGen.generate(a, direct);
    // Independently parse the fully qualified token backing in the oracle only.
    const control = try Ast.parse(a, direct.source, .{});
    if (control.errors.len != 0) return error.InvalidQualifiedSyntax;
    const expected = try std.zig.AstGen.generate(a, control);
    if (actual.hasCompileErrors() or expected.hasCompileErrors()) return error.InvalidZir;
    if (!std.mem.eql(std.zig.Zir.Inst.Tag, actual.instructions.items(.tag), expected.instructions.items(.tag)) or
        !std.mem.eql(u8, actual.string_bytes, expected.string_bytes)) return error.ZirMismatch;
    std.debug.print("{s},{d},{d},{d},{d},{d}\n", .{ std.fs.path.stem(input), data.len, source.len, i - 1, decoded.direct, actual.instructions.len });
}

pub fn main(init: std.process.Init) !void {
    const args = try init.minimal.args.toSlice(init.arena.allocator());
    if (args.len < 4 or args.len % 3 != 1) return error.ExpectedTriples;
    std.debug.print("program,tree_bytes,standalone_bytes,tokens,events,zir_instructions\n", .{});
    var i: usize = 1;
    while (i < args.len) : (i += 3) {
        compare(init.gpa, init.io, args[i], args[i + 1], try std.fmt.parseInt(usize, args[i + 2], 10)) catch |err| {
            std.debug.print("comparison failed for {s}\n", .{args[i]});
            return err;
        };
    }
}
