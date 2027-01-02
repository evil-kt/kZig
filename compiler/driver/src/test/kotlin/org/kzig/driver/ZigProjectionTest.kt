package org.kzig.driver

import org.junit.jupiter.api.io.TempDir
import org.kzig.core.*
import java.nio.file.Path
import kotlin.test.*

class ZigProjectionTest {
    @TempDir lateinit var root: Path
    private val compiler = Compiler()
    private val native = SourceInput("api.zig", """
        pub const Packet = extern struct { samples: [3]i32, flags: u32 };
        pub const Failure = error{ Empty, Negative };
        pub const Event = union(enum) { code: i32, busy: bool };
        pub const Raw = extern union { n: i32, f: f32 };
        pub fn sum(a: [3]i32) i32 { return a[0] + a[1] + a[2]; }
        pub fn id(a: *i32) *i32 { return a; }
        pub fn load(n: i32) Failure!i32 { return if (n < 0) error.Negative else n; }
        pub fn read(s: [:0]const u8) u8 { return s[0]; }
        pub fn invokeFn(cb: *const fn(i32) i32, x: i32) i32 { return cb(x); }
        pub fn checked(label: []const u8) i32 { return @intCast(label.len); }
    """.trimIndent())
    private fun compile(body: String, opts: CompilerOptions = CompilerOptions(), files: List<SourceInput> = listOf(native)) =
        compiler.compile(CompilationRequest(files + SourceInput("Main.kt", body.trimIndent()), opts))

    private val bare = CompilerOptions(profile = Profile(sdk = Sdk.NONE, runtime = false, exceptions = false, gc = false),
        dumpCapabilities = true, emitHeader = true)

    @Test fun fixedArraysCarryLengthAndUseInlineNativeStorage() {
        val code = """
            import zig.types.*
            import zig.native.api.*
            data class Outer(val data: ZigArray<Int, N3>)
            private fun <N : ZigLength> fixedSize(a: ZigArray<Int, N>): Int = a.size
            @kzig.CExport fun compute(n: Int): Int {
                val x: ZigArray<Int, N3> = zigArrayOf(n, 1, 2)
                val packet = Packet(x, 0u)
                return sum(packet.samples) + Outer(x).data[1] + fixedSize(x) + zigSizeOf<ZigArray<Int, N3>>()
            }
        """
        val opts = bare.copy(cacheDirectory = root.toString(), emitIndex = true)
        val result = compile(code, opts)
        assertTrue(result.success, result.diagnostics.toString())
        assertContains(result.dumps.getValue("capabilities"), "runtime=none")
        val zig = result.outputs.first().content
        assertContains(zig, "[3]i32")
        assertFalse("kzt_Seq" in zig || "kzt_Ref" in zig)
        val hot = compile(code, opts)
        assertTrue(hot.cacheEvents.any { "hit:" in it }, hot.cacheEvents.toString())
        assertEquals(result.outputs, hot.outputs)
    }

    @Test fun rawAndBorrowedPointersAreDifferentTypes() {
        val result = compile("""
            import zig.types.*
            @kzig.CExport fun pass(x: Ptr<Int>): ZigPtr<Int, SingleMutable> = x
            @kzig.CExport fun peek(p: ConstPtr<Int>) = p.value
            @kzig.CExport fun nested(p: Ptr<Ptr<Int>>) = p.value.value
            @kzig.CExport fun nullable(p: Ptr<Int>?) = p
        """, bare, emptyList())
        assertTrue(result.success, result.diagnostics.toString())
        val zig = result.outputs.first().content
        assertContains(zig, "export fn pass(x: *i32) *i32")
        assertContains(zig, "**i32")
        assertContains(zig, "?*i32")
        assertFalse("kzt_Ref" in zig)
        assertContains(result.outputs.last().content, "int32_t const * p")
    }

    @Test fun resultWorksWithoutKotlinExceptionServices() {
        val result = compile("""
            import zig.types.*
            import zig.native.api.*
            @kzig.CExport fun loadOr(n: Int): Int {
                val x: ZigResult<Int, Failure> = load(n)
                return x.getOrElse { error -> when (error) { Failure.Negative -> 42; Failure.Empty -> 0 } }
            }
        """, bare)
        assertTrue(result.success, result.diagnostics.toString())
        val code = result.outputs.first().content
        assertContains(code, ".Failure!i32")
        assertContains(code, "catch |")
        assertFalse("kzt_error" in code || "kzt_Result" in code)
        val throws = compile("fun f() = zig.native.api.load(-1).getOrThrow()", bare)
        assertFalse(throws.success)
    }

