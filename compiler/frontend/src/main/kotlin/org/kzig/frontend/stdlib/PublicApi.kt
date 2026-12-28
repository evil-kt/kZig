@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)
package org.kzig.frontend.stdlib

import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.common.arguments.K2JVMCompilerArguments
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.jetbrains.kotlin.config.Services
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.name.FqName
import org.kzig.core.CompilationError
import org.kzig.core.SourceInput
import java.io.File

/**
 * The normal JVM classpath already declares upstream stdlib APIs. Give K2
 * signatures for additions in a custom SDK without granting the application
 * permission to declare kotlin.* or exposing any internal or machine function.
 * The body below is used only to satisfy the signature compiler. Application
 * IR is always redirected to the checked Core implementation.
 */
private class Header(private val fn: IrSimpleFunction) {
    private fun identifier(name: String): String {
        if (name.any { it.isISOControl() || it == '`' }) invalidSdk("invalid public SDK name")
        return "`$name`"
    }

    private fun type(t: IrType): String {
        val simple = t as? IrSimpleType ?: invalidSdk("unsupported SDK API type")
        val owner = simple.classifier.owner
        val id = when (owner) {
            is IrTypeParameter -> "T${owner.index}"
            is IrClass -> owner.fqNameWhenAvailable?.pathSegments()?.joinToString(".") { identifier(it.asString()) }
                ?: invalidSdk("anonymous type in public SDK API")
            else -> invalidSdk("unsupported SDK type classifier")
        }
        val args = simple.arguments
        val rendered = when {
            args.isEmpty() -> id
            (owner as? IrClass)?.fqNameWhenAvailable?.asString()?.matches(Regex("kotlin\\.Function[0-9]+")) == true -> {
                val types = args.map { type(it.typeOrNull ?: invalidSdk("star-projected function in SDK signature")) }
                val ext = t.hasAnnotation(FqName("kotlin.ExtensionFunctionType"))
                val receiver = if (ext) types.first() + "." else ""
                val parameters = types.drop(if (ext) 1 else 0).dropLast(1).joinToString()
                "($receiver($parameters) -> ${types.last()})"
            }
            else -> id + args.joinToString(", ", "<", ">") {
                val item = it as? IrTypeProjection ?: return@joinToString "*"
                val variance = item.variance.label
                (if (variance.isEmpty()) "" else "$variance ") + type(item.type)
            }
        }
        return rendered + when (simple.nullability) {
            SimpleTypeNullability.MARKED_NULLABLE -> "?"
            SimpleTypeNullability.DEFINITELY_NOT_NULL -> if (owner is IrTypeParameter) " & kotlin.Any" else ""
            else -> ""
        }
    }

    fun source(name: String, packageName: String): SourceInput {
        val property = fn.correspondingPropertySymbol?.owner
        val receiver = fn.parameters.singleOrNull { it.kind == IrParameterKind.ExtensionReceiver }
        val arguments = fn.parameters.filter { it.kind == IrParameterKind.Regular }
        if (arguments.size + (if (receiver == null) 0 else 1) != fn.parameters.size || fn.isSuspend) {
            invalidSdk("unsupported parameters for additional Core declaration ${fn.name}")
        }
        val content = buildString {
            appendLine("@file:Suppress(\"UNUSED_PARAMETER\", \"NOTHING_TO_INLINE\")")
            appendLine("package " + packageName.split('.').joinToString(".") { identifier(it) })
            if (fn.isInline) append("inline ")
            if (fn.isOperator) append("operator ")
            if (fn.isInfix) append("infix ")
            append(if (property == null) "fun " else "val ")
            if (fn.typeParameters.isNotEmpty()) append(fn.typeParameters.joinToString(", ", "<", "> ") {
                (if (it.isReified) "reified " else "") + "T${it.index}"
            })
            if (receiver != null) append(type(receiver.type) + ".")
            append(identifier((property?.name ?: fn.name).asString()))
            if (property == null) append(arguments.joinToString(", ", "(", ")") { parameter ->
                buildString {
                    if (parameter.isCrossinline) append("crossinline ")
                    if (parameter.isNoinline) append("noinline ")
                    if (parameter.varargElementType != null) append("vararg ")
                    append(identifier(parameter.name.asString()) + ": " + type(parameter.varargElementType ?: parameter.type))
                    if (parameter.defaultValue != null) append(" = kotlin.error(\"SDK signature\")")
                }
            })
            append(": " + type(fn.returnType))
            val bounds = fn.typeParameters.flatMap { p ->
                p.superTypes.filterNot { it.isNullableAny() }.map { "T${p.index} : ${type(it)}" }
            }
            if (bounds.isNotEmpty()) append(bounds.joinToString(", ", " where "))
            if (property != null) append(" get()")
            appendLine(" = kotlin.error(\"SDK signature\")")
        }
        return SourceInput("kzig/sdk-api/$name.kt", content, "<builtins>")
    }
}

internal fun IrSimpleFunction.publicHeader(index: Int): SourceInput =
    Header(this).source("KzigCoreApi$index", file.packageFqName.asString().removePrefix(CORE_PREFIX))

internal fun apiClasspath(inputs: List<SourceInput>, directory: File, stdlib: String): String {
    if (inputs.isEmpty()) return stdlib
    val files = inputs.associateBy { input ->
        directory.resolve("headers/${input.name}").apply {
            parentFile.mkdirs()
            writeText(input.text)
        }.absolutePath
    }
    val classes = directory.resolve("public-api")
    val args = K2JVMCompilerArguments().apply {
        noStdlib = true
        noReflect = true
        classpath = stdlib
        allowKotlinPackage = true
        destination = classes.absolutePath
        moduleName = "kzig_declarations"
        freeArgs = files.keys.toList()
    }
    val messages = SdkMessages(files)
    val result = K2JVMCompiler().exec(messages, Services.EMPTY, args)
    messages.firstError?.let { throw CompilationError(it) }
    if (result != ExitCode.OK) invalidSdk("cannot compile Core API signatures")
    return stdlib + File.pathSeparator + classes.absolutePath
}
