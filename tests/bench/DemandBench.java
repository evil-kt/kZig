import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Pattern;
import kotlin.Unit;
import org.kzig.analysis.FunctionPlanner;
import org.kzig.analysis.ProgramAnalysisKt;
import org.kzig.cli.MainKt;
import org.kzig.driver.Compiler;
import org.kzig.core.*;
import org.kzig.frontend.K2Frontend;
import org.kzig.ir.DependencyProfile;
import org.kzig.ir.Program;
import org.kzig.lowering.Lowering;

/** Compare off, exhaustive and demand in a single warm JVM. The exhaustive
 * route uses the same compiler as demand. Separate processes test the old CLI. */
public final class DemandBench {
    private static final com.sun.management.ThreadMXBean COUNTERS =
            (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    private static final Pattern PROFILE = Pattern.compile("regionTimeNs=(\\d+) regionAllocatedBytes=(\\d+)");
    private static volatile Program sink;

    // Counterbalance all six permutations, including adjacency effects.
    private static final String[][] ORDER = {
        {"off","full","demand"}, {"full","demand","off"}, {"demand","off","full"},
        {"demand","full","off"}, {"full","off","demand"}, {"off","demand","full"}
    };

    private static void cli(List<String> names) throws Exception {
        var compiler = new Compiler();
        var log = new ByteArrayOutputStream();
        var stream = new PrintStream(log);
        for (int i=-12; i<12; ++i) {
            var order = new ArrayList<>(names);
            Collections.shuffle(order, new Random(7531+i));
            for (String name : order) {
                Path src = Path.of("before-1",name,"bench.kt");
                Path dest = Path.of("paired",name,"bench.zig");
                int index = Math.floorMod(i+names.indexOf(name), ORDER.length);
                for (String mode : ORDER[index]) {
                    var options = new ArrayList<>(List.of("compile",src.toString(),"--emit-header","-o",dest.toString()));
                    options.add(mode.equals("off") ? "--no-partial-specialization" : "--partial-specialization");
                    if (mode.equals("full")) options.add("--analyze-regions");
                    log.reset();
                    long before=COUNTERS.getCurrentThreadAllocatedBytes();
                    long startCpu=COUNTERS.getCurrentThreadCpuTime();
                    long start=System.nanoTime();
                    int exit=MainKt.runCli(options,stream,stream,compiler);
                    long elapsed=System.nanoTime()-start;
                    long cpu=COUNTERS.getCurrentThreadCpuTime()-startCpu;
                    long allocated=COUNTERS.getCurrentThreadAllocatedBytes()-before;
                    if (exit!=0) throw new IllegalStateException(log.toString());
                    var reference = mode.equals("off") ? "off" : "before-1";
                    for (String file : List.of("bench.zig","bench.h")) {
                        if (Files.mismatch(dest.resolveSibling(file), Path.of(reference,name,file))!=-1)
                            throw new IllegalStateException("mismatch "+name+" "+mode);
                    }
                    System.out.println(name+","+i+","+mode+","+elapsed+","+cpu+","+allocated+",,");
                }
            }
        }
    }

    private static void phase(List<String> names) throws Exception {
        var options = new CompilerOptions();
        for (String name : names) {
            String text=Files.readString(Path.of("before-1",name,"bench.kt"));
            var request=new CompilationRequest(List.of(new SourceInput("bench.kt",text,"main",null)), options,Map.of());
            var diagnostics=new ArrayList<Diagnostic>();
            var rows=new ArrayList<String>();
            new K2Frontend().analyze(request,diagnostics,new HashMap<>(),List.of(),(module,sources,values)->{
                for (int trial=-48;trial<36;++trial) {
                    int index=Math.floorMod(trial+names.indexOf(name),ORDER.length);
                    var order = new ArrayList<>(Arrays.asList(ORDER[index]));
                    if (trial>=-6) {
                        order.add((trial & 1)==0 ? "profile-full" : "profile-demand");
                        order.add((trial & 1)==0 ? "profile-demand" : "profile-full");
                    }
                    for (String mode : order) {
                        boolean partial=!mode.equals("off");
                        boolean all=mode.endsWith("full");
                        var measure=mode.startsWith("profile-") ? new DependencyProfile() : null;
                        sink=null;
                        long before=COUNTERS.getCurrentThreadAllocatedBytes();
                        long startCpu=COUNTERS.getCurrentThreadCpuTime();
                        long start=System.nanoTime();
                        var lower=new Lowering(sources,request.getDependencies(),values,Set.of(),null,true,null,all,measure,partial);
                        var planner=new FunctionPlanner(false);
                        var model=lower.lower(module.getFiles(),planner::plan);
                        var result=ProgramAnalysisKt.analyze(model,options,planner);
                        sink=result;
                        long elapsed=System.nanoTime()-start;
                        long cpu=COUNTERS.getCurrentThreadCpuTime()-startCpu;
                        long allocated=COUNTERS.getCurrentThreadAllocatedBytes()-before;
                        var selection=result.getRegionSelection();
                        if (partial && (selection==null || selection.getDemand()==all))
                            throw new IllegalStateException("unexpected region mode "+mode);
                        String counters=",";
                        if (measure!=null) {
                            var matcher=PROFILE.matcher(measure.describe("region"));
                            if (!matcher.matches()) throw new IllegalStateException("missing profile");
                            counters=matcher.group(1)+","+matcher.group(2);
                        }
                        rows.add(name+","+trial+","+mode+","+elapsed+","+cpu+","+allocated+","+counters);
                    }
                }
                sink=null;
                return Unit.INSTANCE;
            });
            if (rows.isEmpty() || diagnostics.stream().anyMatch(d -> d.getSeverity()==Severity.ERROR))
                throw new IllegalStateException(diagnostics.toString());
            rows.forEach(System.out::println);
        }
    }

    public static void main(String[] args) throws Exception {
        if (!COUNTERS.isThreadCpuTimeEnabled() || !COUNTERS.isThreadAllocatedMemoryEnabled())
            throw new IllegalStateException("JDK thread counters required");
        System.out.println("case,trial,mode,elapsed_ns,cpu_ns,allocated_B,region_ns,region_B");
        List<String> names=Arrays.asList(args).subList(1,args.length);
        if (args[0].equals("cli")) cli(names); else phase(names);
    }
}
