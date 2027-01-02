package org.kzig.analysis

import org.kzig.ir.*

/** Different arities share a tuple entry in Zig. The front end can
 * supply the tuple at statically identified Kotlin calls in mixed builds. */
fun Program.kotlinTupleCalls(): Map<String, Int> = buildMap {
    val factories = mutableMapOf<String, String>()
    fun group(prefix: String, entries: List<KotlinEntry>) {
        for ((name, variants) in entries.groupBy { it.name }) {
            val result = variants.map { bySymbol.getValue(it.symbol).result }.distinct().singleOrNull()
            if (result is RecordType) factories["$prefix.$name"] = result.qualifiedName.substringBefore('<')
            if (!variants.hasOverloads()) continue
            val arities = variants.map { bySymbol.getValue(it.symbol).parameters.size }.distinct()
            val generic = variants.map { it.arguments.size }.distinct().singleOrNull()
            if (arities.size > 1 || generic == null) put("$prefix.$name", generic ?: 0)
        }
    }
    for ((pkg, module) in kotlinModules) {
        group(pkg, module.functions)
        for (klass in module.classes) group("$pkg.${klass.name}", klass.members)
    }
    // A receiver returned by a factory can be identified without guessing
    // about user code when every overload has the same result type.
    val byOwner = entries.map { it.key to it.value }.groupBy { it.first.substringBeforeLast('.') }
    for ((factory, owner) in factories) for ((key, count) in byOwner[owner].orEmpty()) {
        put("$factory.${key.substringAfterLast('.')}", count)
    }
}

/** A type-only argument or a named backing value can require a Zig module
 * even when no ordinary function from that file is called. */
fun Program.zigImports(): List<String> {
    val files = linkedSetOf<String>()
    fun include(type: KType) {
        when (type) {
            is ZigNative -> {
                type.declaration?.let { files += it.file }
                type.arguments.forEach(::include)
            }
            is SequenceType -> include(type.element)
            is RecordType -> {
                type.zigDeclaration?.let { files += it.file }
                type.arguments.forEach(::include)
            }
            else -> Unit
        }
    }
    val tags = object : Walker() {
        override fun expression(e: Expression) {
            if (e is Literal) (e.value as? ZigEnumTag)?.let { include(it.owner) }
            if (e.type is ZigNative) include(e.type)
            if (e is Projected) e.subject?.let(::include)
            super.expression(e)
        }
    }
    for (fn in functions) {
        tags.statements(fn.body)
        fn.parameters.filter { it.type is ZigNative }.forEach { include(it.type) }
        if (fn.result is ZigNative) include(fn.result)
        val imported = fn.zigImport ?: continue
        if (!imported.bundled) files += imported.file
        fn.genericArguments.forEach(::include)
    }
    return files.toList()
}

/** Plain pointers require an exact ABI. A managed Kotlin export instead
 * goes through an explicit rooting and exception adapter. */
internal fun Program.validateNativeEntries() {
    fun fail(reason: String, at: org.kzig.core.SourceSpan): Nothing = throw org.kzig.core.CompilationError(
        org.kzig.core.Diagnostic(org.kzig.core.Stage.IR, reason, at))
    val records = kotlinClasses.keys
    fun allowed(type: KType): Boolean = when (type) {
        is Scalar -> type != Scalar.NEVER
        is ZigNative -> type.kind !in setOf(NativeKind.OPAQUE, NativeKind.LENGTH, NativeKind.TYPE)
        is RecordType -> type in records && !type.tracked() && !type.layout.flattened
        else -> false
    }
    for ((record, klass) in kotlinClasses) {
        if (record.zigHandle() && klass.members.any { it.name in setOf("retain", "release", "persist", "kzt_handle") })
            fail("managed type ${record.qualifiedName} clashes with a Zig handle operation", record.source)
        if (!record.zigHandle() && (!allowed(record) || record.fields.any { !allowed(it.type) }))
            fail("Kotlin value ${record.qualifiedName} cannot expose managed or flattened fields to Zig", record.source)
    }
    fun checkEntry(symbol: String) {
        val fn = bySymbol.getValue(symbol)
        val scoped = (fn.persistentCallback || fn.captures.isNotEmpty()) && fn.result is Scalar
        val needsAdapter = symbol in throwing || symbol in allocatorArguments
        if ((needsAdapter && !scoped) || fn.parameters.any { !allowed(it.type) } ||
            !allowed(fn.result) || fn.tasks.isNotEmpty())
            fail("Zig entry '${fn.sourceName}' needs a native signature without hidden allocation or Kotlin exceptions", fn.location)
    }
    fun exportable(t: KType): Boolean = when (t) {
        is RecordType -> t in records && (t.zigHandle() || allowed(t))
        is SequenceType -> exportable(t.element)
        is OptionalType -> exportable(t.payload)
        TextType -> true
        else -> allowed(t)
    }
    // One erased layout may have several distinct nominal Zig views.
    // Validate the selected views before an unavailable type reaches Zig.
    val views = kotlinModules.values.flatMap { it.classes }.mapTo(mutableSetOf()) { it.record to it.arguments }
    for (module in kotlinModules.values) for (entry in module.entries) {
        val fn = bySymbol.getValue(entry.symbol)
        for ((index, args) in entry.views) {
            val t = if (index == -1) fn.result else fn.parameters[index].type
            val record = ((t as? OptionalType)?.payload ?: t) as RecordType
            if (record to args !in views) fail("missing Zig specialization for erased class " +
                "${record.qualifiedName.substringBefore('<')}<${args.joinToString { it.name }}>", fn.location)
        }
    }
    for (symbol in kotlinEntries) {
        val fn = bySymbol.getValue(symbol)
        if (fn.tasks.isNotEmpty() || fn.parameters.any { !exportable(it.type) } || !exportable(fn.result))
            fail("unsupported Zig export '${fn.sourceName}'", fn.location)
    }
    val callbacks = object : Walker() {
        override fun expression(e: Expression) {
            if (e is Projected && e.op in setOf(ZigOp.CALLBACK, ZigOp.CLOSURE)) checkEntry(e.member)
            super.expression(e)
        }
    }
    for (fn in functions) {
        callbacks.statements(fn.body)
        val output = fn.result
        if (fn.linkage == Linkage.EXPORT && output is ZigNative && !output.nullable && fn.symbol in throwing)
            fail("a throwing C export must use a nullable pointer result", fn.location)
    }
}
