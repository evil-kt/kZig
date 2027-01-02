// Return a borrowed range. The same slice result adapter used for application
// Zig modules copies the units into a Kotlin String in the caller's domain.
pub fn range(units: []const u16, start: i32, count: i32) ![]const u16 {
    if (start < 0 or count < 0) return error.Bounds;
    const first: usize = @intCast(start);
    const size: usize = @intCast(count);
    if (first > units.len or size > units.len - first) return error.Bounds;
    return units[first..][0..size];
}
