// The address of an identity object, sequence or dynamic box is the
// allocation base. Access to this prefix must go through kzt_Ref.ptr so a
// shared allocation is protected before its first byte is read.
const kzt_header_module = @import("root");
pub const kzt_Header = extern struct {
    type_id: u32,
};

pub fn kzt_Payload(comptime T: type) type {
    if (comptime T.@"kzig.type".payload_offset == 0) {
        return extern struct { data: T align(@max(4, @alignOf(T))) };
    }
    const header = kzt_Header{ .type_id = T.@"kzig.type".id };
    if (comptime @hasDecl(kzt_header_module, "kzt_monitored") and kzt_header_module.kzt_monitored(T)) {
        return extern struct {
            head: kzt_Header = header,
            data: T,
            monitor: @import("std").atomic.Mutex = .unlocked,
        };
    }
    return extern struct { head: kzt_Header = header, data: T };
}

// Explicit borrows still point at the borrowed location, not at an object.
pub fn kzt_data(comptime T: type, ref: kzt_Ref) *T {
    return &ref.ptr(kzt_Payload(T)).data;
}

pub const kzt_TypeInfo = struct {
    id: u32,
    kind: enum { none, class, value, sequence },
    size: usize = 0,
    alignment: usize = 1,
    payload_offset: usize = 0,
    scan: []const usize = &.{},
    interfaces: []const u32 = &.{},
};
