import java.lang.management.ManagementFactory;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import kotlin.Unit;
import org.kzig.analysis.FunctionPlanner;
import org.kzig.analysis.ProgramAnalysisKt;
import org.kzig.cli.MainKt;
import org.kzig.driver.Compiler;
import org.kzig.core.*;
import org.kzig.frontend.K2Frontend;
import org.kzig.ir.Program;
import org.kzig.lowering.Lowering;

/** Pair both modes on identical resolved K2 input, including the region pass in "on". */
public final class PartialBench {
    private static volatile Program sink;
    private static void compilePairs(List<String> cases, com.sun.management.ThreadMXBean bean) throws Exception {
        var compiler = new Compiler();
        var messages = new ByteArrayOutputStream();
        var stream = new PrintStream(messages);
        System.out.println("case,trial,mode,elapsed_ns,cpu_ns,allocated_B");
        for (int i = -12; i < 12; ++i) {
            var order = new ArrayList<>(cases);
            Collections.shuffle(order, new Random(3117+i));
            for (String name : order) {
                Path src = Path.of("off-1", name, "bench.kt");
                Path dest = Path.of("pairs", name, "bench.zig");
                for (int k = 0; k < 2; ++k) {
                    boolean on = ((i + k + cases.indexOf(name)) & 1) != 0;
                    String mode = on ? "on" : "off";
                    String flag = on ? "--partial-specialization" : "--no-partial-specialization";
                    var args = List.of("compile", src.toString(), flag, "--emit-header", "-o", dest.toString());
                    messages.reset();
                    long before = bean.getCurrentThreadAllocatedBytes();
                    long cpuStart = bean.getCurrentThreadCpuTime();
                    long start = System.nanoTime();
                    int exit = MainKt.runCli(args, stream, stream, compiler);
                    long elapsed = System.nanoTime() - start;
                    long cpu = bean.getCurrentThreadCpuTime() - cpuStart;
                    long allocated = bean.getCurrentThreadAllocatedBytes() - before;
                    if (exit != 0) throw new IllegalStateException(messages.toString());
                    for (String file : List.of("bench.zig", "bench.h")) {
                        if (Files.mismatch(dest.resolveSibling(file), Path.of(mode+"-1", name, file)) != -1)
                            throw new IllegalStateException("unexpected code in " + name);
                    }
                    System.out.println(name+","+i+","+mode+","+elapsed+","+cpu+","+allocated);
                }
            }
        }
    }

    public static void main(String[] args) throws Exception {
        var bean = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        if (!bean.isThreadAllocatedMemoryEnabled() || !bean.isThreadCpuTimeEnabled())
            throw new IllegalStateException("JDK thread counters required");
        if (args[0].equals("--cli")) {
            compilePairs(Arrays.asList(args).subList(1,args.length), bean);
            return;
        }
        var options = new CompilerOptions();
        System.out.println("case,trial,mode,elapsed_ns,cpu_ns,allocated_B,helpers");
        for (String name : args) {
            var text = Files.readString(Path.of("off-1", name, "bench.kt"));
            var request = new CompilationRequest(List.of(new SourceInput("bench.kt", text, "main", null)), options, Map.of());
            var diagnostics = new ArrayList<Diagnostic>();
            var rows = new ArrayList<String>();
            new K2Frontend().analyze(request, diagnostics, new HashMap<>(), List.of(), (module, sources, values) -> {
                for (int i = -48; i < 36; ++i) {
                    for (int j = 0; j < 2; ++j) {
                        boolean on = ((i+j)&1) != 0;
                        sink = null;
                        long before = bean.getCurrentThreadAllocatedBytes();
                        long cpuStart = bean.getCurrentThreadCpuTime();
                        long start = System.nanoTime();
                        var lower = new Lowering(sources, request.getDependencies(), values, Set.of(), null,
                                true, null, false, null, on);
                        var planner = new FunctionPlanner(false);
                        var model = lower.lower(module.getFiles(), planner::plan);
                        var result = ProgramAnalysisKt.analyze(model, options, planner);
                        sink = result;
                        long elapsed = System.nanoTime() - start;
                        long cpu = bean.getCurrentThreadCpuTime() - cpuStart;
                        long allocated = bean.getCurrentThreadAllocatedBytes() - before;
                        int helpers = on ? result.getExtractedRegions().size() : 0;
                        rows.add(name + "," + i + "," + (on ? "on" : "off") + "," + elapsed + "," + cpu + "," + allocated + "," + helpers);
                    }
                }
                sink = null;
                return Unit.INSTANCE;
            });
            if (rows.isEmpty() || diagnostics.stream().anyMatch(d -> d.getSeverity() == Severity.ERROR))
                throw new IllegalStateException(diagnostics.toString());
            rows.forEach(System.out::println);
        }
    }
}
