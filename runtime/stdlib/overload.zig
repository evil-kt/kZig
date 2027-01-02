// Resolve only from argument types and comptime literals. Never probe by
// running a candidate: the caller evaluates its arguments exactly once.
pub fn kzt_Overload(comptime label: []const u8, comptime choices: anytype, comptime member: bool, comptime packed_args: bool) type {
    return struct {
        const skip = @intFromBool(member);
        const Rank = struct {
            cost: usize,
            generic: bool,
            defaults: usize,

            fn better(a: Rank, b: Rank) bool {
                if (a.cost != b.cost) return a.cost < b.cost;
                if (a.generic != b.generic) return !a.generic;
                return a.defaults < b.defaults;
            }
        };

        fn spread(comptime Input: type) bool {
            if (!packed_args) return false;
            const T = @typeInfo(Input).@"struct".field_types[0];
            return @typeInfo(T) == .@"struct" and @typeInfo(T).@"struct".is_tuple;
        }

        fn shape(comptime Input: type) @import("std").lang.Type.Struct {
            const raw = @typeInfo(Input).@"struct";
            return if (spread(Input)) @typeInfo(raw.field_types[0]).@"struct" else raw;
        }

        fn typeCount(comptime Input: type) usize {
            var n: usize = 0;
            for (shape(Input).field_types) |T| {
                if (T != type) break;
                n += 1;
            }
            return n;
        }

        fn conversion(comptime Input: type, comptime index: usize, comptime target: type) ?usize {
            const input = shape(Input);
            const actual = input.field_types[index];
            if (actual == target) return 0;
            if (@typeInfo(target) == .optional) {
                if (actual == @TypeOf(null)) return 1;
                return 1 + (conversion(Input, index, @typeInfo(target).optional.child) orelse return null);
            }
            if (actual == comptime_int and @typeInfo(target) == .int) {
                const math = @import("std").math;
                const value = input.field_attrs[index].defaultValue(comptime_int).?;
                if (value < math.minInt(target) or value > math.maxInt(target)) return null;
                return if (target == i32) 1 else 2;
            }
            if (actual == comptime_float and @typeInfo(target) == .float)
                return if (target == f64) 1 else 2;
            return null;
        }

        fn pick(comptime Input: type, comptime explicit: anytype) type {
            @setEvalBranchQuota(1_000_000);
            const input = shape(Input);
            const prefix = typeCount(Input);
            var best: ?type = null;
            var score: Rank = undefined;
            var ambiguous = false;
            candidates: for (choices) |Candidate| {
                const f = @typeInfo(@TypeOf(Candidate.invoke)).@"fn";
                if (input.field_types.len - prefix + skip != f.param_types.len) continue;
                if (explicit.len != 0) {
                    if (explicit.len != Candidate.types.len or prefix != 0) continue;
                    for (explicit, 0..) |T, i| if (T != Candidate.types[i]) continue :candidates;
                } else if (prefix != 0) {
                    if (prefix != Candidate.types.len) continue;
                    for (0..prefix) |i| if (input.field_attrs[i].defaultValue(type).? != Candidate.types[i]) continue :candidates;
                }
                var cost: usize = 0;
                for (f.param_types[skip..], prefix..) |T, i| cost += conversion(Input, i, T.?) orelse continue :candidates;
                const rank = Rank{ .cost = cost, .generic = Candidate.types.len != 0, .defaults = Candidate.defaults };
                if (best == null or rank.better(score)) {
                    best = Candidate;
                    score = rank;
                    ambiguous = false;
                } else if (!score.better(rank)) ambiguous = true;
            }
            if (ambiguous) @compileError("ambiguous Kotlin overload for " ++ label ++ ", use an explicit Zig type");
            return best orelse @compileError("no matching Kotlin overload for " ++ label ++ " with " ++ @typeName(Input));
        }

        pub fn Result(comptime Input: type, comptime explicit: anytype) type {
            return @typeInfo(@TypeOf(pick(Input, explicit).invoke)).@"fn".return_type.?;
        }

        pub fn call(comptime explicit: anytype, receiver: anytype, input: anytype) Result(@TypeOf(input), explicit) {
            const Input = @TypeOf(input);
            const target = pick(Input, explicit).invoke;
            const supplied = if (comptime spread(Input)) input[0] else input;
            const prefix = comptime typeCount(Input);
            const params = @typeInfo(@TypeOf(target)).@"fn".param_types;
            var args: @import("std").meta.ArgsTuple(@TypeOf(target)) = undefined;
            if (member) args[0] = if (params[0].? == @TypeOf(receiver)) receiver else receiver.*;
            inline for (skip..params.len) |i| args[i] = supplied[i - skip + prefix];
            return @call(.auto, target, args);
        }
    };
}
