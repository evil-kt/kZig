package org.kzig.driver

import org.junit.jupiter.api.io.TempDir
import org.kzig.core.*
import java.nio.file.Path
import kotlin.test.*

class ZigInteropTest {
    @TempDir lateinit var root: Path
    private val compiler = Compiler()
    private val math = SourceInput("math.zig", """
        // pub fn comment(x: i32) i32 { return x; }
        const literal = "} pub fn string() void {";
        const multiline =
            \\pub fn line() void {}
        ;
        const Box = struct { pub fn member() void {} };
        fn hidden(x: i32) i32 { return x; }
        pub fn add(
            a: i32, // input
            b: i32,
        ) i32 { return hidden(a) +% b; }
    """.trimIndent())

    private fun compile(
        kotlin: String, zig: List<SourceInput> = listOf(math), options: CompilerOptions = CompilerOptions(),
        dependencies: Map<String, Set<String>> = emptyMap(),
    ) = compiler.compile(CompilationRequest(listOf(SourceInput("App.kt", kotlin)) + zig, options, dependencies))

    @Test fun importsAreResolvedBySymbolAndKeptOutOfCHeaders() {
        val code = """
            import kzig.CExport
            import zig.math.add as sum
            external fun add(a: Int, b: Int): Int
            @CExport fun calculate(n: Int) = sum(add(n, 1), zig.extra.math.add(n, 2))
        """.trimIndent()
        val result = compile(code, listOf(math, math.copy(path = "extra/math.zig"), math.copy(path = "unused.zig")),
            CompilerOptions(emitHeader = true, emitIndex = true, profile = Profile(runtime = false, sdk = Sdk.NONE)))
        assertTrue(result.success, result.diagnostics.toString())
        val output = result.outputs.first().content
        val modules = result.outputs.filter { it.name.startsWith("kzig_import_") }
        assertEquals(2, modules.size)
        modules.forEach { assertContains(output, """@import("${it.name}").add(""") }
        assertContains(output, "extern fn add(")
        assertContains(result.outputs.single { it.name.endsWith(".h") }.content, "int32_t add(")
        assertFalse("kzig_import_" in result.outputs.single { it.name.endsWith(".h") }.content)
        val index = result.outputs.last().content
        assertContains(index, "zig.extra.math.add")
        assertContains(index, "extra/math.zig")
        assertFalse("zig-api/" in index)
    }

    @Test fun privateNestedAndLiteralDeclarationsDoNotLeak() {
        for (name in listOf("hidden", "member", "comment", "string", "line")) {
            val result = compile("import zig.math.$name\nfun f() = 0")
            assertFalse(result.success, name)
            assertTrue(result.diagnostics.any { it.stage == Stage.K2 && it.location?.path == "App.kt" })
        }
        for (args in listOf("true, 2", "42", "1L, 2", "null, 2")) {
            val result = compile("fun f() = zig.math.add($args)")
            assertTrue(result.diagnostics.any { it.stage == Stage.K2 && it.location?.path == "App.kt" }, args)
        }
    }

    @Test fun rejectInvalidZigAtItsSource() {
        for (signature in listOf("a: **i32", "a: []const []u8", "a: ?i32", "comptime data: []i32", "a: i128")) {
            val result = compile("fun f() = 1", listOf(math.copy(content = "\npub fn bad($signature) i32 { return 0; }")))
            assertFalse(result.success)
            val diagnostic = result.diagnostics.single()
            assertEquals(Stage.INPUT, diagnostic.stage)
            assertEquals("math.zig", diagnostic.location?.path)
            assertEquals(2, diagnostic.location?.start?.line)
        }
        for (path in listOf("../bad.zig", "std/math.zig", "builtin.zig")) {
            assertEquals(Stage.INPUT, compile("fun f() = 1", listOf(math.copy(path = path))).diagnostics.single().stage)
        }
    }

    @Test fun zigImportsRespectTheModuleGraphAndEffectChecks() {
        val dependency = listOf(math.copy(module = "lib"))
        val use = "fun f() = zig.math.add(1, 2)"
        val rejected = compile(use, dependency)
        assertContains(rejected.diagnostics.first().message, "missing source dependency")
        val allowed = compile(use, dependency, dependencies = mapOf("main" to setOf("lib")))
        assertTrue(allowed.success, allowed.diagnostics.toString())
        val constrained = compile("@kzig.NoAlloc $use")
        assertTrue(constrained.diagnostics.any { "cannot prove" in it.message }, constrained.diagnostics.toString())
    }

