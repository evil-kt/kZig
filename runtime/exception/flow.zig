const kzt_exception_module = @This();
const kzt_Message = if (@hasDecl(kzt_exception_module, "kzt_Text")) kzt_exception_module.kzt_Text else void;
pub const kzt_Throwable = struct {
    code: u32,
    id: usize,
    message: ?kzt_Message,
    cause: if (@hasDecl(kzt_exception_module, "kzt_cause")) ?*const kzt_Throwable else void =
        if (@hasDecl(kzt_exception_module, "kzt_cause")) null else {},
    detail: if (@hasDecl(kzt_exception_module, "kzt_SdkDetail")) ?kzt_exception_module.kzt_SdkDetail else void =
        if (@hasDecl(kzt_exception_module, "kzt_SdkDetail")) null else {},
    trace: if (@hasDecl(kzt_exception_module, "kzt_Trace")) kzt_exception_module.kzt_Trace else void =
        if (@hasDecl(kzt_exception_module, "kzt_Trace")) .{} else {},

    pub fn kztVisit(self: *const kzt_Throwable, tracer: anytype) void {
        tracer.value(&self.message);
        if (comptime @hasDecl(kzt_exception_module, "kzt_cause")) tracer.value(&self.cause);
    }
};

// Throwable has native layout, so the ordinary extern optional cannot hold it.
pub const kzt_MaybeThrowable = struct {
    pub const none: @This() = .{ .has = false, .payload = undefined };
    has: bool,
    payload: kzt_Throwable,

    pub fn some(value: kzt_Throwable) @This() {
        return .{ .has = true, .payload = value };
    }

    pub fn kztVisit(self: *const @This(), tracer: anytype) void {
        if (self.has) tracer.value(&self.payload);
    }
};

threadlocal var kzt_sequence: usize = 0;
pub threadlocal var kzt_error_code: u32 = 0;

pub fn kzt_error(code: u32, message: ?kzt_Message) kzt_Throwable {
    kzt_sequence +%= 1;
    return .{ .code = code, .id = kzt_sequence, .message = message };
}

export fn kzig_last_error() u32 {
    return kzt_error_code;
}

pub fn kzt_Result(comptime T: type) type {
    return union(enum) { value: T, failure: kzt_Throwable };
}

// A finally block runs after capture of the exit reason and before redispatch.
// Its own return or throw can supersede the pending exit.
pub fn kzt_Flow(comptime T: type, comptime R: type) type {
    return union(enum) { value: T, failure: kzt_Throwable, returned: R, breaking, continuing, inline_jump: u32 };
}
