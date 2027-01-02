// The link owns a copy of the failure record, including its identity. GC
// scans the chain through its normal worklist. Null never allocates.
pub fn kzt_with_cause(value: kzt_Throwable, parent: kzt_MaybeThrowable, allocator: anytype) !kzt_Throwable {
    if (!parent.has) return value;
    var result = value;
    result.cause = try kzt_exception_module.kzt_new(kzt_Throwable, allocator, parent.payload);
    return result;
}

pub fn kzt_cause(value: kzt_Throwable) kzt_MaybeThrowable {
    return if (value.cause) |p| kzt_MaybeThrowable.some(p.*) else kzt_MaybeThrowable.none;
}
