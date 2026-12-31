// A scalar SDK diagnostic crosses an arena boundary by value. The renderer
// is specialized on literal UTF-16 fragments and the tuple's scalar types.
// No pointer to an input, temporary array, or arena text is retained.
pub const kzt_SdkDetail = struct {
    words: [3]u64,
    render: *const fn ([3]u64, kzt_std.mem.Allocator) anyerror!kzt_Text,

    fn bits(comptime T: type) type {
        return switch (@bitSizeOf(T)) {
            8 => u8,
            16 => u16,
            32 => u32,
            64 => u64,
            else => @compileError("unexpected SDK diagnostic argument"),
        };
    }

    fn create(comptime parts: []const []const u16, values: anytype) kzt_SdkDetail {
        const Fields = @typeInfo(@TypeOf(values)).@"struct".field_types;
        comptime {
            if (Fields.len > 3 or Fields.len + 1 != parts.len) @compileError("invalid SDK diagnostic shape");
        }
        const Renderer = struct {
            fn run(words: [3]u64, allocator: kzt_std.mem.Allocator) !kzt_Text {
                // kzt_Text.scalar emits at most 64 UTF-16 units. Keep the
                // intermediate numbers in this frame across the allocation.
                var storage: [3 * 64 * 2]u8 align(2) = undefined;
                var local = kzt_std.heap.FixedBufferAllocator.init(&storage);
                var numbers: [Fields.len]kzt_Text = undefined;
                var length: usize = parts[0].len;
                inline for (Fields, 0..) |field, i| {
                    const raw: bits(field) = @truncate(words[i]);
                    const value: field = @bitCast(raw);
                    numbers[i] = try kzt_Text.scalar(value, local.allocator());
                    length += numbers[i].len + parts[i + 1].len;
                }
                const output = try allocator.alloc(u16, length);
                @memcpy(output[0..parts[0].len], parts[0]);
                var offset: usize = parts[0].len;
                inline for (numbers, 0..) |number, i| {
                    @memcpy(output[offset..][0..number.len], number.slice());
                    offset += number.len;
                    @memcpy(output[offset..][0..parts[i + 1].len], parts[i + 1]);
                    offset += parts[i + 1].len;
                }
                return kzt_Text.owned(allocator, output);
            }
        };
        var words: [3]u64 = @splat(0);
        inline for (Fields, 0..) |field, i| words[i] = @as(bits(field), @bitCast(values[i]));
        return .{ .words = words, .render = Renderer.run };
    }
};

pub fn kzt_sdk_error(code: u32, comptime parts: []const []const u16, values: anytype) kzt_Throwable {
    var failure = kzt_error(code, null);
    failure.detail = kzt_SdkDetail.create(parts, values);
    return failure;
}

pub fn kzt_sdk_message(failure: kzt_Throwable, allocator: kzt_std.mem.Allocator) !?kzt_Text {
    if (failure.detail) |detail| return try detail.render(detail.words, allocator);
    return failure.message;
}
