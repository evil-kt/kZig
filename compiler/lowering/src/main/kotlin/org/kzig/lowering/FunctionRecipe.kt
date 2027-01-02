@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package org.kzig.lowering

import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.*
import org.kzig.ir.RefKind

/**
 * Built during the existing symbolic dependency scan, once per source template.
 * Only explicit storage types and calls need revisiting with concrete bindings.
 * Unrecognised constructs get singleton bodies. Inline callbacks, the SDK and
 * compiler-generated scopes may themselves discover further declarations.
 */
internal class FunctionRecipe(private val fn: IrSimpleFunction) {
    val calls = mutableListOf<IrCall>()
    val storage = mutableListOf<Pair<IrElement, IrType>>()
    val readPath: List<String>? = reader()
    var transport = !fn.isSuspend && fn.parameters.none { it.defaultValue != null || it.varargElementType != null } &&
        fn.typeParameters.none { p -> p.isReified || p.superTypes.any { it.classifierOrNull?.owner is IrTypeParameter } }
        private set
    var open = fn.expandsAtCallSite() || fn.parameters.any { it.defaultValue != null }
        private set

    fun visit(node: IrElement) {
        when (node) {
            is IrCall -> return // inspectCall also knows whether the target is a user template
            is IrBlockBody, is IrBlock, is IrComposite, is IrReturn, is IrBranch, is IrLoop,
            is IrBreakContinue, is IrConst, is IrGetValue, is IrSetValue -> Unit
            is IrWhen -> store(node, node.type)
            is IrVariable -> {
                // A type used only in a local (notably T?) is absent from the
                // ABI. It still has to be resolved and checked for every T.
                if (node.type.classifierOrNull?.owner is IrTypeParameter &&
                    node.type != fn.returnType && fn.parameters.none { it.type == node.type }) {
                    transport = false
                }
                store(node, node.type)
            }
            is IrConstructorCall -> {
                transport = false
                store(node, node.type)
                if (!node.symbol.owner.isPrimary || node.arguments.any { it == null }) open = true
            }
            is IrTypeOperatorCall -> if (node.operator != IrTypeOperator.IMPLICIT_COERCION_TO_UNIT) {
                transport = false
                store(node, node.typeOperand)
            }
            else -> { transport = false; open = true }
        }
    }

    private fun store(node: IrElement, type: IrType) {
        val cls = type.classOrNull?.owner ?: return
        if (cls.typeParameters.isNotEmpty()) {
            storage += node to type
            transport = false
        }
    }

    fun inspectCall(call: IrCall, userTemplate: Boolean) {
        val target = call.symbol.owner
        if (userTemplate) {
            calls += call
            store(call, call.type)
            // A return adapter from an erased callee may need the concrete
            // result tag even when that formal never occurs in the arguments.
            if (target.typeParameters.any { it.marked("Erased") }) transport = false
            if (target.expandsAtCallSite() || call.arguments.any { it == null }) open = true
            return
        }
        val parent = target.parent as? IrClass
        if (target.typeParameters.isNotEmpty() || target.expandsAtCallSite()) {
            open = true
            transport = false
            return
        }
        val receiver = call.arguments.firstOrNull()?.type
        if (parent?.kind == ClassKind.INTERFACE && receiver?.classifierOrNull?.owner is IrTypeParameter) {
            // The METHOD site pins its receiver. Do not elide conversions on
            // additional arguments or effects hidden behind a generic result.
            if (call.arguments.size != 1 || !call.type.isPrimitiveType()) transport = false
            return
        }
        // Primitive operations on concrete operands have the same lowering
        // under all substitutions. Generic equality, conversions and boxing
        // require stronger evidence than their K2 signature.
        if (call.type.isPrimitiveType() && call.arguments.all { it != null && it.type.isPrimitiveType() } &&
            target.fqNameWhenAvailable?.asString()?.startsWith("kotlin.") == true) return
        transport = false
        if (target.correspondingPropertySymbol == null) open = true
    }

    /** A fully resolved, immutable access path rooted at the sole ReadOnlyRef.
     * Any extra operation (including a cast or custom getter) disqualifies it. */
    private fun reader(): List<String>? {
        val param = fn.parameters.singleOrNull() ?: return null
        if (param.type.classOrNull?.owner?.fqNameWhenAvailable?.asString() != RefKind.READ_ONLY.fq) return null
        val ret = (fn.body as? IrBlockBody)?.statements?.singleOrNull() as? IrReturn ?: return null
        var current = ret.value
        val path = mutableListOf<String>()
        while (current is IrCall) {
            val getter = current.symbol.owner
            val prop = getter.correspondingPropertySymbol?.owner ?: return null
            if (prop.getter != getter) return null
            val base = current.arguments.singleOrNull() ?: return null
            if (base is IrGetValue && base.symbol == param.symbol && prop.name.asString() == "value")
                return path.asReversed().takeIf { it.isNotEmpty() }
            if (prop.backingField == null || getter.origin != IrDeclarationOrigin.DEFAULT_PROPERTY_ACCESSOR) return null
            path += prop.name.asString()
            current = base
        }
        return null
    }
}
