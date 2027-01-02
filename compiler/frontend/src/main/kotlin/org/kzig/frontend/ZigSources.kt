package org.kzig.frontend

import org.kzig.core.*
import org.jetbrains.kotlin.lexer.KotlinLexer
import org.jetbrains.kotlin.lexer.KtTokens
import java.security.MessageDigest

/** Simple signatures stay in process. A computed native surface requires
 * Zig's semantic analysis before K2 can resolve its concrete types. */
class ZigSources @JvmOverloads constructor(
    inputs: List<SourceInput>,
    target: CompilationTarget = CompilationTarget.resolve(),
    settings: ZigComptimeOptions = ZigComptimeOptions(),
) {
    private val kotlin = inputs.filter { it.name.endsWith(".kt") }
    private val definitions = linkedMapOf<SourceInput, ZigHeader>()
    val headers: Map<SourceInput, ZigHeader> get() = definitions
    private val typeFiles = mutableListOf<SourceInput>()
    val sources: List<SourceInput> get() = kotlin + definitions.keys + typeFiles
    val kotlinPackages = linkedSetOf<String>()
    val kotlinCalls: Map<String, List<List<String>>>
    private val modules = linkedMapOf<String, GeneratedFile>()
    private val dependencies = mutableMapOf<String, List<String>>()
    private val kotlinSites = mutableMapOf<String, Pair<ZigScanner, List<Pair<Int, Int>>>>()

    /** A native build may run in a scratch directory, and the source output
     * may be moved. Preserve the import graph in either case. */
    private fun closure(roots: List<String>): Set<String> {
        val queue = ArrayDeque(roots)
        val used = sortedSetOf<String>()
        while (queue.isNotEmpty()) {
            val file = queue.removeFirst()
            if (used.add(file)) queue.addAll(dependencies.getValue(file))
        }
        return used
    }

    fun companions(roots: List<String>, tuples: Map<String, Int> = emptyMap()): List<GeneratedFile> =
        closure(roots).map { name ->
            val module = modules.getValue(name)
            val sites = kotlinSites[name]
            if (tuples.isEmpty() || sites == null) module
            else module.copy(content = sites.first.groupOverloads(module.content, sites.second, tuples))
        }

    init {
        fun register(header: ZigHeader, module: String) {
            val source = header.source(module)
            if (kotlin.any { it.path == source.path && it.module == module } ||
                definitions.values.any { it.pkg == header.pkg }) {
                throw CompilationError(Diagnostic(Stage.INPUT, "duplicate Zig module or header '${header.pkg}'"))
            }
            definitions[source] = header
        }

        if (kotlin.any { zigName.containsMatchIn(it.text) }) {
            for (header in zigIntrinsics) register(header, "<builtins>")
        }
        val files = inputs.filter { it.name.endsWith(".zig") }.sortedBy { it.path }
        val index = files.associateWith { source ->
            val parts = source.path.removeSuffix(".zig").replace('\\', '/').split('/')
            if (parts.any { !identifier.matches(it) || it == "_" }) {
                invalid(source, 0, "expected Zig source path components to be identifiers")
            }
            val pkg = "zig." + parts.joinToString(".")
            if (pkg == "zig.builtin" || pkg == "zig.std" || pkg.startsWith("zig.std.")) {
                invalid(source, 0, "reserved Zig module '$pkg'")
            }
            ZigScanner(source, pkg)
        }
        val namesUsed = if (kotlin.none { zigName.containsMatchIn(it.text) }) "" else kotlin.joinToString("\n") { input ->
            val lexer = KotlinLexer()
            lexer.start(input.text)
            buildString {
                while (lexer.tokenType != null) {
                    when (val token = lexer.tokenType) {
                        KtTokens.IDENTIFIER -> append(lexer.tokenText.trim('`'))
                        KtTokens.DOT, KtTokens.LT, KtTokens.GT, KtTokens.COMMA, KtTokens.LPAR -> append(lexer.tokenText)
                        KtTokens.WHITE_SPACE -> if ('.' != lastOrNull()) append(' ')
                        else -> if (!KtTokens.COMMENTS.contains(token)) append(' ')
                    }
                    lexer.advance()
                }
            }
        }
        val applications = Regex("""\b([A-Za-z_][A-Za-z_0-9]*)\s*<\s*([A-Za-z_0-9,\s]+)>\s*\(""")
            .findAll(namesUsed).groupBy({ it.groupValues[1] }, { it.groupValues[2].split(',').map(String::trim) })
        val extra = index.mapValues { (_, scanner) ->
            if (scanner.packageName.replaceFirst("zig.", "zig.native.") + "." in namesUsed)
                scanner.specialize(applications) else ""
        }
        // Name all members of a module together so even cyclic imports can be
        // rewritten without modifying an already published compilation.
        val names = mutableMapOf<Pair<String, String>, String>()
        for ((module, group) in files.groupBy { it.module }) {
            val digest = MessageDigest.getInstance("SHA-256")
            for (source in group) {
                val bytes = (source.text + extra.getValue(source)).toByteArray()
                digest.update("${source.path}\u0000${bytes.size}:".toByteArray())
                digest.update(bytes)
            }
            // Kotlin declarations can change the argument grouping in a Zig
            // companion even if its own original tokens did not change.
            if (group.any { index.getValue(it).kotlinImports.isNotEmpty() }) {
                for (input in kotlin.filter { it.module == "main" }.sortedBy { it.path }) {
                    val bytes = input.text.toByteArray()
                    digest.update("kotlin:${input.path}\u0000${bytes.size}:".toByteArray())
                    digest.update(bytes)
                }
            }
            val key = digest.digest().toHexString()
            for (source in group) {
                val id = digest.digest("$module\u0000${source.path}\u0000$key".toByteArray()).toHexString()
                names[module to source.path] = "kzig_import_$id.zig"
            }
        }
        val scanners = index.mapKeys { (source, _) -> names.getValue(source.module to source.path) }
        for ((file, scanner) in scanners) {
            val source = scanner.source
            val parts = source.path.replace('\\', '/').split('/')
            val deps = mutableListOf<String>()
            val shifts = mutableListOf<Pair<Int, Int>>()
            val content = buildString {
                var previous = 0
                for ((range, path) in scanner.imports) {
                    val packageName = scanner.kotlinImports[range]
                    if (packageName != null) {
                        append(source.text, previous, range.first)
                        append("@import(\"root\")")
                        if (packageName.isNotEmpty()) {
                            kotlinPackages += packageName
                            append(".kotlin.")
                            append(packageName.split('.').joinToString(".") { "@\"${it}\"" })
                        }
                        previous = range.last + 1
                        shifts += previous to (length - previous)
                        continue
                    }
                    val relative = parts.dropLast(1).toMutableList()
                    for (part in path.split('/')) when (part) {
                        "." -> continue
                        ".." -> if (relative.removeLastOrNull() == null)
                            invalid(source, range.first, "Zig import outside source root: $path")
                        else -> relative += part
                    }
                    val target = names[source.module to relative.joinToString("/")]
                        ?: invalid(source, range.first, "missing Zig source '$path' in module '${source.module}'")
                    scanner.bindImport(range, scanners.getValue(target))
                    deps += target
                    append(source.text, previous, range.first)
                    append(target)
                    previous = range.last + 1
                    shifts += previous to (length - previous)
                }
                append(source.text, previous, source.text.length)
                append(extra.getValue(source))
            }
            if (scanner.kotlinImports.isNotEmpty()) kotlinSites[file] = scanner to shifts
            dependencies[file] = deps
            modules[file] = GeneratedFile(file, content)
        }
        kotlinCalls = scanners.values.flatMap { it.kotlinCalls() }.groupBy({ it.first }, { it.second })
        // A project may mix the two views, even for a single source file.
        val projected = closure(scanners.filterValues {
            it.packageName.replaceFirst("zig.", "zig.native.") + "." in namesUsed
        }.keys.toList())
        val regular = closure(scanners.filter { (file, scanner) ->
            file !in projected || (scanner.packageName + ".") in namesUsed
        }.keys.toList())
        for ((file, scanner) in scanners) {
            if (file in projected) {
                val parsed = if (scanner.computed) null else try {
                    scanner.nativeHeader(file)
                } catch (_: CompilationError) {
                    // An expression in a signature may require semantic analysis.
                    null
                }
                val header = parsed ?: reflectZig(scanner, file, companions(listOf(file)), target, settings)
                register(header, scanner.source.module)
            }
            if (file in regular) register(scanner.header(file), scanner.source.module)
        }
        if (projected.isNotEmpty() || "zig.types" in namesUsed) {
            val base = requireNotNull(javaClass.getResource("/kzig/ZigTypes.kt")).readText()
            val all = namesUsed + "\n" + definitions.keys.joinToString("\n") { it.text } + "\n" + base
            val text = buildString {
                appendLine(base)
                val markers = Regex("""\bN(?:0|[1-9][0-9]*)\b""").findAll(all).map { it.value }.toSortedSet()
                for (n in markers) appendLine("class $n private constructor() : ZigLength")
                val spaces = Regex("""\bZigSpace_[A-Za-z_][A-Za-z0-9_]*\b""").findAll(all).map { it.value }.toSortedSet()
                for (space in spaces) appendLine("class $space private constructor()")
                val arities = Regex("""kotlin\.Function([0-9]+)<""").findAll(all).mapNotNull {
                    it.groupValues[1].toIntOrNull()?.takeIf { n -> n in 0..22 }
                }.toSet() + setOf(0, 1, 2)
                val closureArities = if ("zigClosure" in namesUsed || "ZigClosure" in namesUsed) (0..22).toSet() else emptySet()
                for (n in (arities + closureArities).sorted()) {
                    val types = (0 until n).map { "A$it" }
                    val params = (types + "R").joinToString()
                    val args = types.mapIndexed { i, t -> "a$i: $t" }.joinToString()
                    for (family in listOf("ZigFunction", "ZigCFunction", "ZigClosure")) {
                        if (family != "ZigClosure" && n !in arities) continue
                        val factory = family.replaceFirstChar(Char::lowercaseChar)
                        val shape = "(${types.joinToString()}) -> R"
                        if (family != "ZigClosure") appendLine("fun <$params> $factory(fn: $shape): $family<$shape> = error(\"Zig callback\")")
                        appendLine("operator fun <$params> $family<(${types.joinToString()}) -> R>.invoke($args): R = error(\"Zig callback\")")
                    }
                }
            }
            typeFiles += SourceInput("zig/types/ZigTypes.kt", text, "<builtins>")
        }
    }
}

/** Only these packaged, reviewed Zig modules participate in Core. Use the
 * normal scanner so the actual Zig declaration defines the Kotlin ABI. */
val coreZigHeaders: Map<SourceInput, ZigHeader> by lazy {
    val bundled = listOf("utf16").map { name ->
        val path = "zig/$name"
        val text = requireNotNull(ZigSources::class.java.getResource("/kzig/$path.zig")).readText()
        val source = SourceInput("$path.zig", text, STDLIB_MODULE)
        ZigScanner(source, "zig.$name").header(path)
    }
    (zigIntrinsics + bundled).associateBy { it.source(STDLIB_MODULE) }
}
