// A plain Zig function pointer has no userdata. Each lambda's nominal
// environment type gets an independent stack top, restored even on reentry.
pub fn kzt_Closure(comptime Env: type) type {
    return struct {
        threadlocal var active: ?*const Env = null;

        pub fn push(env: *const Env) ?*const Env {
            const previous = active;
            active = env;
            return previous;
        }

        pub fn pop(previous: ?*const Env) void {
            active = previous;
        }

        pub fn get() *const Env {
            return active orelse @panic("expired or cross-thread Kotlin callback");
        }
    };
}
