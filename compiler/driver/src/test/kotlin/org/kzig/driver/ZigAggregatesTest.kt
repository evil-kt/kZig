package org.kzig.driver

import org.junit.jupiter.api.io.TempDir
import org.kzig.core.*
import java.nio.file.Path
import kotlin.test.*

class ZigAggregatesTest {
    @TempDir lateinit var root: Path
    private val compiler = Compiler()
    private val module = SourceInput("model.zig", """
        pub const Mode = enum(u16) { low = 1, high = 0xabcd, _ };
        pub const Pair = struct { x: i32, mode: Mode };
        pub const Link = struct { p: *i32, next: ?*const i32 = null };
        pub const Node = struct { value: i32, next: ?*@This() = null };
        pub fn echo(m: Mode) Mode { return m; }
        pub fn read(a: []const Pair) i32 { return @intCast(a.len); }
        pub fn exchange(a: []Pair) []Pair { return a; }
        pub fn copy(comptime T: type, xs: []const T) []const T { return xs; }
        pub fn reverse(xs: [2]Pair) [2]Pair { return .{xs[1], xs[0]}; }
        pub fn follow(l: Link) *i32 { return l.p; }
        pub fn wrap(p: *i32) Link { return .{ .p = p }; }
        pub fn set(l: *Link, p: *i32) void { l.p = p; }
        pub fn hop(x: *Node) *Node { return x.next orelse x; }
    """.trimIndent())

    private fun compile(body: String, options: CompilerOptions = CompilerOptions(), input: SourceInput = module) =
        compiler.compile(CompilationRequest(listOf(SourceInput("App.kt",
            "import zig.model.*\nimport kzig.*\n$body"), input), options))

    @Test fun unknownTagsUseTheNativeIntegerAndDoNotRequireRuntime() {
        val src = """
            @CExport fun round(n: UShort): UShort = echo(Mode.fromRaw(n)).rawValue
            @CExport fun known(n: UShort) = Mode(n).isKnown
            @CExport fun tag() = Mode.high.rawValue
        """
        val result = compile(src, CompilerOptions(profile = Profile(runtime = false, sdk = Sdk.NONE), emitHeader = true))
        assertTrue(result.success, result.diagnostics.toString())
        val zig = result.outputs.first().content
        assertContains(zig, "@fromBackingInt")
        assertContains(zig, "@backingInt")
        assertContains(zig, ".Mode.high")
        assertFalse("kzt_ZigValues" in zig)
        assertContains(result.outputs.last().content, "uint16_t round(")
        val missing = compile("fun f(m: Mode): Int = when(m) { Mode.low -> 1; Mode.high -> 2 }")
        assertTrue(missing.diagnostics.any { it.stage == Stage.K2 }, missing.diagnostics.toString())
        val tagOnly = compile("fun f(): UShort = Mode.low.rawValue")
        assertTrue(tagOnly.outputs.any { it.name.startsWith("kzig_import_") })
    }

    @Test fun concreteAndGenericArraysShareTheConverterAndCache() {
        val code = """
            @CExport fun test(n: Int): Int {
                val xs = arrayOf(Pair(n, Mode.high), Pair(4, Mode.low))
                val ys = reverse(exchange(xs))
                return copy(ys)[0].x + read(emptyArray<Pair>())
            }
        """
        val opts = CompilerOptions(profile = Profile(sdk = Sdk.CORE), cacheDirectory = root.toString(), emitIndex = true)
        val cold = compile(code, opts)
        assertTrue(cold.success, cold.diagnostics.toString())
        val hot = compile(code, opts)
        assertTrue(hot.cacheEvents.any { it.startsWith("hit:") }, hot.cacheEvents.toString())
        assertEquals(cold.outputs, hot.outputs)
        val zig = hot.outputs.first().content
        assertContains(zig, "kzt_ZigValues.init()")
        assertContains(zig, ".commit()")
        assertContains(zig, "kzt_into_K_zig_model_Pair")
        assertContains(zig, "kzt_from_K_zig_model_Pair")
        assertFalse(compile("fun f() = read(arrayOf(Mode.low))").success)
    }

    @Test fun pointerFieldsAndRecursiveTypesPreserveBorrowChecks() {
        val good = compile("""
            fun run(): Int {
                var n = 4
                val link = Link(Ref(n))
                follow(link).value = 9
                var item = Node(n)
                item.next = Ref(item)
                return hop(Ref(item)).value.value
            }
        """)
        assertTrue(good.success, good.diagnostics.toString())
        assertContains(good.outputs.first().content, "ctx.recover(")
        for ((body, reason) in listOf(
            "fun f() { val n = 1; val x = Link(Ref(n)) }" to "read-only",
            "fun f() = arena { var n = 1; wrap(Ref(n)) }" to "escapes",
            "fun f() = arena { var n = 1; follow(Link(Ref(n))) }" to "escapes",
            "fun f() { var n = 1; var l = Link(Ref(n)); arena { var q = 2; set(Ref(l), Ref(q)) } }" to "external",
            "fun f() { val x = SelfHostMemory.alloc(4); val l = Link(x); SelfHostMemory.free(x); follow(l) }" to "release",
        )) {
            val result = compile(body)
            assertTrue(result.diagnostics.any { reason in it.message }, "$body -> ${result.diagnostics}")
            assertTrue(result.outputs.isEmpty())
        }
    }
}
