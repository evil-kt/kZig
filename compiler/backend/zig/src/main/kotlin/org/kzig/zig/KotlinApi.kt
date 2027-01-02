package org.kzig.zig

import org.kzig.ir.*
import org.kzig.zig.ZigNode.*

private fun public(key: String, value: Z) = letZ(name(key), value).copy(public = true)
// An erased class has one physical record. Its typed public handles must
// remain distinct, including the runtime tag checked by retain/open.
private fun viewName(type: KType, args: List<KType>?): String {
    if (type !is RecordType || ANY !in type.arguments) return type.name
    return type.name + requireNotNull(args).joinToString("", "_view") { "_${it.name.length}_${it.name}" }
}
private fun opaqueType(type: KType, view: List<KType>? = null) =
    id("kzt_Managed").call("Handle", ty(type), string(viewName(type, view)))
private fun apiName(type: RecordType, view: List<KType>?) = name("kzt_api_${viewName(type, view)}")
private fun exportedType(type: KType, view: List<KType>? = null): Z = when {
    type is OptionalType -> Prefix("?", exportedType(type.payload, view))
    !type.zigHandle() -> ty(type)
    type is RecordType -> id(apiName(type, view))
    else -> opaqueType(type)
}

internal fun Program.kotlinNamespace(grouped: Boolean): Z {
    fun tree(prefix: String): Z = Container(buildList {
        kotlinModules[prefix.removeSuffix(".")]?.let { module ->
            for ((key, field) in module.constants) add(public(key, id("kzt_program").dot(name(field))))
            for ((key, variants) in module.classes.groupBy { it.name }) {
                if (variants.first().arguments.isEmpty()) add(public(key, exportedType(variants.single().record)))
                else add(selectType(key, variants.map { it.arguments to exportedType(it.record, it.arguments) }, true))
            }
            addAll(kotlinFunctions(module.functions, grouped))
        }
        val nested = kotlinModules.keys.filter { it.startsWith(prefix) }
            .map { it.removePrefix(prefix).substringBefore('.') }.distinct()
        for (part in nested) add(public(part, tree(prefix + part + ".")))
    })
    return public("kotlin", tree(""))
}

/** One nominal receiver per Kotlin class. Only the runtime has access to
 * the payload. Copies of this struct keep the original ticket semantics. */
internal fun Program.managedClass(klass: KotlinClass): Z {
    val self = invoke("@This")
    val handle = id("kzt_self").dot("kzt_handle")
    val members = buildList {
        add(FieldDecl("kzt_handle", opaqueType(klass.record, klass.arguments)))
        for (method in listOf("retain", "persist", "release")) {
            val release = method == "release"
            val call = handle.call(method)
            val value = if (release) call else fields("kzt_handle" to call.tried())
            add(ZFn("", method, listOf("kzt_self" to self), if (release) id("void") else self, block(ret(value)),
                inferredError = true, public = true))
        }
        addAll(kotlinFunctions(klass.members, grouped = true))
    }
    return letZ(apiName(klass.record, klass.arguments), Container(members))
}

private fun typeParams(count: Int) = List(count) { "kzt_T$it" to id("type") }

/** Never reinterpret a Zig argument as a similarly sized Kotlin value.
 * Dispatch on the exact comptime tuple and reject missing instances. */
private fun selectType(key: String, choices: List<Pair<List<KType>, Z>>, visible: Boolean, display: String = key): Z {
    val params = typeParams(choices.first().first.size)
    val body = buildList {
        for ((types, value) in choices) {
            val test = types.mapIndexed { i, type -> id(params[i].first).eq(exportedType(type)) }.joined("and", true)
            add(ZIf(test, ret(value)))
        }
        add(invoke("@compileError", string("no exported Kotlin specialization for $display")))
    }
    return ZFn("", name(key), params, id("type"), ZBlock(body), comptime = params.indices.toSet(), public = visible)
}

