package org.kzig.driver

import org.kzig.core.*
import kotlin.test.*

class EnumsTest {
    private val compiler = Compiler()
    private fun compile(code: String, allC: Boolean = false) = compiler.compile(CompilationRequest(
        listOf(SourceInput("Enums.kt", "import kzig.*\n" + code)),
        CompilerOptions(defaultCStruct = allC, dumpLayout = true),
    ))

    @Test fun noImplicitCRepresentation() {
        for ((code, reason) in listOf(
            "enum class Code { A, B }\n@CExport fun f(code: Code) = code.ordinal" to "explicit integer",
            "enum class Code { A, B }\n@CStruct data class Event(val code: Code)" to "enum in C layout",
            "enum class Code(val number: Int) { A(1) }" to "custom members",
            "@CStruct enum class Code { A, B }" to "no C layout",
        )) {
            val result = compile(code)
            assertTrue(result.outputs.isEmpty() && result.diagnostics.any { reason in it.message && it.location != null },
                "$code -> ${result.diagnostics}")
        }
        val explicit = compile("enum class Code { A, B }\n@CExport fun f() = Code.B.ordinal", allC = true)
        assertTrue(explicit.success, explicit.diagnostics.toString())
        assertContains(explicit.dumps.getValue("layout"), "enum adaptive size=4")
    }
}