    @Test fun sourceAndDirectShareCacheAndInvalidateOnZigBodyChanges() {
        val use = "import zig.math.add\n@kzig.CExport fun sum(x: Int) = add(x, 3)"
        val options = CompilerOptions(cacheDirectory = root.toString())
        fun run(file: SourceInput = math) = compile(use, listOf(file), options)
        val first = run()
        assertTrue(first.success, first.diagnostics.toString())
        val again = run()
        assertTrue(again.cacheEvents.any { it.startsWith("hit:") }, again.cacheEvents.toString())
        assertEquals(first.outputs, again.outputs)
        val direct = compile(use, options = options.copy(zigBackend = ZigBackend.DIRECT))
        assertTrue(direct.success, direct.diagnostics.toString())
        assertEquals(first.outputs.last(), direct.outputs.last())
        assertContains(direct.outputs.first().content, first.outputs.last().name)
        val changed = run(math.copy(content = math.content.replace("+%", "-%")))
        assertTrue(changed.success, changed.diagnostics.toString())
        assertFalse(changed.cacheEvents.any { it.startsWith("hit:") })
        assertNotEquals(first.outputs.first(), changed.outputs.first())
        assertFalse(run(math.copy(content = math.content.replace("b: i32", "b: bool"))).success)
    }

    @Test fun localImportsTravelWithTheCallerAndCannotEscapeTheInputGraph() {
        val lib = SourceInput("sub/lib.zig", """
            const math = @import("../math.zig");
            // @import("unknown.zig")
            pub fn increment(a: i32) i32 { return math.add(a, 1); }
        """.trimIndent())
        val use = "fun test() = zig.sub.lib.increment(2)"
        val result = compile(use, listOf(lib, math, math.copy(path = "unused.zig")))
        assertTrue(result.success, result.diagnostics.toString())
        assertEquals(3, result.outputs.size)
        val base = result.outputs.single { it.content == math.text }
        val child = result.outputs.single { "const math =" in it.content }
        assertContains(child.content, """@import("${base.name}")""")
        assertContains(result.outputs.first().content, """@import("${child.name}").increment(""")
        val missing = compile(use, listOf(lib))
        assertContains(missing.diagnostics.single().message, "missing Zig source")
        val outside = lib.copy(content = lib.content.replace("../math", "../../math"))
        assertContains(compile(use, listOf(outside, math)).diagnostics.single().message, "outside source root")
    }

    private val buffers = listOf(SourceInput("buffers.zig", """
        pub fn sum(data: []const i32) i32 { return data[0]; }
        pub fn bump(data: []i32) void { data[0] += 1; }
        pub fn fixed(data: [3]i32) [3]i32 { return data; }
        pub fn word(data: []const u8) []const u8 { return data; }
        pub fn raw(data: []u8) []u8 { return data; }
        pub fn peek(p: *const i32) i32 { return p.*; }
        pub fn inc(p: *i32) void { p.* += 1; }
        pub fn borrow(p: *i32) *i32 { return p; }
    """.trimIndent()))

    @Test fun borrowedBuffersHaveCheckedMutabilityAndLifetimes() {
        fun run(body: String) = compile("import kzig.*\nimport zig.buffers.*\n$body", buffers)
        val valid = run("""
            fun f(x: Int): Int {
                val source = intArrayOf(x)
                val read = arena { sum(source) }
                var v = read
                inc(Ref(v))
                return peek(Ref(v).readOnly()) + arena { fixed(intArrayOf(1, 2, 3))[0] }
            }
        """.trimIndent())
        assertTrue(valid.success, valid.diagnostics.toString())
        for ((text, reason) in listOf(
            "fun f() { val x = 1; inc(Ref(x)) }" to "read-only",
            "fun f() { val a = intArrayOf(1); arena { bump(a) } }" to "cannot write external",
            "fun f() = arena { fixed(intArrayOf(0, 1, 2)) }" to "escapes through result",
            "fun f() = arena { word(\"text\") }" to "escapes through result",
            "fun f() = arena { var x = 1; borrow(Ref(x)) }" to "escapes through result",
            "fun f() = arena(strict = true) { sum(intArrayOf(1)) }" to "unsafe arena call",
            "fun f() { val p = SelfHostMemory.alloc(3); SelfHostMemory.free(p); peek(p) }" to "release",
        )) {
            val result = run(text)
            assertTrue(result.diagnostics.any { reason in it.message }, "$text -> ${result.diagnostics}")
            assertTrue(result.outputs.isEmpty())
        }
    }

