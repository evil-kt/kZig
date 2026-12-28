@file:Suppress("DEPRECATION", "DEPRECATION_ERROR")
@file:OptIn(org.jetbrains.kotlin.CoreEnvironmentDeprecation::class, org.jetbrains.kotlin.config.CompilerConfiguration.Internals::class,
    org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi::class)
import com.google.gson.GsonBuilder
import org.jetbrains.kotlin.cli.jvm.compiler.EnvironmentConfigFiles
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.cli.extensionsStorage
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.com.intellij.psi.PsiErrorElement
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.*
import org.jetbrains.kotlin.metadata.ProtoBuf
import org.jetbrains.kotlin.metadata.deserialization.Flags
import org.jetbrains.kotlin.metadata.deserialization.NameResolverImpl
import java.io.File
import java.util.zip.ZipFile

private val gson = GsonBuilder().disableHtmlEscaping().create()
private val space = Regex("\\s+")
private fun clean(s: String?) = s?.replace(space, " ")?.trim().orEmpty()
private fun KtDeclaration.flag(t: org.jetbrains.kotlin.lexer.KtModifierKeywordToken) = hasModifier(t)
private fun visibility(d: KtDeclaration) = when {
    d.flag(KtTokens.PRIVATE_KEYWORD) -> "private"
    d.flag(KtTokens.INTERNAL_KEYWORD) -> "internal"
    d.flag(KtTokens.PROTECTED_KEYWORD) -> "protected"
    else -> "public"
}
private fun kind(d: KtDeclaration): String = when (d) {
    is KtNamedFunction -> "fun"
    is KtProperty -> if (d.isVar) "var" else "val"
    is KtParameter -> if (d.isMutable) "var" else "val"
    is KtTypeAlias -> "typealias"
    is KtEnumEntry -> "enum entry"
    is KtClass -> when {
        d.isAnnotation() -> "annotation"
        d.isEnum() -> "enum"
        d.isInterface() -> "interface"
        else -> "class"
    }
    is KtObjectDeclaration -> "object"
    is KtConstructor<*> -> "constructor"
    is KtAnonymousInitializer -> "init"
    else -> error(d.javaClass.name)
}

private fun scan(factory: KtPsiFactory, layer: String, base: File, src: File): Map<String, Any?> {
    val text = src.readText().replace("\r\n","\n")
    val f = factory.createFile(src.name, text)
    val errors = PsiTreeUtil.collectElementsOfType(f, PsiErrorElement::class.java)
    val document = requireNotNull(f.viewProvider.document)
    val declarations = mutableListOf<Map<String, Any?>>()
    fun visit(d: KtDeclaration, parent: String, ownerIndex: Int) {
        val index = declarations.size
        val name = when (d) {
            is KtConstructor<*> -> "<init>"
            is KtAnonymousInitializer -> "<block>"
            else -> (d as? KtNamedDeclaration)?.name ?: "<anonymous>"
        }
        val callable = d as? KtCallableDeclaration
        val params = callable?.valueParameters.orEmpty()
        val generic = d as? KtTypeParameterListOwner
        val anno = d.annotationEntries.map { it.shortName?.asString().orEmpty() }
        val definition = when (d) {
            is KtNamedFunction -> d.hasBody()
            is KtProperty -> d.hasBody() || d.hasDelegate()
            is KtConstructor<*> -> d.hasBody()
            else -> false
        }
        val body = when (d) {
            is KtNamedFunction -> d.bodyExpression
            is KtProperty -> d.delegateExpressionOrInitializer ?: d.getter?.bodyExpression
            else -> null
        }
        val start = d.textRange.startOffset
        val end = d.textRange.endOffset
        val head = d.modifierList?.textRange?.startOffset ?: d.textOffset
        val annotations = d.annotationEntries.map { listOf(it.textRange.startOffset, it.textRange.endOffset) }
        val flags = listOf(KtTokens.EXPECT_KEYWORD, KtTokens.ACTUAL_KEYWORD, KtTokens.INLINE_KEYWORD,
            KtTokens.SUSPEND_KEYWORD, KtTokens.EXTERNAL_KEYWORD, KtTokens.ABSTRACT_KEYWORD,
            KtTokens.OPERATOR_KEYWORD, KtTokens.CONST_KEYWORD, KtTokens.OVERRIDE_KEYWORD,
            KtTokens.INFIX_KEYWORD, KtTokens.VALUE_KEYWORD, KtTokens.DATA_KEYWORD,
            KtTokens.OPEN_KEYWORD).filter { d.flag(it) }.map { it.value }
        declarations += linkedMapOf(
            "index" to index, "parent" to parent,"ownerIndex" to ownerIndex,
            "kind" to kind(d), "name" to name, "visibility" to visibility(d),
            "receiver" to clean(callable?.receiverTypeReference?.text),
            "params" to params.map { clean(it.typeReference?.text) },
            "paramNames" to params.map { it.name.orEmpty() },
            "vararg" to params.map { it.isVarArg },
            "result" to clean(callable?.typeReference?.text ?: (d as? KtTypeAlias)?.getTypeReference()?.text),
            "generic" to clean(generic?.typeParameterList?.text),
            "typeNames" to generic?.typeParameters.orEmpty().map { it.name.orEmpty() },
            "annotations" to anno,"flags" to flags, "hasBody" to definition,
            "line" to document.getLineNumber(d.textOffset)+1, "head" to head, "start" to start,
            "end" to end,"bodyStart" to body?.textRange?.startOffset,
            "bodyEnd" to body?.textRange?.endOffset, "annotationsAt" to annotations
        )
        if (d is KtClassOrObject) {
            val path = if (parent.isEmpty()) name else "$parent.$name"
            d.primaryConstructor?.let { visit(it, path, index) }
            d.primaryConstructorParameters.filter { it.hasValOrVar() }.forEach { visit(it, path, index) }
            d.declarations.forEach { visit(it, path, index) }
        }
    }
    f.declarations.forEach { visit(it,"",-1) }
    return linkedMapOf(
        "layer" to layer, "path" to src.relativeTo(base).invariantSeparatorsPath,
        "pkg" to f.packageFqName.asString(), "lines" to text.trimEnd().count { it == '\n' }+1,
        "errors" to errors.map { "${it.textOffset} ${it.errorDescription}" }.take(20),
        "imports" to f.importDirectives.map { it.text },
        "fileAnnotations" to f.annotationEntries.map { it.shortName?.asString().orEmpty() },
        "declarations" to declarations
    )
}

