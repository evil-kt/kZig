//! Host adapter for kZig's experimental tree. All slices belong to one compilation arena.
//! The wire format is a private, trusted compiler artifact, never a native memory dump.
const std = @import("std");
const builtin = @import("builtin");
const Ast = std.zig.Ast;
const Node = Ast.Node;
const Id = Node.Index;
const Tag = std.zig.Token.Tag;
const Allocator = std.mem.Allocator;

comptime {
    if (!std.mem.eql(u8, builtin.zig_version_string, "0.17.1"))
        @compileError("kZig AST adapter requires Zig 0.17.1");
}

const Kind = enum {
    identifier,
    number,
    string,
    unreachable_literal,
    member,
    deref,
    record,
    @"switch",
    case,
    enum_value,
    prefix,
    binary,
    group,
    call,
    builtin,
    binding,
    block,
    conditional,
    loop,
    @"break",
    @"continue",
    @"return",
    result,
    prototype,
    function,
    root,
    container,
    field,
    local_aligned,
    error_value,
    unwrap,
    index,
    slice,
    range,
    foreach,
    pointer,
    array_type,
    array,
    tuple,
};

const Event = struct {
    kind: Kind,
    first: u32,
    main: u32,
    end: u32,
    count: u32,
};

fn lowerBound(starts: []const u32, offset: u32) u32 {
    var low: usize = 0;
    var high = starts.len;
    while (low < high) {
        const mid = low + (high - low) / 2;
        if (starts[mid] < offset) low = mid + 1 else high = mid;
    }
    return @intCast(low);
}

fn uint(field: ?[]const u8) !u32 {
    return std.fmt.parseInt(u32, field orelse return error.MissingField, 10);
}

fn position(field: ?[]const u8, starts: []const u32, indexed: bool) !u32 {
    const v = try uint(field);
    return if (indexed) v else lowerBound(starts, v);
}

fn decode(arena: Allocator, tape: []const u8, starts: []const u32, indexed: bool) ![]Event {
    var list: std.ArrayList(Event) = .empty;
    var lines = std.mem.tokenizeScalar(u8, tape, '\n');
    const header = lines.next() orelse return error.EmptyInput;
    if (indexed) {
        if (!std.mem.startsWith(u8, header, "kzig-ast-v3 ")) return error.UnsupportedVersion;
    } else if (!std.mem.eql(u8, header, "kzig-ast-v1")) return error.UnsupportedVersion;
    var depth: usize = 0;
    var done = false;
    while (lines.next()) |line| {
        var fields = std.mem.tokenizeScalar(u8, line, ' ');
        const kind = std.meta.stringToEnum(Kind, fields.next() orelse return error.InvalidTag) orelse return error.InvalidTag;
        const first = try position(fields.next(), starts, indexed);
        const center = try position(fields.next(), starts, indexed);
        const end = try position(fields.next(), starts, indexed);
        const count = try uint(fields.next());
        if (fields.next() != null or count > depth or done or first > center or center >= end or end >= starts.len)
            return error.InvalidEvent;
        const e: Event = .{ .kind = kind, .first = first, .main = center, .end = end, .count = count };
        if (kind == .root) {
            if (depth != count or count == 0 or end != starts.len - 1 or (indexed and first != 0)) return error.UnbalancedTree;
            done = true;
        } else depth = depth - count + 1;
        try list.append(arena, e);
    }
    if (!done) return error.UnbalancedTree;
    return list.items;
}

fn binary(tag: Tag) !Node.Tag {
    return switch (tag) {
        .plus => .add,
        .minus => .sub,
        .asterisk => .mul,
        .slash => .div,
        .plus_percent => .add_wrap,
        .minus_percent => .sub_wrap,
        .asterisk_percent => .mul_wrap,
        .angle_bracket_left => .less_than,
        .angle_bracket_right => .greater_than,
        .angle_bracket_left_equal => .less_or_equal,
        .angle_bracket_right_equal => .greater_or_equal,
        .equal_equal => .equal_equal,
        .bang_equal => .bang_equal,
        .keyword_and => .bool_and,
        .keyword_or => .bool_or,
        .keyword_catch => .@"catch",
        .keyword_orelse => .@"orelse",
        .bang => .error_union,
        .ampersand => .bit_and,
        .pipe => .bit_or,
        .caret => .bit_xor,
        .angle_bracket_angle_bracket_left => .shl,
        .angle_bracket_angle_bracket_right => .shr,
        .equal => .assign,
        .plus_equal => .assign_add,
        .minus_equal => .assign_sub,
        else => error.InvalidOperator,
    };
}

