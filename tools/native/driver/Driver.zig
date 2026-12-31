//! kZig native bitcode driver. The Zig compiler lives in a separate,
//! unmodified source tree alongside this file in the build directory.
const std = @import("std");
const Io = std.Io;
const mem = std.mem;
const Allocator = mem.Allocator;
const builtin = @import("builtin");
const opts = @import("build_options");
const Compilation = @import("zig-0.17.1/src/Compilation.zig");
const Module = @import("zig-0.17.1/src/Module.zig");
const Zcu = @import("zig-0.17.1/src/Zcu.zig");
const Input = @import("compiler_input");
pub const std_options: std.Options = .{ .log_level = .warn };

const Request = struct {
    mode: std.lang.OutputMode,
    input: []const u8 = "",
    runtime: ?[]const u8 = null,
    lib: ?[]const u8 = null,
    output: ?[]const u8 = null,
    ir: ?[]const u8 = null,
    optimize: std.lang.Optimize = .debug,
    target: []const u8 = "native",
    cpu: ?[]const u8 = null,
    pic: ?bool = null,
    libc: ?bool = null,
    static: bool = false,

    fn parse(args: []const [:0]const u8) !Request {
        if (args.len == 0) return error.MissingCommand;
        var req: Request = .{ .mode = if (eq(args[0], "build-obj"))
            .Obj
        else if (eq(args[0], "build-exe"))
            .Exe
        else if (eq(args[0], "build-lib"))
            .Lib
        else
            return error.UnsupportedCommand };
        var runtime_dep = false;
        var i: usize = 1;
        while (i < args.len) : (i += 1) {
            const a = args[i];
            if (eq(a, "-fllvm") or eq(a, "-fno-emit-bin")) continue;
            if (eq(a, "-lc")) {
                req.libc = true;
                continue;
            }
            if (eq(a, "-static")) {
                req.static = true;
                continue;
            }
            if (eq(a, "-fPIC")) {
                req.pic = true;
                continue;
            }
            if (mem.cutPrefix(u8, a, "-mcpu=")) |v| {
                req.cpu = v;
                continue;
            }
            if (mem.cutPrefix(u8, a, "--verbose-llvm-bc=")) |v| {
                req.output = v;
                continue;
            }
            if (mem.cutPrefix(u8, a, "--verbose-llvm-ir=")) |v| {
                req.ir = v;
                continue;
            }
            if (mem.cutPrefix(u8, a, "-Mkzig_runtime=")) |v| {
                req.runtime = v;
                continue;
            }
            if (mem.cutPrefix(u8, a, "-Mroot=")) |v| {
                if (req.input.len != 0) return error.DuplicateInput;
                req.input = v;
                continue;
            }
            if (!mem.startsWith(u8, a, "-") and req.input.len == 0) {
                req.input = a;
                continue;
            }
            i += 1;
            if (i == args.len) return error.MissingOptionValue;
            const v = args[i];
            if (eq(a, "-target")) {
                req.target = v;
            } else if (eq(a, "--zig-lib-dir")) {
                req.lib = v;
            } else if (eq(a, "--dep") and eq(v, "kzig_runtime")) {
                runtime_dep = true;
            } else if (eq(a, "-O")) {
                req.optimize = if (eq(v, "Debug"))
                    .debug
                else if (eq(v, "ReleaseSafe"))
                    .safe
                else if (eq(v, "ReleaseSmall"))
                    .small
                else if (eq(v, "ReleaseFast"))
                    .fast
                else
                    return error.BadOptimization;
            } else return error.UnsupportedOption;
        }
        if (req.input.len == 0) return error.MissingInput;
        if (runtime_dep != (req.runtime != null)) return error.InvalidRuntimeDependency;
        if (!Input.matches(req.input) and !(Input.runtime(req.input) and req.output == null and req.runtime == null))
            return error.ExpectedIndexedTree;
        return req;
    }
};

fn eq(a: []const u8, b: []const u8) bool {
    return mem.eql(u8, a, b);
}

// Module paths must end in .zig in stock Zig. Only the synthetic application
// path goes to this read-only binding. updateFile checks the real .kza's stat
// against the injected Zcu.File before considering any parse or cache lookup.
const VirtualRoot = struct {
    dir: Io.Dir,
    logical: []const u8,
    backing: []const u8,
    stat: Io.File.Stat,

    fn unchanged(root: VirtualRoot, now: Io.File.Stat) bool {
        return root.stat.size == now.size and root.stat.inode == now.inode and
            root.stat.mtime.nanoseconds == now.mtime.nanoseconds;
    }
};