/** KLIB metadata gives an independent count of what survives publication. */
private fun metadata(archive: File, output: File) {
    output.bufferedWriter().use { log ->
        ZipFile(archive).use { zip ->
            for (entry in zip.entries().asSequence().filter { it.name.endsWith(".knm") }) {
                val layer = entry.name.substringBefore('/')
                val pkg = entry.name.substringAfter("package_").substringBefore('/')
                val fragment = zip.getInputStream(entry).use { ProtoBuf.PackageFragment.parseFrom(it) }
                val names = NameResolverImpl(fragment.strings, fragment.qualifiedNames)
                fun record(name: String, kind: String, flags: Int, expect: Boolean) {
                    log.appendLine(gson.toJson(mapOf("layer" to layer, "pkg" to pkg, "name" to name,
                        "kind" to kind, "visibility" to Flags.VISIBILITY.get(flags).toString(), "expect" to expect)))
                }
                for (t in fragment.class_List) {
                    val name = names.getQualifiedClassName(t.fqName).substringAfterLast('/')
                    if ('.' !in name) record(name,"class",t.flags,Flags.IS_EXPECT_CLASS.get(t.flags))
                }
                val scope = fragment.`package`
                for (t in scope.functionList) record(names.getString(t.name),"fun",t.flags,Flags.IS_EXPECT_FUNCTION.get(t.flags))
                for (t in scope.propertyList) record(names.getString(t.name),"property",t.flags,Flags.IS_EXPECT_PROPERTY.get(t.flags))
                for (t in scope.typeAliasList) record(names.getString(t.name),"typealias",t.flags,false)
            }
        }
    }
}

fun main(args: Array<String>) {
    val root = File(args[0])
    val results = File(args[1]).apply { mkdirs() }
    val core = args.getOrNull(2) == "--core"
    val sources = if (core) mapOf("kzig" to listOf("actual/kotlin")) else linkedMapOf(
        "commonMain" to listOf("commonMain"),
        "commonNonJvmMain" to listOf("commonNonJvmMain"),
        "webMain" to listOf("webMain"),
        "nativeWasmMain" to listOf("repo/libraries/stdlib/native-wasm/src"),
        "nativeWasmWasiMain" to listOf("repo/libraries/stdlib/native-wasm/wasi"),
        "nativeMain" to listOf("repo/kotlin-native/runtime/src/main/kotlin",
            "repo/kotlin-native/Interop/Runtime/src/main/kotlin","repo/kotlin-native/Interop/Runtime/src/native/kotlin"),
        "jvmMain" to listOf("jvmMain")
    )
    val disposable = Disposer.newDisposable()
    try {
        val config = CompilerConfiguration().apply { extensionsStorage = CompilerPluginRegistrar.ExtensionStorage() }
        val environment = KotlinCoreEnvironment.createForProduction(disposable, config, EnvironmentConfigFiles.JVM_CONFIG_FILES)
        val factory = KtPsiFactory(environment.project, false)
        results.resolve("inventory.jsonl").bufferedWriter().use { log ->
            for ((layer, roots) in sources) {
                val files = roots.flatMap { dir ->
                    val base = root.resolve(dir)
                    check(base.isDirectory) { "Missing $base" }
                    base.walkTopDown().filter { it.extension == "kt" }.toList()
                }.sortedBy { it.path }
                for (file in files) log.appendLine(gson.toJson(scan(factory, layer, root, file)))
                println("Parsed $layer: ${files.size} files")
            }
        }
        if (!core) metadata(root.resolve("kotlin-stdlib-2.5.0-all.jar"), results.resolve("metadata.jsonl"))
    } finally {
        Disposer.dispose(disposable)
    }
}
