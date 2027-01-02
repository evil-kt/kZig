// A typed owning callback. Only a versioned token and three immutable
// thunks cross the boundary. No pointer into a Kotlin frame is exported.
const kzt_callback_module = @This();
pub fn kzt_ZigClosure(comptime Signature: type) type {
    const Args = @import("std").meta.ArgsTuple(Signature);
    const info = @typeInfo(Signature).@"fn";
    const R = info.return_type.?;
    return extern struct {
        const Self = @This();
        pub const kzt_signature = Signature;
        context: u64,
        ops: *const Operations,

        const Operations = struct {
            invoke_fn: *const fn (u64, Args) anyerror!R,
            retain_fn: *const fn (u64) anyerror!u64,
            release_fn: *const fn (u64) anyerror!void,
        };

        // Function pointers and token are not GC addresses. The context is
        // kept alive by exactly one strong slot for each owned ticket.
        pub fn kztVisit(_: *const Self, _: anytype) void {}

        pub fn call(self: Self, args: Args) anyerror!R {
            return self.ops.invoke_fn(self.context, args);
        }

        pub const invoke = switch (info.param_types.len) {
            0 => struct {
                fn run(self: Self) anyerror!R {
                    return self.call(.{});
                }
            }.run,
            1 => struct {
                fn run(self: Self, arg: info.param_types[0].?) anyerror!R {
                    return self.call(.{arg});
                }
            }.run,
            else => call,
        };

        pub fn retain(self: Self) !Self {
            var result = self;
            result.context = try self.ops.retain_fn(self.context);
            return result;
        }

        pub fn release(self: Self) !void {
            return self.ops.release_fn(self.context);
        }

        pub fn create(environment: anytype, comptime target: anytype, comptime allocator: bool, comptime fallible: bool, comptime stress: bool) !Self {
            const Env = @TypeOf(environment);
            const Managed = kzt_callback_module.kzt_Managed;
            const Adapter = struct {
                var key: u8 = 0;

                fn run(token: u64, args: Args) anyerror!R {
                    var scope = Managed.Scope{};
                    scope.enter(stress);
                    defer scope.leave();
                    const env: *Env = @ptrFromInt(try scope.pin(token, @intFromPtr(&key)));
                    const prefix = if (allocator) .{ env, scope.allocator() } else .{env};
                    const result = @call(.auto, target, prefix ++ args);
                    if (!fallible) return result;
                    switch (result) {
                        .value => |value| return value,
                        .failure => |ex| {
                            kzt_callback_module.kzt_error_code = ex.code;
                            return error.KotlinException;
                        },
                    }
                }

                fn duplicate(token: u64) anyerror!u64 {
                    const tag = @intFromPtr(&key);
                    return @bitCast(try Managed.retainSlot(token, tag, tag));
                }

                fn drop(token: u64) anyerror!void {
                    try Managed.releaseSlot(token, @intFromPtr(&key));
                }
            };
            return .{
                .context = try Managed.publish(Env, environment, @intFromPtr(&Adapter.key)),
                .ops = &.{ .invoke_fn = Adapter.run, .retain_fn = Adapter.duplicate, .release_fn = Adapter.drop },
            };
        }
    };
}
