//! Compare three representations of Array<Int?>. Boxes get an optimistic
//! packed pool with no allocator metadata. No timed loop includes setup.
const std = @import("std");
const Maybe = @import("memory/optional.zig").kzt_Optional(i32);
const Kind = enum { tagged, bitmap, pointers };
const repeats = 21;
const kinds = [_]Kind{ .tagged, .bitmap, .pointers };

fn now() u64 {
    return @intCast(std.Io.Timestamp.now(std.testing.io, .awake).nanoseconds);
}

fn random(seed: *u64) usize {
    seed.* ^= seed.* << 13;
    seed.* ^= seed.* >> 7;
    seed.* ^= seed.* << 17;
    return @intCast(seed.*);
}

const Arrays = struct {
    tagged: []Maybe,
    payload: []i32,
    present: []u64,
    pointers: []?*i32,
    boxes: []i32,
    count: usize = 0,

    inline fn get(a: Arrays, comptime policy: Kind, i: usize) i64 {
        return switch (policy) {
            .tagged => if (a.tagged[i].has) a.tagged[i].payload else 0,
            .bitmap => if ((a.present[i / 64] >> @intCast(i % 64)) & 1 != 0) a.payload[i] else 0,
            .pointers => if (a.pointers[i]) |p| p.* else 0,
        };
    }

    fn bytes(a: Arrays, policy: Kind) usize {
        return switch (policy) {
            .tagged => @sizeOf(Maybe) * a.tagged.len,
            .bitmap => @sizeOf(i32) * a.payload.len + @sizeOf(u64) * a.present.len,
            .pointers => @sizeOf(?*i32) * a.pointers.len + @sizeOf(i32) * a.count,
        };
    }

    noinline fn sum(a: Arrays, comptime policy: Kind, indices: ?[]const usize) i64 {
        var total: i64 = 0;
        if (indices) |order| {
            for (order) |i| total += a.get(policy, i);
        } else {
            for (0..a.payload.len) |i| total += a.get(policy, i);
        }
        return total;
    }
};

fn compare(len: usize, percent: usize) !void {
    var arena = std.heap.ArenaAllocator.init(std.heap.page_allocator);
    defer arena.deinit();
    const alloc = arena.allocator();
    var a = Arrays{
        .tagged = try alloc.alloc(Maybe, len),
        .payload = try alloc.alloc(i32, len),
        .present = try alloc.alloc(u64, len / 64),
        .pointers = try alloc.alloc(?*i32, len),
        .boxes = try alloc.alloc(i32, len),
    };
    @memset(a.present, 0);
    const order = try alloc.alloc(usize, len);
    var expected: i64 = 0;
    var seed: u64 = 100137;
    for (0..len) |i| {
        order[i] = i;
        const value: i32 = @intCast((i % 97) + 1);
        if (random(&seed) % 100 < percent) {
            expected += value;
            a.tagged[i] = .some(value);
            a.payload[i] = value;
            a.present[i / 64] |= @as(u64, 1) << @intCast(i % 64);
            a.boxes[a.count] = value;
            a.pointers[i] = &a.boxes[a.count];
            a.count += 1;
        } else {
            a.tagged[i] = .none;
            a.pointers[i] = null;
        }
        std.mem.swap(usize, &order[i], &order[random(&seed) % (i + 1)]);
    }
    for ([_]bool{ false, true }) |shuffled| {
        var samples: [3][repeats]u64 = undefined;
        for (0..repeats + 3) |pass| {
            for (0..3) |j| {
                const k = (pass + j) % 3;
                const t0 = now();
                const total = switch (kinds[k]) {
                    inline else => |kind| a.sum(kind, if (shuffled) order else null),
                };
                const delta = now() - t0;
                try std.testing.expectEqual(expected, total);
                if (pass >= 3) samples[k][pass - 3] = delta;
            }
        }
        for (&samples, kinds) |*row, kind| {
            std.mem.sort(u64, row, {}, std.sort.asc(u64));
            std.debug.print("{d},{d},{s},{s},{d},{d},{d}\n", .{
                len,           percent,          if (shuffled) "random" else "linear", @tagName(kind),
                a.bytes(kind), row[repeats / 2], expected,
            });
        }
    }
}

test "optional slot and presence bitmap trade-offs" {
    std.debug.print("\nslots,percent,order,kind,bytes,median_ns,checksum\n", .{});
    for ([_]usize{ 4096, 524288 }) |len| for ([_]usize{ 5, 50, 95 }) |percent| try compare(len, percent);
}
