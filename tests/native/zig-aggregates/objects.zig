pub const Status = enum(u8) { pending = 5, done = 0x81, _ };
pub const Kind = enum { a, b };
pub const Item = struct { flag: bool, state: Status, value: i64, kind: Kind };
pub const Link = struct { ptr: *i32, other: ?*const i32 = null };
pub const Node = struct { value: i32, next: ?*Node = null };
pub const Envelope = struct { link: Link, data: *Item };
pub fn state(x: u8) Status {
    return @fromBackingInt(x);
}
pub fn raw(s: Status) u8 {
    return @backingInt(s);
}
pub fn slice(items: []Item) []const Item {
    for (items) |*item| {
        item.value += 1;
    }
    return items;
}
pub fn fixed(items: [2]Item) [2]Item {
    return .{ items[1], items[0] };
}
pub fn alias(a: []Item, b: []const Item) i64 {
    a[1].value += 3;
    return b[1].value;
}
pub fn same(p: *Item, a: *[2]Item) i64 {
    p.value += 4;
    return a[0].value;
}
pub fn count(items: []const Item) usize {
    return items.len;
}
pub fn first(comptime T: type, items: []const T) T {
    return items[0];
}
pub fn copy(comptime T: type, items: []const T) []const T {
    return items;
}
pub fn bump(link: Link) Link {
    link.ptr.* += 2;
    return link;
}
pub fn inner(link: Link) *i32 {
    return link.ptr;
}
pub fn read(link: Link) i32 {
    return if (link.other) |p| p.* else -1;
}
pub fn change(data: *Link, replacement: *i32) void {
    data.ptr = replacement;
    data.other = null;
}
pub fn mixed(box: Envelope) Envelope {
    box.data.value += box.link.ptr.*;
    return box;
}
pub fn visit(start: *Node) i32 {
    start.next.?.value += 10;
    return start.next.?.next.?.value;
}
pub fn links(data: []Link) []Link {
    const a = data[0];
    data[0] = data[1];
    data[1] = a;
    data[0].ptr.* += 1;
    return data;
}
var unrelated: i32 = 9;
pub fn bad(link: Link) Link {
    _ = link;
    return .{ .ptr = &unrelated };
}
pub fn alter(links_: []Link) void {
    links_[0].ptr = links_[1].ptr;
    links_[1].ptr = &unrelated;
}
pub fn fail(items: []Item) !void {
    items[0].value += 1;
    return error.Broken;
}

pub const View = struct {
    data: []Item,
    pair: *[2]i32,
    bytes: [*]const u8,
};

pub fn mutate(v: View) View {
    v.data[0].value += v.bytes[0];
    v.pair[1] += 1;
    return v;
}

pub fn shorten(v: *View) void {
    v.data = v.data[1..];
}

pub const Signed = enum(i16) { off = -5, valid = 9, _ };
pub const Wide = enum(u64) { marked = 0xffff_ffff_ffff_fffe, _ };

pub fn signed(x: Signed) Signed {
    return x;
}
pub fn wide(x: Wide) Wide {
    return x;
}
pub fn stamps(list: []Status) []const Status {
    list[0] = .done;
    return list;
}

pub fn revoked(v: *const i32) Link {
    return .{ .ptr = @constCast(v) };
}
pub fn reversed(comptime N: usize, xs: [N]Item) [N]Item {
    var a = xs;
    for (0..N) |i| a[N - 1 - i] = xs[i];
    return a;
}
pub fn firstValue(p: [*]const Item) i64 {
    return p[0].value;
}

pub fn replaceAndReturn(a: []Link, p: *i32) [1]Link {
    const original = a[0];
    a[0].ptr = p;
    return .{original};
}
