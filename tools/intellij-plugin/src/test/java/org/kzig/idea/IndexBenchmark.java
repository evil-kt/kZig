package org.kzig.idea;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;

/** Standalone reader latency. Does not start an editor or measure UI scheduling. */
public final class IndexBenchmark {
    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]);
        String text = "//" + "x".repeat(2045) + "\n";
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
            .digest(text.getBytes(StandardCharsets.UTF_8)));
        var csv = new StringBuilder("files,bytes_each,variant,samples,median_ns,p95_ns\n");
        for (int size : new int[] {1, 16, 64, 256, 512}) {
            Path project = root.resolve("project-" + size);
            Path sources = Files.createDirectories(project.resolve("src"));
            Path first = sources.resolve("F0.kt");
            Path index = Files.createDirectories(project.resolve("build/generated/kzig")).resolve("app.kzig.json");
            for (int i = 0; i < size; i++) Files.writeString(sources.resolve("F" + i + ".kt"), text);
            for (String variant : new String[] {"legacy", "cold", "cached", "one_changed"}) {
                if (size == 1 && variant.equals("one_changed")) continue;
                var all = new JsonArray();
                for (int i = 0; i < size; i++) {
                    var input = new JsonObject();
                    input.addProperty("module", "main");
                    input.addProperty("path", "F" + i + ".kt");
                    input.addProperty("sha256", digest);
                    if (!variant.equals("legacy")) input.addProperty("projectPath", "src/F" + i + ".kt");
                    all.add(input);
                }
                Files.writeString(index, """
                    {"schema":1,"sources":%s,"hints":[{"source":"F0.kt","module":"main",
                     "line":1,"column":1,"label":"value","detail":"hint","before":false}]}
                    """.formatted(all));
                IndexReader.invalidate(index);
                long[] samples = new long[41];
                for (int i = -10; i < samples.length; i++) {
                    if (variant.equals("cold")) IndexReader.invalidate(index);
                    if (variant.equals("one_changed")) IndexReader.sourceChanged(sources.resolve("F1.kt"));
                    long start = System.nanoTime();
                    var hints = IndexReader.find(project, first, text);
                    long duration = System.nanoTime() - start;
                    if (hints.size() != 1) throw new AssertionError("Missing hint");
                    if (i >= 0) samples[i] = duration;
                }
                Arrays.sort(samples);
                csv.append("%d,%d,%s,%d,%d,%d%n".formatted(size, text.length(), variant,
                    samples.length, samples[20], samples[38]));
            }
        }
        Files.writeString(root.resolve("results.csv"), csv);
        System.out.print(csv);
    }
}