fn optional(ids: []const Id, i: usize) Node.OptionalIndex {
    return if (i < ids.len) ids[i].toOptional() else .none;
}

const Builder = struct {
    arena: Allocator,
    tags: []const Tag,
    nodes: Ast.NodeList = .{},
    extra: std.ArrayList(u32) = .empty,

    fn reserve(b: *Builder, n: Node) !Id {
        const id: Id = @fromBackingInt(@intCast(b.nodes.len));
        try b.nodes.append(b.arena, n);
        return id;
    }

    fn span(b: *Builder, ids: []const Id) !Node.SubRange {
        const start = b.extra.items.len;
        try b.extra.appendSlice(b.arena, @ptrCast(ids));
        return .{ .start = @fromBackingInt(@intCast(start)), .end = @fromBackingInt(@intCast(b.extra.items.len)) };
    }

    fn range(b: *Builder, ids: []const Id) !Ast.ExtraIndex {
        const r = try b.span(ids);
        const start = b.extra.items.len;
        try b.extra.appendSlice(b.arena, &.{ @backingInt(r.start), @backingInt(r.end) });
        return @fromBackingInt(@intCast(start));
    }

    fn node(b: *Builder, e: Event, a: []const Id) !Node {
        const t = e.main;
        const token = b.tags[t];
        const pair: Node.Data = .{ .opt_node_and_opt_node = .{ optional(a, 0), optional(a, 1) } };
        switch (e.kind) {
            .identifier, .number, .string, .enum_value, .unreachable_literal => {
                if (a.len != 0 or e.end != t + 1) return error.InvalidAtom;
                const tag: Node.Tag = switch (token) {
                    .identifier => if (e.kind == .enum_value and t > 0 and b.tags[t - 1] == .period) .enum_literal else if (e.kind == .identifier) .identifier else return error.InvalidAtom,
                    .number_literal => if (e.kind == .number) .number_literal else return error.InvalidAtom,
                    .string_literal => if (e.kind == .string) .string_literal else return error.InvalidAtom,
                    .keyword_unreachable => if (e.kind == .unreachable_literal) .unreachable_literal else return error.InvalidAtom,
                    else => return error.InvalidAtom,
                };
                return .{ .tag = tag, .main_token = t, .data = undefined };
            },
            .member => {
                if (a.len != 1 or token != .period or b.tags[t + 1] != .identifier) return error.InvalidMember;
                return .{ .tag = .field_access, .main_token = t, .data = .{ .node_and_token = .{ a[0], t + 1 } } };
            },
            .deref => {
                if (a.len != 1 or token != .period_asterisk) return error.InvalidDeref;
                return .{ .tag = .deref, .main_token = t, .data = .{ .node = a[0] } };
            },
            .record => {
                if (a.len == 0 or token != .l_brace) return error.InvalidRecord;
                if (a.len <= 2) return .{ .tag = .struct_init_one, .main_token = t, .data = .{ .node_and_opt_node = .{ a[0], optional(a, 1) } } };
                return .{ .tag = .struct_init, .main_token = t, .data = .{ .node_and_extra = .{ a[0], try b.range(a[1..]) } } };
            },
            .@"switch" => {
                if (a.len < 2 or token != .keyword_switch) return error.InvalidSwitch;
                return .{ .tag = if (b.tags[e.end - 2] == .comma) .switch_comma else .@"switch", .main_token = t, .data = .{ .node_and_extra = .{ a[0], try b.range(a[1..]) } } };
            },
            .case => {
                if (a.len < 1 or token != .equal_angle_bracket_right) return error.InvalidCase;
                const body = a[a.len - 1];
                if (a.len <= 2) return .{ .tag = .switch_case_one, .main_token = t, .data = .{ .opt_node_and_node = .{ if (a.len == 2) a[0].toOptional() else .none, body } } };
                return .{ .tag = .switch_case, .main_token = t, .data = .{ .extra_and_node = .{ try b.range(a[0 .. a.len - 1]), body } } };
            },
            .prefix => {
                if (a.len != 1) return error.InvalidPrefix;
                const tag: Node.Tag = switch (token) {
                    .minus => .negation,
                    .minus_percent => .negation_wrap,
                    .bang => .bool_not,
                    .tilde => .bit_not,
                    .ampersand => .address_of,
                    .keyword_defer => .@"defer",
                    .keyword_try => .@"try",
                    .keyword_comptime => .@"comptime",
                    .question_mark => .optional_type,
                    else => return error.InvalidPrefix,
                };
                return .{ .tag = tag, .main_token = t, .data = .{ .node = a[0] } };
            },
            .binary => {
                if (a.len != 2) return error.InvalidBinary;
                return .{ .tag = try binary(token), .main_token = t, .data = .{ .node_and_node = .{ a[0], a[1] } } };
            },
            .group => {
                if (a.len != 1 or token != .l_paren or b.tags[e.end - 1] != .r_paren) return error.InvalidGroup;
                return .{ .tag = .grouped_expression, .main_token = t, .data = .{ .node_and_token = .{ a[0], e.end - 1 } } };
            },
            .call => {
                if (a.len == 0 or token != .l_paren) return error.InvalidCall;
                if (a.len <= 2) return .{ .tag = .call_one, .main_token = t, .data = .{ .node_and_opt_node = .{ a[0], optional(a, 1) } } };
                return .{ .tag = .call, .main_token = t, .data = .{ .node_and_extra = .{ a[0], try b.range(a[1..]) } } };
            },
            .builtin => {
                if (token != .builtin) return error.InvalidBuiltin;
                if (a.len <= 2) return .{ .tag = .builtin_call_two, .main_token = t, .data = pair };
                return .{ .tag = .builtin_call, .main_token = t, .data = .{ .extra_range = try b.span(a) } };
            },
            .binding => {
                if (a.len < 1 or a.len > 2 or (token != .keyword_var and token != .keyword_const)) return error.InvalidBinding;
                const data: Node.Data = if (a.len == 2) pair else .{ .opt_node_and_opt_node = .{ .none, a[0].toOptional() } };
                return .{ .tag = .simple_var_decl, .main_token = t, .data = data };
            },
            .@"return" => {
                if (a.len > 1 or token != .keyword_return) return error.InvalidReturn;
                return .{ .tag = .@"return", .main_token = t, .data = .{ .opt_node = optional(a, 0) } };
            },
            .@"break", .@"continue" => {
                if (a.len > 1 or (token != .keyword_break and token != .keyword_continue)) return error.InvalidJump;
                const label: Ast.OptionalTokenIndex = if (b.tags[t + 1] == .colon) .fromToken(t + 2) else .none;
                return .{ .tag = if (e.kind == .@"break") .@"break" else .@"continue", .main_token = t, .data = .{ .opt_token_and_opt_node = .{ label, optional(a, 0) } } };
            },
            .result, .tuple => {
                if (token != .l_brace or e.end < t + 2) return error.InvalidInit;
                const comma = b.tags[e.end - 2] == .comma;
                const tuple = e.kind == .tuple;
                if (a.len <= 2) return .{ .tag = if (tuple) (if (comma) .array_init_dot_two_comma else .array_init_dot_two) else (if (comma) .struct_init_dot_two_comma else .struct_init_dot_two), .main_token = t, .data = pair };
                return .{ .tag = if (tuple) (if (comma) .array_init_dot_comma else .array_init_dot) else (if (comma) .struct_init_dot_comma else .struct_init_dot), .main_token = t, .data = .{ .extra_range = try b.span(a) } };
            },
            .array => {
                if (token != .l_brace or e.end < t + 2 or a.len < 2) return error.InvalidArray;
                const comma = b.tags[e.end - 2] == .comma;
                if (a.len == 2) return .{ .tag = if (comma) .array_init_one_comma else .array_init_one, .main_token = t, .data = .{ .node_and_node = .{ a[0], a[1] } } };
                return .{ .tag = if (comma) .array_init_comma else .array_init, .main_token = t, .data = .{ .node_and_extra = .{ a[0], try b.range(a[1..]) } } };
            },
            .array_type, .index => {
                if (a.len != 2 or token != .l_bracket) return error.InvalidArray;
                return .{ .tag = if (e.kind == .array_type) .array_type else .array_access, .main_token = t, .data = .{ .node_and_node = .{ a[0], a[1] } } };
            },
            .slice => {
                if (a.len != 3 or token != .l_bracket) return error.InvalidSlice;
                return .{ .tag = .slice, .main_token = t, .data = .{ .node_and_extra = .{ a[0], (try b.span(a[1..])).start } } };
            },
            .pointer => {
                if (a.len < 1 or a.len > 2 or (token != .asterisk and token != .l_bracket)) return error.InvalidPointer;
                return .{ .tag = .ptr_type_aligned, .main_token = t, .data = .{ .opt_node_and_node = .{ if (a.len == 2) a[0].toOptional() else .none, a[a.len - 1] } } };
            },
            .error_value => {
                if (a.len != 0 or token != .keyword_error) return error.InvalidError;
                return .{ .tag = .error_value, .main_token = t, .data = undefined };
            },
            .unwrap => {
                if (a.len != 1 or token != .period or b.tags[t + 1] != .question_mark) return error.InvalidUnwrap;
                return .{ .tag = .unwrap_optional, .main_token = t, .data = .{ .node_and_token = .{ a[0], t + 1 } } };
            },
            .container => {
                if (token != .keyword_struct or e.end < t + 3) return error.InvalidContainer;
                const trailing = b.tags[e.end - 2] == .comma or b.tags[e.end - 2] == .semicolon;
                if (a.len <= 2) return .{ .tag = if (trailing) .container_decl_two_trailing else .container_decl_two, .main_token = t, .data = pair };
                return .{ .tag = if (trailing) .container_decl_trailing else .container_decl, .main_token = t, .data = .{ .extra_range = try b.span(a) } };
            },
            .field => {
                if (a.len < 1 or a.len > 2 or token != .identifier) return error.InvalidField;
                return .{ .tag = .container_field_init, .main_token = t, .data = .{ .node_and_opt_node = .{ a[0], optional(a, 1) } } };
            },
            .local_aligned => {
                if (a.len != 3) return error.InvalidBinding;
                return .{ .tag = .local_var_decl, .main_token = t, .data = .{ .extra_and_opt_node = .{ (try b.span(a[0..2])).start, a[2].toOptional() } } };
            },
            .range => {
                if (a.len != 1 or token != .ellipsis2) return error.InvalidRange;
                return .{ .tag = .for_range, .main_token = t, .data = .{ .node_and_opt_node = .{ a[0], .none } } };
            },
            .foreach => {
                if (a.len < 2 or a.len > 3 or token != .keyword_for) return error.InvalidFor;
                if (a.len == 2) return .{ .tag = .for_simple, .main_token = t, .data = .{ .node_and_node = .{ a[0], a[1] } } };
                return .{ .tag = .@"for", .main_token = t, .data = .{ .@"for" = .{ (try b.span(a)).start, .{ .inputs = 2, .has_else = false } } } };
            },
            .conditional, .loop => {
                const loop = e.kind == .loop;
                if (a.len < 2 or a.len > 3 or token != (if (loop) Tag.keyword_while else Tag.keyword_if)) return error.InvalidControl;
                if (a.len == 2) return .{ .tag = if (loop) .while_simple else .if_simple, .main_token = t, .data = .{ .node_and_node = .{ a[0], a[1] } } };
                return .{ .tag = if (loop) .while_cont else .@"if", .main_token = t, .data = .{ .node_and_extra = .{ a[0], (try b.span(a[1..])).start } } };
            },
            .block => {
                if (token != .l_brace or e.end < t + 2 or b.tags[e.end - 1] != .r_brace) return error.InvalidBlock;
                const semi = b.tags[e.end - 2] == .semicolon;
                if (a.len <= 2) return .{ .tag = if (semi) .block_two_semicolon else .block_two, .main_token = t, .data = pair };
                return .{ .tag = if (semi) .block_semicolon else .block, .main_token = t, .data = .{ .extra_range = try b.span(a) } };
            },
            .prototype, .function => {
                const last: usize = if (e.kind == .function) 2 else 1;
                if (a.len < last or token != .keyword_fn) return error.InvalidPrototype;
                const params = a[0 .. a.len - last];
                const result = a[params.len].toOptional();
                const proto: Node = if (params.len <= 1)
                    .{ .tag = .fn_proto_simple, .main_token = t, .data = .{ .opt_node_and_opt_node = .{ optional(params, 0), result } } }
                else
                    .{ .tag = .fn_proto_multi, .main_token = t, .data = .{ .extra_and_opt_node = .{ try b.range(params), result } } };
                if (e.kind == .prototype) return proto;
                return .{ .tag = .fn_decl, .main_token = t, .data = .{ .node_and_node = .{ try b.reserve(proto), a[a.len - 1] } } };
            },
            .root => unreachable,
        }
    }
};

