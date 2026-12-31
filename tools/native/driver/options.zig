//! Host build parameters for importing the upstream compiler as a library.
//! Keep the LLVM bitcode producer, without linking LLVM into the driver.
const std = @import("std");
pub const version: [:0]const u8 = "0.17.1-kzig.driver.1";
pub const semver: std.SemanticVersion = std.SemanticVersion.parse(version) catch unreachable;
pub const dev: enum { llvm } = .llvm;
pub const io_mode: enum { threaded, evented } = .threaded;
pub const value_interpret_mode: enum { direct, by_name } = .direct;
pub const have_llvm = false;
pub const llvm_has_m68k = false;
pub const llvm_has_csky = false;
pub const llvm_has_arc = false;
pub const llvm_has_xtensa = false;
pub const debug_gpa = false;
pub const mem_leak_frames: u32 = 0;
pub const enable_debug_extensions = false;
pub const enable_logging = false;
pub const enable_tracy = false;
pub const enable_tracy_callstack = false;
pub const enable_tracy_allocation = false;
pub const tracy_callstack_depth: u32 = 6;
pub const value_tracing = false;