// Retain Threaded's userdata for all the ordinary I/O methods. There is no
// global path registry. One request owns this I/O context and its vtable.
const Host = struct {
    threaded: Io.Threaded,
    binding: ?VirtualRoot = null,

    fn open(userdata: ?*anyopaque, dir: Io.Dir, path: []const u8, flags: Io.Dir.OpenFileOptions) Io.File.OpenError!Io.File {
        const threaded: *Io.Threaded = @ptrCast(@alignCast(userdata.?));
        const host: *Host = @alignCast(@fieldParentPtr("threaded", threaded));
        const base = threaded.io();
        if (host.binding) |root| {
            if (dir.handle == root.dir.handle and eq(path, root.logical)) {
                if (flags.mode != .read_only) return error.AccessDenied;
                const file = try Io.Dir.cwd().openFile(base, root.backing, .{});
                errdefer file.close(base);
                if (!root.unchanged(file.stat(base) catch return error.Unexpected)) return error.Unexpected;
                return file;
            }
        }
        return base.vtable.dirOpenFile(userdata, dir, path, flags);
    }
};

fn paths(arena: Allocator, dirs: std.zig.Directories, path: []const u8, virtual: bool) !Module.CreateOptions.Paths {
    const name = std.fs.path.basename(path);
    return .{
        .root = try .fromUnresolved(arena, dirs, &.{std.fs.path.dirname(path) orelse "."}),
        .root_src_path = if (virtual) try arena.print("{s}.zig", .{std.fs.path.stem(name)}) else name,
    };
}

const Injection = struct {
    file: *Zcu.File,
    nodes: [*]const std.zig.Ast.Node.Tag,
    instructions: [*]const std.zig.Zir.Inst.Tag,

    fn verify(self: Injection) !void {
        const f = self.file;
        if (f.tree == null or f.zir == null or f.prev_zir != null or
            self.nodes != f.tree.?.nodes.items(.tag).ptr or
            self.instructions != f.zir.?.instructions.items(.tag).ptr)
            return error.InjectedRootReplaced;
    }
};

fn inject(comp: *Compilation, module: *Module, host: *Host, input: []const u8) !Injection {
    const base = host.threaded.io();
    const zcu = comp.zcu.?;
    const idx = zcu.module_roots.get(module).?.unwrap().?;
    const file = zcu.fileByIndex(idx);
    if (file.status != .never_loaded) return error.RootAlreadyLoaded;
    const backing = try Io.Dir.cwd().openFile(base, input, .{});
    defer backing.close(base);
    const stat = try backing.stat(base);
    const dir, const path = file.path.openInfo(comp.dirs);
    host.binding = .{ .dir = dir, .logical = path, .backing = input, .stat = stat };
    try Input.load(comp.gpa, base, backing, stat.size, file);
    if (!host.binding.?.unchanged(try backing.stat(base))) return error.InputChanged;
    file.stat = .init(stat);
    const zir = file.zir.?;
    if (zir.hasCompileErrors()) try zcu.failed_files.putNoClobber(comp.gpa, idx, null);
    file.status = if (zir.loweringFailed()) .astgen_failure else .success;
    return .{ .file = file, .nodes = file.tree.?.nodes.items(.tag).ptr, .instructions = zir.instructions.items(.tag).ptr };
}

// Normal Zig file loading retains the tree on a parse and only the ZIR on a
// hit. Reproduce its diagnostic cache id without writing any Zig cache files.
fn reportRuntime(comp: *Compilation, module: *Module) void {
    const zcu = comp.zcu.?;
    const idx = zcu.module_roots.get(module).?.unwrap() orelse return;
    const f = zcu.fileByIndex(idx);
    if (f.zir == null) return;
    var h: std.Build.Cache.HashHelper = .{};
    f.path.addToHasher(&h.hasher);
    h.addBytes(opts.version);
    h.add(builtin.zig_backend);
    const digest = h.final();
    std.debug.print("kzig-runtime {s} {s}\n", .{ if (f.tree == null) "zir-hit" else "parse", &digest });
}

fn renderErrors(arena: Allocator, comp: *Compilation, app: ?Injection, bundle: std.zig.ErrorBundle) !void {
    var display = bundle;
    if (app) |root| {
        // Both extensions occupy three bytes. Change only the exact logical
        // path in our presentation copy, keeping all ErrorBundle offsets valid.
        const logical = try arena.print("{f}", .{root.file.path.fmt(comp)});
        const bytes = try arena.dupe(u8, bundle.string_bytes);
        var pos: usize = 0;
        while (pos < bytes.len) {
            const entry = mem.sliceTo(bytes[pos..], 0);
            if (eq(entry, logical)) @memcpy(bytes[pos + entry.len - 3 ..][0..3], "kza");
            pos += entry.len + 1;
        }
        display.string_bytes = bytes;
    }
    try display.renderToStderr(comp.io, .{}, .off);
}