pub const Output = struct {
    tree: Ast,
    direct: usize,
    runtime_tokens: usize,
};

pub fn build(arena: Allocator, input: []const u8) !Output {
    const split = std.mem.indexOf(u8, input, "\n\n") orelse return error.InvalidHeader;
    const source = try arena.allocSentinel(u8, input.len - split - 2, 0);
    @memcpy(source, input[split + 2 ..]);
    if (source.len >= std.math.maxInt(u32)) return error.SourceTooLarge;
    var lex = std.zig.Tokenizer.init(source);
    var tokens: Ast.TokenList = .{};
    while (true) {
        const tok = lex.next();
        if (tok.tag == .invalid) return error.InvalidToken;
        try tokens.append(arena, .{ .tag = tok.tag, .start = @intCast(tok.loc.start) });
        if (tok.tag == .eof) break;
    }
    const events = try decode(arena, input[0..split], tokens.items(.start), false);
    return assemble(arena, source, &tokens, events, false);
}

/// Only the v2 token format is accepted by the compiler. Zig's Ast.tokenSlice
/// and diagnostic spans require addressable lexemes, even when parsing is skipped.
/// Build that scratch storage here, without rendering an Ast or reading source.
pub fn buildIndexed(arena: Allocator, input: []const u8) !Output {
    if (!std.mem.startsWith(u8, input, "kzig-ast-v3 ")) return error.UnsupportedVersion;
    const split = std.mem.indexOf(u8, input, "\n\n") orelse return error.InvalidHeader;
    const body = input[split + 2 ..];
    const div = std.mem.indexOf(u8, body, "\n\n") orelse return error.InvalidDictionary;
    const Entry = struct { spelling: []const u8, tag: Tag };
    var dict: std.ArrayList(Entry) = .empty;
    var words = std.mem.tokenizeScalar(u8, body[0..div], '\n');
    while (words.next()) |word| {
        const spelling = try arena.allocSentinel(u8, word.len, 0);
        @memcpy(spelling, word);
        var lexer = std.zig.Tokenizer.init(spelling);
        const tok = lexer.next();
        if (tok.tag == .invalid or tok.tag == .eof or tok.loc.start != 0 or tok.loc.end != word.len)
            return error.InvalidSpelling;
        try dict.append(arena, .{ .spelling = spelling, .tag = tok.tag });
    }
    var ids = std.mem.tokenizeAny(u8, body[div + 2 ..], " \n");
    var backing: std.ArrayList(u8) = .empty;
    var tokens: Ast.TokenList = .{};
    while (ids.next()) |raw| {
        const id = try uint(raw);
        if (id > dict.items.len) return error.InvalidTokenId;
        if (id == 0) {
            try backing.append(arena, '\n');
            continue;
        }
        const entry = dict.items[id - 1];
        if (backing.items.len + entry.spelling.len + 1 >= std.math.maxInt(u32)) return error.SourceTooLarge;
        try tokens.append(arena, .{ .tag = entry.tag, .start = @intCast(backing.items.len) });
        try backing.appendSlice(arena, entry.spelling);
        try backing.append(arena, ' ');
    }
    if (tokens.len == 0) return error.EmptyInput;
    try tokens.append(arena, .{ .tag = .eof, .start = @intCast(backing.items.len) });
    const events = try decode(arena, input[0..split], tokens.items(.start), true);
    return assemble(arena, try backing.toOwnedSliceSentinel(arena, 0), &tokens, events, true);
}

