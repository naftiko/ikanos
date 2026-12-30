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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.apache.avro.Schema;
import org.apache.avro.generic.GenericData;
import org.apache.avro.generic.GenericDatumWriter;
import org.apache.avro.generic.GenericRecord;
import org.apache.avro.io.BinaryEncoder;
import org.apache.avro.io.EncoderFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.dataformat.protobuf.ProtobufMapper;
import tools.jackson.dataformat.protobuf.schema.ProtobufSchema;
import tools.jackson.dataformat.protobuf.schema.ProtobufSchemaLoader;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.engine.util.Converter;
import io.ikanos.spec.consumes.file.FileClientSpec;
import io.ikanos.spec.util.IkanosMappers;

/**
 * The {@code read} action of the file adapter (#74): safe path resolution, the size cap, format
 * detection by extension, and one test per format of the parity table, each against the fixture
 * and the converter the HTTP adapter tests use, so that a file and the same bytes served over HTTP
 * give the same document.
 */
class FileClientAdapterReadTest {

    @TempDir
    Path root;

    /** A file adapter on {@link #root} with one resource and one operation. */
    static FileClientAdapter adapter(Path root, String path, String operation) throws Exception {
        String yaml = """
                type: file
                namespace: files
                location: "%s"
                resources:
                  data:
                    path: "%s"
                    operations:
                      read-data:
                %s
                """.formatted(root.toUri(), path,
                operation.indent(8).stripTrailing());
        FileClientSpec spec = IkanosMappers.yaml().readValue(yaml, FileClientSpec.class);
        return new FileClientAdapter(null, spec);
    }

    private ConsumedResult read(String path, String operation, Map<String, Object> parameters)
            throws Exception {
        return adapter(root, path, operation).prepare("read-data", parameters).invoke();
    }

    private ConsumedResult read(String path) throws Exception {
        return read(path, "description: read", Map.of());
    }

    private static byte[] fixture(String name) throws IOException {
        try (InputStream in = FileClientAdapterReadTest.class.getClassLoader()
                .getResourceAsStream("schemas/" + name)) {
            assertNotNull(in, name);
            return in.readAllBytes();
        }
    }

