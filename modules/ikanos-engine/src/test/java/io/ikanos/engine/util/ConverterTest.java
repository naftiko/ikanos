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
package io.ikanos.engine.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.time.Duration;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import org.restlet.data.MediaType;
import org.restlet.representation.InputRepresentation;
import org.restlet.representation.StringRepresentation;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.dataformat.protobuf.ProtobufMapper;
import tools.jackson.dataformat.protobuf.schema.ProtobufSchema;
import tools.jackson.dataformat.protobuf.schema.ProtobufSchemaLoader;
import tools.jackson.databind.node.NullNode;
import io.ikanos.spec.OutputParameterSpec;
import io.ikanos.spec.util.IkanosMappers;

public class ConverterTest {

    @TempDir
    Path tempDir;

    @Test
    public void convertToJsonShouldRejectUnsupportedFormat() {
        StringRepresentation entity =
                new StringRepresentation("{}", MediaType.APPLICATION_JSON);

        IOException error = assertThrows(IOException.class,
                () -> Converter.convertToJson("INI", null, entity));

        assertEquals("Unsupported \"INI\" format specified", error.getMessage());
    }

    @Test
    public void convertToJsonShouldRequireSchemaForProtobuf() {
        StringRepresentation entity =
                new StringRepresentation("{}", MediaType.APPLICATION_OCTET_STREAM);

        IOException error = assertThrows(IOException.class,
                () -> Converter.convertToJson("Protobuf", null, entity));

        assertEquals(
                "Protobuf format requires outputSchema to be specified in operation specification",
                error.getMessage());
    }

    @Test
    public void convertToJsonShouldRequireSchemaForProtobufWhenSchemaIsEmpty() {
        StringRepresentation entity =
                new StringRepresentation("{}", MediaType.APPLICATION_OCTET_STREAM);

        IOException error = assertThrows(IOException.class,
                () -> Converter.convertToJson("Protobuf", "", entity));

        assertEquals(
                "Protobuf format requires outputSchema to be specified in operation specification",
                error.getMessage());
    }

    @Test
    public void convertToJsonShouldRequireSchemaForAvro() {
        StringRepresentation entity =
                new StringRepresentation("{}", MediaType.APPLICATION_OCTET_STREAM);

        IOException error = assertThrows(IOException.class,
                () -> Converter.convertToJson("Avro", "", entity));

        assertEquals("Avro format requires outputSchema to be specified in operation specification",
                error.getMessage());
    }