internal fun Program.kotlinFunctions(entries: List<KotlinEntry>, grouped: Boolean): List<Z> = buildList {
    fun binding(key: String, entry: KotlinEntry): Z {
        val target = bySymbol.getValue(entry.symbol)
        val ref = if (grouped) id("kzt_program").dot(name(entry.symbol)) else id(name(entry.symbol))
        val optional = target.result is OptionalType || target.parameters.any { it.type is OptionalType }
        return if (optional || target.hasZigHandles() || entry.symbol in throwing)
            exportAdapter(key, target, ref, entry) else public(key, ref)
    }
    val groups = entries.groupByTo(linkedMapOf()) { it.name }
    // Zig functions have a fixed parameter count. A mixed-arity family
    // accepts an argument tuple, plus direct WithN aliases for each shape.
    for ((key, variants) in groups.toMap()) {
        if (!variants.hasOverloads()) continue
        val arities = variants.groupBy {
            val fn = bySymbol.getValue(it.symbol)
            fn.parameters.size - if (fn.member) 1 else 0
        }
        if (arities.size > 1) for ((size, group) in arities) {
            val alias = if (key == "init" && size == 0) "initDefault" else "${key}With$size"
            val existing = groups[alias]
            if (existing == null || existing.all { it.defaults > 0 })
                groups[alias] = group.mapTo(mutableListOf()) { it.copy(name = alias) }
        }
    }
    for ((key, variants) in groups) {
        val first = variants.first()
        if (variants.hasOverloads()) {
            val choices = variants.map { variant ->
                Container(listOf(
                    public("types", tuple(variant.arguments.map(::exportedType))),
                    public("defaults", num(variant.defaults)),
                    binding("invoke", variant),
                ))
            }
            val targets = variants.map { bySymbol.getValue(it.symbol) }
            val method = targets.first().member
            val dispatch = "kzt_overload_${first.symbol}_$key"
            val genericArity = variants.map { it.arguments.size }.distinct().singleOrNull()
            val arity = targets.map { it.parameters.size - if (method) 1 else 0 }.distinct().singleOrNull()
                .takeIf { genericArity != null }
            add(letZ(name(dispatch), invoke("kzt_Overload", string(targets.first().sourceName),
                tuple(choices), bool(method), bool(arity == null))))
            val params = mutableListOf<Pair<String, Z>>()
            val receiver = if (method) {
                val self = targets.first().parameters.first().type
                val kind = exportedType(self, first.views[0])
                val pointer = !self.zigHandle() && targets.any { it.parameters.first().written }
                params += "kzt_self" to if (pointer) ZPtr(kind) else kind
                id("kzt_self")
            } else UnitLiteral
            val start = params.size
            val explicit = typeParams(genericArity ?: 0)
            params += explicit
            val types = tuple(explicit.map { id(it.first) })
            val values = if (arity == null) {
                params += "kzt_args" to id("anytype")
                tuple(listOf(id("kzt_args")))
            } else tuple(List(arity) { i ->
                params += "kzt_arg_$i" to id("anytype")
                id("kzt_arg_$i")
            })
            val picker = id(name(dispatch))
            val result = picker.call("Result", invoke("@TypeOf", values), types)
            val call = picker.call("call", types, receiver, values)
            add(ZFn("", name(key), params, result, block(ret(call)),
                comptime = explicit.indices.mapTo(mutableSetOf()) { it + start }, public = true))
            continue
        }
        if (first.arguments.isEmpty()) {
            add(binding(key, variants.single()))
            continue
        }
        val picker = "kzt_select_${first.symbol}"
        val fn = bySymbol.getValue(first.symbol)
        add(selectType(picker, variants.map { it.arguments to Container(listOf(binding("invoke", it))) }, false, fn.sourceName))
        val types = typeParams(first.arguments.size)
        val method = Invoke(name(picker), types.map { id(it.first) }).dot("invoke")
        val info = invoke("@typeInfo", invoke("@TypeOf", method)).dot(name("fn"))
        val args = fn.parameters.indices.map { id("kzt_arg_$it") }
        val params = mutableListOf<Pair<String, Z>>()
        if (fn.member) {
            val self = fn.parameters.first()
            val type = exportedType(self.type, first.views[0])
            params += "kzt_arg_0" to if (self.written && !self.type.zigHandle()) ZPtr(type) else type
        }
        val start = params.size
        params += types
        for (i in start until args.size) params += "kzt_arg_$i" to info.dot("param_types").at(num(i)).present()
        add(ZFn("", name(key), params, info.dot("return_type").present(), block(ret(Invoke(method, args))),
            comptime = types.indices.mapTo(mutableSetOf()) { it + start }, public = true))
    }
}