    @Test fun unsafeOrAmbiguousUsesAreRejectedBeforeZig() {
        val imports = "import kzig.*\nimport zig.types.*\nimport zig.native.api.*\n"
        for (bad in listOf(
            "fun f() = sum(zigArrayOf<Int, N2>(1, 2))",
            "fun f() = zigArrayOf<Int, N4>(1, 2)",
            "fun f(a: ZigArray<Int, N4>) = a[4]",
            "fun f(p: ConstPtr<Int>) { p.value = 3 }",
            "fun f(s: ConstSlice<UByte>) { s[0] = 1u }",
            "fun f(s: ConstSlice<UByte>) = read(s)",
            "fun f(p: Ptr<Int>) = p[4]",
            "fun f(a: Ref<Int>) = zigPtr(a)",
            "fun f(a: Ref<Int>) = id(zigPtr(a))",
            "fun f(a: Ref<Int>) = id(a)",
            "fun f() = checked(zigSlice(intArrayOf(1)).asConst())",
            "fun f(x: ZigPtr<Int, ZigAligned<N3, SingleMutable>>) = x.value",
            "fun f(x: Int) = zigFunction { y: Int -> y + x }",
            "fun bad(x: Int) = 42 / x\nfun f() = invokeFn(zigFunction(::bad), 2)",
        )) {
            val result = compile(imports + bad)
            assertFalse(result.success, bad)
            assertTrue(result.outputs.isEmpty(), bad)
            assertFalse(result.diagnostics.any { it.stage == Stage.DRIVER }, "$bad: ${result.diagnostics}")
        }
    }

    @Test fun synchronousCallbacksBindMutableStateWithoutChangingTheSignature() {
        val result = compile("""
            import zig.types.*
            import zig.native.api.*
            fun run(seed: Int): Int {
                var total = seed
                val cb = zigFunction { x: Int -> total += x; total }
                return invokeFn(cb, 1) + invokeFn(cb, 2)
            }
        """)
        assertTrue(result.success, result.diagnostics.toString())
        val zig = result.outputs.first().content
        assertContains(zig, "kzt_Closure(")
        assertContains(zig, ".pop(")
        assertContains(zig, "p0: *i32")
        assertFalse("kzt_GC" in zig)
    }

    @Test fun persistentClosureIsDistinctFromAScopedFunctionPointer() {
        val events = SourceInput("events.zig", """
            const ZigClosure = @import("kotlin").ZigClosure;
            pub fn save(f: ZigClosure(fn(i32) i32)) void { _ = f; }
        """.trimIndent())
        val imports = "import zig.types.*\nimport zig.native.events.*\n"
        val source = imports + """
            fun build(seed: Int): ZigClosure<(Int) -> Int> {
                var count = seed
                return zigClosure { n: Int -> count += n; count }
            }
            fun listen() {
                val listener = build(0)
                save(listener)
                listener.release()
            }
        """
        val program = compile(source, files = listOf(events))
        assertTrue(program.success, program.diagnostics.toString())
        val zig = program.outputs.first().content
        assertContains(zig, "kzt_Managed.cell(")
        assertContains(zig, "pub const ZigClosure")
        assertFalse("kzt_Closure(" in zig)
        assertFalse(compile(imports + "fun f() = save(zigFunction { n: Int -> n })", files = listOf(events)).success)
        val noGc = compile(source, CompilerOptions(profile = Profile(gc = false)), listOf(events))
        assertFalse(noGc.success)
        assertContains(noGc.diagnostics.single().message, "--no-gc")
    }