fn assemble(arena: Allocator, source: [:0]const u8, tokens: *Ast.TokenList, events: []Event, comptime indexed: bool) !Output {
    const root = events[events.len - 1];
    var b: Builder = .{ .arena = arena, .tags = tokens.items(.tag) };
    var stack: std.ArrayList(Id) = .empty;
    // Only the optional standalone source inspector may have a Runtime prefix.
    // The native v3 reader has no parser, template slots or fallback.
    if (!indexed and root.first > 0) {
        const prefix = try arena.dupeSentinel(u8, source[0..tokens.items(.start)[root.first]], 0);
        const runtime = try Ast.parse(arena, prefix, .{});
        if (runtime.errors.len != 0 or runtime.tokens.len != root.first + 1) return error.InvalidRuntime;
        b.nodes = runtime.nodes.toMultiArrayList();
        try b.extra.appendSlice(arena, runtime.extra_data);
        try stack.appendSlice(arena, runtime.rootDecls());
    } else {
        _ = try b.reserve(.{ .tag = .root, .main_token = 0, .data = undefined });
    }
    for (events[0 .. events.len - 1]) |e| {
        if (e.first < root.first or e.end > root.end) return error.InvalidEvent;
        const start = stack.items.len - e.count;
        const spec = try b.node(e, stack.items[start..]);
        stack.shrinkRetainingCapacity(start);
        try stack.append(arena, try b.reserve(spec));
    }
    b.nodes.items(.data)[0] = .{ .extra_range = try b.span(stack.items) };
    return .{ .tree = .{ .source = source, .tokens = tokens.toOwnedSlice(), .nodes = b.nodes.toOwnedSlice(), .extra_data = b.extra.items, .errors = &.{} }, .direct = events.len, .runtime_tokens = root.first };
}

