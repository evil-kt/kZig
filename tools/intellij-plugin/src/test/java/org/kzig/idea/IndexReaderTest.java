package org.kzig.idea;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class IndexReaderTest {
    private final Path source = Path.of(System.getProperty("kzig.source"));
    private final Path fixture = Path.of(System.getProperty("kzig.fixture"));

    @Test void matchingCompilerIndexLocatesTheImplicitAnnotation() throws Exception {
        String code = Files.readString(source);
        var input = fixture.resolve("src/main/kzig/Records.kt");
        var hints = IndexReader.find(fixture, input, code);
        var implicit = hints.stream().filter(IndexReader.Hint::before).toList();
        assertEquals(1, implicit.size());
        var item = implicit.getFirst();
        assertEquals("@CStruct", item.label());
        assertEquals(6, item.line());
        assertEquals(0, item.column());
        assertTrue(item.detail().contains("records.B.a -> records.A"));
        assertTrue(item.detail().contains("id @ 4"));
        assertTrue(hints.stream().anyMatch(h -> h.detail().contains("caller-storage=")));
        assertEquals(hints, IndexReader.find(fixture, input, "\uFEFF" + code.replace("\n", "\r\n")));
        assertTrue(IndexReader.find(fixture, input, code + "\n").isEmpty());
        assertTrue(IndexReader.find(fixture, input.resolveSibling("Other.kt"), code).isEmpty());
    }

    @Test void cacheReplacementAndVfsInvalidation(@TempDir Path project) throws Exception {
        var dir = Files.createDirectories(project.resolve("build/generated/kzig"));
        var sourceFile = project.resolve("src/Records.kt");
        var index = dir.resolve("program.kzig.json");
        String text = Files.readString(source);
        String valid = Files.readString(fixture.resolve("build/generated/kzig/records.kzig.json"));
        Files.writeString(index, valid);
        var original = IndexReader.find(project, sourceFile, text);
        assertFalse(original.isEmpty());
        assertSame(original, IndexReader.find(project, sourceFile, text));
        var timestamp = Files.getLastModifiedTime(index);
        var next = Files.writeString(dir.resolve("temp"), valid.replace("12 B", "80 B"));
        Files.setLastModifiedTime(next, timestamp);
        Files.move(next, index, StandardCopyOption.REPLACE_EXISTING);
        var replaced = IndexReader.find(project, sourceFile, text);
        assertNotEquals(original, replaced);
        assertEquals(project, BuildIndexListener.origin(index.toString()));
        assertNotSame(replaced, IndexReader.find(project, sourceFile, text));
        assertNull(BuildIndexListener.origin(project.resolve("other/place.kzig.json").toString()));
        assertNull(BuildIndexListener.origin(dir.resolve("source.kt").toString()));
        Files.writeString(index, "{");
        assertTrue(IndexReader.find(project, sourceFile, text).isEmpty());
    }

    @Test void dirtyDependencyHidesSnapshot(@TempDir Path project) throws Exception {
        var dir = Files.createDirectories(project.resolve("build/generated/kzig"));
        Path src = project.resolve("src/Records.kt");
        String text = Files.readString(source);
        var json = com.google.gson.JsonParser.parseString(
            Files.readString(fixture.resolve("build/generated/kzig/records.kzig.json"))).getAsJsonObject();
        var sources = json.getAsJsonArray("sources");
        var dependency = sources.get(0).getAsJsonObject().deepCopy();
        dependency.addProperty("module", "lib");
        dependency.addProperty("path", "lib/model/Other.kt");
        sources.add(dependency);
        Files.writeString(dir.resolve("app.kzig.json"), json.toString());
        Path other = project.resolve("vendor/src/model/Other.kt");
        assertFalse(IndexReader.find(project, src, text, () -> Map.of(other, text)).isEmpty());
        assertTrue(IndexReader.find(project, src, text, () -> Map.of(other, text + " ")).isEmpty());
        assertFalse(IndexReader.find(project, src, text, () -> Map.of(project.resolve("Unrelated.kt"), "x")).isEmpty());
    }

    @Test void savedChangesInAnotherModuleInvalidateThePropagatedLayout(@TempDir Path project) throws Exception {
        var base = fixture.resolve("multi");
        for (String name : new String[] {"src/app/Packet.kt", "src/vendor/model/Header.kt", "build/generated/kzig/app.kzig.json"}) {
            var target = project.resolve(name);
            Files.createDirectories(target.getParent());
            Files.copy(base.resolve(name), target);
        }
        var header = project.resolve("src/vendor/model/Header.kt");
        var packet = project.resolve("src/app/Packet.kt");
        var code = Files.readString(header);
        var original = Files.readString(packet);
        var hints = IndexReader.find(project, header, code);
        assertTrue(hints.stream().anyMatch(h -> h.before() && h.label().equals("@CStruct")));
        assertTrue(IndexReader.find(project, header, code, () -> Map.of(packet, original + " ")).isEmpty());
        var stamp = Files.getLastModifiedTime(packet);
        Files.writeString(packet, original.replace("@CStruct", "        "));
        Files.setLastModifiedTime(packet, stamp);
        var changed = new HashSet<Path>();
        BuildIndexListener.changed(project.resolve("unrelated/Packet.kt").toString(), changed);
        assertTrue(changed.isEmpty());
        BuildIndexListener.changed(packet.toString(), changed);
        assertEquals(Set.of(project), changed);
        assertTrue(IndexReader.find(project, header, code).isEmpty(), "VFS edit with identical length and mtime");
        Files.writeString(packet, original);
        assertEquals(hints, IndexReader.find(project, header, code));
        Files.writeString(packet, original.replace("@CStruct ", ""));
        assertTrue(IndexReader.find(project, header, code).isEmpty(), "saved edit leaves obsolete @CStruct");
        Files.writeString(packet, "\uFEFF" + original.replace("\n", "\r\n"));
        assertEquals(hints, IndexReader.find(project, header, code));
        var other = project.resolve("other/model/Header.kt");
        assertTrue(IndexReader.find(project, other, code).isEmpty(), "identical suffix and content in a different folder");
        assertEquals(hints, IndexReader.find(project, header, code,
            () -> Map.of(project.resolve("unrelated/Packet.kt"), "unrelated edit")));
        Files.delete(packet);
        assertTrue(IndexReader.find(project, header, code).isEmpty());
    }

    @Test void invalidProjectPathsDoNotLocateDependencies(@TempDir Path project) throws Exception {
        var input = project.resolve("src/vendor/model/Header.kt");
        var text = Files.readString(fixture.resolve("multi/src/vendor/model/Header.kt"));
        var directory = Files.createDirectories(project.resolve("build/generated/kzig"));
        var valid = Files.readString(fixture.resolve("multi/build/generated/kzig/app.kzig.json"));
        for (String path : new String[] {"../Packet.kt", "/Packet.kt", "src/../Packet.kt", "C:/Packet.kt",
                "src/App.kt", "src\\app\\Packet.kt", "src/app/Packet.txt"}) {
            var candidate = directory.resolve("bad.kzig.json");
            Files.writeString(candidate,
                valid.replace("src/app/Packet.kt", path.replace("\\", "\\\\")));
            assertTrue(IndexReader.find(project, input, text).isEmpty(), path);
            assertTrue(IndexReader.sourceChanged(input).isEmpty(), "bad snapshot entered cache");
        }
    }

    @Test void invalidOrConflictingIndexesAreIgnored(@TempDir Path root) throws Exception {
        Path input = root.resolve("src/Records.kt");
        Path target = Files.createDirectories(root.resolve("build/generated/kzig"));
        String code = Files.readString(source);
        Files.writeString(target.resolve("bad.kzig.json"), "{\"schema\": 1,");
        assertTrue(IndexReader.find(root, input, code).isEmpty());
        String valid = Files.readString(fixture.resolve("build/generated/kzig/records.kzig.json"));
        Files.writeString(target.resolve("a.kzig.json"), valid);
        assertFalse(IndexReader.find(root, input, code).isEmpty());
        Files.writeString(target.resolve("b.kzig.json"), valid.replace("12 B", "64 B"));
        assertTrue(IndexReader.find(root, input, code).isEmpty());
        var nested = Files.createDirectories(root.resolve("src/build/generated/kzig"));
        Files.move(target.resolve("b.kzig.json"), nested.resolve("moved.kzig.json"));
        assertTrue(IndexReader.find(root, input, code).isEmpty(), "nested program uses another layout");
    }
}