    /** Copy an HTTP converter fixture under the root, and return its text. */
    private String copy(String fixture, String as) throws IOException {
        byte[] bytes = fixture(fixture);
        Files.write(root.resolve(as), bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private void assertSameAsHttp(String format, String fixture, String as, String schema)
            throws Exception {
        String text = copy(fixture, as);
        String operation = schema == null ? "description: read"
                : "outputSchema: \"" + schema + "\"";

        ConsumedResult result = read(as, operation, Map.of());

        assertEquals(200, result.status(), result.reason());
        assertEquals(Converter.convertToJson(format, schema, text), result.document());
        assertEquals(text, result.text());
    }

    @Test
    void readShouldParseACsvFileAsTheHttpAdapterDoes() throws Exception {
        assertSameAsHttp("csv", "sample-users.csv", "users.csv", null);
    }

    @Test
    void readShouldParseATsvFileAsTheHttpAdapterDoes() throws Exception {
        assertSameAsHttp("tsv", "sample-users.tsv", "users.tsv", null);
    }

    @Test
    void readShouldParseAPsvFileAsTheHttpAdapterDoes() throws Exception {
        assertSameAsHttp("psv", "sample-users.psv", "users.psv", null);
    }

    @Test
    void readShouldParseAnXmlFileAsTheHttpAdapterDoes() throws Exception {
        assertSameAsHttp("xml", "sample-users.xml", "users.xml", null);
    }

    @Test
    void readShouldParseAYamlFileAsTheHttpAdapterDoes() throws Exception {
        assertSameAsHttp("yaml", "sample-users.yaml", "users.yml", null);
    }

    @Test
    void readShouldParseAnHtmlFileAsTheHttpAdapterDoes() throws Exception {
        assertSameAsHttp("html", "sample-products.html", "products.html", null);
    }

    @Test
    void readShouldScopeAnHtmlFileWithTheOutputSchemaSelector() throws Exception {
        assertSameAsHttp("html", "sample-products.html", "products.htm", "table");
    }

    @Test
    void readShouldParseAMarkdownFileAsTheHttpAdapterDoes() throws Exception {
        assertSameAsHttp("markdown", "sample-readme.md", "readme.md", null);
    }

    @Test
    void readShouldParseAJsonFileAsTheHttpAdapterDoes() throws Exception {
        Files.writeString(root.resolve("users.json"), "{\"users\":[{\"id\":1}]}");

        ConsumedResult result = read("users.json");

        assertEquals(1, result.document().get("users").get(0).get("id").asInt());
        assertEquals("application/json", result.mediaType());
    }

    @Test
    void readShouldParseAProtobufFileWithItsSchema() throws Exception {
        ProtobufSchema schema;
        try (InputStream proto = Converter.loadSchemaFile("schemas/test-records.proto")) {
            schema = ProtobufSchemaLoader.std.load(proto);
        }
        byte[] body = ProtobufMapper.builder().configureForJackson2().build().writer(schema)
                .writeValueAsBytes(Map.of("records", List.of(Map.of("id", "7", "title", "T",
                        "description", "D"))));
        Files.write(root.resolve("records.pb"), body);

        ConsumedResult result = read("records.pb",
                "outputSchema: \"schemas/test-records.proto\"", Map.of());

        assertEquals(200, result.status(), result.reason());
        assertEquals("7", result.document().get("records").get(0).get("id").asString());
        assertArrayEquals(body, result.bytes(1024));
    }

    @Test
    void readShouldParseAnAvroFileWithItsSchema() throws Exception {
        Schema schema;
        try (InputStream avsc = Converter.loadSchemaFile("schemas/test-records.avsc")) {
            schema = new Schema.Parser().parse(avsc);
        }
        GenericRecord item = new GenericData.Record(
                schema.getField("records").schema().getElementType());
        item.put("id", "9");
        item.put("title", "T");
        GenericRecord list = new GenericData.Record(schema);
        list.put("records", List.of(item));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        BinaryEncoder encoder = EncoderFactory.get().binaryEncoder(out, null);
        new GenericDatumWriter<GenericRecord>(schema).write(list, encoder);
        encoder.flush();
        Files.write(root.resolve("records.avro"), out.toByteArray());

        ConsumedResult result = read("records.avro",
                "outputSchema: \"schemas/test-records.avsc\"", Map.of());

        assertEquals(200, result.status(), result.reason());
        assertEquals(Converter.convertAvroToJson(new ByteArrayInputStream(out.toByteArray()),
                "schemas/test-records.avsc"), result.document());
    }

    @Test
    void readShouldPassABinaryFileThroughWithTheMediaTypeOfItsExtension() throws Exception {
        byte[] pdf = {'%', 'P', 'D', 'F', '-', '1', '.', '7', (byte) 0xE2, (byte) 0xE3};
        Files.write(root.resolve("sheet.pdf"), pdf);

        ConsumedResult result = read("sheet.pdf");

        assertTrue(result.operation().isBinary());
        assertEquals("application/pdf", result.mediaType());
        assertNull(result.document());
        assertArrayEquals(pdf, result.bytes(1024));
    }

    @Test
    void readShouldPreferTheDeclaredMediaTypeOfABinaryFile() throws Exception {
        Files.write(root.resolve("sheet.bin"), new byte[] {1, 2, 3});

        ConsumedResult result = read("sheet.bin", "outputMediaType: application/pdf", Map.of());

        assertEquals("application/pdf", result.mediaType());
    }

    @Test
    void readShouldTreatAnUnknownExtensionAsBinary() throws Exception {
        Files.write(root.resolve("data.weird"), new byte[] {1, 2, 3});

        ConsumedResult result = read("data.weird");

        assertTrue(result.operation().isBinary());
        assertEquals("application/octet-stream", result.mediaType());
    }

    @Test
    void readShouldParseTheDeclaredFormatWhateverTheExtension() throws Exception {
        Files.writeString(root.resolve("export.txt"), "sku,name\nA1,Anvil\n");

        ConsumedResult result = read("export.txt", "outputRawFormat: csv", Map.of());

        assertEquals("Anvil", result.document().get(0).get("name").asString());
    }

    @Test
    void readShouldDecodeTheDeclaredCharsetAndDelimitedDialect() throws Exception {
        Files.write(root.resolve("products.csv"), "Export\nsku;name\nA1;Cr\u00e8me\n"
                .getBytes(Charset.forName("windows-1252")));

        ConsumedResult result = read("products.csv", """
                charset: windows-1252
                delimited:
                  separator: ";"
                  skipLines: 1
                """, Map.of());

        assertEquals("Cr\u00e8me", result.document().get(0).get("name").asString());
    }

    @Test
    void readShouldFillThePathFromTheCallParameters() throws Exception {
        Files.writeString(root.resolve("products-eu.json"), "{\"region\":\"eu\"}");

        ConsumedResult result = read("products-{{region}}.json", "description: read",
                Map.of("region", "eu"));

        assertEquals("eu", result.document().get("region").asString());
    }

    @Test
    void readShouldUseTheValueOfADeclaredPathInput() throws Exception {
        Files.writeString(root.resolve("products-us.json"), "{\"region\":\"us\"}");

        ConsumedResult result = read("products-{{region}}.json", """
                inputParameters:
                  region: { in: path, value: us }
                """, Map.of());

        assertEquals("us", result.document().get("region").asString());
    }

    @Test
    void prepareShouldRefuseAPlaceholderValueThatHoldsAPathSeparatorOrDotDot() throws Exception {
        FileClientAdapter adapter = adapter(root, "products-{{region}}.json", "description: r");

        for (String value : List.of("../secret", "a/b", "a\\b", "..")) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> adapter.prepare("read-data", Map.of("region", value)), value);
            assertTrue(e.getMessage().contains("must not contain"), e.getMessage());
        }
    }

