package org.kzig.driver

import org.junit.jupiter.api.io.TempDir
import org.kzig.core.*
import org.kzig.frontend.cache.LocalKlibCache
import java.io.File
import kotlin.test.*

class CacheTest {
    @TempDir lateinit var scratch: File
    private val compiler = Compiler()
    private val app = SourceInput("Entry.kt", """
        import kzig.CExport
        @CExport fun run(x: Int): Int = helper.triple(x)
    """.trimIndent())
    private val lib = SourceInput("Library.kt", """
        package helper
        @Suppress("NOTHING_TO_INLINE")
        inline fun triple(x: Int) = x * 3
    """.trimIndent(), "helper")

    private fun request(helper: SourceInput = lib) = CompilationRequest(
        listOf(app, helper), CompilerOptions(cacheDirectory = scratch.absolutePath),
        mapOf("main" to setOf("helper")),
    )

    @Test fun cacheLifecycle() {
        val req = request()
        val original = compiler.compile(req.copy(options = CompilerOptions()))
        assertTrue(original.success, original.diagnostics.toString())
        fun verify(expected: String): CompilationResult {
            val result = compiler.compile(req)
            assertEquals(original.outputs, result.outputs)
            assertEquals(original.diagnostics, result.diagnostics)
            assertTrue(result.cacheEvents.any { expected in it }, result.cacheEvents.toString())
            return result
        }
        verify("verified:")
        verify("hit:")
        val files = scratch.listFiles()!!.filter { it.extension == "klib" }
        assertEquals(3, files.size)
        files.first().writeText("corrupt")
        verify("corrupt")
        verify("hit:")
        scratch.listFiles()!!.forEach { assertTrue(it.delete()) }
        verify("verified:")
        val changed = compiler.compile(request(lib.copy(content = lib.content.replace("* 3", "* 4"))))
        assertTrue(changed.cacheEvents.any { "built: src_helper" in it }, changed.cacheEvents.toString())
        assertTrue(changed.cacheEvents.any { "built: src_main" in it })
        assertNotEquals(original.outputs, changed.outputs)
        val annotation = compiler.compile(request(lib.copy(content = lib.content.replace("NOTHING_TO_INLINE", "NOTHING_TO_INLINE\", \"unused"))))
        assertFalse(annotation.cacheEvents.any { "hit:" in it })
        val logs = mutableListOf<String>()
        assertNull(LocalKlibCache(req, logs, "another-toolchain").read { _, _, _ -> error("unexpected hit") })
        assertTrue(logs.first().startsWith("miss:"))
        val target = req.copy(options = req.options.copy(profile = Profile(target = "aarch64-linux")))
        val cross = compiler.compile(target)
        assertTrue(cross.cacheEvents.any { "built: src_helper" in it }, cross.cacheEvents.toString())
        assertContains(cross.outputs.single().content, "kZig expects aarch64-linux")
        assertTrue(compiler.compile(target).cacheEvents.any { "hit:" in it })
        val other = compiler.compile(req.copy(options = req.options.copy(emitHeader = true)))
        assertTrue(other.cacheEvents.any { "miss:" in it })
        verify("hit:")
    }

    @Test fun targetAliasesShareKlibButAbiAndCpuChangesAreDistinct() {
        fun compile(profile: Profile, expected: String): CompilationResult {
            val req = request()
            val result = compiler.compile(req.copy(options = req.options.copy(
                profile = profile, dumpCapabilities = true, emitIndex = true, emitHeader = true,
            )))
            assertTrue(result.success, result.diagnostics.toString())
            assertTrue(result.cacheEvents.any { expected in it }, result.cacheEvents.toString())
            return result
        }
        val old = compile(Profile(target = "aarch64-linux-gnu"), "verified:")
        for (equivalent in listOf(
            Profile(target = "linux-aarch64-glibc"),
            Profile(targetArch = "ARM64", targetOS = "Linux", targetLib = "glibc"),
        )) {
            val same = compile(equivalent, "hit:")
            assertEquals(old.outputs, same.outputs)
            assertEquals(old.dumps, same.dumps)
        }
        val musl = compile(Profile(targetOS = "linux", targetArch = "aarch64", targetLib = "musl"), "built: src_main")
        assertContains(musl.outputs.first().content, "kzt_target.abi != .musl")
        val v8 = compile(Profile(target = "linux-armv8a-glibc"), "built: src_main")
        assertContains(v8.outputs.first().content, ".v8a")
        assertContains(v8.dumps.getValue("capabilities"), "zigCpu=generic+v8a")
        assertContains(v8.outputs.last().content, "\"targetArch\": \"armv8a\"")
        assertEquals(old.outputs, compile(Profile(target = "arm64-linux-glibc"), "hit:").outputs)
    }

    @Test fun richLambdasSyntheticMembersAndValueMarkersRoundTrip() {
        val options = CompilerOptions(cacheDirectory = scratch.absolutePath, dumpLayout = true)
        for (name in listOf("Collections", "Records", "Refs", "Shared", "Pipeline", "Arenas", "Snapshot", "Atomics", "Monitors", "Optional", "Messages", "Blocking", "Inline", "TypeArguments", "HandleViews", "Weak", "Trace", "Buffers", "Enums", "Erased", "ErasedText", "GraphWalk", "ScopeTargets", "Workers")) {
            val text = File(System.getProperty("kzig.testData"), "inputs/$name.kt").readText()
            val request = CompilationRequest(listOf(SourceInput("$name.kt", text)), options)
            val baseline = compiler.compile(request.copy(options = options.copy(cacheDirectory = null)))
            val cold = compiler.compile(request)
            val hit = Compiler().compile(request)
            assertTrue(cold.cacheEvents.any { "verified:" in it }, "$name ${cold.cacheEvents} ${cold.diagnostics}")
            assertTrue(hit.cacheEvents.any { "hit:" in it }, "$name ${hit.cacheEvents}")
            assertEquals(baseline.outputs, hit.outputs, name)
            assertEquals(baseline.dumps, hit.dumps, name)
        }
    }

    @Test fun suspensionIntrinsicsHaveAnIndependentCacheKey() {
        val file = File(System.getProperty("kzig.testData")).parentFile.resolve("tasks/Tasks.kt")
        val input = SourceInput("Tasks.kt", file.readText())
        val options = CompilerOptions(cacheDirectory = scratch.absolutePath, profile = Profile(experimentalTasks = true))
        val request = CompilationRequest(listOf(input), options)
        val fresh = compiler.compile(request)
        assertTrue(fresh.cacheEvents.any { "verified:" in it }, fresh.cacheEvents.toString())
        val cached = Compiler().compile(request)
        assertTrue(cached.cacheEvents.any { "hit:" in it })
        assertEquals(fresh.outputs, cached.outputs)
        val ordinary = compiler.compile(request.copy(options = options.copy(profile = Profile())))
        assertTrue(ordinary.outputs.isEmpty())
        assertFalse(ordinary.cacheEvents.any { "hit:" in it })
    }

    @Test fun failuresDoNotProduceCacheEntries() {
        val invalid = request().copy(sources = listOf(app.copy(content = "fun x(): Int = false"), lib))
        val first = compiler.compile(invalid)
        val second = compiler.compile(invalid)
        assertFalse(first.success)
        assertEquals(first.diagnostics, second.diagnostics)
        assertTrue(scratch.listFiles()!!.isEmpty())
    }
}
