const std = @import("std");
const uefi = std.os.uefi;
extern fn kz_efi_main(revision: i32) i32;

export fn kz_pool_probe(bytes: i32, seed: i32) i32 {
    if (bytes < 2 or seed < 0 or seed > 255) return -1;
    const services = uefi.system_table.boot_services orelse return -2;
    const buffer = services.allocatePool(.loader_data, @intCast(bytes)) catch return -3;
    const memory: [*]volatile u8 = buffer.ptr;
    memory[0] = @intCast(seed);
    memory[buffer.len - 1] = 2;
    const sum = @as(i32, memory[0]) + memory[buffer.len - 1];
    services.freePool(buffer.ptr) catch return -4;
    return sum;
}

pub fn main() uefi.Status {
    const table = uefi.system_table;
    if (table.hdr.signature != uefi.tables.SystemTable.signature) return .unsupported;
    const status = kz_efi_main(@bitCast(table.hdr.revision));
    const message = if (status == 0) std.unicode.utf8ToUtf16LeStringLiteral("KZIG_UEFI_OK 42\r\n") else std.unicode.utf8ToUtf16LeStringLiteral("KZIG_UEFI_ERROR\r\n");
    if (table.con_out) |out| _ = out.outputString(message) catch return .aborted;
    return if (status == 0) .success else .aborted;
}