private fun Program.exportAdapter(key: String, fn: PhysicalFunction, target: Z, entry: KotlinEntry): Z {
    val nullable = entry.nullability
    val scope = id("kzt_access")
    val params = fn.parameters.mapIndexed { i, p ->
        val type = exportedType(p.type, entry.views[i])
        "kzt_arg_$i" to when {
            i in nullable.parameters -> Prefix("?", type)
            p.receiver && p.written && !p.type.zigHandle() -> ZPtr(type)
            else -> type
        }
    }
    val result = exportedType(fn.result, entry.views[-1])
    val items = buildList<Z> {
        if (fn.hasZigHandles() || fn.symbol in allocatorArguments) {
            add(varZ("kzt_access", record(id("kzt_Managed").dot("Scope"), emptyList())))
            add(scope.call("enter", bool(profile.gcStress)))
            add(defer(scope.call("leave")))
        }
        val args = buildList {
            if (fn.symbol in allocatorArguments) add(scope.call("allocator"))
            for ((i, param) in fn.parameters.withIndex()) {
                val arg = id(params[i].first)
                val optional = param.type as? OptionalType
                fun open(value: Z): Z {
                    val payload = optional?.payload ?: param.type
                    if (!payload.zigHandle()) return value
                    val handle = if (payload is RecordType) value.dot("kzt_handle") else value
                    val operation = if (param.receiver && param.written) "borrow" else "open"
                    return scope.call(operation, handle).tried()
                }
                add(when {
                    optional != null -> ZIf(arg, ty(optional).call("some", open(id("kzt_live"))),
                        ty(optional).dot("none"), capture = "kzt_live")
                    i in nullable.parameters -> ZIf(arg, open(id("kzt_live")), id("kzt_Ref").dot("none"), capture = "kzt_live")
                    else -> open(arg)
                })
            }
        }
        fun success(value: Z): Z {
            val optional = fn.result as? OptionalType
            val payload = optional?.payload ?: fn.result
            fun keep(raw: Z): Z {
                if (!payload.zigHandle()) return raw
                val handle = scope.call("keep", opaqueType(payload, entry.views[-1]), raw).tried()
                return if (payload is RecordType) record(exportedType(payload, entry.views[-1]), listOf("kzt_handle" to handle)) else handle
            }
            if (optional == null && !nullable.result) return ret(keep(value))
            val item = id("kzt_item")
            val missing = if (optional != null) item.dot("has").not() else item.dot("bits").eq(num(0))
            return block(letZ("kzt_item", value), ZIf(missing, ret(id("null"))),
                ret(keep(if (optional != null) item.dot("payload") else item)))
        }
        val call = Invoke(target, args)
        if (fn.symbol in throwing) {
            add(id("kzt_error_code").assign(num(0)))
            val failure = ZBlock(buildList {
                add(id("kzt_error_code").assign(id("kzt_ex").dot("code")))
                if (traces) add(id("kzt_last_trace").assign(id("kzt_ex").dot("trace")))
                add(ret(err("KotlinException")))
            })
            add(Switch(call, listOf(Case("value", "kzt_ok", success(id("kzt_ok"))),
                Case("failure", "kzt_ex", failure)), true))
        } else add(success(call))
    }
    return ZFn("", name(key), params, if (nullable.result) Prefix("?", result) else result, ZBlock(items),
        inferredError = fn.hasZigHandles() || fn.symbol in throwing, public = true)
}