pub fn main(init: std.process.Init) !void {
    const arena = init.arena.allocator();
    const args = try init.minimal.args.toSlice(arena);
    if (args.len < 2 or args.len > 3 or (args.len == 3 and !std.mem.eql(u8, args[2], "--verify")))
        return error.ExpectedTreeAndOptionalVerify;
    const data = try std.Io.Dir.cwd().readFileAlloc(init.io, args[1], arena, .limited(512 * 1024 * 1024));
    const output = if (std.mem.startsWith(u8, data, "kzig-ast-v3 ")) try buildIndexed(arena, data) else try build(arena, data);
    const tree = output.tree;
    const zir = try std.zig.AstGen.generate(arena, tree);
    if (zir.hasCompileErrors()) return error.AstGenFailed;
    const rendered = try tree.renderAlloc(arena);
    if (args.len == 3) {
        const control = try Ast.parse(arena, tree.source, .{});
        if (control.errors.len != 0) return error.SourceParseFailed;
        if (!std.mem.eql(u8, rendered, try control.renderAlloc(arena))) return error.RenderingMismatch;
        const reference = try std.zig.AstGen.generate(arena, control);
        if (reference.hasCompileErrors() or !std.mem.eql(std.zig.Zir.Inst.Tag, zir.instructions.items(.tag), reference.instructions.items(.tag)) or
            !std.mem.eql(u8, zir.string_bytes, reference.string_bytes)) return error.ZirMismatch;
    }
    std.debug.print("direct={d} runtime_tokens={d} tokens={d} zir={d}\n", .{ output.direct, output.runtime_tokens, tree.tokens.len - 1, zir.instructions.len });
    try std.Io.File.stdout().writeStreamingAll(init.io, rendered);
}