    @Test fun persistentEnvironmentsRejectEscapingPrivateStorage() {
        val imports = "import zig.types.*\nimport kzig.*\n"
        for ((code, message) in listOf(
            "fun f(p: Ptr<Int>) = zigClosure { n: Int -> p.value + n }" to "cannot capture",
            "fun f(p: Ref<Int>) = zigClosure { n: Int -> p.value + n }" to "cannot capture",
            "class Box(var n: Int)\nclass Holder(var item: Box)\n" +
                "fun f(h: Holder) = zigClosure { n: Int -> h.item = LocalMemory { Box(n) }; n }" to
                "shared object cannot retain private storage",
            "fun f() = zigClosure { n: String -> n.length }" to "scalar signature",
        )) {
            val failed = compile(imports + code, files = emptyList())
            assertFalse(failed.success, code)
            assertTrue(failed.outputs.isEmpty())
            assertTrue(failed.diagnostics.any { message in it.message }, failed.diagnostics.toString())
        }
    }

    @Test fun managedEntriesNeedRootsButCannotBeUsedAsBareCallbacks() {
        val options = CompilerOptions(zigExports = setOf("app"))
        val source = """
            package app
            class Box(val n: Int)
            fun make(x: Int) = Box(x)
            fun read(b: Box) = b.n
        """
        val hosted = compile(source, options, emptyList())
        assertTrue(hosted.success, hosted.diagnostics.toString())
        val code = hosted.outputs.first().content
        assertContains(code, "pub const Box = kzt_api_")
        assertContains(code, "kzt_handle: kzt_Managed.Handle(")
        assertContains(code, "try kzt_access.open(")
        val noGc = compile(source, options.copy(profile = Profile(gc = false)), emptyList())
        assertFalse(noGc.success)
        assertContains(noGc.diagnostics.single().message, "--no-gc")
    }

    @Test fun classApiHonorsConstructionAndAccessorVisibility() {
        val source = """
            package app
            class Count(seed: Int = 2) {
                var value = seed
                    private set
                val doubled get() = value * 2
                fun next() { value++ }
                private fun secret() = 0
            }
            class Private private constructor(val x: Int)
        """
        val result = compile(source, CompilerOptions(zigExports = setOf("app")), emptyList())
        assertTrue(result.success, result.diagnostics.toString())
        val code = result.outputs.first().content
        assertContains(code, "pub fn initDefault()")
        assertContains(code, "pub fn getDoubled(")
        assertContains(code, "pub fn next(")
        assertFalse("pub fn setValue(" in code || "pub fn secret(" in code)
        assertFalse("pub fn init(" in code.substringAfter("const kzt_api_K_app_Private =").substringBefore("};"))
    }

    @Test fun genericExportsHonorBoundsAndRejectMissingTypes() {
        val source = """
            package app
            fun <T: Number> pick(x: T): T = x
        """
        fun select(key: String, type: String) = compile(source, bare.copy(zigExports = setOf("app"),
            zigSpecializations = mapOf(key to listOf(listOf(type)))), emptyList())
        val ok = select("app.pick", "i32")
        assertTrue(ok.success, ok.diagnostics.toString())
        val zig = ok.outputs.first().content
        assertContains(zig, "pub fn pick(comptime")
        assertFalse("kzt_Managed" in zig || "kzt_T0 == f64" in zig)
        for (bad in listOf(select("app.pick", "bool"), select("app.missing", "f64"))) {
            assertFalse(bad.success)
            assertTrue(bad.outputs.isEmpty())
            assertEquals(Stage.IR, bad.diagnostics.single().stage)
        }
    }

    @Test fun mixedCallsSelectOnlyTheirConcreteTuples() {
        val api = """
            package app
            import kzig.AllowAnyBound
            fun <@AllowAnyBound A, @AllowAnyBound B, @AllowAnyBound C> left(x: A, y: B, z: C): A = x
        """
        val bridge = SourceInput("bridge.zig", """
            const app = @import("kotlin.app");
            pub fn testLeft(x: i32) i32 {
                return app.left(i32, bool, f64, x, true, 0.5);
            }
        """.trimIndent())
        val result = compile(api, bare.copy(dumpCapabilities = false), listOf(bridge))
        assertTrue(result.success, result.diagnostics.toString())
        val code = result.outputs.first().content
        assertContains(code, "pub fn left(comptime")
        assertContains(code, "kzt_T2 == f64")
        assertFalse("kzt_T0 == u32" in code || "kzt_Managed" in code)
    }

