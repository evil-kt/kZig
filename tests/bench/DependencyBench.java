import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;
import org.kzig.cli.MainKt;
import org.kzig.driver.Compiler;

/** Paired jobs in the same JVM. The third, instrumented job is kept out of the A/B timings. */
public final class DependencyBench {
    public static void main(String[] args) throws Exception {
        boolean regions = args.length == 1 && args[0].equals("regions");
        String prefix = regions ? "region" : "dependency";
        var stats = Pattern.compile(prefix + "TimeNs=(\\d+) " + prefix + "AllocatedBytes=(\\d+)");
        var compiler = new Compiler();
        var bean = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        if (!bean.isThreadAllocatedMemoryEnabled()) throw new IllegalStateException("JDK thread allocation counters required");
        var messages = new ByteArrayOutputStream();
        var sink = new PrintStream(messages);
        if (!bean.isThreadCpuTimeEnabled()) throw new IllegalStateException("JDK thread CPU counters required");
        System.out.println("case,trial,mode,elapsed_ns,cpu_ns,allocated_B,analysis_ns,analysis_B");
        for (String line : Files.readAllLines(Path.of("jobs.csv"))) {
            String[] job = line.split(",");
            Path dir = Path.of(job[0]);
            var code = dir.resolve("bench.zig");
            var header = dir.resolve("bench.h");
            byte[] expected = null, expectedHeader = null;
            for (String mode : List.of(job[2], job[3], "profile")) {
                var options = new ArrayList<>(List.of("compile", dir.resolve("bench.kt").toString(), "--emit-header", "-o", code.toString()));
                if (mode.equals("off") && !regions) options.add("--no-generic-tracking");
                if (mode.equals("on") && regions) options.add("--analyze-regions");
                if (mode.equals("profile")) options.add(regions ? "--profile-regions" : "--profile-generics");
                messages.reset();
                long before = bean.getCurrentThreadAllocatedBytes();
                long cpuStart = bean.getCurrentThreadCpuTime();
                long start = System.nanoTime();
                int exit = MainKt.runCli(options, sink, sink, compiler);
                long elapsed = System.nanoTime() - start;
                long cpu = bean.getCurrentThreadCpuTime() - cpuStart;
                long allocated = bean.getCurrentThreadAllocatedBytes() - before;
                if (exit != 0) throw new IllegalStateException(line + " " + messages);
                if (expected == null) {
                    expected = Files.readAllBytes(code);
                    expectedHeader = Files.readAllBytes(header);
                } else if (!Arrays.equals(expected, Files.readAllBytes(code)) ||
                           !Arrays.equals(expectedHeader, Files.readAllBytes(header))) {
                    throw new IllegalStateException("changed code " + line);
                }
                String profile = ",";
                if (mode.equals("profile")) {
                    var match = stats.matcher(messages.toString());
                    if (!match.find()) throw new IllegalStateException("no profile for " + line);
                    profile = match.group(1) + "," + match.group(2);
                }
                System.out.println(String.join(",", job[0], job[1], mode, Long.toString(elapsed),
                        Long.toString(cpu), Long.toString(allocated), profile));
            }
        }
    }
}
