package org.kzig.core

/** A validated target. Only these normalized identifiers may reach generated Zig. */
data class CompilationTarget private constructor(
    val targetArch: String,
    val targetOS: String,
    val targetLib: String,
) {
    val isFreestanding: Boolean get() = targetOS == "uefi" || targetOS == "freestanding"
    val zigArch: String = if (targetArch == "armv8a") "aarch64" else targetArch
    val zigCpu: String? = if (targetArch == "armv8a") "generic+v8a" else null

    // Zig's ABI tag and the system library environment are distinct. In
    // particular UEFI uses the Microsoft calling convention without a CRT.
    val zigAbi: String? = when (targetOS) {
        "uefi" -> "msvc"
        "macos", "freestanding" -> "none"
        else -> when (targetLib) {
            "glibc", "gcc" -> "gnu"
            "auto" -> null
            else -> targetLib
        }
    }

    private fun triple(arch: String): String {
        if (arch == "native" && targetOS == "native") return "native"
        val suffix = if ((targetOS == "linux" || targetOS == "windows") && zigAbi != null) "-$zigAbi" else ""
        return "$arch-$targetOS$suffix"
    }

    /** Canonical kZig key includes the ISA constraint, even for the same Zig triple. */
    val name: String = triple(targetArch)
    val zigTarget: String = triple(zigArch)

    companion object {
        private val libraries = mapOf(
            "linux" to setOf("auto", "glibc", "musl", "none"),
            "windows" to setOf("auto", "msvc", "gcc"),
            "macos" to setOf("system"),
            "uefi" to setOf("none"),
            "freestanding" to setOf("none"),
            "native" to setOf("auto"),
        )

        private fun parse(name: String): CompilationTarget {
            if (name.equals("native", ignoreCase = true)) return resolve()
            val parts = name.lowercase().split('-')
            if (parts.none { it.isEmpty() }) {
                // Accept specific common vendor triples without silently
                // discarding arbitrary components or ABI version constraints.
                if (parts.size == 4) {
                    val (arch, vendor, os, lib) = parts
                    if (vendor == "unknown" && os == "linux" || vendor == "pc" && os == "windows") {
                        return resolve(targetArch = arch, targetOS = os, targetLib = lib)
                    }
                }
                if (parts.size in 2..3) {
                    val (a, b) = parts
                    val c = parts.getOrNull(2)
                    if (b == "apple" && c == "darwin") return resolve(targetArch = a, targetOS = "macos")
                    if (b == "w64" && c == "mingw32") return resolve(targetArch = a, targetOS = "windows", targetLib = "gcc")
                    return if (a != "native" && a in libraries) resolve(targetArch = b, targetOS = a, targetLib = c)
                    else resolve(targetArch = a, targetOS = b, targetLib = c)
                }
            }
            invalid("invalid target '$name', expected ARCH-OS[-LIB] or OS-ARCH[-LIB]")
        }

        /** A bare native axis stays deferred to the Zig build, never to the compiler JVM. */
        fun resolve(
            target: String? = null,
            targetArch: String? = null,
            targetOS: String? = null,
            targetLib: String? = null,
        ): CompilationTarget {
            if (target != null) {
                if (targetArch != null || targetOS != null || targetLib != null) {
                    invalid("use either --target or targetArch, targetOS and targetLib")
                }
                return parse(target)
            }
            val arch = when (val value = targetArch?.lowercase() ?: "native") {
                "amd64", "x86_64" -> "x86_64"
                "arm64", "aarch64" -> "aarch64"
                "native", "armv8a" -> value
                else -> invalid("unsupported targetArch '$targetArch', expected amd64, x86_64, aarch64, arm64, armv8a or native")
            }
            val os = targetOS?.lowercase() ?: "native"
            val valid = libraries[os]
                ?: invalid("unsupported targetOS '$targetOS', expected ${libraries.keys.joinToString()}")
            val lib = when (val value = targetLib?.lowercase() ?: "auto") {
                "auto" -> when (os) {
                    "uefi", "freestanding" -> "none"
                    "macos" -> "system"
                    else -> "auto"
                }
                "gnu" -> if (os == "windows") "gcc" else "glibc"
                "mingw" -> "gcc"
                "libsystem" -> "system"
                else -> value
            }
            if (lib !in valid) {
                if (os == "native") invalid("specify targetOS for targetLib '$targetLib'")
                if (os == "linux" && lib == "gcc") {
                    invalid("targetLib '$targetLib' selects MinGW on Windows. For Linux select glibc, musl, none or auto")
                }
                invalid("unsupported targetLib '$targetLib' for targetOS '$os', expected ${valid.joinToString()}")
            }
            return CompilationTarget(arch, os, lib)
        }

        private fun invalid(message: String): Nothing = throw CompilationError(Diagnostic(Stage.INPUT, message))
    }
}
