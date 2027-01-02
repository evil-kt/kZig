package org.kzig.driver

import org.junit.jupiter.api.io.TempDir
import org.kzig.core.*
import java.nio.file.Path
import kotlin.test.*

class ZigTypesTest {
    @TempDir lateinit var root: Path
    private val compiler = Compiler()
    private val model = SourceInput("model.zig", """
        pub const Point = struct { x: i32, code: Code, y: i32 = 42 };
        pub const Code = enum(u8) { low = 3, high = 91 };
        pub fn rotate(p: Point) Point { return p; }
        pub fn flags(c: Code) Code { return c; }
        pub fn update(p: *Point) void { p.x += 1; }
        pub fn Duo(comptime T: type) type { return struct { a: T, b: T }; }
        pub fn flip(comptime T: type, p: Duo(T)) Duo(T) { return .{ .a = p.b, .b = p.a }; }
    """.trimIndent())
    private val ops = SourceInput("ops.zig", """
        pub fn id(comptime T: type, x: T) T { return x; }
        pub fn inferred(x: anytype) @TypeOf(x) { return x; }
        pub fn left(a: anytype, b: @TypeOf(a)) @TypeOf(a) { _ = b; return a; }
        pub fn choose(value: i32, comptime mode: bool) i32 { return if (mode) value else 0; }
        pub fn scale(comptime T: type, x: T, comptime k: i32) T { return x * k; }
        pub fn width(comptime T: type) usize { return @sizeOf(T); }
        pub fn count(comptime n: i32, xs: [n]i32) i32 { _ = xs; return n; }
        pub fn first(comptime T: type, xs: []const T) T { return xs[0]; }
    """.trimIndent())

    private fun compile(
        source: String, inputs: List<SourceInput> = listOf(model, ops),
        options: CompilerOptions = CompilerOptions(),
    ) = compiler.compile(CompilationRequest(listOf(SourceInput("App.kt", source)) + inputs, options))

    @Test fun projectionsAreNominalAndUseSymbolicTags() {
        val result = compile("""
            import zig.model.*
            @kzig.CExport fun run(v: Int): Int {
                val p = rotate(Point(v, Code.high))
                return flags(p.code).ordinal + p.y
            }
        """.trimIndent(), options = CompilerOptions(emitHeader = true, profile = Profile(runtime = false)))
        assertTrue(result.success, result.diagnostics.toString())
        val code = result.outputs.first().content
        for (token in listOf(".Code.high", ".Code.low", ".Point{", ".rotate(", ".flags(")) assertContains(code, token)
        assertFalse("extern fn" in code || "@bitCast(" in code.substringAfter(".rotate(").substringBefore(".flags("))
        assertFalse("Point" in result.outputs.last().content)
        val other = model.copy(path = "other.zig")
        val bad = compile("fun bad() = zig.model.rotate(zig.other.Point(1, zig.other.Code.low))", listOf(model, other))
        assertTrue(bad.diagnostics.any { it.stage == Stage.K2 && it.location?.path == "App.kt" })
    }

    @Test fun nativeTypesSpecializeAtResolvedCallSitesAndSurviveCache() {
        val source = """
            import zig.ops.*
            import zig.model.*
            const val FACTOR = 7
            @kzig.CExport fun f(n: Int): Int {
                val x = id(n)
                val y = id<Long>(8L)
                val p = id(Point(3, Code.low))
                val pair = flip(Duo(n, p.x))
                return scale(pair.a, FACTOR) + inferred(x) + y.toInt() + width<Code>().toInt()
            }
        """.trimIndent()
        val options = CompilerOptions(emitIndex = true, cacheDirectory = root.toString(), partialSpecialization = true)
        val first = compile(source, options = options)
        assertTrue(first.success, first.diagnostics.toString())
        val hit = compile(source, options = options)
        assertTrue(hit.cacheEvents.any { it.startsWith("hit:") }, hit.cacheEvents.toString())
        assertEquals(first.outputs, hit.outputs)
        val code = hit.outputs.first().content
        for (token in listOf(".id(i32,", ".id(i64,", ".id(@import(", ".Duo(i32)", ".inferred(", ".scale(i32,", ".width(@import("))
            assertContains(code, token)
        // A declaration used only as a concrete type argument is a real import.
        val only = compile("fun size() = zig.ops.width<zig.model.Code>()")
        assertTrue(only.success, only.diagnostics.toString())
        assertEquals(2, only.outputs.count { it.name.startsWith("kzig_import_") })
    }

