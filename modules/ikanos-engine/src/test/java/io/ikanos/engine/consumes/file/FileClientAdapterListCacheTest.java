/**
 * Copyright 2025-2026 Naftiko
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the License
 * is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express
 * or implied. See the License for the specific language governing permissions and limitations under
 * the License.
 */
package io.ikanos.engine.consumes.file;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.spec.consumes.file.FileClientSpec;
import io.ikanos.spec.util.IkanosMappers;

/**
 * The {@code list} action and the cache of the file adapter (#74): a directory listing with
 * {@code glob}, and the four refresh policies, each checked by replacing a file between calls.
 */
class FileClientAdapterListCacheTest {

    @TempDir
    Path root;

    /** A file adapter on {@link #root} with the given cache block and one operation. */
    private FileClientAdapter adapter(String cache, String path, String operation)
            throws Exception {
        String yaml = """
                type: file
                namespace: files
                location: "%s"
                %s
                resources:
                  data:
                    path: "%s"
                    operations:
                      op:
                %s
                """.formatted(root.toUri(), cache.stripTrailing(), path,
                operation.indent(8).stripTrailing());
        FileClientSpec spec = IkanosMappers.yaml().readValue(yaml, FileClientSpec.class);
        FileClientAdapter adapter = new FileClientAdapter(null, spec);
        adapter.start();
        return adapter;
    }

    private static ConsumedResult call(FileClientAdapter adapter) throws Exception {
        return adapter.prepare("op", Map.of()).invoke();
    }

    /** Replace a file's content, keeping its size, and move its modified time forward. */
    private void replace(String name, String content, int secondsLater) throws Exception {
        Path file = root.resolve(name);
        FileTime before = Files.getLastModifiedTime(file);
        Files.writeString(file, content);
        Files.setLastModifiedTime(file,
                FileTime.from(before.toInstant().plusSeconds(secondsLater)));
    }

    @Test
    void listShouldReturnTheMatchingFilesSortedByName() throws Exception {
        Path exports = Files.createDirectory(root.resolve("exports"));
        Files.writeString(exports.resolve("b.xml"), "<b/>");
        Files.writeString(exports.resolve("a.xml"), "<a/>");
        Files.writeString(exports.resolve("c.csv"), "x\n1\n");
        Files.createDirectory(exports.resolve("nested.xml"));
        FileClientAdapter adapter = adapter("", "exports", """
                action: list
                glob: "*.xml"
                """);

        JsonNode listing = call(adapter).document();

        assertEquals(2, listing.size(), listing.toString());
        JsonNode first = listing.get(0);
        assertEquals("a.xml", first.get("name").asString());
        assertEquals("exports/a.xml", first.get("path").asString());
        assertEquals(4, first.get("size").asLong());
        assertEquals("application/xml", first.get("mediaType").asString());
        assertTrue(Instant.parse(first.get("modified").asString()).isAfter(Instant.EPOCH));
    }

    @Test
    void listShouldReturnEveryFileWithoutAGlob() throws Exception {
        Path exports = Files.createDirectory(root.resolve("exports"));
        Files.writeString(exports.resolve("a.xml"), "<a/>");
        Files.writeString(exports.resolve("c.csv"), "x\n1\n");

        JsonNode listing = call(adapter("", "exports", "action: list")).document();

        assertEquals(2, listing.size(), listing.toString());
    }

    @Test
    void listShouldAnswerNotFoundForAMissingDirectory() throws Exception {
        assertEquals(404, call(adapter("", "exports", "action: list")).status());
    }

    @Test
    void adapterShouldRefuseAGlobOnARead() {
        assertThrows(IllegalArgumentException.class,
                () -> adapter("", "a.json", "glob: \"*.json\""));
    }

    @Test
    void onChangeShouldAnswerFromTheCacheWhileTheFileIsUnchanged() throws Exception {
        Files.writeString(root.resolve("a.json"), "{\"v\":1}");
        FileClientAdapter adapter = adapter("", "a.json", "description: read");

        call(adapter);
        call(adapter);

        assertEquals(1, adapter.cache().size());
        assertEquals(1, call(adapter).document().get("v").asInt());
    }

    @Test
    void onChangeShouldReadAgainOnceTheFileIsReplaced() throws Exception {
        Files.writeString(root.resolve("a.json"), "{\"v\":1}");
        FileClientAdapter adapter = adapter("", "a.json", "description: read");
        assertEquals(1, call(adapter).document().get("v").asInt());

        replace("a.json", "{\"v\":2}", 5);

        assertEquals(2, call(adapter).document().get("v").asInt());
    }

    @Test
    void onChangeShouldAnswerNotFoundOnceTheFileIsGone() throws Exception {
        Files.writeString(root.resolve("a.json"), "{\"v\":1}");
        FileClientAdapter adapter = adapter("", "a.json", "description: read");
        call(adapter);

        Files.delete(root.resolve("a.json"));

        assertEquals(404, call(adapter).status());
        assertEquals(0, adapter.cache().size());
    }

