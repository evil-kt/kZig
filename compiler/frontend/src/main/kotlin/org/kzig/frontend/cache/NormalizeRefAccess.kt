@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package org.kzig.frontend.cache

import org.jetbrains.kotlin.cli.pipeline.PipelinePhase
import org.jetbrains.kotlin.cli.pipeline.web.WebFir2IrPipelineArtifact
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.expressions.impl.IrCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.fromSymbolOwner
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.ir.util.isNullable
import org.jetbrains.kotlin.ir.visitors.*

/** KLIB cannot link a synthetic FIR-only extension from another frontend
 * session. Express it as the real Ref.value getter plus the real target
 * member before serializing. Both calls retain the original source range. */
internal object NormalizeRefAccess : PipelinePhase<WebFir2IrPipelineArtifact, WebFir2IrPipelineArtifact>("NormalizeRefAccess") {
    override fun executePhase(input: WebFir2IrPipelineArtifact): WebFir2IrPipelineArtifact {
        input.result.irModuleFragment.transformChildrenVoid(Expand())
        return input
    }

    private class Expand : IrElementTransformerVoid() {
        // The web stdlib has println(Any?) where the host has scalar
        // overloads. Narrow only the resolved two-arm Elvis shape when
        // the fallback has exactly the non-null payload's type.
        override fun visitBlock(expression: IrBlock): IrExpression {
            expression.transformChildrenVoid(this)
            if (expression.origin != IrStatementOrigin.ELVIS || expression.statements.size != 2 ||
                !expression.type.isNullable() || !expression.type.makeNotNull().isAny()) return expression
            val lhs = expression.statements[0] as? IrVariable ?: return expression
            val choice = expression.statements[1] as? IrWhen ?: return expression
            if (choice.branches.size != 2 || !lhs.type.isNullable()) return expression
            val selected = choice.branches[1].result as? IrGetValue ?: return expression
            val fallback = choice.branches[0].result
            if (selected.symbol == lhs.symbol && lhs.type.makeNotNull() == fallback.type) {
                choice.type = fallback.type
                expression.type = fallback.type
            }
            return expression
        }

        override fun visitCall(expression: IrCall): IrExpression {
            expression.transformChildrenVoid(this)
            val stub = expression.symbol.owner
            val property = stub.correspondingPropertySymbol?.owner
            if (stub.origin !is IrDeclarationOrigin.GeneratedByPlugin &&
                property?.origin !is IrDeclarationOrigin.GeneratedByPlugin) return expression
            val receiver = expression.arguments.firstOrNull() ?: return expression
            val ref = receiver.type as? IrSimpleType ?: return expression
            val wrapper = ref.classOrNull?.owner ?: return expression
            if (wrapper.fqNameWhenAvailable?.parent()?.asString() != "kzig") return expression
            val targetType = ref.arguments.singleOrNull()?.typeOrNull ?: return expression
            val target = targetType.classOrNull?.owner ?: return expression
            val getter = wrapper.properties.singleOrNull { it.name.asString() == "value" }?.getter ?: return expression
            val actual = if (property != null) {
                val field = target.properties.singleOrNull { it.name == property.name } ?: return expression
                if (property.getter === stub) field.getter else field.setter
            } else target.functions.singleOrNull { candidate ->
                candidate.name == stub.name &&
                    candidate.parameters.drop(1).map { it.type } == stub.parameters.drop(1).map { it.type }
            }
            if (actual == null) return expression
            val start = expression.startOffset
            val end = expression.endOffset
            val deref = IrCallImpl.fromSymbolOwner(start, end, targetType, getter.symbol, IrStatementOrigin.GET_PROPERTY)
            deref.arguments[0] = receiver
            return IrCallImpl.fromSymbolOwner(start, end, expression.type, actual.symbol, expression.origin).also { result ->
                result.arguments[0] = deref
                for (i in 1 until expression.arguments.size) result.arguments[i] = expression.arguments[i]
            }
        }
    }
}