    @Test fun comptimeAndUnsupportedTypesFailAtTheUserCall() {
        val bad = listOf(
            "fun f(n: Int) = scale(3, n)" to "comptime",
            "fun f(flag: Boolean) = choose(1, flag)" to "comptime",
            "fun f(a: IntArray) = count(-1, a)" to "array length",
            "class Node(val n: Int)\nfun f() = id(Node(3))" to "Zig type argument",
            "fun f() = first(arrayOf(Node()))\nclass Node" to "Zig type argument",
            "fun f() { val p = Point(1, Code.low); update(kzig.Ref(p)) }" to "read-only",
        )
        for ((body, message) in bad) {
            val result = compile("import zig.model.*\nimport zig.ops.*\n$body")
            assertTrue(result.diagnostics.any { message in it.message && it.location?.path == "App.kt" },
                "$body -> ${result.diagnostics}")
            assertTrue(result.outputs.isEmpty())
        }
        for (body in listOf("id<Int>(true)", "width()", "flags(1)", "rotate(1)", "scale(1, false)")) {
            val result = compile("import zig.model.*\nimport zig.ops.*\nfun f() = $body")
            assertFalse(result.success, body)
        }
    }

    @Test fun methodsAndComptimeTextNeedNoRuntimeAndKeepTheCache() {
        val module = SourceInput("plain.zig", """
            pub const Word = struct {
                value: i32,
                pub fn inc(self: @This()) i32 { return self.value + 1; }
            };
            pub fn size(comptime text: []const u8) i32 { return @intCast(text.len); }
        """.trimIndent())
        val source = """
            import zig.plain.*
            @kzig.CExport fun run(x: Int) = Word(x).inc() + size("你好")
        """.trimIndent()
        val opts = CompilerOptions(cacheDirectory = root.toString(), dumpCapabilities = true,
            profile = Profile(runtime = false, sdk = Sdk.NONE))
        val cold = compile(source, listOf(module), opts)
        assertTrue(cold.success, cold.diagnostics.toString())
        assertContains(cold.dumps.getValue("capabilities"), "runtime=none")
        val hot = compile(source, listOf(module), opts)
        assertTrue(hot.cacheEvents.any { it.startsWith("hit:") }, hot.cacheEvents.toString())
        assertEquals(cold.outputs, hot.outputs)
        val code = hot.outputs.first().content
        assertContains(code, ".Word.inc(")
        assertContains(code, ".size(\"你好\")")
        assertFalse("Zig signature" in code || "kzt_Text" in code)
    }

    @Test fun malformedDeclarationsHaveZigLocations() {
        for (decl in listOf(
            "pub const Point = struct { unknown: Private };",
            "pub const Point = struct { p: **i32 };",
            "pub const Code = enum { a, _ };",
            "pub const Code = enum(u8) { _, a };",
            "pub const Code = enum(f32) { x, _ };",
            "pub const Code = enum { a, a };",
            "pub fn broken(x: anytype) @TypeOf(missing) { return x; }",
            "pub fn broken(x: i32) type { return struct { a: i32 }; }",
            "pub fn broken(n: i32, a: [n]i32) void {}",
        )) {
            val result = compile("fun f() = 1", listOf(SourceInput("bad.zig", decl)))
            assertEquals(Stage.INPUT, result.diagnostics.single().stage, decl)
            assertEquals("bad.zig", result.diagnostics.single().location?.path)
        }
    }
}
