@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)
package org.kzig.lowering

import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.util.*
import org.kzig.core.*
import org.kzig.ir.*
import org.kzig.ir.ZigOp.*

/** Resolve only declarations in the compiler-owned type file or an exact
 * native import. Ordinary Kotlin code with the same short name stays ordinary. */
internal fun Body.projectedCall(node: IrCall, qualified: String?): Expression? {
    val fn = node.symbol.owner
    val owner = fn.parent as? IrClass
    val decl = owner?.let { if (it.isCompanion) it.parent as? IrClass else it }?.let(types::nativeDeclaration)
    val builtin = qualified?.startsWith("zig.types.") == true && types.sourceOf(fn)?.module == "<builtins>"
    if (decl == null && !builtin) return null
    val member = fn.name.asString()
    val prop = fn.correspondingPropertySymbol?.owner?.name?.asString()
    val site = source.at(node)
    fun fail(message: String): Nothing = source.fail(node, message)
    fun result() = types.resolve(node.type, source, node)
    fun arg(i: Int) = expression(node.arguments[i] ?: fail("expected a native argument"))
    fun args() = node.arguments.mapIndexed { i, _ -> arg(i) }
    fun typeArg(i: Int) = types.resolve(node.typeArguments[i] ?: fail("expected a concrete native type"), source, node)
    fun op(kind: ZigOp, values: List<Expression>, name: String = "", subject: KType? = null) =
        Projected(kind, values, result(), site, name, subject)

    if (decl != null && owner.isCompanion) {
        if (decl.nativeKind !in setOf(ZigNominal.UNION, ZigNominal.TAGGED_UNION)) fail("unsupported native companion")
        return op(UNION, (1 until node.arguments.size).map(::arg), member)
    }
    if (member == "zigArrayOf") {
        val array = result() as ZigNative
        val elements = (node.arguments.singleOrNull() as? IrVararg)?.elements.orEmpty().map {
            val element = it as? IrExpression ?: fail("ZigArray cannot have spread arguments")
            adapt(expression(element), array.element)
        }
        if (elements.size != array.number) fail("ZigArray requires ${array.number} elements, received ${elements.size}")
        return op(ARRAY, elements)
    }
    if (member == "zigFunction" || member == "zigCFunction" || member == "zigClosure") {
        val ref = node.arguments.singleOrNull()
        val signature = result() as ZigNative
        if (signature.kind == NativeKind.CLOSURE || ref is IrFunctionExpression ||
            ref is IrRichFunctionReference && ref.origin == IrStatementOrigin.LAMBDA) {
            val lambda = ref.lambdaFunction() ?: fail("expected a Zig callback")
            return nativeLambda(lambda, signature, site)
        }
        val symbol = when (ref) {
            is IrRichFunctionReference -> if (ref.boundValues.isEmpty()) ref.reflectionTargetSymbol as? IrSimpleFunctionSymbol else null
            is IrFunctionReference -> ref.symbol as? IrSimpleFunctionSymbol
            else -> null
        } ?: fail("Zig callbacks require an unbound top-level function reference")
        val callback = signatures[symbol.owner] ?: fail("Zig callbacks require a concrete top-level function")
        types.checkDeclaration(symbol.owner, site, symbol.owner.name.asString())
        if (callback.entry || callback.linkage != (if (signature.cFunction) Linkage.EXPORT else Linkage.INTERNAL) ||
            callback.parameters.map { it.type } + callback.result != signature.arguments)
            fail("incompatible Zig callback signature or calling convention")
        calls.add(callback.symbol)
        return op(CALLBACK, emptyList(), callback.symbol)
    }
    when (member) {
        "zigPtr", "zigSlice" -> {
            val value = arg(0)
            val type = result() as ZigNative
            if (member == "zigPtr") {
                val ref = value.type as? RefType ?: fail("expected a Ref")
                if (ref.nullable || ref.value != type.element || (value.restricted() && type.pointer?.readOnly != true))
                    fail("cannot acquire this native pointer from a nullable or read-only reference")
                return op(BORROW, listOf(value))
            }
            if (value.restricted()) fail("cannot create a mutable slice from a read-only view")
            return op(BORROW_SLICE, listOf(value))
        }
        "zigType" -> return op(TYPE, emptyList(), subject = typeArg(0))
        "zigSizeOf", "zigAlignOf" -> return op(if (member == "zigSizeOf") SIZE_OF else ALIGN_OF, emptyList(), subject = typeArg(0))
        "zigInt", "zigUInt", "zigFloat" -> return op(NUMERIC, args())
        "zigOk", "zigErr" -> return op(if (member == "zigOk") SUCCESS else FAILURE, args())
        "invoke" -> if (builtin) {
            val inputs = args()
            if (inputs.first().type.zigClosure()) {
                allocates = true
                mayFail = true
            }
            return op(INVOKE, inputs)
        }
        "retain", "release" -> if (builtin && owner?.name?.asString() == "ZigClosure") {
            mayFail = true
            return op(if (member == "retain") RETAIN else RELEASE, args())
        }
        "errorName" -> return op(ERROR_NAME, args())
        "asConst" -> {
            val borrowed = arg(0)
            if (borrowed is Projected && borrowed.op in setOf(BORROW, BORROW_SLICE))
                return borrowed.copy(type = result())
            return op(CONST, listOf(borrowed))
        }
        "getOrElse" -> {
            val receiver = arg(0)
            val lambda = node.arguments.last().lambdaFunction() ?: fail("ZigResult.getOrElse requires an immediate lambda")
            val param = lambda.parameters.single()
            val slot = Slot(unique("kzc_error", names), (receiver.type as ZigNative).arguments.last(), source = site)
            slots[param.symbol] = slot
            val fallback = try { adapt(inlineBody(lambda, false), result()) } finally { slots.remove(param.symbol) }
            return op(RECOVER, listOf(receiver, fallback), if (slot.read) slot.name else "")
        }
    }

    val values = args()
    val receiver = values.firstOrNull() ?: fail("missing native receiver")
    val native = receiver.type as? ZigNative ?: fail("expected a native receiver for $member")
    if (native.nullable) fail("check the native pointer for null before accessing it")
    fun mutable(value: Expression) {
        when (value) {
            is Read -> {
                if (!value.slot.mutable) fail("native value mutation requires a var")
                value.slot.written = true
            }
            is Projected -> when (value.op) {
                FIELD, GET -> if ((value.args.first().type as? ZigNative)?.pointer == null) mutable(value.args.first())
                    else if ((value.args.first().type as ZigNative).pointer?.readOnly == true) fail("read-only Zig storage")
                VALUE -> if ((value.args.first().type as ZigNative).pointer?.readOnly == true) fail("read-only Zig storage")
                else -> fail("expected addressable native storage")
            }
            else -> fail("expected addressable native storage")
        }
    }
    if (decl != null) {
        if (decl.nativeKind == ZigNominal.STRUCT && prop != null) {
            if (values.size == 2) mutable(receiver)
            return op(if (values.size == 1) FIELD else SET_FIELD, values, prop)
        }
        val field = decl.fields.firstOrNull {
            val suffix = it.name.replaceFirstChar(Char::uppercaseChar)
            prop == "is$suffix" || member == "as$suffix" || member == "unsafe$suffix"
        } ?: fail("unsupported Zig member $member")
        if (member.startsWith("as")) mayFail = true
        return op(when {
            prop != null -> UNION_IS
            member.startsWith("as") -> UNION_READ
            else -> UNION_UNSAFE
        }, values, field.name)
    }
    if (native.kind == NativeKind.TYPE)
        return op(if (prop == "size") SIZE_OF else ALIGN_OF, values, subject = native.element)
    if (prop == "ptr" && native.kind == NativeKind.SLICE) return op(SLICE_PTR, values)
    if (prop == "isNull" && native.kind == NativeKind.POINTER) return op(PRESENT, values)
    if (prop == "value" || member == "get" || member == "set") {
        if ((native.element as? ZigNative)?.kind == NativeKind.OPAQUE) fail("an opaque pointer has no element layout")
        val writing = member == "set" || values.size == 2 && prop == "value"
        if (writing && native.pointer?.readOnly == true) fail("cannot write through a read-only Zig pointer or slice")
        if (writing && native.kind == NativeKind.ARRAY) mutable(receiver)
        if (prop == "value" && native.pointer?.size !in setOf(PointerSize.SINGLE, PointerSize.C))
            fail("dereference requires a single pointer")
        if (prop != "value" && native.pointer?.size == PointerSize.SINGLE)
            fail("indexing requires a slice or a many pointer")
        if (prop == "value") return op(if (writing) WRITE else VALUE, values)
        val index = (values[1] as? IntegerLiteral)?.value
        if (native.kind == NativeKind.POINTER && index != null && index < 0)
            fail("a Zig pointer index must be non-negative")
        if (native.kind == NativeKind.ARRAY && index != null && index !in 0 until native.number)
            fail("ZigArray index $index outside length ${native.number}")
        if (native.kind == NativeKind.SLICE || native.kind == NativeKind.ARRAY && index == null) mayFail = true
        return op(if (writing) SET else GET, values)
    }
    val kind = when (prop ?: member) {
        "size" -> SIZE
        "len" -> LEN
        "isOk", "isSuccess" -> IS_OK
        "isFailure", "isError" -> IS_ERROR
        "errorOrNull" -> ERROR_OR_NULL
        "getOrDefault" -> DEFAULT
        "getOrThrow" -> OR_THROW.also { mayFail = true }
        "toInt", "toLong", "toULong", "toDouble" -> CONVERT
        "plus" -> PLUS
        "minus" -> MINUS
        "times" -> TIMES
        else -> fail("unsupported Zig operation $member")
    }
    if (kind == DEFAULT) return op(kind, listOf(receiver, adapt(values.last(), native.element)))
    return op(kind, values)
}

/** K2 synthesizes a throwing fallback even for a complete enum when. Elide
 * it only for comparisons of the same subject to every named Zig error. */
internal fun exhaustsZigErrors(arms: List<Pair<Expression, Expression>>): Boolean {
    var subject: Slot? = null
    var domain: ZigDeclaration? = null
    val handled = mutableSetOf<String>()
    for ((test, _) in arms) {
        val eq = test as? Equal ?: return false
        val read = (eq.left as? Read ?: eq.right as? Read)?.slot ?: return false
        val tag = eq.left as? Projected ?: eq.right as? Projected ?: return false
        val decl = (tag.type as? ZigNative)?.declaration ?: return false
        if (tag.op != ENUM || decl.nativeKind != ZigNominal.ERROR ||
            subject != null && subject !== read || domain != null && domain != decl) return false
        subject = read
        domain = decl
        handled += tag.member
    }
    return domain?.entries?.toSet() == handled
}
