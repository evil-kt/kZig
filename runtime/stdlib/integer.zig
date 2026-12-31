// One UTF-16 unit per digit, just as for the Kotlin Char API. The decimal
// block starts and space ranges are checked against the host JDK 21 table.
fn kzt_digit(c: u16) u16 {
    return switch (c) {
        '0'...'9' => c - '0',
        'A'...'Z' => 10 + c - 'A',
        'a'...'z' => 10 + c - 'a',
        0xff21...0xff3a => 10 + c - 0xff21,
        0xff41...0xff5a => 10 + c - 0xff41,
        0...47, 58...64, 91...96, 123...0x065f => 36,
        else => {
            const starts = [_]u16{
                0x0660, 0x06f0, 0x07c0, 0x0966, 0x09e6, 0x0a66, 0x0ae6, 0x0b66, 0x0be6,
                0x0c66, 0x0ce6, 0x0d66, 0x0de6, 0x0e50, 0x0ed0, 0x0f20, 0x1040, 0x1090,
                0x17e0, 0x1810, 0x1946, 0x19d0, 0x1a80, 0x1a90, 0x1b50, 0x1bb0, 0x1c40,
                0x1c50, 0xa620, 0xa8d0, 0xa900, 0xa9d0, 0xa9f0, 0xaa50, 0xabf0, 0xff10,
            };
            for (starts) |base| {
                if (c < base) break;
                if (c - base <= 9) return c - base;
            }
            return 36;
        },
    };
}

pub fn kzt_parseInteger(comptime T: type, text: kzt_Text, radix: i32) ?T {
    const units = text.slice();
    if (units.len == 0) return null;
    const negative = units[0] == '-';
    const offset: usize = @intFromBool(negative or units[0] == '+');
    if (offset == units.len) return null;
    const base: u64 = @intCast(radix);
    const limit: u64 = @as(u64, kzt_std.math.maxInt(T)) + @as(u64, @intFromBool(negative));
    const quotient = limit / base;
    const remainder = limit % base;
    var result: u64 = 0;
    for (units[offset..]) |c| {
        const digit = kzt_digit(c);
        if (digit >= base or result > quotient or (result == quotient and digit > remainder)) return null;
        result = result * base + digit;
    }
    if (negative and result == limit) return kzt_std.math.minInt(T);
    const magnitude: T = @intCast(result);
    return if (negative) -magnitude else magnitude;
}