    @Test
    void ttlShouldKeepTheCachedContentUntilItExpires() throws Exception {
        Files.writeString(root.resolve("a.json"), "{\"v\":1}");
        FileClientAdapter adapter = adapter("""
                cache:
                  refresh: ttl
                  ttl: PT1H
                """, "a.json", "description: read");
        call(adapter);

        replace("a.json", "{\"v\":2}", 5);

        assertEquals(1, call(adapter).document().get("v").asInt());
    }

    @Test
    void ttlShouldReadAgainOnceTheTtlPassed() throws Exception {
        Files.writeString(root.resolve("a.json"), "{\"v\":1}");
        FileClientAdapter adapter = adapter("""
                cache:
                  refresh: ttl
                  ttl: PT0.05S
                """, "a.json", "description: read");
        call(adapter);

        replace("a.json", "{\"v\":2}", 5);
        Thread.sleep(100);

        assertEquals(2, call(adapter).document().get("v").asInt());
    }

    @Test
    void onLoadShouldReadTheFileWhenTheAdapterStartsAndNeverAgain() throws Exception {
        Files.writeString(root.resolve("a.json"), "{\"v\":1}");
        FileClientAdapter adapter = adapter("""
                cache:
                  refresh: onLoad
                """, "a.json", "description: read");
        assertEquals(1, adapter.cache().size());

        replace("a.json", "{\"v\":2}", 5);

        assertEquals(1, call(adapter).document().get("v").asInt());
    }

    @Test
    void neverShouldReadTheFileOnEveryCall() throws Exception {
        Files.writeString(root.resolve("a.json"), "{\"v\":1}");
        FileClientAdapter adapter = adapter("""
                cache:
                  refresh: never
                """, "a.json", "description: read");
        call(adapter);

        replace("a.json", "{\"v\":2}", 0);

        assertEquals(2, call(adapter).document().get("v").asInt());
        assertEquals(0, adapter.cache().size());
    }

    @Test
    void cacheShouldGiveEachCallItsOwnCopyOfTheDocument() throws Exception {
        Files.writeString(root.resolve("a.json"), "{\"v\":1}");
        FileClientAdapter adapter = adapter("", "a.json", "description: read");
        ((tools.jackson.databind.node.ObjectNode) call(adapter).document()).put("v", 9);

        assertEquals(1, call(adapter).document().get("v").asInt());
    }

    @Test
    void cacheShouldNeverKeepABinaryFile() throws Exception {
        Files.write(root.resolve("a.pdf"), new byte[] {1, 2, 3});
        FileClientAdapter adapter = adapter("", "a.pdf", "description: read");

        call(adapter);

        assertEquals(0, adapter.cache().size());
    }

    @Test
    void adapterShouldRefuseATtlPolicyWithoutATtl() {
        assertThrows(IllegalArgumentException.class, () -> adapter("""
                cache:
                  refresh: ttl
                """, "a.json", "description: read"));
    }

    @Test
    void contentCacheShouldDropTheLeastRecentlyUsedEntryPastItsBounds() {
        FileContentCache cache = new FileContentCache(2, 100);
        FileTime now = FileTime.from(Instant.now());
        for (String name : new String[] {"a", "b", "c"}) {
            cache.put(new FileContentCache.Key(Path.of(name), "op"),
                    new FileContentCache.Entry("x", null, null, "text/plain", 10, now, 0));
        }

        assertEquals(2, cache.size());
        assertNull(cache.get(new FileContentCache.Key(Path.of("a"), "op")));
    }

    @Test
    void contentCacheShouldNeverKeepAnEntryLargerThanItsBudget() {
        FileContentCache cache = new FileContentCache(10, 100);

        cache.put(new FileContentCache.Key(Path.of("big"), "op"), new FileContentCache.Entry(
                "x", null, null, "text/plain", 101, FileTime.from(Instant.now()), 0));

        assertEquals(0, cache.size());
        assertEquals(0, cache.bytes());
    }

    @Test
    void listShouldLeaveOutTheTemporaryFileOfAWriteInProgress() throws Exception {
        Path exports = Files.createDirectory(root.resolve("exports"));
        Files.writeString(exports.resolve("a.xml"), "<a/>");
        Files.writeString(exports.resolve(".a.xml.1234" + FileClientAdapter.TEMP_SUFFIX), "<");

        JsonNode listing = call(adapter("", "exports", "action: list")).document();

        assertEquals(1, listing.size(), listing.toString());
    }

    @Test
    void putShouldIgnoreAReadThatAnInvalidationOvertook() {
        FileContentCache cache = new FileContentCache();
        FileContentCache.Key key = new FileContentCache.Key(root.resolve("a.json"), "op");
        long generation = cache.generation();
        cache.invalidate(root.resolve("a.json"));

        cache.put(key, new FileContentCache.Entry("{}", null, null, "application/json", 2,
                FileTime.fromMillis(0), 0), generation);

        assertNull(cache.get(key));
    }
}
