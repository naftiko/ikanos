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
package io.ikanos.engine.consumes.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.ikanos.spec.util.IkanosMappers;

/**
 * Unit tests for {@link McpParamHeaders}: reading and checking {@code x-mcp-header} annotations,
 * and the {@code Mcp-Param-*} headers a call carries (SEP-2243).
 */
class McpParamHeadersTest {

    private static final ObjectMapper JSON = IkanosMappers.json();

    private static JsonNode json(String text) {
        return JSON.readTree(text);
    }

    /** An inputSchema with one property carrying the given schema. */
    private static JsonNode oneProperty(String propertySchema) {
        return json("{\"type\":\"object\",\"properties\":{\"value\":" + propertySchema + "}}");
    }

    private static String invalidReason(String inputSchema) {
        return assertThrows(IllegalArgumentException.class,
                () -> McpParamHeaders.of(json(inputSchema))).getMessage();
    }

    @Test
    void ofShouldReturnNoneWhenNoPropertyIsAnnotated() {
        assertSame(McpParamHeaders.NONE, McpParamHeaders.of(oneProperty("{\"type\":\"string\"}")));
        assertSame(McpParamHeaders.NONE, McpParamHeaders.of(null));
    }

    @Test
    void ofShouldMapEachAnnotationToItsPropertyPath() {
        McpParamHeaders headers = McpParamHeaders.of(json("""
                {"type":"object","properties":{
                  "region":{"type":"string","x-mcp-header":"Region"},
                  "target":{"type":"object","properties":{
                    "zone":{"type":"string","x-mcp-header":"Zone"}}},
                  "query":{"type":"string"}}}"""));

        assertEquals(Map.of("Region", List.of("region"), "Zone", List.of("target", "zone")),
                headers.paths());
    }

    @ParameterizedTest
    @ValueSource(strings = {"string", "integer", "boolean"})
    void ofShouldAcceptAnAnnotationOnAPrimitiveProperty(String type) {
        assertFalse(McpParamHeaders.of(
                oneProperty("{\"type\":\"" + type + "\",\"x-mcp-header\":\"Value\"}")).isEmpty());
    }

    @Test
    void ofShouldAcceptANullablePrimitiveProperty() {
        assertFalse(McpParamHeaders.of(oneProperty(
                "{\"type\":[\"string\",\"null\"],\"x-mcp-header\":\"Value\"}")).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"number", "object", "array", "null"})
    void ofShouldRejectAnAnnotationOnANonPrimitiveOrNumberProperty(String type) {
        String reason = invalidReason("{\"type\":\"object\",\"properties\":{\"value\":{\"type\":\""
                + type + "\",\"x-mcp-header\":\"Value\"}}}");

        assertTrue(reason.contains("string, integer or boolean"), reason);
    }

    @Test
    void ofShouldRejectAnAnnotationOnAPropertyWithoutAType() {
        String reason = invalidReason(
                "{\"type\":\"object\",\"properties\":{\"value\":{\"x-mcp-header\":\"Value\"}}}");

        assertTrue(reason.contains("string, integer or boolean"), reason);
    }

    @Test
    void ofShouldRejectAnEmptyAnnotation() {
        String reason = invalidReason("{\"type\":\"object\",\"properties\":{\"value\":"
                + "{\"type\":\"string\",\"x-mcp-header\":\"\"}}}");

        assertTrue(reason.contains("is empty"), reason);
    }

    @Test
    void ofShouldRejectAnAnnotationThatIsNotAString() {
        String reason = invalidReason("{\"type\":\"object\",\"properties\":{\"value\":"
                + "{\"type\":\"string\",\"x-mcp-header\":42}}}");

        assertTrue(reason.contains("not a string"), reason);
    }

    @ParameterizedTest
    @ValueSource(strings = {"My Region", "Region:Primary", "Région", "Region\t1", "Region\r\n",
        "Region(1)", "Region/1"})
    void ofShouldRejectAnAnnotationThatIsNotAnHttpToken(String name) {
        String reason = invalidReason("{\"type\":\"object\",\"properties\":{\"value\":"
                + "{\"type\":\"string\",\"x-mcp-header\":" + JSON.writeValueAsString(name) + "}}}");

        assertTrue(reason.contains("not an HTTP token"), reason);
    }