pub fn main(init: std.process.Init.Minimal) !u8 {
    const gpa = std.heap.smp_allocator;
    var storage = std.heap.ArenaAllocator.init(gpa);
    defer storage.deinit();
    const arena = storage.allocator();
    const args = try init.args.toSlice(arena);
    if (args.len == 2 and eq(args[1], "version")) {
        std.debug.print("{s}\n", .{opts.version});
        return 0;
    }
    const req = try Request.parse(args[1..]);
    var env = try init.environ.createMap(arena);
    const threads = @min(try std.Thread.getCpuCount(), 8);
    var host: Host = .{ .threaded = .init(gpa, .{
        .environ = init.environ,
        .argv0 = .init(init.args),
        .stack_size = 60 << 20,
        .async_limit = .limited(threads - 1),
        .concurrent_limit = .limited(threads - 1),
    }) };
    defer host.threaded.deinit();
    const base = host.threaded.io();
    try Zcu.PerThread.Id.allocate(arena, @max(threads, 2));
    const exe = try std.process.executablePathAlloc(base, arena);
    var dirs: std.zig.Directories = .init(arena, base, .{
        .override_zig_lib = req.lib,
        .override_global_cache = env.get("ZIG_GLOBAL_CACHE_DIR"),
        .local_cache_strat = if (env.get("ZIG_LOCAL_CACHE_DIR")) |p| .{ .override = p } else .search,
        .build_root = null,
        .preopens = .empty,
        .self_exe_path = exe,
        .environ_map = &env,
        .cwd = try std.zig.getResolvedCwd(base, arena),
    });
    defer dirs.deinit(base);
    const query = std.zig.parseTargetQueryOrReportFatalError(arena, .{ .arch_os_abi = req.target, .cpu_features = req.cpu });
    const target: Module.ResolvedTarget = .{
        .result = std.zig.resolveTargetQueryOrFatal(base, query),
        .is_native_os = query.isNativeOs(),
        .is_native_abi = query.isNativeAbi(),
        .is_explicit_dynamic_linker = query.dynamic_linker != null,
    };
    const config = try Compilation.Config.resolve(.{
        .output_mode = req.mode,
        .resolved_target = target,
        .have_zcu = true,
        .is_test = false,
        .emit_bin = false,
        .use_llvm = true,
        .root_optimize_mode = req.optimize,
        .link_libc = req.libc,
        .link_mode = if (req.static) .static else null,
    });
    const indexed = Input.matches(req.input);
    const root = try Module.create(arena, .{
        .paths = try paths(arena, dirs, req.input, indexed),
        .fully_qualified_name = if (req.runtime != null) "root" else std.fs.path.stem(req.input),
        .cc_argv = &.{},
        .global = config,
        .parent = null,
        .inherited = .{ .resolved_target = target, .optimize_mode = req.optimize, .pic = req.pic },
    });
    const runtime = if (req.runtime) |rt| blk: {
        const m = try Module.create(arena, .{
            .paths = try paths(arena, dirs, rt, false),
            .fully_qualified_name = "kzig_runtime",
            .cc_argv = &.{},
            .inherited = .{},
            .global = config,
            .parent = root,
        });
        try root.deps.put(arena, "kzig_runtime", m);
        break :blk m;
    } else if (!indexed) root else null;
    var table = base.vtable.*;
    var io = base;
    if (indexed) {
        table.dirOpenFile = Host.open;
        io.vtable = &table;
    }
    var diagnostic: Compilation.CreateDiagnostic = undefined;
    const comp = try Compilation.create(gpa, arena, io, &diagnostic, .{
        .dirs = dirs,
        .thread_limit = threads,
        .self_exe_path = exe,
        .config = config,
        .root_mod = root,
        .root_name = root.fully_qualified_name,
        .cache_mode = .none,
        .emit_bin = .no,
        // Only the stock Zig invocation links the program. In particular,
        // Sema must not schedule MinGW import-library builds in this process.
        .skip_linker_dependencies = true,
        .verbose_llvm_bc = req.output,
        .verbose_llvm_ir = req.ir,
        .environ_map = &env,
    });
    defer comp.destroy();
    const app = if (indexed) try inject(comp, root, &host, req.input) else null;
    try comp.update(.none);
    if (app) |installed| try installed.verify();
    if (runtime) |m| reportRuntime(comp, m);
    var bundle = try comp.getAllErrorsAlloc();
    defer bundle.deinit(gpa);
    if (bundle.errorMessageCount() != 0) {
        try renderErrors(arena, comp, app, bundle);
        return 1;
    }
    return 0;
}