    @Test
    public void loadSchemaFileShouldPreferLocalFileAndSupportClasspathFallback() throws Exception {
        Path localSchema = tempDir.resolve("local-schema.avsc");
        Files.writeString(localSchema, "{\"type\":\"record\",\"name\":\"Local\",\"fields\":[]}");

        try (InputStream local = Converter.loadSchemaFile(localSchema.toString())) {
            assertNotNull(local);
            assertEquals('{', new String(local.readAllBytes(), StandardCharsets.UTF_8).charAt(0));
        }

        try (InputStream classpath = Converter.loadSchemaFile("schemas/test-records.avsc")) {
            assertNotNull(classpath);
            String content = new String(classpath.readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(true, content.contains("record"));
        }
    }

    @Test
    public void applyMaxLengthIfNeededShouldTruncateAndIgnoreInvalidLengths() throws Exception {
        OutputParameterSpec truncatedSpec = new OutputParameterSpec();
        truncatedSpec.setMaxLength("5");

        JsonNode truncated = Converter.applyMaxLengthIfNeeded(truncatedSpec,
                IkanosMappers.json().readTree("\"abcdefgh\""));
        assertEquals("abcde", truncated.asString());

        OutputParameterSpec invalidSpec = new OutputParameterSpec();
        invalidSpec.setMaxLength("abc");

        JsonNode untouched = Converter.applyMaxLengthIfNeeded(invalidSpec,
                IkanosMappers.json().readTree("\"abcdefgh\""));
        assertEquals("abcdefgh", untouched.asString());
    }

    @Test
    public void jsonPathExtractShouldSupportMissingPathsAndPropertiesWithSpaces() throws Exception {
        JsonNode root = IkanosMappers.json().readTree("""
                {
                  "user details": {
                    "contact email": "alice@example.com"
                  }
                }
                """);

        JsonNode value = Converter.jsonPathExtract(root,
                "$['user details']['contact email']");
        JsonNode missing = Converter.jsonPathExtract(root, "$.missing.field");

        assertEquals("alice@example.com", value.asString());
        assertEquals(true, missing.isNull());
        assertEquals("$.['user details'].email",
                Converter.fixJsonPathWithSpaces("$.user details.email"));
    }

    @Test
    public void convertHtmlAndMarkdownShouldProduceSameTableContract() throws Exception {
        String html = """
                <table>
                  <thead>
                    <tr><th>Name</th><th>Price</th><th>Stock</th></tr>
                  </thead>
                  <tbody>
                    <tr><td>Widget</td><td>$42</td><td>150</td></tr>
                    <tr><td>Gadget</td><td>$99</td><td>30</td></tr>
                  </tbody>
                </table>
                """;

        String markdown = """
                | Name | Price | Stock |
                |------|-------|-------|
                | Widget | $42 | 150 |
                | Gadget | $99 | 30 |
                """;

        JsonNode htmlRoot = Converter.convertHtmlToJson(new StringReader(html), null);
        JsonNode markdownRoot = Converter.convertMarkdownToJson(new StringReader(markdown));

        assertEquals(htmlRoot.get("tables"), markdownRoot.get("tables"));
        assertEquals("$42", htmlRoot.get("tables").get(0).get(0).get("Price").asString());
    }

    @Test
    public void convertHtmlToJsonShouldApplyCssSelectorScoping() throws Exception {
        String html = """
                <div>
                  <table class="ignored">
                    <tr><th>Name</th><th>Stock</th></tr>
                    <tr><td>Ignored</td><td>0</td></tr>
                  </table>
                  <table class="products">
                    <tr><th>Name</th><th>Stock</th></tr>
                    <tr><td>Kept</td><td>42</td></tr>
                  </table>
                </div>
                """;

        JsonNode root = Converter.convertHtmlToJson(new StringReader(html), "table.products");

        assertEquals(1, root.get("tables").size());
        assertEquals("Kept", root.get("tables").get(0).get(0).get("Name").asString());
    }

    @Test
    public void convertHtmlToJsonShouldKeepValuesUnderTheirOwnHeaderAcrossARowspan()
            throws Exception {
        String html = """
                <table>
                  <thead>
                    <tr><th>Region</th><th>Quarter</th><th>Revenue</th></tr>
                  </thead>
                  <tbody>
                    <tr><td rowspan="2">North</td><td>Q1</td><td>100</td></tr>
                    <tr><td>Q2</td><td>200</td></tr>
                  </tbody>
                </table>
                """;

        JsonNode root = Converter.convertHtmlToJson(new StringReader(html), null);

        JsonNode secondRow = root.get("tables").get(0).get(1);
        assertEquals("North", secondRow.get("Region").asString());
        assertEquals("Q2", secondRow.get("Quarter").asString());
        assertEquals("200", secondRow.get("Revenue").asString());
    }

    @Test
    public void convertHtmlToJsonShouldKeepValuesUnderTheirOwnHeaderAfterAColspan()
            throws Exception {
        String html = """
                <table>
                  <thead>
                    <tr><th>Item</th><th>Q1</th><th>Q2</th><th>Total</th></tr>
                  </thead>
                  <tbody>
                    <tr><td>Widget</td><td colspan="2">10</td><td>10</td></tr>
                  </tbody>
                </table>
                """;

        JsonNode root = Converter.convertHtmlToJson(new StringReader(html), null);

        JsonNode row = root.get("tables").get(0).get(0);
        assertEquals("Widget", row.get("Item").asString());
        assertEquals("10", row.get("Q1").asString());
        assertEquals("", row.get("Q2").asString());
        assertEquals("10", row.get("Total").asString());
    }

    @Test
    public void convertHtmlToJsonShouldCoverEveryColumnOfACellWithBothSpans() throws Exception {
        String html = """
                <table>
                  <thead>
                    <tr><th>A</th><th>B</th><th>C</th><th>D</th></tr>
                  </thead>
                  <tbody>
                    <tr><td rowspan="2" colspan="2">X</td><td>c1</td><td>d1</td></tr>
                    <tr><td>c2</td><td>d2</td></tr>
                  </tbody>
                </table>
                """;

        JsonNode root = Converter.convertHtmlToJson(new StringReader(html), null);

        JsonNode secondRow = root.get("tables").get(0).get(1);
        assertEquals("X", secondRow.get("A").asString());
        assertEquals("", secondRow.get("B").asString());
        assertEquals("c2", secondRow.get("C").asString());
        assertEquals("d2", secondRow.get("D").asString());
    }

    @Test
    public void convertHtmlToJsonShouldNameAGroupedColumnWithBothOfItsHeaderLevels()
            throws Exception {
        String html = """
                <table>
                  <thead>
                    <tr><th rowspan="2">Region</th><th colspan="2">Sales</th></tr>
                    <tr><th>Q1</th><th>Q2</th></tr>
                  </thead>
                  <tbody>
                    <tr><td>North</td><td>100</td><td>200</td></tr>
                  </tbody>
                </table>
                """;

        JsonNode root = Converter.convertHtmlToJson(new StringReader(html), null);

        JsonNode row = root.get("tables").get(0).get(0);
        assertEquals("North", row.get("Region").asString());
        assertEquals("100", row.get("Sales Q1").asString());
        assertEquals("200", row.get("Sales Q2").asString());
    }

    @Test
    public void convertHtmlToJsonShouldKeepEveryValueOfAGroupedColumnWithoutALevelBelow()
            throws Exception {
        String html = """
                <table>
                  <thead>
                    <tr><th>Region</th><th colspan="2">Sales</th></tr>
                  </thead>
                  <tbody>
                    <tr><td>North</td><td>100</td><td>200</td></tr>
                  </tbody>
                </table>
                """;

        JsonNode root = Converter.convertHtmlToJson(new StringReader(html), null);

        JsonNode row = root.get("tables").get(0).get(0);
        assertEquals("North", row.get("Region").asString());
        assertEquals("100", row.get("Sales").asString());
        assertEquals("200", row.get("Sales 2").asString());
    }

    @Test
    public void convertHtmlToJsonShouldNumberColumnsThatWouldShareAHeaderName() throws Exception {
        String html = """
                <table>
                  <thead>
                    <tr><th>Item</th><th>Amount</th><th>Amount</th></tr>
                  </thead>
                  <tbody>
                    <tr><td>Widget</td><td>10</td><td>20</td></tr>
                  </tbody>
                </table>
                """;

        JsonNode root = Converter.convertHtmlToJson(new StringReader(html), null);

        JsonNode row = root.get("tables").get(0).get(0);
        assertEquals("Widget", row.get("Item").asString());
        assertEquals("10", row.get("Amount").asString());
        assertEquals("20", row.get("Amount 2").asString());
    }

    @Test
    public void convertHtmlToJsonShouldNotNumberAColumnOntoANameAnotherColumnAlreadyHas()
            throws Exception {
        String html = """
                <table>
                  <thead>
                    <tr><th>Amount</th><th>Amount 2</th><th>Amount</th></tr>
                  </thead>
                  <tbody>
                    <tr><td>10</td><td>20</td><td>30</td></tr>
                  </tbody>
                </table>
                """;

        JsonNode root = Converter.convertHtmlToJson(new StringReader(html), null);

        JsonNode row = root.get("tables").get(0).get(0);
        assertEquals(3, row.size());
        assertEquals("10", row.get("Amount").asString());
        assertEquals("20", row.get("Amount 2").asString());
        assertEquals("30", row.get("Amount 3").asString());
    }

    @Test
    public void convertHtmlToJsonShouldNameColumnsFromAHeaderRowWithAnEmptyCornerCell()
            throws Exception {
        String html = """
                <table>
                  <tr><td></td><th>Q1</th><th>Q2</th></tr>
                  <tr><td>North</td><td>100</td><td>200</td></tr>
                </table>
                """;

        JsonNode root = Converter.convertHtmlToJson(new StringReader(html), null);

        JsonNode row = root.get("tables").get(0).get(0);
        assertEquals("North", row.get("").asString());
        assertEquals("100", row.get("Q1").asString());
        assertEquals("200", row.get("Q2").asString());
    }

    @Test
    public void convertHtmlToJsonShouldKeepAGroupedColumnAlignedBehindACornerCell()
            throws Exception {
        String html = """
                <table>
                  <thead>
                    <tr><td rowspan="2"></td><th colspan="2">Sales</th></tr>
                    <tr><th>Q1</th><th>Q2</th></tr>
                  </thead>
                  <tbody>
                    <tr><td>North</td><td>100</td><td>200</td></tr>
                  </tbody>
                </table>
                """;

        JsonNode root = Converter.convertHtmlToJson(new StringReader(html), null);

        JsonNode row = root.get("tables").get(0).get(0);
        assertEquals("100", row.get("Sales Q1").asString());
        assertEquals("200", row.get("Sales Q2").asString());
    }

    @Test
    public void convertHtmlToJsonShouldNotReadASectionRowBelowAFlatHeaderAsASecondLevel()
            throws Exception {
        String html = """
                <table>
                  <tr><th>Country</th><th>Q1</th><th>Q2</th></tr>
                  <tr><th colspan="3">Europe</th></tr>
                  <tr><td>France</td><td>1</td><td>2</td></tr>
                </table>
                """;

        JsonNode root = Converter.convertHtmlToJson(new StringReader(html), null);

        JsonNode row = root.get("tables").get(0).get(0);
        assertEquals("France", row.get("Country").asString());
        assertEquals("1", row.get("Q1").asString());
        assertEquals("2", row.get("Q2").asString());
    }

    @Test
    public void convertHtmlToJsonShouldNotReadASectionRowBelowAGroupedHeaderAsASecondLevel()
            throws Exception {
        String html = """
                <table>
                  <tr><th>Country</th><th colspan="2">Sales</th></tr>
                  <tr><th colspan="3">Europe</th></tr>
                  <tr><td>France</td><td>1</td><td>2</td></tr>
                </table>
                """;

        JsonNode root = Converter.convertHtmlToJson(new StringReader(html), null);

        JsonNode row = root.get("tables").get(0).get(0);
        assertEquals("France", row.get("Country").asString());
        assertEquals("1", row.get("Sales").asString());
        assertEquals("2", row.get("Sales 2").asString());
    }

    @Test
    public void convertHtmlToJsonShouldReadASecondLevelThatStartsWithAnEmptyCornerCell()
            throws Exception {
        String html = """
                <table>
                  <thead>
                    <tr><td></td><th colspan="2">Sales</th></tr>
                    <tr><td></td><th>Q1</th><th>Q2</th></tr>
                  </thead>
                  <tbody>
                    <tr><td>North</td><td>1</td><td>2</td></tr>
                  </tbody>
                </table>
                """;

        JsonNode root = Converter.convertHtmlToJson(new StringReader(html), null);

        JsonNode row = root.get("tables").get(0).get(0);
        assertEquals("North", row.get("").asString());
        assertEquals("1", row.get("Sales Q1").asString());
        assertEquals("2", row.get("Sales Q2").asString());
    }

    @Test
    public void convertHtmlToJsonShouldBoundTheHeaderLevelsThatNameAColumn() throws Exception {
        String html = "<table>" + "<tr><th colspan=\"2\">ab</th></tr>".repeat(50)
                + "<tr><td>1</td><td>2</td></tr></table>";

        JsonNode root = Converter.convertHtmlToJson(new StringReader(html), null);

        JsonNode row = root.get("tables").get(0).get(0);
        String eightLevels = String.join(" ", Collections.nCopies(8, "ab"));
        assertEquals("1", row.get(eightLevels).asString());
        assertEquals("2", row.get(eightLevels + " 2").asString());
    }

    @Test
    public void convertHtmlToJsonShouldNotReadAOneColumnSectionRowBelowAGroupedHeaderAsALevel()
            throws Exception {
        String html = """
                <table>
                  <tr><th>Name</th><th colspan="2">Contact</th></tr>
                  <tr><th>Team A</th></tr>
                  <tr><td>Bob</td><td>x</td><td>y</td></tr>
                </table>
                """;

        JsonNode root = Converter.convertHtmlToJson(new StringReader(html), null);

        JsonNode row = root.get("tables").get(0).get(0);
        assertEquals("Bob", row.get("Name").asString());
        assertEquals("x", row.get("Contact").asString());
        assertEquals("y", row.get("Contact 2").asString());
    }

    @Test
    public void convertHtmlToJsonShouldReadTheLabelRowBelowANarrowBlankCorner() throws Exception {
        String html = """
                <table>
                  <thead>
                    <tr><th></th><th colspan="2">Sales</th></tr>
                    <tr><th>Region</th><th>Q1</th><th>Q2</th></tr>
                  </thead>
                  <tbody>
                    <tr><td>North</td><td>1</td><td>2</td></tr>
                  </tbody>
                </table>
                """;

        JsonNode root = Converter.convertHtmlToJson(new StringReader(html), null);

        JsonNode row = root.get("tables").get(0).get(0);
        assertEquals("North", row.get("Region").asString());
        assertEquals("1", row.get("Sales Q1").asString());
        assertEquals("2", row.get("Sales Q2").asString());
    }

    @Test
    public void convertHtmlToJsonShouldNotReadASectionRowBelowABlankSpacerRowAsALevel()
            throws Exception {
        String html = """
                <table>
                  <tr><th>Country</th><th colspan="2">Sales</th></tr>
                  <tr><th colspan="3"></th></tr>
                  <tr><th colspan="3">Europe</th></tr>
                  <tr><td>France</td><td>1</td><td>2</td></tr>
                </table>
                """;

        JsonNode root = Converter.convertHtmlToJson(new StringReader(html), null);

        JsonNode row = root.get("tables").get(0).get(0);
        assertEquals("France", row.get("Country").asString());
        assertEquals("1", row.get("Sales").asString());
        assertEquals("2", row.get("Sales 2").asString());
    }

    @Test
    public void convertHtmlToJsonShouldBoundTheTotalLengthOfTheHeaderNames() throws Exception {
        String html = "<table><tr><th colspan=\"1000\">" + "a".repeat(1024)
                + "</th></tr><tr><td>1</td></tr></table>";

        JsonNode root = Converter.convertHtmlToJson(new StringReader(html), null);

        JsonNode row = root.get("tables").get(0).get(0);
        int total = 0;
        for (String name : row.propertyNames()) {
            total += name.length();
        }
        assertEquals(1000, row.size());
        assertTrue(total <= 64 * 1024 + 1000 * " 1000".length(), "header names too long: " + total);
    }

    @Test
    public void convertHtmlToJsonShouldNotCutAHeaderNameInsideACharacter() throws Exception {
        String html = "<table><tr><th>" + "a".repeat(1023) + "😀</th></tr>"
                + "<tr><td>1</td></tr></table>";

        JsonNode root = Converter.convertHtmlToJson(new StringReader(html), null);

        String name = root.get("tables").get(0).get(0).propertyNames().iterator().next();
        assertTrue(!Character.isHighSurrogate(name.charAt(name.length() - 1)),
                "header name ends inside a surrogate pair");
    }

    @Test
    public void convertHtmlToJsonShouldBoundTheLengthOfAHeaderNameAWideCellRepeats()
            throws Exception {
        String html = "<table><tr><th colspan=\"1000\">" + "a".repeat(100_000)
                + "</th></tr><tr><td>1</td></tr></table>";

        JsonNode root = assertTimeoutPreemptively(Duration.ofSeconds(10),
                () -> Converter.convertHtmlToJson(new StringReader(html), null));

        JsonNode row = root.get("tables").get(0).get(0);
        assertEquals(1000, row.size());
        for (String name : row.propertyNames()) {
            assertTrue(name.length() <= 1024 + " 1000".length(), "header name too long");
        }
    }

    @Test
    public void convertHtmlToJsonShouldBoundTheColumnsThatWideHeaderCellsName() throws Exception {
        String html = "<table><tr>" + "<th colspan=\"1000\">x</th>".repeat(20)
                + "</tr><tr><td>1</td></tr></table>";

        JsonNode root = assertTimeoutPreemptively(Duration.ofSeconds(10),
                () -> Converter.convertHtmlToJson(new StringReader(html), null));

        JsonNode row = root.get("tables").get(0).get(0);
        assertEquals(1000, row.size());
        assertEquals("1", row.get("x").asString());
        assertEquals("", row.get("x 1000").asString());
    }

    @Test
    public void uniqueHeadersShouldNumberManyRepeatsOfOneNameInLinearTime() {
        List<String> headers = assertTimeoutPreemptively(Duration.ofSeconds(5),
                () -> Converter.uniqueHeaders(Collections.nCopies(50_000, "x")));

        assertEquals(50_000, new HashSet<>(headers).size());
        assertEquals("x 50000", headers.get(49_999));
    }

    @Test
    public void convertHtmlToJsonShouldTreatANonPositiveOrNonNumericSpanAsOne() throws Exception {
        String html = """
                <table>
                  <thead>
                    <tr><th>A</th><th>B</th><th>C</th></tr>
                  </thead>
                  <tbody>
                    <tr><td colspan="abc">a</td><td rowspan="-2">b</td><td>c</td></tr>
                  </tbody>
                </table>
                """;

        JsonNode root = Converter.convertHtmlToJson(new StringReader(html), null);

        JsonNode row = root.get("tables").get(0).get(0);
        assertEquals("a", row.get("A").asString());
        assertEquals("b", row.get("B").asString());
        assertEquals("c", row.get("C").asString());
    }

    @Test
    public void convertHtmlToJsonShouldNotBuildAGridWiderThanTheHeaders() throws Exception {
        // The row size is clamped before the mapping, so the output alone cannot show it: assert the
        // grid itself, since an unclamped colspan would allocate one entry per unit of the attribute.
        String html = """
                <table>
                  <thead><tr><th>Item</th><th>Q1</th><th>Q2</th></tr></thead>
                  <tbody><tr><td>Widget</td><td colspan="100000">10</td><td>20</td></tr></tbody>
                </table>
                """;

        Element rowElement = Jsoup.parseBodyFragment(html).select("tbody tr").first();
        List<Element> dataRows = List.of(rowElement);

        List<List<String>> grid = Converter.expandMergedCells(dataRows, 3);

        assertEquals(1, grid.size());
        assertEquals(3, grid.get(0).size());
        assertEquals("Widget", grid.get(0).get(0));
        assertEquals("10", grid.get(0).get(1));
    }

    @Test
    public void convertMarkdownToJsonShouldExtractFrontMatterTablesAndSections() throws Exception {
        String markdown = """
                ---
                title: Release Notes
                version: 2.1.0
                ---

                ## Overview
                This **release** introduces [new features](https://example.com).

                | Feature | Status |
                |---------|--------|
                | Search  | GA     |
                """;

        JsonNode root = Converter.convertMarkdownToJson(new StringReader(markdown));

        assertEquals("Release Notes", root.get("frontMatter").get("title").asString());
        assertEquals("2.1.0", root.get("frontMatter").get("version").asString());
        assertEquals("GA", root.get("tables").get(0).get(0).get("Status").asString());
        assertEquals("Overview", root.get("sections").get(0).get("heading").asString());
        assertEquals("This release introduces new features.",
                root.get("sections").get(0).get("content").asString());
    }

    @Test
    public void convertToJsonShouldSupportHtmlAndMarkdownFormats() throws Exception {
        StringRepresentation htmlEntity =
                new StringRepresentation("<table><tr><th>Name</th></tr><tr><td>Alice</td></tr></table>",
                        MediaType.TEXT_HTML);
        StringRepresentation markdownEntity =
                new StringRepresentation("| Name | Role |\n|------|------|\n| Alice | User |",
                        MediaType.TEXT_PLAIN);

        JsonNode htmlRoot = Converter.convertToJson("html", null, htmlEntity);
        JsonNode markdownRoot = Converter.convertToJson("markdown", null, markdownEntity);

        assertEquals("Alice", htmlRoot.get("tables").get(0).get(0).get("Name").asString());
        assertEquals("Alice", markdownRoot.get("tables").get(0).get(0).get("Name").asString());
    }

    @Test
    public void convertDelimitedToJsonShouldParseTabSeparatedValues() throws Exception {
        String tsv = "id\tname\temail\n1\tAlice Smith\talice@example.com\n2\tBob Johnson\tbob@example.com\n";
        JsonNode root = Converter.convertDelimitedToJson(new StringReader(tsv), '\t');

        assertEquals(2, root.size());
        assertEquals("1", root.get(0).get("id").asString());
        assertEquals("Alice Smith", root.get(0).get("name").asString());
        assertEquals("alice@example.com", root.get(0).get("email").asString());
        assertEquals("Bob Johnson", root.get(1).get("name").asString());
    }

    @Test
    public void convertDelimitedToJsonShouldParsePipeSeparatedValues() throws Exception {
        String psv = "id|name|email\n1|Alice Smith|alice@example.com\n2|Bob Johnson|bob@example.com\n";
        JsonNode root = Converter.convertDelimitedToJson(new StringReader(psv), '|');

        assertEquals(2, root.size());
        assertEquals("1", root.get(0).get("id").asString());
        assertEquals("Alice Smith", root.get(0).get("name").asString());
        assertEquals("Bob Johnson", root.get(1).get("name").asString());
    }

    @Test
    public void convertToJsonShouldRouteTsvAndPsvFormats() throws Exception {
        StringRepresentation tsvEntity =
                new StringRepresentation("id\tname\n1\tAlice\n", MediaType.TEXT_PLAIN);
        StringRepresentation psvEntity =
                new StringRepresentation("id|name\n1|Alice\n", MediaType.TEXT_PLAIN);

        JsonNode tsvRoot = Converter.convertToJson("tsv", null, tsvEntity);
        JsonNode psvRoot = Converter.convertToJson("psv", null, psvEntity);

        assertEquals("Alice", tsvRoot.get(0).get("name").asString());
        assertEquals("Alice", psvRoot.get(0).get("name").asString());
    }

    @Test
    public void convertCsvToJsonShouldDelegateToDelimited() throws Exception {
        String csv = "id,name\n1,Alice\n";
        JsonNode root = Converter.convertCsvToJson(new StringReader(csv));

        assertEquals(1, root.size());
        assertEquals("Alice", root.get(0).get("name").asString());
    }

    @Test
    public void convertToJsonShouldSupportJsonWhenFormatIsNull() throws Exception {
        StringRepresentation entity =
                new StringRepresentation("{\"status\":\"ok\"}", MediaType.APPLICATION_JSON);

        JsonNode root = Converter.convertToJson(null, null, entity);

        assertEquals("ok", root.get("status").asString());
    }

    @Test
    public void convertToJsonShouldSupportExplicitJsonFormat() throws Exception {
        StringRepresentation entity =
                new StringRepresentation("{\"status\":\"ok\",\"count\":2}",
                        MediaType.APPLICATION_JSON);

        JsonNode root = Converter.convertToJson("JSON", null, entity);

        assertEquals("ok", root.get("status").asString());
        assertEquals(2, root.get("count").asInt());
    }

    @Test
    public void convertToJsonShouldSupportXmlYamlAndCsvFormats() throws Exception {
        StringRepresentation xmlEntity =
                new StringRepresentation("<root><name>Alice</name></root>", MediaType.APPLICATION_XML);
        JsonNode xml = Converter.convertToJson("XML", null, xmlEntity);
        assertEquals("Alice", xml.get("name").asString());

        StringRepresentation yamlEntity = new StringRepresentation("name: Alice\nage: 42\n",
                MediaType.valueOf("application/yaml"));
        JsonNode yaml = Converter.convertToJson("YAML", null, yamlEntity);
        assertEquals("Alice", yaml.get("name").asString());
        assertEquals(42, yaml.get("age").asInt());

        StringRepresentation csvEntity =
                new StringRepresentation("name,age\nAlice,42\nBob,39\n", MediaType.TEXT_CSV);
        JsonNode csv = Converter.convertToJson("CSV", null, csvEntity);
        assertTrue(csv.isArray());
        assertEquals("Alice", csv.get(0).get("name").asString());
        assertEquals("39", csv.get(1).get("age").asString());
    }

    @Test
    public void convertProtobufToJsonShouldWrapMissingSchemaAsIOException() {
        ByteArrayInputStream payload = new ByteArrayInputStream(new byte[] {1, 2, 3});

        IOException error = assertThrows(IOException.class,
                () -> Converter.convertProtobufToJson(payload, "schemas/does-not-exist.proto"));

        assertTrue(error.getMessage().contains("Failed to deserialize Protocol Buffer"));
        assertTrue(error.getMessage().contains("Proto schema file not found"));
    }

    @Test
    public void convertAvroToJsonShouldWrapMissingSchemaAsIOException() {
        ByteArrayInputStream payload = new ByteArrayInputStream(new byte[] {1, 2, 3});

        IOException error = assertThrows(IOException.class,
                () -> Converter.convertAvroToJson(payload, "schemas/does-not-exist.avsc"));

        assertTrue(error.getMessage().contains("Failed to deserialize Avro data"));
        assertTrue(error.getMessage().contains("Avro schema file not found"));
    }

    @Test
    public void loadSchemaFileShouldReturnNullWhenSchemaCannotBeFound() throws Exception {
        InputStream stream = Converter.loadSchemaFile("schemas/does-not-exist.any");
        assertEquals(null, stream);
    }

    @Test
    public void jsonPathExtractShouldHandleRootSelectorsAndEmptyMapping() throws Exception {
        ObjectMapper mapper = IkanosMappers.json();
        JsonNode root = mapper.readTree("{\"a\":1}");

        assertEquals(root, Converter.jsonPathExtract(root, "$"));
        assertEquals(root, Converter.jsonPathExtract(root, "$."));
        assertEquals(NullNode.instance, Converter.jsonPathExtract(root, ""));
        assertEquals(NullNode.instance, Converter.jsonPathExtract(root, null));
        assertEquals(NullNode.instance, Converter.jsonPathExtract(null, "$"));
    }

    @Test
    public void applyMaxLengthIfNeededShouldHandleNullSpecAndNonTextualValues() throws Exception {
        ObjectMapper mapper = IkanosMappers.json();
        JsonNode numberNode = mapper.readTree("123");
        JsonNode textNode = mapper.readTree("\"hello\"");

        assertEquals(numberNode, Converter.applyMaxLengthIfNeeded(new OutputParameterSpec(),
                numberNode));
        assertEquals(textNode, Converter.applyMaxLengthIfNeeded(null, textNode));
        assertEquals(NullNode.instance,
                Converter.applyMaxLengthIfNeeded(new OutputParameterSpec(), NullNode.instance));
    }

    @Test
    public void fixJsonPathWithSpacesShouldLeaveMappingsWithoutSpacesUntouched() {
        assertEquals(null, Converter.fixJsonPathWithSpaces(null));
        assertEquals("$.user.email", Converter.fixJsonPathWithSpaces("$.user.email"));
    }

    @Test
    public void convertHtmlToJsonShouldSkipRowsContainingThElements() throws Exception {
        String html = """
                <table>
                  <tr><th>Name</th><th>Price</th></tr>
                  <tr><th>Widget</th><td>$42</td></tr>
                  <tr><td>Gadget</td><td>$99</td></tr>
                </table>
                """;

        JsonNode root = Converter.convertHtmlToJson(new StringReader(html), null);

        assertEquals(1, root.get("tables").get(0).size());
        assertEquals("Gadget", root.get("tables").get(0).get(0).get("Name").asString());
    }

    @Test
    public void convertMarkdownToJsonShouldFilterSectionsByHeadingPrefix() throws Exception {
        String markdown = """
                ## Overview
                General introduction.

                ## API Reference
                Details about the API.

                ## API Usage
                How to use the API.
                """;

        JsonNode root = Converter.convertMarkdownToJson(new StringReader(markdown), "API");

        assertEquals(2, root.get("sections").size());
        assertEquals("API Reference", root.get("sections").get(0).get("heading").asString());
        assertEquals("API Usage", root.get("sections").get(1).get("heading").asString());
    }

    @Test
    public void convertMarkdownToJsonWithNullFilterShouldReturnAllSections() throws Exception {
        String markdown = """
                ## First
                Content one.

                ## Second
                Content two.
                """;

        JsonNode root = Converter.convertMarkdownToJson(new StringReader(markdown), null);

        assertEquals(2, root.get("sections").size());
    }

    @Test
    public void convertHtmlToJsonShouldNotFlattenANestedTableIntoTheOuterRows() throws Exception {
        String html = """
                <table>
                  <thead>
                    <tr><th>Name</th><th>Detail</th><th>Price</th></tr>
                  </thead>
                  <tbody>
                    <tr>
                      <td>Widget</td>
                      <td><table><tbody><tr><td>color</td><td>red</td></tr></tbody></table></td>
                      <td>9.99</td>
                    </tr>
                    <tr><td>Gadget</td><td>-</td><td>19.99</td></tr>
                  </tbody>
                </table>
                """;

        JsonNode root = Converter.convertHtmlToJson(new StringReader(html), "table");

        JsonNode outer = root.get("tables").get(0);
        assertEquals(2, outer.size());
        assertEquals("Widget", outer.get(0).get("Name").asString());
        assertEquals("9.99", outer.get(0).get("Price").asString());
        assertEquals("19.99", outer.get(1).get("Price").asString());
    }

    @Test
    public void convertHtmlToJsonShouldSkipOnlyRowsWhoseOwnCellsAreHeaders() throws Exception {
        String html = """
                <table>
                  <thead>
                    <tr><th>Name</th><th>Detail</th></tr>
                  </thead>
                  <tbody>
                    <tr>
                      <td>Widget</td>
                      <td><table><thead><tr><th>key</th></tr></thead>
                          <tbody><tr><td>color</td></tr></tbody></table></td>
                    </tr>
                    <tr><td>Gadget</td><td>-</td></tr>
                  </tbody>
                </table>
                """;

        JsonNode root = Converter.convertHtmlToJson(new StringReader(html), "table");

        JsonNode outer = root.get("tables").get(0);
        assertEquals(2, outer.size());
        assertEquals("Widget", outer.get(0).get("Name").asString());
        assertEquals("Gadget", outer.get(1).get("Name").asString());

        // The nested header must not reach the host's column names.
        assertEquals(2, outer.get(0).size());
        assertNull(outer.get(0).get("key"));
    }

    @Test
    public void convertToJsonShouldReadAJsonBodyThatStartsWithAByteOrderMark() throws Exception {
        JsonNode root = Converter.convertToJson("JSON", null, "\uFEFF{\"id\":1}");

        assertEquals(1, root.get("id").asInt());
    }

    @Test
    public void convertToJsonFromRepresentationShouldReadAJsonBodyThatStartsWithAByteOrderMark()
            throws Exception {
        StringRepresentation entity =
                new StringRepresentation("\uFEFF{\"id\":1}", MediaType.APPLICATION_JSON);

        JsonNode root = Converter.convertToJson("JSON", null, entity);

        assertEquals(1, root.get("id").asInt());
    }

    @Test
    public void convertToJsonShouldNotPutALeadingByteOrderMarkInTheFirstColumnName()
            throws Exception {
        JsonNode root = Converter.convertToJson("CSV", null, "\uFEFFid,name\n1,Alice\n");

        assertTrue(root.get(0).has("id"), root.get(0).toString());
        assertEquals("1", root.get(0).get("id").asString());
    }

    @Test
    public void convertToJsonShouldDropALeadingByteOrderMarkBeforeAPsvBody() throws Exception {
        JsonNode root = Converter.convertToJson("PSV", null, "\uFEFFid|name\n1|Alice\n");

        assertTrue(root.get(0).has("id"), root.get(0).toString());
    }

    @Test
    public void convertToJsonShouldReadFrontMatterBehindALeadingByteOrderMark() throws Exception {
        JsonNode root =
                Converter.convertToJson("MARKDOWN", null, "\uFEFF---\ntitle: T\n---\n\nBody\n");

        assertEquals("T", root.get("frontMatter").get("title").asString());
    }

    @Test
    public void convertToJsonFromRepresentationShouldStillDecodeABinaryBody()
            throws Exception {
        // The text formats read the representation's reader, which consumes the representation's
        // stream: the binary formats must keep getting a live stream, so this pins that they are
        // not routed through the reader.
        try (InputStream protoFile = Converter.loadSchemaFile("schemas/test-records.proto")) {
            ProtobufSchema schema = ProtobufSchemaLoader.std.load(protoFile);
            ProtobufMapper mapper = ProtobufMapper.builder().configureForJackson2().build();
            byte[] body = mapper.writer(schema).writeValueAsBytes(
                    Map.of("records", List.of(Map.of(
                            "id", "7", "title", "a title", "description", "a description"))));

            InputRepresentation entity = new InputRepresentation(
                    new ByteArrayInputStream(body), MediaType.APPLICATION_OCTET_STREAM);

            JsonNode root = Converter.convertToJson("PROTOBUF", "schemas/test-records.proto", entity);

            assertEquals("7", root.get("records").get(0).get("id").asString());
            assertEquals("a title", root.get("records").get(0).get("title").asString());
        }
    }

    /**
     * Every JSONPath read shares one mapper and one configuration (#919): many threads reading at
     * once, as the requests of a loaded server do, each get their own node's values, including
     * through the bracket-notation retry for a property with a space.
     */
    @Test
    public void jsonPathExtractShouldReadCorrectlyFromManyThreadsAtOnce() throws Exception {
        ObjectMapper mapper = IkanosMappers.json();
        int threads = 16;
        int reads = 2_000;
        java.util.concurrent.ExecutorService pool =
                java.util.concurrent.Executors.newFixedThreadPool(threads);
        try {
            List<java.util.concurrent.Future<Integer>> results = new java.util.ArrayList<>();
            for (int t = 0; t < threads; t++) {
                int id = t;
                results.add(pool.submit(() -> {
                    JsonNode root = mapper.readTree(
                            "{\"ship\":{\"name\":\"Ship " + id + "\",\"home port\":\"Port " + id + "\"}}");
                    int matched = 0;
                    for (int i = 0; i < reads; i++) {
                        if (("Ship " + id).equals(
                                Converter.jsonPathExtract(root, "$.ship.name").asString())
                                && ("Port " + id).equals(Converter
                                        .jsonPathExtract(root, "$.ship.home port").asString())) {
                            matched++;
                        }
                    }
                    return matched;
                }));
            }
            for (java.util.concurrent.Future<Integer> result : results) {
                assertEquals(reads, result.get());
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