    @Test
    void prepareShouldRefuseAMissingPathParameter() throws Exception {
        FileClientAdapter adapter = adapter(root, "products-{{region}}.json", "description: r");

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> adapter.prepare("read-data", Map.of()));

        assertTrue(e.getMessage().contains("region"), e.getMessage());
    }

    @Test
    void prepareShouldRefuseAResourcePathThatLeavesTheLocation() throws Exception {
        FileClientAdapter adapter = adapter(root, "../outside.json", "description: r");

        assertThrows(IllegalArgumentException.class, () -> adapter.prepare("read-data", Map.of()));
    }

    @Test
    void readShouldRefuseASymbolicLinkThatLeavesTheLocation(@TempDir Path outside)
            throws Exception {
        Files.writeString(outside.resolve("secret.json"), "{\"secret\":true}");
        try {
            Files.createSymbolicLink(root.resolve("link.json"), outside.resolve("secret.json"));
        } catch (IOException | UnsupportedOperationException e) {
            assumeTrue(false, "symbolic links are not available here: " + e.getMessage());
        }
        FileClientAdapter adapter = adapter(root, "link.json", "description: r");

        assertThrows(IllegalArgumentException.class, () -> adapter.prepare("read-data", Map.of()));
    }

    @Test
    void readShouldAnswerNotFoundForAMissingFile() throws Exception {
        ConsumedResult result = read("missing.json");

        assertEquals(404, result.status());
        assertFalse(result.reason().contains(root.toString()), result.reason());
    }

    @Test
    void readShouldAnswerBadGatewayForAFileThatDoesNotParse() throws Exception {
        Files.writeString(root.resolve("broken.json"), "{not json");

        ConsumedResult result = read("broken.json");

        assertEquals(502, result.status());
        assertEquals("The file does not parse as json", result.reason());
    }

    @Test
    void readShouldAnswerBadGatewayForAFileLargerThanMaxSize() throws Exception {
        Files.writeString(root.resolve("big.json"), "[" + "1,".repeat(600) + "1]");

        ConsumedResult result = read("big.json", "maxSize: 1KiB", Map.of());

        assertEquals(502, result.status());
        assertEquals("The file is larger than maxSize", result.reason());
    }

    @Test
    void prepareShouldReturnNullForAnUndeclaredOperation() throws Exception {
        assertNull(adapter(root, "a.json", "description: r").prepare("other", Map.of()));
    }

    @Test
    void adapterShouldRefuseAProtobufOperationWithoutOutputSchema() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> adapter(root, "records.pb", "description: r"));

        assertTrue(e.getMessage().contains("outputSchema"), e.getMessage());
    }

    @Test
    void adapterShouldRefuseAQueryInput() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> adapter(root, "a.json", """
                        inputParameters:
                          page: { in: query }
                        """));

        assertTrue(e.getMessage().contains("path inputs only"), e.getMessage());
    }

    @Test
    void adapterShouldRefuseAnUnknownCharset() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> adapter(root, "a.csv", "charset: klingon-1"));

        assertTrue(e.getMessage().contains("klingon-1"), e.getMessage());
    }
}
