package org.kzig.zig

import org.kzig.core.*
import org.kzig.ir.*

/** Both C directions share the exact signatures selected during IR lowering. */
class CHeader {
    fun emit(program: Program, outputName: String): GeneratedFile {
        val header = outputName.substringBeforeLast('.') + ".h"
        val guard = "KZIG_" + header.uppercase().replace(Regex("[^A-Z0-9_]"), "_") + "_INCLUDED"
        val lines = mutableListOf(
            "#ifndef $guard", "#define $guard", "", "#include <stdint.h>", "#include <stdbool.h>", "",
            "#ifdef __cplusplus", "extern \"C\" {", "#endif", "",
        )
        val mappings = mutableListOf<SourceMapping>()
        for (record in program.records.filter { it.cLayout }) {
            requireIdentifier(record.name, record.source)
            lines += "typedef struct ${record.name} {"
            for (field in record.fields) {
                requireIdentifier(field.name, field.source)
                var element = field.type
                var suffix = ""
                while (element is ZigNative && element.kind == NativeKind.ARRAY) {
                    suffix += "[${element.number}]"
                    element = element.element
                }
                lines += "    ${cType(element)} ${field.name}$suffix;"
            }
            lines += "} ${record.name};"
            lines += ""
        }
        if (program.throwing.isNotEmpty()) {
            lines += "/* Zero on success. Read immediately after a fallible entry on this thread. */"
            lines += "uint32_t kzig_last_error(void);"
        }
        if (program.traces) {
            lines += "/* Most recent failure, innermost first. Returned strings are borrowed static UTF-8. */"
            lines += "uint32_t kzig_last_trace_size(void);"
            lines += "bool kzig_last_trace_truncated(void);"
            lines += "const char *kzig_trace_function(uint32_t i);"
            lines += "const char *kzig_trace_file(uint32_t i);"
            lines += "uint32_t kzig_trace_line(uint32_t i);"
            lines += "uint32_t kzig_trace_column(uint32_t i);"
        }
        for (function in program.functions) {
            if (!function.linkage.cAbi || function.entry) continue
            val where = function.location
            if (function.symbol in cKeywords) throw CompilationError(
                Diagnostic(Stage.CODEGEN, "'${function.symbol}' is reserved in C", where),
            )
            val taken = program.records.mapTo(mutableSetOf()) { it.name }
            taken += cKeywords
            val args = function.parameters.mapIndexed { index, slot ->
                val local = slot.name
                var identifier = if (!portable.matches(local) || local in taken) "arg$index" else local
                while (!taken.add(identifier)) identifier += "_"
                val qualifier = if (slot.readOnly && (slot.cBuffer || slot.type is RefType)) "const " else ""
                if (slot.cBuffer) {
                    var count = "${identifier}_count"
                    while (!taken.add(count)) count += "_"
                    val element = cType((slot.type as SequenceType).element)
                    "$qualifier$element * $identifier, int32_t $count"
                } else "$qualifier${cType(slot.type)} $identifier"
            }.joinToString().ifEmpty { "void" }
            val direction = if (function.linkage == Linkage.EXTERNAL) "import" else "export"
            val path = where.path.replace("*/", "* /").replace('\n', ' ').replace('\r', ' ')
            lines += "/* $direction $path:${where.start.line} */"
            function.parameters.forEachIndexed { index, param ->
                if (param.cBuffer) lines += "/* Array argument ${index + 1}: borrowed for this call only. NULL when empty. Count is in elements. */"
                val ref = param.type as? RefType ?: return@forEachIndexed
                val mode = if (ref.nullable) "nullable" else "non-null"
                lines += "/* Parameter ${index + 1} is a $mode borrowed pointer, owned by the caller. */"
            }
            mappings += SourceMapping(lines.size + 1, where)
            lines += "${cType(function.result)} ${function.symbol}($args);"
        }
        lines += listOf("", "#ifdef __cplusplus", "}", "#endif", "", "#endif /* $guard */")
        return GeneratedFile(header, lines.joinToString("\n", postfix = "\n"), mappings)
    }

    private fun requireIdentifier(name: String, where: SourceSpan) {
        if (name in cKeywords || !portable.matches(name)) {
            throw CompilationError(Diagnostic(Stage.CODEGEN, "invalid C identifier '$name'", where))
        }
    }

    private fun cType(type: KType): String = when (type) {
        is ZigNative -> if (type.kind == NativeKind.OPAQUE) "void" else {
            val p = requireNotNull(type.pointer)
            val qualifier = (if (p.readOnly) "const " else "") + (if (p.volatile) "volatile " else "")
            cType(type.element) + " " + qualifier + "*"
        }
        is RefType -> "${cType(type.value)} *"
        TextType, is SequenceType, is DynamicType, is ExceptionType, is OptionalType -> error("managed container cannot be exported")
        is RecordType -> type.name
        Scalar.UBYTE -> "uint8_t"
        Scalar.USHORT -> "uint16_t"
        Scalar.UINT -> "uint32_t"
        Scalar.ULONG -> "uint64_t"
        Scalar.BYTE -> "int8_t"
        Scalar.SHORT -> "int16_t"
        Scalar.CHAR -> "uint16_t"
        Scalar.LONG -> "int64_t"
        Scalar.FLOAT -> "float"
        Scalar.DOUBLE -> "double"
        Scalar.INT -> "int32_t"
        Scalar.UNIT -> "void"
        Scalar.BOOL -> "bool"
        Scalar.NEVER -> error("noreturn cannot be exported")
    }

    private val portable = Regex("[A-Za-z_][A-Za-z0-9_]*")
    private val cKeywords = """
        auto break case char const continue default do double else enum extern float for
        goto if inline int long register restrict return short signed sizeof static struct
        switch typedef union unsigned void volatile while _Alignas _Alignof _Atomic _Bool
        _Complex _Generic _Imaginary _Noreturn _Static_assert _Thread_local
        bool true false alignas alignof nullptr static_assert thread_local constexpr typeof typeof_unqual
        int8_t int16_t int32_t int64_t uint8_t uint16_t uint32_t uint64_t uintptr_t intptr_t
        class typename concept operator template new delete public private protected friend virtual this namespace
        throw try catch noexcept static_cast dynamic_cast reinterpret_cast const_cast using requires explicit
        and and_eq bitand bitor compl not not_eq or or_eq xor xor_eq typeid decltype consteval constinit
    """.trim().split(Regex("\\s+")).toSet()
}
