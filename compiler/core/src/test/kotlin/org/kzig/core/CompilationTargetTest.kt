package org.kzig.core

import kotlin.test.*

class CompilationTargetTest {
    @Test fun spellingAndOrderDoNotChangeThePlatform() {
        for ((name, aliases) in mapOf(
            "x86_64-linux-gnu" to listOf("linux-amd64-glibc", "AMD64-Linux-GNU", "linux-x86_64-gnu"),
            "aarch64-linux-musl" to listOf("linux-arm64-musl", "aarch64-LINUX-musl", "aarch64-unknown-linux-musl"),
            "x86_64-windows-gnu" to listOf("windows-amd64-gcc", "windows-x86_64-mingw", "x86_64-w64-mingw32"),
            "aarch64-windows-msvc" to listOf("WINDOWS-AARCH64-MSVC", "aarch64-pc-windows-msvc"),
            "aarch64-macos" to listOf("macos-arm64-libSystem", "macos-aarch64-system", "aarch64-apple-darwin"),
            "x86_64-uefi" to listOf("UEFI-amd64", "amd64-UEFI-none"),
            "aarch64-freestanding" to listOf("freestanding-arm64-none"),
        )) {
            val expected = CompilationTarget.resolve(name)
            for (spelling in aliases) {
                val actual = CompilationTarget.resolve(spelling)
                assertEquals(expected, actual, spelling)
                assertEquals(name, actual.name, spelling)
                assertEquals(expected.zigTarget, actual.zigTarget, spelling)
                assertEquals(expected.targetLib, actual.targetLib, spelling)
                assertEquals(expected.zigAbi, actual.zigAbi, spelling)
            }
        }
    }

    @Test fun targetDefaultsAndCpuFeaturesAreIndependentOfTheJvmHost() {
        assertEquals("native", Profile().resolvedTarget.name)
        assertEquals("native-linux-musl", Profile(targetOS = "linux", targetLib = "musl").resolvedTarget.zigTarget)
        assertEquals("x86_64-native", Profile(targetArch = "amd64").resolvedTarget.zigTarget)
        assertNull(CompilationTarget.resolve("linux-aarch64").zigAbi)
        val efi = Profile(targetArch = "armv8a", targetOS = "UEFI").resolvedTarget
        assertEquals("armv8a-uefi", efi.name)
        assertEquals("none", efi.targetLib)
        assertEquals("msvc", efi.zigAbi)
        assertEquals("aarch64-uefi", efi.zigTarget)
        assertEquals("generic+v8a", efi.zigCpu)
        assertTrue(efi.isFreestanding)
        assertNull(CompilationTarget.resolve("UEFI-arm64-none").zigCpu)
    }

    @Test fun everyNormalizedNameRoundTrips() {
        for (arch in listOf("native", "amd64", "aarch64", "armv8a")) {
            for ((os, libs) in mapOf(
                "linux" to listOf("auto", "glibc", "musl", "none"),
                "windows" to listOf("auto", "gcc", "msvc"),
                "macos" to listOf("system"),
                "uefi" to listOf("none"),
                "freestanding" to listOf("none"),
                "native" to listOf("auto"),
            )) for (lib in libs) {
                val a = CompilationTarget.resolve(targetArch = arch, targetOS = os, targetLib = lib)
                val b = CompilationTarget.resolve(a.name)
                assertEquals(a.targetArch, b.targetArch, a.name)
                assertEquals(a.targetOS, b.targetOS, a.name)
                assertEquals(lib, b.targetLib, a.name)
                assertEquals(a.zigCpu, b.zigCpu)
            }
        }
    }

    @Test fun invalidAndAmbiguousTargetsFailBeforeCodeGeneration() {
        for (target in listOf("", "linux", "linux--glibc", "linux-x86_64-gnu-extra", "linux-mips",
            "x86_64-invalid", "linux-amd64-msvc", "windows-amd64-musl", "uefi-arm64-msvc", "linux-amd64-gcc",
            "amd64-custom-linux-gnu", "aarch64-apple-ios", "x86_64-linux-gnu.2.31",
            "macos-aarch64-glibc", "freestanding-amd64-glibc", "amd64-linux-\"x", "amd64,aarch64-linux")) {
            val failure = assertFailsWith<CompilationError>(target) { CompilationTarget.resolve(target) }
            assertEquals(Stage.INPUT, failure.diagnostic.stage)
        }
        assertFailsWith<CompilationError> { CompilationTarget.resolve("native", targetArch = "amd64") }
        assertFailsWith<CompilationError> { CompilationTarget.resolve(targetLib = "glibc") }
    }
}