    @Test fun nonScalarSignaturesAreCheckedBeforeZigEmission() {
        for (body in listOf("raw(\"no\")", "sum(arrayOf(\"no\"))", "sum(longArrayOf(1L))",
            "inc(Ref(1).readOnly())", "inc(null)", "inc(1)", "sum(listOf(1))")) {
            val result = compile("import kzig.*\nimport zig.buffers.*\nfun f() = $body", buffers)
            assertTrue(result.diagnostics.any { it.stage == Stage.K2 && it.location?.path == "App.kt" },
                "$body -> ${result.diagnostics}")
        }
        for (declaration in listOf("pub fn own() *i32", "pub fn leak(x: *const i32) *i32",
            "pub fn unbounded() [*]u8", "pub fn bad(data: []const Foo) void")) {
            val result = compile("fun f() = 1", listOf(SourceInput("bad.zig", "$declaration { unreachable; }")))
            assertEquals(Stage.INPUT, result.diagnostics.single().stage)
        }
    }

    @Test fun builtInAndImportedSlicesUseTheSameReturnAdapter() {
        val code = """
            import zig.buffers.*
            fun f(input: IntArray, p: kzig.Ref<Int>): Int {
                inc(p)
                bump(input)
                return sum(arrayOf(1, 2)) + word("abc").length + charArrayOf('a').concatToString().length
            }
        """.trimIndent()
        val options = CompilerOptions(profile = Profile(sdk = Sdk.CORE), dumpSdk = true, emitHeader = true,
            cacheDirectory = root.toString())
        val first = compile(code, buffers, options)
        assertTrue(first.success, first.diagnostics.toString())
        val hot = compile(code, buffers, options)
        assertTrue(hot.cacheEvents.any { it.startsWith("hit:") }, hot.cacheEvents.toString())
        assertEquals(first.outputs, hot.outputs)
        assertContains(hot.dumps.getValue("sdk"), "primitive zig.utf16.range(kotlin.CharArray,kotlin.Int,kotlin.Int):kotlin.String")
        val zig = hot.outputs.first().content
        assertContains(zig, "kzt_Zig.string(u8,")
        assertContains(zig, "kzt_Zig.string(u16,")
        assertContains(zig, "kzt_zig_utf16.range(")
        assertFalse("extern fn" in zig)
        assertFalse("zig.buffers" in hot.outputs.last().content)
    }

    @Test fun conversionFailuresAndAllocationsRequireTheCorrespondingServices() {
        for ((code, profile, flag) in listOf(
            Triple("fun f(x: String) = zig.buffers.word(x)", Profile(gc = false), "--no-gc"),
            Triple("fun f(xs: IntArray) = zig.buffers.fixed(xs)", Profile(exceptions = false), "--no-exceptions"),
            Triple("fun f(xs: IntArray) = zig.buffers.sum(xs)", Profile(runtime = false), "--no-runtime"),
        )) {
            val result = compile(code, buffers, CompilerOptions(profile = profile))
            assertTrue(result.diagnostics.any { flag in it.message }, result.diagnostics.toString())
        }
        val bare = compile("fun f(xs: IntArray) = zig.buffers.sum(xs)", buffers,
            CompilerOptions(profile = Profile(gc = false, exceptions = false)))
        assertTrue(bare.success, bare.diagnostics.toString())
    }

    @Test fun kotlinAndCoreShareTypedZigBuiltins() {
        val result = compile("""
            import zig.builtin.sqrt as nativeSqrt
            @kzig.CExport fun compute(x: Double) =
                nativeSqrt(x) + kotlin.math.sqrt(x) + zig.std.math.pow(x, 2.0)
        """.trimIndent(), emptyList(), CompilerOptions(profile = Profile(sdk = Sdk.CORE, runtime = false),
            dumpSdk = true, emitHeader = true))
        assertTrue(result.success, result.diagnostics.toString())
        val zig = result.outputs.first().content
        assertEquals(2, zig.split("@sqrt(").size - 1)
        assertContains(zig, ".math.pow(f64,")
        assertContains(result.dumps.getValue("sdk"), "primitive zig.builtin.sqrt(kotlin.Double)")
        assertFalse("kzSqrt" in zig || "extern fn" in zig)
        assertFalse(compile("fun f() = zig.builtin.sqrt(true)", emptyList()).success)
    }
}
