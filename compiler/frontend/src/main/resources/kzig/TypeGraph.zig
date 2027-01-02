// Compile-only type discovery. Each type is interned by Zig type identity.
// The host reads just these rows. No target code is linked or executed.
const std = @import("std");
const Str = []const u8;
const Graph = struct {
    types: []const type = &.{},

    fn id(comptime self: *Graph, comptime T: type) Str {
        for (self.types, 0..) |old, i| if (old == T) return number(i);
        const n = self.types.len;
        self.types = self.types ++ .{T};
        return number(n);
    }

    fn number(comptime n: anytype) Str {
        return std.fmt.comptimePrint("{d}", .{n});
    }

    fn name(comptime s: Str) Str {
        if (s.len == 0) @compileError("empty Zig identifier");
        for (s) |c| if (!std.ascii.isAlphanumeric(c) and c != '_')
            @compileError("unsupported Zig identifier " ++ s);
        return s;
    }

    fn row(comptime self: *Graph, comptime T: type) Str {
        if (T == anyopaque) return "anyopaque";
        switch (@typeInfo(T)) {
            .int, .float, .bool, .void, .noreturn, .comptime_int, .comptime_float => return "scalar|" ++ @typeName(T),
            .array => |a| {
                if (a.sentinel_ptr != null) return "value";
                return "array|" ++ number(a.len) ++ "|" ++ self.id(a.child);
            },
            .pointer => |p| {
                const attr = p.attrs;
                const sentinel = if (p.sentinel_ptr != null) blk: {
                    if (@typeInfo(p.child) != .int or p.sentinel().? < 0) return "value";
                    break :blk number(p.sentinel().?);
                } else "-";
                return "pointer|" ++ @tagName(p.size) ++ "|" ++ self.id(p.child) ++
                    "|" ++ number(@intFromBool(attr.@"const")) ++ "|" ++ number(@intFromBool(attr.@"volatile")) ++
                    "|" ++ number(@intFromBool(attr.@"allowzero")) ++ "|" ++
                    (if (attr.@"align") |a| number(a) else "-") ++ "|" ++
                    (if (attr.@"addrspace") |a| @tagName(a) else "-") ++ "|" ++ sentinel;
            },
            .optional => |o| return "optional|" ++ self.id(o.child),
            .error_union => |e| return "result|" ++ self.id(e.payload) ++ "|" ++ self.id(e.error_set),
            .error_set => |e| {
                if (e.error_names) |names| {
                    var s: Str = "error";
                    for (names) |n| s = s ++ "|" ++ name(n);
                    return s;
                }
                return "anyerror";
            },
            .@"struct" => |s| {
                if (@hasDecl(T, "kzt_signature") and @TypeOf(T.kzt_signature) == type and T == ZigClosure(T.kzt_signature)) {
                    return "closure|" ++ self.row(T.kzt_signature)["fn|".len..];
                }
                if (s.is_tuple) return "value";
                var fields: Str = "struct";
                for (s.field_names, s.field_types, s.field_attrs, 0..) |n, field, attr, index| {
                    if (attr.@"comptime") continue;
                    fields = fields ++ "|" ++ name(n) ++ ":" ++ self.id(field) ++ ":" ++ number(index);
                }
                return fields;
            },
            .@"enum" => |e| {
                var s: Str = "enum";
                for (e.field_names) |n| s = s ++ "|" ++ name(n);
                return s;
            },
            .@"union" => |u| {
                var fields: Str = if (u.tag_type == null) "union" else "tagged";
                for (u.field_names, u.field_types) |n, field|
                    fields = fields ++ "|" ++ name(n) ++ ":" ++ self.id(field);
                return fields;
            },
            .@"fn" => |f| {
                if (f.is_generic) return "generic";
                if (f.attrs.varargs) return "value";
                const cc = if (f.attrs.@"callconv" == .auto) "auto" else if (std.meta.eql(f.attrs.@"callconv", std.lang.CallingConvention.c)) "c" else "other";
                var s: Str = "fn|" ++ cc ++ "|" ++ self.id(f.return_type.?);
                for (f.param_types) |param| s = s ++ "|" ++ self.id(param.?);
                return s;
            },
            else => return "value",
        }
    }

    fn log(comptime data: Str) void {
        @compileLog(@as([]const u8, "KZIG_TYPES_1|" ++ data));
    }

    fn describe(comptime api: type, comptime roots: []const Str) void {
        @setEvalBranchQuota(5_000_000);
        var g = Graph{};
        for (roots) |n| {
            const T = @TypeOf(@field(api, n));
            if (T == type) {
                log("alias|" ++ name(n) ++ "|" ++ g.id(@field(api, n)));
            } else if (@typeInfo(T) == .@"fn") {
                log("function|" ++ name(n) ++ "|" ++ g.id(T));
            }
        }
        var i: usize = 0;
        while (i < g.types.len) : (i += 1) {
            const data = g.row(g.types[i]);
            log("type|" ++ number(i) ++ "|" ++ data);
        }
        log("end|" ++ number(i));
    }
};
