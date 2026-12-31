import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import org.kzig.cli.MainKt;
import org.kzig.driver.Compiler;

/** Paired, warm CLI invocations. Includes publication, excludes the external Zig adapter. */
public final class ZigAstBench {
    public static void main(String[] args) throws Exception {
        var compiler = new Compiler();
        var bean = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        if (!bean.isThreadAllocatedMemoryEnabled() || !bean.isThreadCpuTimeEnabled())
            throw new IllegalStateException("JDK thread counters required");
        var messages = new ByteArrayOutputStream();
        var output = new PrintStream(messages);
        var cases = Arrays.asList(args);
        if (cases.isEmpty()) throw new IllegalArgumentException("missing benchmark inputs");
        System.out.println("case,trial,backend,elapsed_ns,cpu_ns,allocated_B");
        for (int trial = -8; trial < 12; ++trial) {
            var order = new ArrayList<>(cases);
            Collections.shuffle(order, new Random(7421 + trial));
            for (var name : order) {
                for (int i = 0; i < 2; ++i) {
                    var backend = ((trial + cases.indexOf(name) + i) & 1) == 0 ? "source" : "ast";
                    var options = List.of("compile", name + ".kt", "--partial-specialization",
                        "--zig-backend=" + backend, "--emit-header", "-o", backend + "/" + name + ".zig");
                    messages.reset();
                    long before = bean.getCurrentThreadAllocatedBytes();
                    long cpuStart = bean.getCurrentThreadCpuTime();
                    long start = System.nanoTime();
                    int code = MainKt.runCli(options, output, output, compiler);
                    long elapsed = System.nanoTime() - start;
                    long cpu = bean.getCurrentThreadCpuTime() - cpuStart;
                    long allocated = bean.getCurrentThreadAllocatedBytes() - before;
                    if (code != 0) throw new IllegalStateException(messages.toString());
                    System.out.println(name + "," + trial + "," + backend + "," + elapsed + "," + cpu + "," + allocated);
                }
                for (String suffix : List.of(".zig", ".h")) {
                    if (Files.mismatch(Path.of("source", name + suffix), Path.of("ast", name + suffix)) != -1)
                        throw new IllegalStateException("output mismatch " + name + suffix);
                }
                if (Files.size(Path.of("ast", name + ".kzast")) == 0)
                    throw new IllegalStateException("missing AST " + name);
            }
        }
    }
}
