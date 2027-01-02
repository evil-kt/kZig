// Delegate to Zig to select the target C calling convention. These private
// thunks need neither an exported symbol nor a function-pointer cast.
pub fn kzt_CClosure(comptime target: anytype) type {
    const info = @typeInfo(@TypeOf(target)).@"fn";
    const p = info.param_types;
    const R = info.return_type.?;
    return struct {
        pub const invoke = switch (p.len) {
            0 => struct {
                fn call() callconv(.c) R {
                    return target();
                }
            }.call,
            1 => struct {
                fn call(x0: p[0].?) callconv(.c) R {
                    return target(x0);
                }
            }.call,
            2 => struct {
                fn call(x0: p[0].?, x1: p[1].?) callconv(.c) R {
                    return target(x0, x1);
                }
            }.call,
            3 => struct {
                fn call(x0: p[0].?, x1: p[1].?, x2: p[2].?) callconv(.c) R {
                    return target(x0, x1, x2);
                }
            }.call,
            4 => struct {
                fn call(x0: p[0].?, x1: p[1].?, x2: p[2].?, x3: p[3].?) callconv(.c) R {
                    return target(x0, x1, x2, x3);
                }
            }.call,
            5 => struct {
                fn call(x0: p[0].?, x1: p[1].?, x2: p[2].?, x3: p[3].?, x4: p[4].?) callconv(.c) R {
                    return target(x0, x1, x2, x3, x4);
                }
            }.call,
            6 => struct {
                fn call(x0: p[0].?, x1: p[1].?, x2: p[2].?, x3: p[3].?, x4: p[4].?, x5: p[5].?) callconv(.c) R {
                    return target(x0, x1, x2, x3, x4, x5);
                }
            }.call,
            7 => struct {
                fn call(x0: p[0].?, x1: p[1].?, x2: p[2].?, x3: p[3].?, x4: p[4].?, x5: p[5].?, x6: p[6].?) callconv(.c) R {
                    return target(x0, x1, x2, x3, x4, x5, x6);
                }
            }.call,
            8 => struct {
                fn call(x0: p[0].?, x1: p[1].?, x2: p[2].?, x3: p[3].?, x4: p[4].?, x5: p[5].?, x6: p[6].?, x7: p[7].?) callconv(.c) R {
                    return target(x0, x1, x2, x3, x4, x5, x6, x7);
                }
            }.call,
            else => @compileError("unsupported Kotlin C callback arity"),
        };
    };
}
