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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import io.ikanos.Capability;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.consumes.file.FileClientSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * The {@code write} and {@code append} actions of the file adapter (#74): each text format is
 * written from a {@code json} body and read back with a {@code read} operation on the same file,
 * so that what a write puts in a file is what a read returns.
 */
class FileClientAdapterWriteTest {

    private static final String ROWS = """
            body:
              type: json
              data:
                - sku: "A-1"
                  name: "Anchor, small"
                  price: 12.5
                - sku: "B-2"
                  name: "Buoy"
                  price: 30
            """;

    @TempDir
    Path root;

    /** A file adapter on {@link #root} with a {@code put} and a {@code get} on one path. */
    private FileClientAdapter adapter(String path, String put, String get) throws Exception {
        String yaml = """
                type: file
                namespace: files
                location: "%s"
                resources:
                  data:
                    path: "%s"
                    operations:
                      put:
                %s
                      get:
                %s
                """.formatted(root.toUri(), path, put.indent(8).stripTrailing(),
                get.indent(8).stripTrailing());
        FileClientSpec spec = IkanosMappers.yaml().readValue(yaml, FileClientSpec.class);
        return new FileClientAdapter(null, spec);
    }

    private static ConsumedResult call(FileClientAdapter adapter, String operation,
            Map<String, Object> parameters) throws Exception {
        return adapter.prepare(operation, parameters).invoke();
    }

    private JsonNode writeThenRead(String file, String options) throws Exception {
        FileClientAdapter adapter = adapter(file, "action: write\n" + options + ROWS,
                "action: read\n" + options);
        ConsumedResult written = call(adapter, "put", Map.of());
        assertEquals(200, written.status(), written.reason());
        return call(adapter, "get", Map.of()).document();
    }

    @Test
    void writeShouldReadBackTheSameRowsWhenTheFileIsCsv() throws Exception {
        JsonNode rows = writeThenRead("products.csv", "");

        assertEquals("Anchor, small", rows.get(0).get("name").asString());
        assertEquals("30", rows.get(1).get("price").asString());
        assertEquals("sku,name,price\nA-1,\"Anchor, small\",12.5\nB-2,Buoy,30\n",
                Files.readString(root.resolve("products.csv")));
    }

    @Test
    void writeShouldHonorTheDelimitedDialectWhenDeclared() throws Exception {
        JsonNode rows = writeThenRead("products.csv", """
                delimited:
                  separator: ";"
                """);

        assertEquals("Anchor, small", rows.get(0).get("name").asString());
        assertEquals("sku;name;price\nA-1;Anchor, small;12.5\nB-2;Buoy;30\n",
                Files.readString(root.resolve("products.csv")));
    }

    @Test
    void writeShouldReadBackTheSameRowsWhenTheFileIsTsv() throws Exception {
        assertEquals("B-2", writeThenRead("products.tsv", "").get(1).get("sku").asString());
    }

    @Test
    void writeShouldReadBackTheSameRowsWhenTheFileIsPsv() throws Exception {
        assertEquals("B-2", writeThenRead("products.psv", "").get(1).get("sku").asString());
    }

    @Test
    void writeShouldReadBackTheSameDocumentWhenTheFileIsJson() throws Exception {
        JsonNode rows = writeThenRead("products.json", "");

        assertEquals(30, rows.get(1).get("price").asInt());
    }

    @Test
    void writeShouldReadBackTheSameDocumentWhenTheFileIsYaml() throws Exception {
        JsonNode rows = writeThenRead("products.yaml", "");

        assertEquals("Anchor, small", rows.get(0).get("name").asString());
    }

    @Test
    void writeShouldWrapTheDocumentInARootElementWhenTheFileIsXml() throws Exception {
        FileClientAdapter adapter = adapter("order.xml", """
                action: write
                body:
                  type: json
                  data:
                    id: "{{id}}"
                    total: 42
                """, "action: read");
        call(adapter, "put", Map.of("id", "o-7"));

        JsonNode order = call(adapter, "get", Map.of()).document();

        assertEquals("o-7", order.get("id").asString());
        assertEquals("42", order.get("total").asString());
        assertEquals(true, Files.readString(root.resolve("order.xml")).startsWith("<root>"));
    }

    @Test
    void writeShouldEncodeTheTextInTheDeclaredCharset() throws Exception {
        FileClientAdapter adapter = adapter("note.txt", """
                action: write
                charset: windows-1252
                body:
                  type: text
                  data: "Caf\u00e9 {{name}}"
                """, "action: read");

        call(adapter, "put", Map.of("name", "Nord"));

        assertArrayEquals("Caf\u00e9 Nord".getBytes(Charset.forName("windows-1252")),
                Files.readAllBytes(root.resolve("note.txt")));
    }

    @Test
    void writeShouldPutTheDecodedBytesWhenTheBodyIsBinary() throws Exception {
        byte[] pdf = {'%', 'P', 'D', 'F', 0, 1, 2, (byte) 0xff};
        FileClientAdapter adapter = adapter("{{name}}.pdf", """
                action: write
                body:
                  type: binary
                  data: "{{content}}"
                """, "action: read");

        ConsumedResult result = call(adapter, "put", Map.of("name", "sheet",
                "content", Base64.getEncoder().encodeToString(pdf)));

        assertEquals("sheet.pdf", result.document().get("path").asString());
        assertEquals(pdf.length, result.document().get("size").asInt());
        assertArrayEquals(pdf, Files.readAllBytes(root.resolve("sheet.pdf")));
    }

    @Test
    void writeShouldReplaceTheFileWithoutLeavingATemporaryFile() throws Exception {
        Files.writeString(root.resolve("note.txt"), "a much longer previous content");
        FileClientAdapter adapter = adapter("note.txt", """
                action: write
                body: "new"
                """, "action: read");

        call(adapter, "put", Map.of());

        assertEquals("new", Files.readString(root.resolve("note.txt")));
        try (var files = Files.list(root)) {
            assertEquals(1, files.count());
        }
    }

    @Test
    void writeShouldCreateMissingDirectoriesUnderTheLocation() throws Exception {
        FileClientAdapter adapter = adapter("exports/2026/report.txt", """
                action: write
                body: "done"
                """, "action: read");

        call(adapter, "put", Map.of());

        assertEquals("done", Files.readString(root.resolve("exports/2026/report.txt")));
    }

    @Test
    void writeShouldAnswer413WhenTheFileWouldBeLargerThanMaxSize() throws Exception {
        FileClientAdapter adapter = adapter("note.txt", """
                action: write
                maxSize: 4B
                body: "too long"
                """, "action: read");

        ConsumedResult result = call(adapter, "put", Map.of());

        assertEquals(413, result.status());
        assertFalse(Files.exists(root.resolve("note.txt")));
    }

    @Test
    void writeShouldLeaveNoDirectoryBehindWhenItIsRefused() throws Exception {
        FileClientAdapter adapter = adapter("exports/2026/note.txt", """
                action: write
                maxSize: 4B
                body: "too long"
                """, "action: read");

        assertEquals(413, call(adapter, "put", Map.of()).status());

        assertFalse(Files.exists(root.resolve("exports")));
    }

    @Test
    void writeShouldWriteThroughALinkToAFileUnderTheLocation() throws Exception {
        Path target = root.resolve("v2.txt");
        Files.writeString(target, "old");
        try {
            Files.createSymbolicLink(root.resolve("current.txt"), target);
        } catch (UnsupportedOperationException | java.io.IOException e) {
            assumeTrue(false, "symbolic links are not available here");
        }
        FileClientAdapter adapter = adapter("current.txt", """
                action: write
                body: "new"
                """, "action: read");

        assertEquals(200, call(adapter, "put", Map.of()).status());

        assertTrue(Files.isSymbolicLink(root.resolve("current.txt")));
        assertEquals("new", Files.readString(target));
    }

    @Test
    void writeShouldAnswer404WhenTheLocationDoesNotExist() throws Exception {
        FileClientAdapter adapter = adapter("note.txt", """
                action: write
                body: "x"
                """, "action: read");
        Files.delete(root);

        assertEquals(404, call(adapter, "put", Map.of()).status());
    }

    @Test
    void writeShouldRefuseALinkedDirectoryThatLeavesTheLocation(@TempDir Path outside)
            throws Exception {
        try {
            Files.createSymbolicLink(root.resolve("out"), outside);
        } catch (UnsupportedOperationException | java.io.IOException e) {
            assumeTrue(false, "symbolic links are not available here");
        }
        FileClientAdapter adapter = adapter("out/{{name}}.txt", """
                action: write
                body: "x"
                """, "action: read");

        try {
            ConsumedResult result = call(adapter, "put", Map.of("name", "a"));
            assertFalse(result.isSuccessful());
        } catch (IllegalArgumentException e) {
            // refused while the path is resolved: as good
        }

        assertFalse(Files.exists(outside.resolve("a.txt")));
    }

    @Test
    void writeShouldDropTheCachedContentOfTheFile() throws Exception {
        Files.writeString(root.resolve("note.json"), "{\"v\":1}");
        FileClientAdapter adapter = adapter("note.json", """
                action: write
                body: '{"v":2}'
                """, "action: read");
        assertEquals(1, call(adapter, "get", Map.of()).document().get("v").asInt());

        call(adapter, "put", Map.of());

        assertEquals(2, call(adapter, "get", Map.of()).document().get("v").asInt());
    }

    @Test
    void appendShouldAddRowsWithoutASecondHeader() throws Exception {
        Files.writeString(root.resolve("orders.csv"), "price,sku\n1,Z-0");
        FileClientAdapter adapter = adapter("orders.csv", """
                action: append
                body:
                  type: json
                  data:
                    sku: "{{sku}}"
                    price: 5
                """, "action: read");

        call(adapter, "put", Map.of("sku", "A-1"));
        call(adapter, "put", Map.of("sku", "B-2"));

        assertEquals("price,sku\n1,Z-0\n5,A-1\n5,B-2\n",
                Files.readString(root.resolve("orders.csv")));
    }

    @Test
    void appendShouldWriteTheHeaderWhenTheFileIsNew() throws Exception {
        FileClientAdapter adapter = adapter("orders.csv", "action: append\n" + ROWS,
                "action: read");

        call(adapter, "put", Map.of());

        assertEquals(2, call(adapter, "get", Map.of()).document().size());
    }

    @Test
    void appendShouldAddTheTextAsIsWhenTheBodyIsText() throws Exception {
        Files.writeString(root.resolve("log.txt"), "a\n");
        FileClientAdapter adapter = adapter("log.txt", """
                action: append
                body:
                  type: text
                  data: "{{line}}\\n"
                """, "action: read");

        call(adapter, "put", Map.of("line", "b"));

        assertEquals("a\nb\n", Files.readString(root.resolve("log.txt"), StandardCharsets.UTF_8));
    }

    @Test
    void appendShouldKeepTheByteOrderOfAUtf16File() throws Exception {
        Path log = root.resolve("log.txt");
        Files.write(log, "a\n".getBytes(StandardCharsets.UTF_16LE));
        byte[] marked = new byte[2 + (int) Files.size(log)];
        marked[0] = (byte) 0xFF;
        marked[1] = (byte) 0xFE;
        System.arraycopy(Files.readAllBytes(log), 0, marked, 2, marked.length - 2);
        Files.write(log, marked);
        FileClientAdapter adapter = adapter("log.txt", """
                action: append
                charset: UTF-16
                body:
                  type: text
                  data: "{{line}}\\n"
                """, "action: read");

        call(adapter, "put", Map.of("line", "b"));

        byte[] text = "a\nb\n".getBytes(StandardCharsets.UTF_16LE);
        byte[] expected = new byte[2 + text.length];
        expected[0] = (byte) 0xFF;
        expected[1] = (byte) 0xFE;
        System.arraycopy(text, 0, expected, 2, text.length);
        assertArrayEquals(expected, Files.readAllBytes(log));
    }

    @Test
    void appendShouldAddRowsWithoutABlankLineWhenTheFileIsUtf16Le() throws Exception {
        byte[] head = "sku,qty\nA-1,1\n".getBytes(StandardCharsets.UTF_16LE);
        byte[] marked = new byte[2 + head.length];
        marked[0] = (byte) 0xFF;
        marked[1] = (byte) 0xFE;
        System.arraycopy(head, 0, marked, 2, head.length);
        Files.write(root.resolve("orders.csv"), marked);
        FileClientAdapter adapter = adapter("orders.csv", """
                action: append
                charset: UTF-16
                body:
                  type: json
                  data:
                    sku: "B-2"
                    qty: 2
                """, "action: read");

        call(adapter, "put", Map.of());

        byte[] text = "sku,qty\nA-1,1\nB-2,2\n".getBytes(StandardCharsets.UTF_16LE);
        byte[] expected = new byte[2 + text.length];
        expected[0] = (byte) 0xFF;
        expected[1] = (byte) 0xFE;
        System.arraycopy(text, 0, expected, 2, text.length);
        assertArrayEquals(expected, Files.readAllBytes(root.resolve("orders.csv")));
    }

    @Test
    void appendShouldQuoteAFirstValueThatStartsWithTheCommentCharacter() throws Exception {
        Files.writeString(root.resolve("orders.csv"), "sku,qty\nA-1,1\n");
        FileClientAdapter adapter = adapter("orders.csv", """
                action: append
                delimited:
                  comment: "#"
                body:
                  type: json
                  data:
                    sku: "#2"
                    qty: 2
                """, """
                action: read
                delimited:
                  comment: "#"
                """);

        call(adapter, "put", Map.of());

        JsonNode rows = call(adapter, "get", Map.of()).document();
        assertEquals(2, rows.size());
        assertEquals("#2", rows.get(1).get("sku").asString());
    }

    @Test
    void appendShouldAnswer413WhenTheFileWouldGrowPastMaxSize() throws Exception {
        Files.writeString(root.resolve("log.txt"), "1234");
        FileClientAdapter adapter = adapter("log.txt", """
                action: append
                maxSize: 5B
                body: "56"
                """, "action: read");

        assertEquals(413, call(adapter, "put", Map.of()).status());
        assertEquals("1234", Files.readString(root.resolve("log.txt")));
    }

    @Test
    void prepareShouldRefuseABodyPlaceholderWithoutAValue() throws Exception {
        FileClientAdapter adapter = adapter("log.txt", """
                action: write
                body: "{{missing}}"
                """, "action: read");

        assertThrows(IllegalArgumentException.class, () -> adapter.prepare("put", Map.of()));
    }

    @Test
    void isWriteOperationShouldBeTrueForWriteAndAppendOnly() throws Exception {
        FileClientAdapter adapter = adapter("log.txt", """
                action: append
                body: "x"
                """, "action: read");

        assertEquals(true, adapter.isWriteOperation("put"));
        assertFalse(adapter.isWriteOperation("get"));
    }

    @Test
    void constructorShouldRefuseAJsonBodyForAnHtmlFile() {
        assertThrows(IllegalArgumentException.class, () -> adapter("page.html", """
                action: write
                body:
                  type: json
                  data: {a: 1}
                """, "action: read"));
    }

    @Test
    void constructorShouldRefuseAJsonBodyAppendedToAJsonFile() {
        assertThrows(IllegalArgumentException.class, () -> adapter("items.json", """
                action: append
                body:
                  type: json
                  data: {a: 1}
                """, "action: read"));
    }

    @Test
    void constructorShouldRefuseAFormBody() {
        assertThrows(IllegalArgumentException.class, () -> adapter("items.txt", """
                action: write
                body:
                  type: formUrlEncoded
                  data: {a: 1}
                """, "action: read"));
    }

    @Test
    void constructorShouldRefuseAWriteWithoutABody() {
        assertThrows(IllegalArgumentException.class,
                () -> adapter("items.txt", "action: write", "action: read"));
    }

    @Test
    void appendShouldRefuseALinkThatLeadsNowhere(@TempDir Path outside) throws Exception {
        Path target = outside.resolve("created.csv");
        try {
            Files.createSymbolicLink(root.resolve("orders.csv"), target);
        } catch (UnsupportedOperationException | java.io.IOException e) {
            assumeTrue(false, "symbolic links are not available here");
        }
        FileClientAdapter adapter = adapter("orders.csv", """
                action: append
                body: "x"
                """, "action: read");

        ConsumedResult result = call(adapter, "put", Map.of());

        assertEquals(409, result.status());
        assertFalse(Files.exists(target));
    }

    @Test
    void writeShouldKeepThePermissionsOfTheFileItReplaces() throws Exception {
        Path note = root.resolve("note.txt");
        Files.writeString(note, "old");
        assumeTrue(Files.getFileAttributeView(note,
                java.nio.file.attribute.PosixFileAttributeView.class) != null,
                "POSIX permissions are not available here");
        var shared = java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--");
        Files.setPosixFilePermissions(note, shared);
        FileClientAdapter adapter = adapter("note.txt", """
                action: write
                body: "new"
                """, "action: read");

        call(adapter, "put", Map.of());

        assertEquals(shared, Files.getPosixFilePermissions(note));
    }

    @Test
    void constructorShouldRefuseAPathWithCharactersAFileNameCannotHold() {
        assertThrows(IllegalArgumentException.class, () -> adapter("Sales Report.csv", """
                action: write
                body: "x"
                """, "action: read"));
    }

    @Test
    void capabilityShouldRefuseAReadOnlyToolThatReachesAnAppend() throws Exception {
        String yaml = """
                ikanos: "%s"
                capability:
                  consumes:
                    - type: file
                      namespace: files
                      location: "%s"
                      resources:
                        log:
                          path: "log.txt"
                          operations:
                            add-line:
                              action: append
                              body: "{{line}}"
                  exposes:
                    - type: mcp
                      port: 0
                      namespace: files-mcp
                      tools:
                        add-line:
                          description: "Add a line"
                          hints:
                            readOnly: true
                          inputParameters:
                            line:
                              type: string
                              description: "The line"
                          call: files.add-line
                """.formatted(VersionHelper.getSchemaVersion(), root.toUri());
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(yaml, IkanosSpec.class);

        Exception refused = assertThrows(Exception.class, () -> new Capability(spec));

        assertTrue(String.valueOf(refused.getMessage()).contains("add-line"),
                refused.getMessage());
    }
}
