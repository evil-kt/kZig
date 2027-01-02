package org.kzig.driver

import kotlin.test.*
import org.kzig.core.*

class ThrowableTest : ConstraintTestSupport() {
    private val core = Profile(sdk = Sdk.CORE)

    @Test fun assertionsUseTheErrorHierarchyAndConcreteMessages() {
        val result = accept("""
            @NoThrow @NoAlloc @CExport fun guarded(n: Int): Int {
                try {
                    assert(n > 0) { "positive" }
                    return n
                } catch (e: Error) { return -1 }
            }
        """, core)
        assertContains(result.dumps.getValue("analysis"), "boxSites=0")
        reject("""
            @NoThrow @CExport fun missed(n: Int): Int {
                try { assert(n != 0); return 1 }
                catch (e: Exception) { return 0 }
            }
        """, "@NoThrow", "AssertionError", profile = core)
        reject("@CExport fun test(n: Int) { assert(n > 0) }", "--no-exceptions",
            profile = core.copy(exceptions = false))
        accept("""
            private fun assert(value: Boolean) = if (value) 7 else 8
            @NoThrow @CExport fun mine(n: Int) = assert(n > 0)
        """, core.copy(exceptions = false))
    }

    @Test fun aCauseLinkIsARealAllocationButAnAbsentCauseIsFree() {
        accept("""
            @NoAlloc fun empty() = RuntimeException("ok", null)
            @NoAlloc fun plain() = RuntimeException("ok")
        """)
        reject("@NoAlloc fun chain(t: Throwable) = IllegalStateException(\"outer\", t)",
            "@NoAlloc", "exception cause")
        reject("@NoAlloc fun <@AllowAnyBound T> template(t: Throwable, value: T): T { Exception(\"wrapped\", t); return value }",
            "@NoAlloc", "exception cause")
        reject("@NoThrow fun wrap(t: Throwable) = RuntimeException(\"outer\", t)",
            "@NoThrow", "OutOfMemoryError")
        accept("""
            @NoAlloc @NoThrow fun lookup(t: Throwable) = t.cause as? Error
        """)
    }

    @Test fun anArenaCannotLeakThroughTheCauseOfAnException() {
        reject("""
            @CExport fun test(): Int {
                return try { arena(strict = true) { throw Exception("bad", Error("nested")) } }
                    catch (e: Throwable) { e.cause?.message?.length ?: -1 }
            }
        """, "exception contains arena storage")
        reject("""
            @CExport fun test(): Int {
                val t = Exception("outer", Error("nested"))
                return arena(strict = true) { if (t.cause == null) 0 else 1 }
            }
        """, "strict arena")
    }

    @Test fun exceptionCastsAndOptionalIdentityPreserveFailureEffects() {
        accept("""
            @NoThrow fun matches(t: Throwable, e: Error) = (t.cause as? Error) === e
            @NoThrow fun matchesParent(t: Throwable) = t.cause is RuntimeException
            private fun describe(e: IllegalArgumentException) = e.message
            @NoThrow fun smart(t: Throwable): String? {
                val cause = t.cause
                return if (cause is IllegalArgumentException) describe(cause) else null
            }
        """)
        reject("@NoThrow fun bad(t: Throwable) = t.cause as Error", "ClassCastException")
        reject("@NoThrow fun bad(t: Throwable) = t.cause!!", "NullPointerException")
    }
}