    @Test fun overloadedEntryKeepsAllTargetsAndSkipsPrivateConstructors() {
        val source = """
            package app
            class C private constructor(val a: Int, val b: Int) {
                constructor(n: Int) : this(n, 0)
                constructor(flag: Boolean) : this(if (flag) 42 else 0)
                fun get(n: Int) = a + n
                fun get(up: Boolean) = get(if (up) 1 else 0)
            }
            fun make(n: Int) = C(n)
            fun make(flag: Boolean) = C(flag)
        """
        val compiled = compile(source, CompilerOptions(zigExports = setOf("app")), emptyList())
        assertTrue(compiled.success, compiled.diagnostics.toString())
        val zig = compiled.outputs.first().content
        assertContains(zig, "pub fn make(kzt_arg_0: anytype)")
        assertContains(zig, "pub fn get(kzt_self:")
        assertContains(zig, "pub fn init(kzt_arg_0: anytype)")
        assertFalse("pub fn initWith2" in zig)
    }

    @Test fun erasedGenericsExposeTypedCallsAndOnePhysicalBody() {
        val source = """
            package app
            import kzig.*
            class Cell<@Erased @AllowAnyBound T>(var item: T) {
                fun read(): T = item
            }
            fun <@Erased @AllowAnyBound T> echo(x: T): T = x
        """
        val args = listOf(listOf("i32"), listOf("bool"))
        val opts = CompilerOptions(zigExports = setOf("app"), zigSpecializations = mapOf(
            "app.echo" to args, "app.Cell" to args))
        val compiled = compile(source, opts, emptyList())
        assertTrue(compiled.success, compiled.diagnostics.toString())
        val lines = compiled.outputs.first().content.lines().map(String::trim)
        assertEquals(1, lines.count { it.startsWith("fn kz_app_echo__") && "kzt_Dyn" in it })
        assertEquals(1, lines.count { it.startsWith("fn kz_app_Cell_read__") })
        assertEquals(1, lines.count { it.startsWith("const K_app_Cell_") && "extern struct" in it })
        assertEquals(2, lines.count { it.startsWith("const kzt_api_K_app_Cell_") })
        val disabled = compile(source, opts.copy(profile = Profile(gc = false)), emptyList())
        assertFalse(disabled.success)
        assertContains(disabled.diagnostics.single().message, "--no-gc")
    }

    @Test fun mixedArityOnlyRewritesKnownKotlinCalls() {
        val source = """
            package app
            fun count() = 0
            fun count(a: Int, b: Int) = a + b
            fun main() { zig.native.bridge.test() }
        """
        val bridge = SourceInput("bridge.zig", """
            const api = @import("kotlin.app");
            const other = struct { fn count() void {} };
            pub fn test() void {
                other.count();
                _ = api.count(api.count(), 42);
            }
        """.trimIndent())
        val result = compile(source, files = listOf(bridge))
        assertTrue(result.success, result.diagnostics.toString())
        val extra = result.outputs.single { it.name.startsWith("kzig_import_") }.content
        assertContains(extra, "other.count();")
        assertContains(extra, "api.count(.{api.count(.{}), 42})")
    }

    @Test fun collisionsWithHandleOperationsAreDiagnosed() {
        val result = compile("package app\nclass Thing { fun release() = 1 }",
            CompilerOptions(zigExports = setOf("app")), emptyList())
        assertFalse(result.success)
        assertContains(result.diagnostics.single().message, "ambiguous Zig member")
    }

    @Test fun publicModuleIsExplicitAndDoesNotLeakPrivateFunctions() {
        val options = bare.copy(zigExports = setOf("app.math"))
        val source = "package app.math\nfun sum(a:Int,b:Int)=a+b\nprivate fun hidden()=3"
        val on = compile(source, options, emptyList())
        assertTrue(on.success, on.diagnostics.toString())
        val code = on.outputs.first().content
        assertContains(code, "pub const kotlin")
        assertContains(code, "pub const sum")
        assertFalse("hidden" in code || "export fn" in code)
        assertFalse("pub const kotlin" in compile(source, bare, emptyList()).outputs.first().content)
        for (bad in listOf("fun unsupported(s:kzig.Ref<Int>)=s", "fun unsupportedResult():Any=42")) {
            val rejected = compile(source + "\n" + bad, CompilerOptions(zigExports = setOf("app.math")), emptyList())
            assertFalse(rejected.success, bad)
            assertFalse(rejected.diagnostics.any { it.stage == Stage.DRIVER }, rejected.diagnostics.toString())
        }
    }
}
