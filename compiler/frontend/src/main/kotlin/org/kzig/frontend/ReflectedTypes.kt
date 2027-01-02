package org.kzig.frontend

import org.kzig.core.*

/** Project concrete types, never expressions. A path into the original
 * declaration lets the backend use the exact same nominal Zig type even
 * when the factory's output has no public name. */
internal class ReflectedTypes(
    private val scanner: ZigScanner, private val file: String, rows: List<List<String>>,
) {
    private val pkg = scanner.packageName.replaceFirst("zig.", "zig.native.")
    private val roots = rows.takeWhile { it[0] == "alias" || it[0] == "function" }
    private val types = rows.drop(roots.size).dropLast(1).mapIndexed { i, row ->
        require(row[0] == "type" && row[1] == i.toString()) { "invalid Zig type index" }
        row.drop(2)
    }
    private val named = linkedMapOf<Int, String>()
    private val declarations = mutableListOf<ZigDeclaration>()
    private val aliases = linkedMapOf<String, String>()
    private val cache = mutableMapOf<Int, String>()
    private val occupied = scanner.surface.keys.toMutableSet()

    init {
        require(rows.lastOrNull() == listOf("end", types.size.toString())) { "incomplete Zig type graph" }
        for ((kind, name, id) in roots) {
            require(name in scanner.surface)
            if (kind == "alias" && name !in scanner.specializations) named.putIfAbsent(id.toInt(), name)
        }
    }

    private fun ZigTypePath.child(kind: String, field: String, index: Int? = null, optional: Boolean = false) =
        copy(steps = steps + ZigTypeStep(kind, field, index, optional))

    private fun scalar(key: String): String? {
        val basic = scalars[key] ?: when (key) {
            "void" -> "Unit"
            "usize" -> "ULong"
            "isize" -> "Long"
            else -> null
        }
        if (basic != null) return "kotlin.$basic"
        if (!Regex("[iuf][0-9]+").matches(key)) return null
        val bits = key.drop(1).toIntOrNull() ?: return null
        if (bits !in 1..65535) return null
        val family = when (key.first()) { 'i' -> "Int"; 'u' -> "UInt"; else -> "Float" }
        return "zig.types.Zig$family<zig.types.N$bits>"
    }

    private fun pointer(node: List<String>, path: ZigTypePath): String? {
        val child = node[2].toInt()
        val element = types[child]
        val pointer = path.child("pointer", "child")
        val constant = node[3] == "1"
        if (element[0] == "fn") {
            if (!constant || node[1] != "one" || element[1] == "other" || node[4] != "0" ||
                node[5] != "0" || node[6] != "-" || node[7] !in listOf("generic", "-")) return null
            val family = if (element[1] == "c") "ZigCFunction" else "ZigFunction"
            val signature = parameters(element, pointer) + result(element, pointer)
            return "zig.types.$family<kotlin.Function${signature.size - 1}<${signature.joinToString(",")}>>"
        }
        val slice = node[1] == "slice"
        val base = when (node[1]) {
            "slice" -> ""
            "one" -> "Single"
            "many" -> "Many"
            "c" -> "C"
            else -> return null
        }
        var spec = "zig.types.Zig" + base + when {
            !constant -> "Mutable"
            slice -> "ReadOnly"
            else -> "Const"
        }
        if (node[4] == "1") spec = "zig.types.ZigVolatile<$spec>"
        if (node[5] == "1") spec = "zig.types.ZigAllowZero<$spec>"
        if (node[6] != "-") spec = "zig.types.ZigAligned<zig.types.N${node[6]},$spec>"
        if (node[7] !in listOf("generic", "-")) spec = "zig.types.ZigAddressSpace<zig.types.ZigSpace_${node[7]},$spec>"
        if (node[8] != "-") {
            val n = node[8].toIntOrNull() ?: return null
            spec = "zig.types.ZigSentinel<zig.types.N$n,$spec>"
        }
        val outer = if (slice) "ZigSlice" else "ZigPtr"
        return "zig.types.$outer<${resolve(child, pointer)},$spec>"
    }

    private fun result(node: List<String>, path: ZigTypePath) =
        resolve(node[2].toInt(), path.child("fn", "return_type", optional = true))

    private fun parameters(node: List<String>, path: ZigTypePath) = node.drop(3).mapIndexed { i, p ->
        resolve(p.toInt(), path.child("fn", "param_types", i, true))
    }

    private fun resolve(id: Int, path: ZigTypePath): String {
        cache[id]?.let { return it }
        require(path.steps.size <= 128) { "Zig type nesting exceeds 128" }
        val node = types[id]
        val kind = node[0]
        val type = when (kind) {
            "scalar" -> scalar(node[1])
            "closure" -> {
                val signature = parameters(node, path) + result(node, path)
                "zig.types.ZigClosure<kotlin.Function${signature.size - 1}<${signature.joinToString(",")}>>"
            }
            "anyopaque" -> "zig.types.ZigOpaque"
            "anyerror" -> "zig.types.ZigError"
            "array" -> node[1].toIntOrNull()?.let { n ->
                val child = resolve(node[2].toInt(), path.child("array", "child"))
                "zig.types.ZigArray<$child,zig.types.N$n>"
            }
            "pointer" -> pointer(node, path)
            "optional" -> {
                val child = node[1].toInt()
                if (types[child][0] == "pointer") resolve(child, path.child("optional", "child")) + "?" else null
            }
            "result" -> {
                val payload = resolve(node[1].toInt(), path.child("error_union", "payload"))
                val errors = resolve(node[2].toInt(), path.child("error_union", "error_set"))
                "zig.types.ZigResult<$payload,$errors>"
            }
            else -> null
        }
        if (type != null) return type.also { cache[id] = it }
        val key = named[id] ?: run {
            var name = "ZigDerived$id"
            while (!occupied.add(name)) name += "_"
            name
        }
        val spelling = "$pkg.$key"
        // Install the identity before descending through recursive pointers.
        cache[id] = spelling
        val fields = mutableListOf<ZigField>()
        val entries = mutableListOf<String>()
        val nominal = when (kind) {
            "struct" -> ZigNominal.STRUCT
            "union" -> ZigNominal.UNION
            "tagged" -> ZigNominal.TAGGED_UNION
            "enum" -> ZigNominal.ENUM
            "error" -> ZigNominal.ERROR
            else -> ZigNominal.VALUE
        }
        if (nominal == ZigNominal.ENUM || nominal == ZigNominal.ERROR) {
            entries += node.drop(1)
        } else if (nominal != ZigNominal.VALUE) {
            val owner = if (kind == "struct") "struct" else "union"
            for ((i, part) in node.drop(1).withIndex()) {
                val field = part.split(':')
                val index = field.getOrNull(2)?.toInt() ?: i
                val t = resolve(field[1].toInt(), path.child(owner, "field_types", index))
                fields += ZigField(field.first(), if (t == "kotlin.Unit") "Unit" else t)
            }
        }
        val location = scanner.surface.getValue(named[id] ?: path.member)
        declarations += ZigDeclaration(file, key, location, fields, entries, nativeKind = nominal,
            typePath = path.takeUnless { id in named })
        return spelling
    }

    fun header(): ZigHeader {
        val generics = linkedSetOf<String>()
        val functions = mutableListOf<ZigFunction>()
        for ((kind, name, index) in roots) {
            val id = index.toInt()
            val path = ZigTypePath(name, kind == "function")
            val special = scanner.specializations[name]
            if (!path.function && special == null) {
                val type = resolve(id, path)
                if (type != "$pkg.$name") aliases[name] = type
                continue
            }
            val fn = types[id]
            if (fn[0] == "generic") {
                if (scanner.specializations.values.none { it.member == name }) generics += name
                continue
            }
            require(fn[0] == "fn") { "unsupported calling convention on '$name'" }
            val params = parameters(fn, path)
            val result = result(fn, path)
            fun native(t: String) = ZigType(ZigShape.VALUE, t, t)
            val member = special?.member ?: name
            val target = ZigImport(file, member, scanner.surface.getValue(name), params.map(::native),
                native(result), false, typeArguments = special?.hidden.orEmpty(), typeCount = special?.bounds?.size ?: 0,
                projected = true, lengths = special?.lengths.orEmpty(), specialization = special)
            val names = special?.parameters ?: scanner.parameterNames(name)
            functions += ZigFunction(member, params.mapIndexed { i, t -> (names.getOrNull(i) ?: "_arg$i") to t }, result, target)
        }
        if (generics.isNotEmpty()) {
            val header = scanner.nativeHeader(file, generics)
            functions += header.functions
            declarations += header.declarations.values
        }
        declarations += scanner.factoryTypes(file)
        return ZigHeader(pkg, functions, declarations, projected = true, aliases = aliases)
    }
}
