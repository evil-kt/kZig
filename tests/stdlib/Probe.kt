import com.google.gson.Gson
import org.kzig.core.*
import org.kzig.driver.Compiler
import java.io.File

/** Isolated source-file probes via the same driver as the kzig command. */
fun main(args: Array<String>) {
    val base = File(args[0]).canonicalFile
    val output = File(args[1])
    val compiler = Compiler()
    val gson = Gson()
    val groups = args.drop(2).map { base.resolve(it) }
    val sources = groups.flatMap { group ->
        group.walkTopDown().filter { it.isFile && it.extension == "kt" }.sortedBy { it.path }.map {
            SourceInput(it.relativeTo(base).invariantSeparatorsPath, it.readText())
        }
    }
    output.parentFile.mkdirs()
    output.bufferedWriter().use { writer ->
        fun test(id: String, group: List<SourceInput>) {
            val result = compiler.compile(CompilationRequest(group, CompilerOptions(dumpCapabilities = true)))
            val errors = result.diagnostics.filter { it.severity == Severity.ERROR }
            val report = mapOf("file" to id, "ok" to result.success, "errorCount" to errors.size,
                "packageRejected" to errors.any { "Only the Kotlin standard library" in it.message },
                "kmpRejected" to errors.any { "multiplatform projects" in it.message },
                "accessRejected" to errors.any { "Cannot access" in it.message },
                "diagnostics" to errors.take(5).map { it.render().take(340) },
                "outputBytes" to result.outputs.sumOf { it.content.toByteArray().size },
                "capabilities" to result.dumps["capabilities"])
            writer.appendLine(gson.toJson(report))
            writer.flush()
            if (result.success) {
                val zig = output.resolveSibling(output.nameWithoutExtension + "-outputs").resolve("$id.zig")
                zig.parentFile.mkdirs()
                zig.writeText(result.outputs.first().content)
            }
        }
        sources.forEachIndexed { i, file ->
            test(file.path, listOf(file))
            if ((i + 1) % 25 == 0) println("Checked ${i+1}/${sources.size} files")
        }
        if (System.getenv("KZIG_AUDIT_BATCH") == "1") {
            for (root in args.drop(2)) test("@" + root, sources.filter { it.path.startsWith("$root/") })
            test("@combined", sources)
        }
        println("Wrote ${output.name} with ${sources.size} individual probes")
    }
}
