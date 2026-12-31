import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.kzig.cli.MainKt;
import org.kzig.driver.Compiler;

/** Identical driver for both compiler distributions. One fresh JVM per run. */
public final class PhysicalBench {
    public static void main(String[] args) throws Exception {
        var compiler = new Compiler();
        var bean = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        if (!bean.isThreadAllocatedMemoryEnabled() || !bean.isThreadCpuTimeEnabled())
            throw new IllegalStateException("JDK thread counters required");
        var messages = new ByteArrayOutputStream();
        var sink = new PrintStream(messages);
        System.out.println("case,trial,elapsed_ns,cpu_ns,allocated_B");
        for (String line : Files.readAllLines(Path.of("jobs.csv"))) {
            var dir = Path.of(line.split(",")[0]);
            var options = new ArrayList<>(List.of("compile", dir.resolve("bench.kt").toString(),
                    "--emit-header", "-o", dir.resolve("bench.zig").toString()));
            options.addAll(List.of(args));
            messages.reset();
            long before = bean.getCurrentThreadAllocatedBytes();
            long cpuStart = bean.getCurrentThreadCpuTime();
            long start = System.nanoTime();
            int exit = MainKt.runCli(options, sink, sink, compiler);
            long elapsed = System.nanoTime() - start;
            long cpu = bean.getCurrentThreadCpuTime() - cpuStart;
            long allocated = bean.getCurrentThreadAllocatedBytes() - before;
            if (exit != 0) throw new IllegalStateException(line + " " + messages);
            System.out.println(line + "," + elapsed + "," + cpu + "," + allocated);
        }
    }
}
