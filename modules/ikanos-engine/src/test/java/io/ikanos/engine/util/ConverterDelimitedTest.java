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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import io.ikanos.spec.consumes.DelimitedSpec;

/**
 * The {@code delimited} dialect of the shared converter (#74), which both the {@code http} and the
 * {@code file} adapters read csv, tsv and psv with.
 */
class ConverterDelimitedTest {

    private static JsonNode csv(String text, DelimitedSpec dialect) throws IOException {
        return Converter.convertToJson("csv", null, text, dialect);
    }

    @Test
    void convertToJsonShouldReadASemicolonCsvWhenTheSeparatorIsDeclared() throws IOException {
        DelimitedSpec dialect = new DelimitedSpec();
        dialect.setSeparator(";");

        JsonNode rows = csv("sku;name\nA1;Anvil, large\n", dialect);

        assertEquals(1, rows.size());
        assertEquals("Anvil, large", rows.get(0).get("name").asString());
    }

    @Test
    void convertToJsonShouldReadRowsAsArraysWhenThereIsNoHeader() throws IOException {
        DelimitedSpec dialect = new DelimitedSpec();
        dialect.setHeader(false);

        JsonNode rows = csv("A1,Anvil\nB2,Rocket\n", dialect);

        assertEquals(2, rows.size());
        assertTrue(rows.get(0).isArray(), rows.toString());
        assertEquals("Rocket", rows.get(1).get(1).asString());
    }

    @Test
    void convertToJsonShouldNameColumnsFromColumnsWhenThereIsNoHeaderRow() throws IOException {
        DelimitedSpec dialect = new DelimitedSpec();
        dialect.setColumns(List.of("sku", "name"));

        JsonNode rows = csv("A1,Anvil\nB2,Rocket\n", dialect);

        assertEquals(2, rows.size());
        assertEquals("A1", rows.get(0).get("sku").asString());
    }

    @Test
    void convertToJsonShouldRenameTheHeaderRowWhenHeaderAndColumnsAreBothDeclared()
            throws IOException {
        DelimitedSpec dialect = new DelimitedSpec();
        dialect.setHeader(true);
        dialect.setColumns(List.of("sku", "label"));

        JsonNode rows = csv("Code,Name\nA1,Anvil\n", dialect);

        assertEquals(1, rows.size());
        assertEquals("Anvil", rows.get(0).get("label").asString());
    }

    @Test
    void convertToJsonShouldSkipTheDeclaredLinesBeforeTheHeader() throws IOException {
        DelimitedSpec dialect = new DelimitedSpec();
        dialect.setSkipLines(2);

        JsonNode rows = csv("Nightly export\nGenerated 2026-12-22\nsku,name\nA1,Anvil\n",
                dialect);

        assertEquals(1, rows.size());
        assertEquals("Anvil", rows.get(0).get("name").asString());
    }

    @Test
    void convertToJsonShouldSkipCommentLinesButKeepAQuotedValueThatStartsWithTheMarker()
            throws IOException {
        DelimitedSpec dialect = new DelimitedSpec();
        dialect.setComment(";");

        JsonNode rows = csv("sku,note\n; a comment\nA1,\"first\n; not a comment\"\n", dialect);

        assertEquals(1, rows.size(), rows.toString());
        assertEquals("first\n; not a comment", rows.get(0).get("note").asString());
    }

    @Test
    void convertToJsonShouldReadTheNullValueAsJsonNull() throws IOException {
        DelimitedSpec dialect = new DelimitedSpec();
        dialect.setNullValue("NULL");

        JsonNode rows = csv("sku,price\nA1,NULL\nB2,10\n", dialect);

        assertTrue(rows.get(0).get("price").isNull(), rows.toString());
        assertEquals("10", rows.get(1).get("price").asString());
    }

    @Test
    void convertToJsonShouldReadAnEmptyValueAsNullWhenTheNullValueIsEmpty() throws IOException {
        DelimitedSpec dialect = new DelimitedSpec();
        dialect.setNullValue("");

        JsonNode rows = csv("sku,price\nA1,\n", dialect);

        assertTrue(rows.get(0).get("price").isNull(), rows.toString());
    }

    @Test
    void convertToJsonShouldTrimSpacePaddedValuesWhenTrimIsOn() throws IOException {
        DelimitedSpec dialect = new DelimitedSpec();
        dialect.setTrim(true);

        JsonNode rows = csv("sku,name\nA1  ,  Anvil\n", dialect);

        assertEquals("Anvil", rows.get(0).get("name").asString());
        assertEquals("A1", rows.get(0).get("sku").asString());
    }

    @Test
    void convertToJsonShouldReadSingleQuotedValuesWhenTheQuoteIsDeclared() throws IOException {
        DelimitedSpec dialect = new DelimitedSpec();
        dialect.setQuote("'");

        JsonNode rows = csv("sku,name\nA1,'Anvil, large'\n", dialect);

        assertEquals("Anvil, large", rows.get(0).get("name").asString());
    }

    @Test
    void convertToJsonShouldKeepQuotesAsTextWhenQuotingIsOff() throws IOException {
        DelimitedSpec dialect = new DelimitedSpec();
        dialect.setQuote("none");

        JsonNode rows = csv("sku,name\nA1,\"Anvil\"\n", dialect);

        assertEquals("\"Anvil\"", rows.get(0).get("name").asString());
    }

    @Test
    void convertToJsonShouldReadBackslashEscapedQuotesWhenTheEscapeIsDeclared()
            throws IOException {
        DelimitedSpec dialect = new DelimitedSpec();
        dialect.setEscape("\\");

        JsonNode rows = csv("sku,name\nA1,\"the \\\"best\\\" anvil\"\n", dialect);

        assertEquals("the \"best\" anvil", rows.get(0).get("name").asString());
    }

    @Test
    void convertToJsonShouldSkipBlankLinesByDefault() throws IOException {
        JsonNode rows = csv("sku,name\nA1,Anvil\n\nB2,Rocket\n", null);

        assertEquals(2, rows.size(), rows.toString());
    }

    @Test
    void convertToJsonShouldApplyTheDialectToTsvToo() throws IOException {
        DelimitedSpec dialect = new DelimitedSpec();
        dialect.setSkipLines(1);

        JsonNode rows = Converter.convertToJson("tsv", null, "banner\nsku\tname\nA1\tAnvil\n",
                dialect);

        assertEquals("Anvil", rows.get(0).get("name").asString());
    }

    @Test
    void convertToJsonShouldRefuseASeparatorOfMoreThanOneCharacter() {
        DelimitedSpec dialect = new DelimitedSpec();
        dialect.setSeparator("||");

        IOException e = assertThrows(IOException.class, () -> csv("a||b\n1||2\n", dialect));

        assertTrue(e.getMessage().contains("separator"), e.getMessage());
    }

    @Test
    void convertToJsonShouldIgnoreTheDialectForJson() throws IOException {
        DelimitedSpec dialect = new DelimitedSpec();
        dialect.setSkipLines(5);

        JsonNode doc = Converter.convertToJson("json", null, "{\"a\":1}", dialect);

        assertEquals(1, doc.get("a").asInt());
    }

    @Test
    void readDelimitedHeaderShouldReadTheFirstRecordWhenTheTextEndsInAQuotedValue()
            throws Exception {
        List<String> header = Converter.readDelimitedHeader("sku,name\nA-1,\"cut in the mi",
                ',', null);

        assertEquals(List.of("sku", "name"), header);
    }
}
