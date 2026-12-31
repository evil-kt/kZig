import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import kotlin.Unit;
import org.kzig.core.*;
import org.kzig.frontend.K2Frontend;
import org.kzig.ir.Program;
import org.kzig.lowering.Lowering;
import org.kzig.analysis.ProgramAnalysisKt;

/** Compile this driver against each version's own K2 handover API. No Zig,
 * CLI publishing, K2 or source reading is inside the measured loop. */
public final class PhaseBench {
    private static volatile Program sink;
    public static void main(String[] args) throws Exception {
        var bean = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        if (!bean.isThreadAllocatedMemoryEnabled() || !bean.isThreadCpuTimeEnabled())
            throw new IllegalStateException("JDK thread counters required");
        var options = new CompilerOptions();
        System.out.println("case,trial,elapsed_ns,cpu_ns,allocated_B,logical,bodies,emitted");
        for (String name : args) {
            var text = Files.readString(Path.of(name, "bench.kt"));
            var request = new CompilationRequest(List.of(new SourceInput("bench.kt", text, "main", null)), options, Map.of());
            var diagnostics = new ArrayList<Diagnostic>();
            var results = new ArrayList<String>();
            new K2Frontend().analyze(request, diagnostics, new HashMap<>(), List.of(), (module, sources, values) -> {
                for (int i = -48; i < 36; ++i) {
                    sink = null;
                    long before = bean.getCurrentThreadAllocatedBytes();
                    long cpuStart = bean.getCurrentThreadCpuTime();
                    long start = System.nanoTime();
                    var lower = new Lowering(sources, request.getDependencies(), values, Set.of(), null, true, null);
                    // PLAN
                    var model = lower.lower(module.getFiles()/* GROUP */);
                    Program result = ProgramAnalysisKt.analyze(model, options/* PLANNER */);
                    sink = result;
                    long elapsed = System.nanoTime() - start;
                    long cpu = bean.getCurrentThreadCpuTime() - cpuStart;
                    long allocated = bean.getCurrentThreadAllocatedBytes() - before;
                    long bodies = model.getFunctions().stream().filter(f -> f.getInstance() != null).count();
                    var stats = result.getStats();
                    results.add(name + "," + i + "," + elapsed + "," + cpu + "," + allocated + "," +
                            stats.getLogicalFunctions() + "," + bodies + "," + stats.getEmittedFunctions());
                }
                sink = null;
                return Unit.INSTANCE;
            });
            if (results.isEmpty() || diagnostics.stream().anyMatch(d -> d.getSeverity() == Severity.ERROR))
                throw new IllegalStateException(diagnostics.toString());
            results.forEach(System.out::println);
        }
    }
}