    @ParameterizedTest
    @CsvSource({"Region,Region", "MyField,myfield"})
    void ofShouldRejectAnnotationsThatRepeatCaseInsensitively(String first, String second) {
        String reason = invalidReason("""
                {"type":"object","properties":{
                  "field1":{"type":"string","x-mcp-header":"%s"},
                  "field2":{"type":"string","x-mcp-header":"%s"}}}""".formatted(first, second));

        assertTrue(reason.contains("repeats another annotation"), reason);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"type\":\"object\",\"x-mcp-header\":\"Root\"}",
        "{\"type\":\"object\",\"properties\":{\"list\":{\"type\":\"array\",\"items\":"
                + "{\"type\":\"string\",\"x-mcp-header\":\"Item\"}}}}",
        "{\"type\":\"object\",\"oneOf\":[{\"properties\":{\"value\":"
                + "{\"type\":\"string\",\"x-mcp-header\":\"Value\"}}}]}",
        "{\"type\":\"object\",\"$defs\":{\"value\":{\"type\":\"string\",\"x-mcp-header\":\"Value\"}},"
                + "\"properties\":{\"value\":{\"$ref\":\"#/$defs/value\"}}}",
        "{\"type\":\"object\",\"if\":{\"properties\":{\"value\":"
                + "{\"type\":\"string\",\"x-mcp-header\":\"Value\"}}}}"})
    void ofShouldRejectAnAnnotationNotReachedThroughPropertiesOnly(String inputSchema) {
        String reason = invalidReason(inputSchema);

        assertTrue(reason.contains("not on a property reached through properties only"), reason);
    }

    @Test
    void ofShouldIgnoreAnXMcpHeaderKeyInsideData() {
        assertSame(McpParamHeaders.NONE, McpParamHeaders.of(json("""
                {"type":"object","properties":{"value":{"type":"object",
                  "default":{"x-mcp-header":"NotAnAnnotation"}}}}""")));
    }

    @Test
    void ofShouldAcceptAPropertyNamedLikeTheKeyword() {
        McpParamHeaders headers = McpParamHeaders.of(json("""
                {"type":"object","properties":{
                  "x-mcp-header":{"type":"string","x-mcp-header":"Odd"}}}"""));

        assertEquals(Map.of("Odd", List.of("x-mcp-header")), headers.paths());
    }

    @Test
    void headersShouldMirrorEachAnnotatedValueAndNothingElse() {
        McpParamHeaders headers = McpParamHeaders.of(json("""
                {"type":"object","properties":{
                  "region":{"type":"string","x-mcp-header":"Region"},
                  "priority":{"type":"integer","x-mcp-header":"Priority"},
                  "verbose":{"type":"boolean","x-mcp-header":"Verbose"},
                  "debug":{"type":"boolean","x-mcp-header":"Debug"},
                  "method_val":{"type":"string","x-mcp-header":"Method"},
                  "float_val":{"type":"number"},
                  "query":{"type":"string"}}}"""));

        Map<String, String> sent = headers.headers(json("""
                {"region":"us-west1","priority":42,"verbose":false,"debug":true,
                 "method_val":"test-method","float_val":3.14159,"query":"SELECT 1"}"""));

        assertEquals(Map.of("Mcp-Param-Region", "us-west1", "Mcp-Param-Priority", "42",
                "Mcp-Param-Verbose", "false", "Mcp-Param-Debug", "true",
                "Mcp-Param-Method", "test-method"), sent);
    }

    @Test
    void headersShouldOmitANullOrAbsentValue() {
        McpParamHeaders headers = McpParamHeaders.of(json("""
                {"type":"object","properties":{
                  "region":{"type":"string","x-mcp-header":"Region"},
                  "verbose":{"type":"boolean","x-mcp-header":"Verbose"},
                  "zone":{"type":"string","x-mcp-header":"Zone"}}}"""));

        Map<String, String> sent = headers.headers(json("{\"region\":\"eu\",\"verbose\":null}"));

        assertEquals(Map.of("Mcp-Param-Region", "eu"), sent);
    }

    @Test
    void headersShouldReadANestedValueAtItsPropertyPath() {
        McpParamHeaders headers = McpParamHeaders.of(json("""
                {"type":"object","properties":{"target":{"type":"object","properties":{
                  "zone":{"type":"string","x-mcp-header":"Zone"}}}}}"""));

        assertEquals(Map.of("Mcp-Param-Zone", "b"),
                headers.headers(json("{\"target\":{\"zone\":\"b\"}}")));
        assertEquals(Map.of(), headers.headers(json("{\"target\":\"not an object\"}")));
    }

    @Test
    void headersShouldSendAnEmptyStringAsAnEmptyValue() {
        McpParamHeaders headers = McpParamHeaders.of(
                oneProperty("{\"type\":\"string\",\"x-mcp-header\":\"EmptyVal\"}"));

        assertEquals(Map.of("Mcp-Param-EmptyVal", ""), headers.headers(json("{\"value\":\"\"}")));
    }

    @Test
    void headersShouldRefuseAnIntegerOutsideTheSafeRange() {
        McpParamHeaders headers = McpParamHeaders.of(
                oneProperty("{\"type\":\"integer\",\"x-mcp-header\":\"Big\"}"));

        assertThrows(McpClientException.class,
                () -> headers.headers(json("{\"value\":9007199254740992}")));
        assertEquals(Map.of("Mcp-Param-Big", "9007199254740991"),
                headers.headers(json("{\"value\":9007199254740991}")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"-9007199254740992", "-9223372036854775808",
        "-9.223372036854775808E18"})
    void headersShouldRefuseANegativeIntegerBelowTheSafeRange(String number) {
        McpParamHeaders headers = McpParamHeaders.of(
                oneProperty("{\"type\":\"integer\",\"x-mcp-header\":\"Big\"}"));

        assertThrows(McpClientException.class,
                () -> headers.headers(json("{\"value\":" + number + "}")));
    }

    @Test
    void ofShouldEscapeControlCharactersOfAnUpstreamKeyInTheReason() {
        String reason = invalidReason("{\"type\":\"object\",\"properties\":{\"a\\r\\nFORGED\":"
                + "{\"type\":\"object\",\"x-mcp-header\":\"A\"}}}");

        assertFalse(reason.contains("\r") || reason.contains("\n"), reason);
        assertTrue(reason.contains("a\\u000d\\u000aFORGED"), reason);
    }

    @Test
    void ofShouldEscapeControlCharactersOfAStrayLocationInTheReason() {
        String reason = invalidReason("{\"type\":\"object\",\"$defs\":{\"x\\ny\":"
                + "{\"type\":\"string\",\"x-mcp-header\":\"Value\"}}}");

        assertFalse(reason.contains("\n"), reason);
        assertTrue(reason.contains("/$defs/x\\u000ay"), reason);
    }

    @Test
    void printableShouldCutALongLocation() {
        String quoted = McpParamHeaders.printable("k".repeat(500));

        assertEquals("k".repeat(200) + "...", quoted);
        assertEquals("k".repeat(200), McpParamHeaders.printable("k".repeat(200)));
    }

    @ParameterizedTest
    @CsvSource({"42,42", "-7,-7", "42.0,42"})
    void formatShouldWriteAnIntegerInDecimal(String number, String expected) {
        assertEquals(expected, McpParamHeaders.format(json(number)));
    }

    @Test
    void formatShouldWriteBooleansInLowercaseAndSkipNullObjectsAndArrays() {
        assertEquals("true", McpParamHeaders.format(json("true")));
        assertEquals("false", McpParamHeaders.format(json("false")));
        assertNull(McpParamHeaders.format(json("null")));
        assertNull(McpParamHeaders.format(json("{}")));
        assertNull(McpParamHeaders.format(json("[]")));
        assertNull(McpParamHeaders.format(null));
    }

    /** The examples of the specification's Value Encoding table, and the scenario's values. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
        "us-west1|us-west1",
        "us west 1|us west 1",
        "\"\"|\"\"",
        "Hello, 世界|=?base64?SGVsbG8sIOS4lueVjA==?=",
        "\" padded \"|=?base64?IHBhZGRlZCA=?=",
        "\" us-west1\"|=?base64?IHVzLXdlc3Qx?=",
        "\"us-west1 \"|=?base64?dXMtd2VzdDEg?=",
        "=?base64?literal?=|=?base64?PT9iYXNlNjQ/bGl0ZXJhbD89?="})
    void encodeShouldBase64OnlyAValueThatIsNotHeaderSafe(String value, String expected) {
        assertEquals(expected, McpParamHeaders.encode(value));
    }

    @ParameterizedTest
    @ValueSource(strings = {"line1\nline2", "line1\r\nline2", "\tindented", "a\u0001b", "a\u007fb"})
    void encodeShouldBase64ControlCharacters(String value) {
        String encoded = McpParamHeaders.encode(value);

        assertTrue(encoded.startsWith("=?base64?") && encoded.endsWith("?="), encoded);
        assertEquals(value, new String(java.util.Base64.getDecoder()
                .decode(encoded.substring(9, encoded.length() - 2)),
                java.nio.charset.StandardCharsets.UTF_8));
    }
}
