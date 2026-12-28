@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)
package org.kzig.lowering

import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.kzig.ir.*

private val diagnosticTypes = setOf("kotlin.Byte", "kotlin.Short", "kotlin.Int", "kotlin.Long",
    "kotlin.Char", "kotlin.Float", "kotlin.Double")

/** Only a literal format and at most three primitive reads can travel by
 * value. Never defer callbacks, reference reads, or arbitrary user messages. */
internal fun sdkDiagnostics(files: List<IrFile>): Set<IrConstructorCall> {
    val result = mutableSetOf<IrConstructorCall>()
    val scan = object : IrVisitorVoid() {
        override fun visitElement(element: IrElement) {
            if (element is IrConstructorCall) {
                val parts = element.arguments.singleOrNull() as? IrStringConcatenation
                if (parts != null && ThrowableTypes.builtin(element.type.classOrNull?.owner?.fqNameWhenAvailable?.asString()) != null &&
                    parts.arguments.count { it is IrGetValue } in 1..3 && parts.arguments.all {
                        (it is IrConst && it.value is String) || (it is IrGetValue &&
                            it.type.classOrNull?.owner?.fqNameWhenAvailable?.asString() in diagnosticTypes)
                    }) result += element
            }
            element.acceptChildrenVoid(this)
        }
    }
    files.forEach { it.acceptChildrenVoid(scan) }
    return result
}

internal fun Body.sdkException(type: ExceptionType, node: IrConstructorCall): NewException {
    val raw = node.arguments.single() as IrStringConcatenation
    val fragments = mutableListOf("")
    val values = mutableListOf<Expression>()
    for (part in raw.arguments) {
        if (part is IrConst) fragments[fragments.lastIndex] += part.value as String
        else {
            val arg = expression(part)
            if (arg.type !is Scalar) source.fail(part, "expected a scalar SDK diagnostic")
            values += arg
            fragments += ""
        }
    }
    return NewException(type, null, DiagnosticFormat(fragments, values))
}
