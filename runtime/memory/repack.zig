// Convert between proven layout-equivalent value records without reading
// padding, changing a pointer's target type or constructing new identities.
pub fn kzt_repack(comptime To: type, value: anytype) To {
    const From = @TypeOf(value);
    if (comptime From == To) return value;
    const src = @typeInfo(From).@"struct".field_names;
    const dst = @typeInfo(To).@"struct".field_names;
    if (src.len != dst.len or @sizeOf(From) != @sizeOf(To) or @alignOf(From) != @alignOf(To))
        @compileError("incompatible kZig shared implementation");
    var result: To = undefined;
    inline for (src, dst) |a, b| {
        if (@offsetOf(From, a) != @offsetOf(To, b)) @compileError("incompatible kZig shared field");
        @field(result, b) = kzt_repack(@FieldType(To, b), @field(value, a));
    }
    return result;
}
