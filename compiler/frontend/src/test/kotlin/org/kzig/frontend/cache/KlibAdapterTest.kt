@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package org.kzig.frontend.cache

import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.name.FqName
import org.junit.jupiter.api.io.TempDir
import org.kzig.core.SourceInput
import org.kzig.frontend.K2Frontend
import java.io.File
import kotlin.test.*

class KlibAdapterTest {
    @TempDir lateinit var scratch: File

    @Test fun preservesRelativePathsTypesVisibilityAndInlineBodies() {
        val adapter = KlibAdapter(scratch)
        val input = SourceInput("lib/Model.kt", """
            package probe
            import kzig.CStruct
            @CStruct data class Cell(val number: Int)
            internal inline fun <T> identity(value: T): T = value
            fun number(cell: Cell) = identity(cell.number)
        """.trimIndent())
        val file = adapter.serialize("probe", mapOf(
            "lib/Model.kt" to input, "builtin/Builtins.kt" to K2Frontend().builtins,
        ), emptyList())
        val evidence = adapter.read(file, emptyList()) { files ->
            val model = files.single { it.fileEntry.name == input.path }
            val value = model.declarations.filterIsInstance<IrClass>().single()
            val identity = model.declarations.filterIsInstance<IrSimpleFunction>().single { it.name.asString() == "identity" }
            val call = model.declarations.filterIsInstance<IrSimpleFunction>().single { it.name.asString() == "number" }
            listOf(
                value.hasAnnotation(FqName("kzig.CStruct")),
                identity.visibility == DescriptorVisibilities.INTERNAL,
                identity.isInline,
                identity.typeParameters.single().name.asString() == "T",
                identity.body?.dump()?.contains("GET_VAR") == true,
                call.body?.dump()?.contains("identity") == true,
                input.position(identity.startOffset).line == 4,
                !model.dump().contains(scratch.absolutePath),
            )
        }
        assertTrue(evidence.all { it }, evidence.toString())
    }
}
