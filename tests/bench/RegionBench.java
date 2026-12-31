import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Pattern;
import kotlin.Unit;
import org.kzig.analysis.FunctionPlanner;
import org.kzig.analysis.ProgramAnalysisKt;
import org.kzig.core.*;
import org.kzig.frontend.K2Frontend;
import org.kzig.ir.DependencyProfile;
import org.kzig.ir.Program;
import org.kzig.lowering.Lowering;

/** Paired analysis on the same K2 template. Never include printing, index or
 * source generation in the timed interval. The third job measures just the pass. */
public final class RegionBench {
    private static volatile Program sink;
    private static final Pattern PROFILE = Pattern.compile("regionTimeNs=(\\d+) regionAllocatedBytes=(\\d+)");

    public static void main(String[] args) throws Exception {
        var bean = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        if (!bean.isThreadAllocatedMemoryEnabled() || !bean.isThreadCpuTimeEnabled())
            throw new IllegalStateException("JDK thread counters required");
        var options = new CompilerOptions();
        System.out.println("case,trial,mode,elapsed_ns,cpu_ns,allocated_B,region_ns,region_B");
        for (String name : args) {
            var text = Files.readString(Path.of("off-1", name, "bench.kt"));
            var request = new CompilationRequest(List.of(new SourceInput("bench.kt", text, "main", null)), options, Map.of());
            var diagnostics = new ArrayList<Diagnostic>();
            var results = new ArrayList<String>();
            new K2Frontend().analyze(request, diagnostics, new HashMap<>(), List.of(), (module, sources, values) -> {
                for (int i = -48; i < 36; ++i) {
                    var order = (i & 1) == 0 ? List.of("off","on","profile") : List.of("on","off","profile");
                    org.kzig.ir.SpecializationStats expectedStats = null;
                    org.kzig.ir.InstantiationStats expectedBodies = null;
                    for (String mode : order) {
                        var measure = mode.equals("profile") ? new DependencyProfile() : null;
                        boolean enabled = !mode.equals("off");
                        sink = null;
                        long before = bean.getCurrentThreadAllocatedBytes();
                        long cpuStart = bean.getCurrentThreadCpuTime();
                        long start = System.nanoTime();
                        var lower = new Lowering(sources, request.getDependencies(), values, Set.of(), null, true, null, enabled, measure);
                        var planner = new FunctionPlanner(false);
                        var model = lower.lower(module.getFiles(), planner::plan);
                        var result = ProgramAnalysisKt.analyze(model, options, planner);
                        sink = result;
                        long elapsed = System.nanoTime() - start;
                        long cpu = bean.getCurrentThreadCpuTime() - cpuStart;
                        long allocated = bean.getCurrentThreadAllocatedBytes() - before;
                        if (enabled != (result.getSpecializationRegions() != null))
                            throw new IllegalStateException("wrong analysis mode " + name);
                        if (expectedStats != null && (!result.getStats().equals(expectedStats) ||
                                !result.getInstantiations().equals(expectedBodies)))
                            throw new IllegalStateException("physical partition changed " + name);
                        expectedStats = result.getStats();
                        expectedBodies = result.getInstantiations();
                        String counters = ",";
                        if (measure != null) {
                            var match = PROFILE.matcher(measure.describe("region"));
                            if (!match.matches()) throw new IllegalStateException("region counters unavailable");
                            counters = match.group(1) + "," + match.group(2);
                        }
                        results.add(name + "," + i + "," + mode + "," + elapsed + "," + cpu + "," + allocated + "," + counters);
                    }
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
