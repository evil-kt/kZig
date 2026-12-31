import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.kzig.cli.MainKt;
import org.kzig.driver.Compiler;

/** Use the installed CLI entry point. Exclude JDK startup and correctness checks from timing. */
public final class WarmGenerics {
    public static void main(String[] args) throws Exception {
        var compiler = new Compiler();
        var diagnostics = new ByteArrayOutputStream();
        var sink = new PrintStream(diagnostics);
        System.out.println("case,policy,trial,kzig_ms");
        for (String job : Files.readAllLines(Path.of(args[0]))) {
            String[] fields = job.split(",");
            Path dir = Path.of(fields[0], fields[1]);
            Path code = dir.resolve("bench.zig");
            Path header = dir.resolve("bench.h");
            var expected = Files.readAllBytes(code);
            var expectedHeader = Files.readAllBytes(header);
            var options = List.of("compile", dir.resolve("bench.kt").toString(), "--emit-header", "-o", code.toString());
            diagnostics.reset();
            long start = System.nanoTime();
            int exit = MainKt.runCli(options, sink, sink, compiler);
            long end = System.nanoTime();
            if (exit != 0) throw new IllegalStateException(diagnostics.toString());
            if (!java.util.Arrays.equals(expected, Files.readAllBytes(code)) ||
                    !java.util.Arrays.equals(expectedHeader, Files.readAllBytes(header)))
                throw new IllegalStateException("Output changed for " + job);
            System.out.println(job + "," + ((end - start) / 1e6));
        }
    }
}
