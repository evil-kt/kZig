@file:OptIn(org.jetbrains.kotlin.fir.declarations.DirectDeclarationsAccess::class)
import com.google.gson.Gson
import org.jetbrains.kotlin.backend.common.phaser.then
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.common.arguments.K2MetadataCompilerArguments
import org.jetbrains.kotlin.cli.common.messages.*
import org.jetbrains.kotlin.cli.pipeline.*
import org.jetbrains.kotlin.cli.pipeline.metadata.*
import org.jetbrains.kotlin.config.Services
import org.jetbrains.kotlin.fir.FirElement
import org.jetbrains.kotlin.fir.declarations.*
import org.jetbrains.kotlin.fir.expressions.FirAnnotation
import org.jetbrains.kotlin.fir.expressions.FirResolvedQualifier
import org.jetbrains.kotlin.fir.references.FirResolvedNamedReference
import org.jetbrains.kotlin.fir.symbols.FirBasedSymbol
import org.jetbrains.kotlin.fir.symbols.impl.*
import org.jetbrains.kotlin.fir.types.*
import org.jetbrains.kotlin.fir.visitors.FirVisitorVoid
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.platform.CommonPlatforms
import org.jetbrains.kotlin.util.PerformanceManagerImpl
import java.io.File
import java.util.IdentityHashMap

private class Analysis(val root: File, val output: File) :
    PipelinePhase<MetadataFrontendPipelineArtifact, MetadataFrontendPipelineArtifact>("StdlibDependencies") {
    override fun executePhase(input: MetadataFrontendPipelineArtifact): MetadataFrontendPipelineArtifact {
        val files = input.frontendOutput.outputs.flatMap { it.fir }
        val symbols = IdentityHashMap<FirBasedSymbol<*>,String>()
        val classes = hashMapOf<ClassId,String>()
        val owners = linkedMapOf<String,FirDeclaration>()
        for (f in files) {
            val file = File(f.sourceFile!!.path!!).canonicalFile.relativeTo(root).invariantSeparatorsPath
            for (d in f.declarations) {
                val offset = d.source?.startOffset ?: continue
                val key = "$file#$offset"
                check(owners.put(key,d) == null) { key }
                d.accept(object : FirVisitorVoid() {
                    override fun visitElement(element: FirElement) {
                        if (element is FirDeclaration) {
                            symbols[element.symbol] = key
                            val s = element.symbol
                            if (s is FirClassLikeSymbol<*> && !s.classId.isLocal) classes[s.classId] = key
                        }
                        element.acceptChildren(this)
                    }
                })
            }
        }
        val gson = Gson()
        output.bufferedWriter().use { out ->
            for ((key,d) in owners) {
                val calls = mutableSetOf<String>()
                val types = mutableSetOf<String>()
                val unmatched = mutableSetOf<String>()
                fun use(s: FirBasedSymbol<*>) {
                    val id = when (s) {
                        is FirCallableSymbol<*> -> s.callableId?.classId
                        is FirClassLikeSymbol<*> -> s.classId
                        else -> null
                    }
                    val target = symbols[s] ?: classes[id]
                    if (target != null) {
                        if (target != key) calls.add(target)
                    } else if (s is FirCallableSymbol<*> && s.callableId?.isLocal == false) {
                        unmatched.add(s.callableId.toString())
                    }
                }
                fun type(t: ConeKotlinType) {
                    classes[t.classId]?.let { if (it != key) types += it }
                    for (p in t.typeArguments) (p as? ConeKotlinTypeProjection)?.type?.let(::type)
                }
                d.accept(object : FirVisitorVoid() {
                    override fun visitElement(element: FirElement) {
                        when (element) {
                            is FirAnnotation -> return
                            is FirResolvedNamedReference -> use(element.resolvedSymbol)
                            is FirResolvedQualifier -> element.qualifierSymbol?.let(::use)
                            is FirResolvedTypeRef -> type(element.coneType)
                        }
                        element.acceptChildren(this)
                    }
                })
                out.appendLine(gson.toJson(mapOf("key" to key, "calls" to calls.sorted(),
                    "types" to types.sorted(), "unmatched" to unmatched.sorted())))
            }
        }
        println("Resolved ${files.size} common files and ${owners.size} top-level declarations")
        return input
    }
}

private class MetadataAudit(val step: Analysis) : AbstractCliPipeline<K2MetadataCompilerArguments>() {
    override val defaultPerformanceManager = PerformanceManagerImpl(CommonPlatforms.defaultCommonPlatform, "Stdlib analysis")
    override fun createCompoundPhase(arguments: K2MetadataCompilerArguments) =
        MetadataConfigurationPipelinePhase then MetadataFrontendPipelinePhase then step
}

fun main(args: Array<String>) {
    val root = File(args[0]).canonicalFile
    val work = File(args[1]).canonicalFile
    val options = K2MetadataCompilerArguments().apply {
        moduleName = "kotlin-stdlib-common"
        destination = work.resolve("fir-analysis").path
        multiPlatform = true
        allowKotlinPackage = true
        stdlibCompilation = true
        expectActualClasses = true
        collectionLiterals = true
        companionBlocks = true
        dontWarnOnErrorSuppression = true
        returnValueChecker = "full"
        optIn = arrayOf("kotlin.ExperimentalMultiplatform", "kotlin.contracts.ExperimentalContracts")
        freeArgs = listOf(root.resolve("commonMain").path)
    }
    val log = PrintingMessageCollector(System.err,MessageRenderer.PLAIN_RELATIVE_PATHS,false)
    val code = MetadataAudit(Analysis(root, work.resolve("graph.jsonl"))).execute(options, Services.EMPTY, log)
    check(code == ExitCode.OK && !log.hasErrors()) { "Metadata analysis failed: $code" }
}
