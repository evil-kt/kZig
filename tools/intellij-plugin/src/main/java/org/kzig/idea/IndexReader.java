package org.kzig.idea;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.function.Supplier;

/** Bounded cache of hint data and source verification stamps. Never retain
 * editors, PSI, project objects or user source text, or start a compiler. */
final class IndexReader {
    private static final int MAX_INDEX = 8 * 1024 * 1024;
    private static final int MAX_SOURCES = 50_000;
    private static final int MAX_HINTS = 100_000;
    private static final int BYTE_BUDGET = 16 * 1024 * 1024;
    private static final int MAX_ENTRIES = 32;
    private static final int MAX_DISK_INPUTS = 512;
    private static final Map<Path, Snapshot> CACHE = new LinkedHashMap<>(16, 0.75f, true);
    private static long bytes;

    record Hint(int line, int column, boolean before, String label, String detail) {}
    private record Input(String module, String path) {
        String relative() {
            return !module.equals("main") && path.startsWith(module + "/") ? path.substring(module.length() + 1) : path;
        }
    }

    private record Stamp(Object fileKey, FileTime modified, long size) {
        static Stamp of(Path file) throws IOException {
            var attributes = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attributes.isRegularFile() || attributes.size() > MAX_INDEX) return null;
            return new Stamp(attributes.fileKey(), attributes.lastModifiedTime(), attributes.size());
        }
    }

    private static final class Source {
        final String hash;
        final Path path;
        volatile Stamp verified;

        Source(String hash, Path path) {
            this.hash = hash;
            this.path = path;
        }

        boolean matches(Path candidate, Input key) {
            return path != null ? candidate.equals(path) : candidate.endsWith(key.relative());
        }

        boolean saved(Path root, Stamp stamp) throws IOException {
            if (stamp.equals(verified)) return true;
            if (!path.toRealPath().startsWith(root)) return false;
            try (var stream = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                byte[] bytes = stream.readNBytes((int)stamp.size() + 1);
                if (bytes.length != stamp.size() || !hash.equals(digest(new String(bytes, StandardCharsets.UTF_8))) ||
                    !stamp.equals(Stamp.of(path))) return false;
            }
            verified = stamp;
            return true;
        }
    }

    private record Snapshot(Stamp stamp, Path module, Map<Input, Source> sources,
                            Map<Path, Source> local, Map<Input, List<Hint>> hints) {
        List<Hint> match(Path source, String hash, Map<Path, CharSequence> unsaved) throws IOException {
            Input match = null;
            for (var file : sources.entrySet()) {
                if (!file.getValue().hash.equals(hash) || !file.getValue().matches(source, file.getKey())) continue;
                if (match != null) return List.of();
                match = file.getKey();
            }
            if (match == null || !hints.containsKey(match)) return List.of();
            // An unsaved dependency can change the final program layout even if
            // this editor's own document is byte-for-byte unchanged.
            for (var dirty : unsaved.entrySet()) {
                if (dirty.getKey().equals(source)) continue;
                for (var file : sources.entrySet()) {
                    if (file.getValue().matches(dirty.getKey(), file.getKey()) &&
                        !file.getValue().hash.equals(digest(dirty.getValue()))) return List.of();
                }
            }
            // A saved change in the owner of a @CStruct can remove a propagated
            // constraint in a different module. Prefer open documents to disk.
            long remaining = BYTE_BUDGET;
            Path root = module.toRealPath();
            for (var input : local.values()) {
                if (source.equals(input.path) || unsaved.containsKey(input.path)) continue;
                Stamp current = Stamp.of(input.path);
                if (current == null || current.size() > remaining || !input.saved(root, current)) return List.of();
                remaining -= current.size();
            }
            return hints.get(match);
        }
    }

    static List<Hint> find(Path project, Path source, CharSequence text) {
        return find(project, source, text, Map::of);
    }

    static List<Hint> find(Path project, Path source, CharSequence text, Supplier<Map<Path, CharSequence>> dirty) {
        if (!source.startsWith(project) || source.getParent() == null) return List.of();
        String hash = null;
        Map<Path, CharSequence> edits = null;
        List<Hint> found = List.of();
        for (Path dir = source.getParent(); dir != null && dir.startsWith(project); dir = dir.getParent()) {
            Path results = dir.resolve("build/generated/kzig");
            if (!Files.isDirectory(results, LinkOption.NOFOLLOW_LINKS)) continue;
            try (var stream = Files.newDirectoryStream(results, "*.kzig.json")) {
                if (!results.toRealPath().startsWith(project.toRealPath())) continue;
                int count = 0;
                for (Path file : stream) {
                    if (++count > MAX_ENTRIES) return List.of();
                    Snapshot index = read(file, dir);
                    if (index == null) continue;
                    if (hash == null) hash = digest(text);
                    if (edits == null) edits = dirty.get();
                    List<Hint> match;
                    try {
                        match = index.match(source, hash, edits);
                    } catch (IOException | SecurityException stale) {
                        continue;
                    }
                    if (match.isEmpty()) continue;
                    if (!found.isEmpty() && !found.equals(match)) return List.of();
                    found = match;
                }
            } catch (IOException | SecurityException | java.nio.file.DirectoryIteratorException ignored) {
                continue;
            }
        }
        return found;
    }

    static void invalidate(Path file) {
        synchronized (CACHE) {
            Snapshot old = CACHE.remove(file);
            if (old != null) bytes -= old.stamp().size();
        }
    }

    /** Called under the IDE write action. Do not inspect the filesystem here. */
    static Set<Path> sourceChanged(Path source) {
        Set<Path> modules = new HashSet<>();
        synchronized (CACHE) {
            for (var index : CACHE.values()) {
                Source input = index.local.get(source);
                if (input != null) {
                    input.verified = null;
                    modules.add(index.module);
                }
            }
        }
        return modules;
    }

    private static Snapshot read(Path file, Path module) {
        try {
            Stamp stamp = Stamp.of(file);
            if (stamp == null) return null;
            synchronized (CACHE) {
                Snapshot known = CACHE.get(file);
                if (known != null && known.stamp().equals(stamp)) return known;
            }
            // Never hold the cache lock across file I/O or JSON parsing.
            byte[] data;
            try (var stream = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                data = stream.readNBytes(MAX_INDEX + 1);
            }
            if (data.length != stamp.size()) return null;
            JsonObject index = JsonParser.parseString(new String(data, StandardCharsets.UTF_8)).getAsJsonObject();
            if (index.get("schema").getAsInt() != 1) return null;
            var inputs = index.getAsJsonArray("sources");
            var items = index.getAsJsonArray("hints");
            if (inputs.size() > MAX_SOURCES || items.size() > MAX_HINTS) return null;
            var sources = new HashMap<Input, Source>();
            var local = new HashMap<Path, Source>();
            for (JsonElement el : inputs) {
                JsonObject input = el.getAsJsonObject();
                var key = new Input(input.get("module").getAsString(), input.get("path").getAsString());
                Path relative = Path.of(key.relative());
                if (relative.isAbsolute() || relative.startsWith("..") || !relative.equals(relative.normalize())) return null;
                Path path = null;
                if (input.has("projectPath")) {
                    String raw = input.get("projectPath").getAsString();
                    Path name = Path.of(raw);
                    if (!raw.endsWith(".kt") || raw.contains(":") || raw.contains("\\") ||
                        name.isAbsolute() || name.startsWith("..") || !name.equals(name.normalize()) ||
                        !name.endsWith(relative)) return null;
                    path = module.resolve(name);
                }
                var value = new Source(input.get("sha256").getAsString(), path);
                if (sources.put(key, value) != null) return null;
                if (path != null && (local.put(path, value) != null || local.size() > MAX_DISK_INPUTS)) return null;
            }
            var hints = new HashMap<Input, List<Hint>>();
            for (JsonElement el : items) {
                var item = el.getAsJsonObject();
                var key = new Input(item.get("module").getAsString(), item.get("source").getAsString());
                if (!sources.containsKey(key)) continue;
                String label = item.get("label").getAsString();
                String detail = item.get("detail").getAsString();
                if (label.isBlank() || label.length() > 180 || label.chars().anyMatch(Character::isISOControl)) continue;
                hints.computeIfAbsent(key, ignored -> new ArrayList<>()).add(new Hint(
                    item.get("line").getAsInt() - 1, item.get("column").getAsInt() - 1,
                    item.get("before").getAsBoolean(), label, detail.substring(0, Math.min(detail.length(), 4096))));
            }
            hints.replaceAll((key, values) -> List.copyOf(values));
            var snapshot = new Snapshot(stamp, module, Map.copyOf(sources), Map.copyOf(local), Map.copyOf(hints));
            if (!stamp.equals(Stamp.of(file))) return null;
            synchronized (CACHE) {
                invalidate(file);
                CACHE.put(file, snapshot);
                bytes += stamp.size();
                while (CACHE.size() > MAX_ENTRIES || bytes > BYTE_BUDGET) invalidate(CACHE.keySet().iterator().next());
            }
            return snapshot;
        } catch (IOException | RuntimeException invalid) {
            return null;
        }
    }

    private static String digest(CharSequence source) {
        String text = source.toString().replace("\r\n", "\n").replace('\r', '\n');
        if (text.startsWith("\uFEFF")) text = text.substring(1);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }
}
