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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.restlet.ext.mcp.McpProtocol;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.ikanos.engine.consumes.Freshness;
import io.ikanos.engine.util.OperationStepExecutor.BinarySizeExceededException;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.mcp.McpClientSpec;
import io.ikanos.spec.util.IkanosMappers;

/**
 * What a consumed MCP resource read or prompt get gives a step ({@link McpReadResult}), what a
 * server card gives the adapter ({@link McpServerCards}), and how a read's URI and the era are
 * chosen ({@link McpClientAdapter}).
 */
class McpClientReadsTest {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final ObjectMapper YAML = IkanosMappers.yaml();

    private static McpReadResult read(String result) throws Exception {
        return McpReadResult.resource(null, JSON.readTree(result), System.currentTimeMillis());
    }

    @Test
    void documentShouldParseASingleJsonContent() throws Exception {
        McpReadResult result = read("""
                {"contents":[{"uri":"a://1","mimeType":"application/json","text":"{\\"n\\":1}"}]}""");

        assertEquals(1, result.document().path("n").asInt());
        assertEquals("application/json", result.mediaType());
    }

    @Test
    void documentShouldBeTheContentsWhenTheSingleContentIsNotJson() throws Exception {
        McpReadResult result = read("""
                {"contents":[{"uri":"a://1","mimeType":"text/plain","text":"hello"}]}""");

        JsonNode document = result.document();
        assertTrue(document.isArray(), document.toString());
        assertEquals("hello", document.path(0).path("text").asString());
        assertEquals("hello", result.text());
    }

    @Test
    void documentShouldBeTheContentsWhenThereAreSeveral() throws Exception {
        McpReadResult result = read("""
                {"contents":[{"uri":"a://1","mimeType":"application/json","text":"{}"},\
                {"uri":"a://2","mimeType":"application/json","text":"{}"}]}""");

        assertEquals(2, result.document().size());
        assertEquals("application/json", result.mediaType());
    }

    @Test
    void documentShouldBeTheMessagesOfAPrompt() throws Exception {
        McpReadResult result = McpReadResult.prompt(null, JSON.readTree("""
                {"messages":[{"role":"user","content":{"type":"text","text":"hi"}}]}"""));

        assertFalse(result.isResource());
        assertEquals("user", result.document().path(0).path("role").asString());
        assertEquals(Freshness.UNKNOWN, result.freshness());
    }

    @Test
    void bytesShouldDecodeASingleBlob() throws Exception {
        McpReadResult result = read("""
                {"contents":[{"uri":"a://1","mimeType":"image/png","blob":"AQID"}]}""");

        assertEquals(3, result.bytes(10).length);
    }

    @Test
    void requireBlobsWithinShouldRefuseBlobsLargerThanTheCapTogether() throws Exception {
        McpReadResult result = read("""
                {"contents":[{"uri":"a://1","blob":"AQID"},{"uri":"a://2","blob":"AQ=="},
                 {"uri":"a://3","text":"ignored"}]}""");

        // 3 + 1 decoded bytes
        result.requireBlobsWithin(4);
        BinarySizeExceededException error = assertThrows(BinarySizeExceededException.class,
                () -> result.requireBlobsWithin(3));
        assertEquals(4, error.getSizeBytes());
    }

    @Test
    void decodedSizeShouldDeductThePadding() {
        assertEquals(3, McpReadResult.decodedSize("AQID"));
        assertEquals(2, McpReadResult.decodedSize("AQI="));
        assertEquals(1, McpReadResult.decodedSize("AQ=="));
        assertEquals(0, McpReadResult.decodedSize(""));
    }

    @Test
    void freshnessShouldCarryTheUpstreamTtlAndScope() throws Exception {
        McpReadResult result = read("""
                {"contents":[],"ttlMs":60000,"cacheScope":"private"}""");

        Freshness freshness = result.freshness();
        assertTrue(freshness.ttlMs() > 59000 && freshness.ttlMs() <= 60000, freshness.toString());
        assertTrue(freshness.privateOnly());
        assertFalse(result.hasBody());
    }

    @Test
    void parseShouldTakeTheFirstStreamableHttpRemote() {
        McpServerCards.Card card = McpServerCards.parse("ns", "https://h/card", """
                {"remotes":[{"type":"sse","url":"https://h/sse"},
                 {"type":"streamable-http","url":"https://h/mcp",
                  "supportedProtocolVersions":["2025-11-25"],
                  "headers":[{"name":"Authorization","isRequired":true}]}]}""");

        assertEquals("https://h/mcp", card.endpoint());
        assertEquals(List.of("2025-11-25"), card.versions());
        assertTrue(card.asksForCredential());
    }

    @Test
    void parseShouldRefuseARemoteUrlWithVariables() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> McpServerCards.parse("ns", "https://h/card", """
                        {"remotes":[{"type":"streamable-http","url":"https://{tenant}.h/mcp"}]}"""));

        assertTrue(error.getMessage().contains("declare endpoint"), error.getMessage());
    }

    @Test
    void parseShouldRefuseAPlainHttpRemoteOutsideLocalhost() {
        assertThrows(IllegalArgumentException.class,
                () -> McpServerCards.parse("ns", "https://h/card", """
                        {"remotes":[{"type":"streamable-http","url":"http://h/mcp"}]}"""));
    }

    @Test
    void parseShouldRefuseACardWithoutAStreamableHttpRemote() {
        assertThrows(IllegalArgumentException.class,
                () -> McpServerCards.parse("ns", "https://h/card", "{\"remotes\":[]}"));
    }

    @Test
    void encodeShouldEncodeAllButUnreservedCharacters() {
        assertEquals("a-b_c.d~e", McpClientAdapter.encode("a-b_c.d~e"));
        assertEquals("a%2Fb%20c", McpClientAdapter.encode("a/b c"));
        assertEquals("100%25", McpClientAdapter.encode("100%"));
        assertEquals("%C3%A9", McpClientAdapter.encode("\u00e9"));
    }

    @Test
    void decodeShouldDecodeValidEscapesOnlySoAValueIsNeverEncodedTwice() {
        assertEquals("a b", McpClientAdapter.decode("a%20b"));
        assertEquals("%zz", McpClientAdapter.decode("%zz"));
        assertEquals("a%20b", McpClientAdapter.encode(McpClientAdapter.decode("a%20b")));
        assertEquals("\u00e9", McpClientAdapter.decode("%C3%A9"));
    }

    @Test
    void isDotSegmentShouldFindADotSegmentAnywhereInTheValue() {
        assertTrue(McpClientAdapter.isDotSegment(".."));
        assertTrue(McpClientAdapter.isDotSegment("."));
        assertTrue(McpClientAdapter.isDotSegment(McpClientAdapter.decode("..%2Fsecrets")));
        assertTrue(McpClientAdapter.isDotSegment(McpClientAdapter.decode("%2e%2e")));
        assertTrue(McpClientAdapter.isDotSegment("a/../b"));
        assertFalse(McpClientAdapter.isDotSegment("..."));
        assertFalse(McpClientAdapter.isDotSegment("v1.2"));
    }

    @Test
    void sameOriginShouldCompareSchemeHostAndPort() {
        assertTrue(McpClientAdapter.sameOrigin("https://h/mcp", "https://H:443/card.json"));
        assertFalse(McpClientAdapter.sameOrigin("https://other/mcp", "https://h/card.json"));
        assertFalse(McpClientAdapter.sameOrigin("https://h:8443/mcp", "https://h/card.json"));
        assertFalse(McpClientAdapter.sameOrigin("http://h/mcp", "https://h/card.json"));
    }

    @Test
    void boundedShouldRefuseACardLargerThanTheLimit() {
        byte[] big = new byte[McpServerCards.MAX_CARD_BYTES + 1];

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> McpServerCards.bounded(new java.io.ByteArrayInputStream(big), "ns",
                        "https://h/card"));

        assertTrue(error.getMessage().contains("larger than"), error.getMessage());
    }

    @Test
    void matchesTemplateShouldMatchOneSegmentPerVariable() {
        assertTrue(McpClientAdapter.matchesTemplate("invoices://{id}", "invoices://INV-1"));
        assertFalse(McpClientAdapter.matchesTemplate("invoices://{id}", "invoices://a/b"));
        assertFalse(McpClientAdapter.matchesTemplate("invoices://all", "invoices://all"));
    }

    private static McpClientSpec spec(String protocolVersion) throws Exception {
        return (McpClientSpec) YAML.readValue("""
                type: mcp
                namespace: up
                endpoint: https://h/mcp
                protocolVersion: %s
                tools:
                  t: { description: T }
                """.formatted(protocolVersion), ClientSpec.class);
    }

    @Test
    void protocolShouldFollowTheDeclaredEra() throws Exception {
        assertEquals(McpProtocol.MODERN_VERSION,
                McpClientAdapter.protocol(spec("modern"), null));
        assertEquals(McpProtocol.VERSION, McpClientAdapter.protocol(spec("legacy"), null));
        assertEquals(McpProtocol.AUTO, McpClientAdapter.protocol(spec("auto"), null));
    }

    @Test
    void protocolShouldTakeTheEraOfTheCardWhenAuto() throws Exception {
        McpServerCards.Card legacyOnly =
                new McpServerCards.Card("https://h/mcp", List.of("2025-11-25"), false);
        McpServerCards.Card both = new McpServerCards.Card("https://h/mcp",
                List.of("2025-11-25", McpProtocol.MODERN_VERSION), false);

        assertEquals(McpProtocol.VERSION, McpClientAdapter.protocol(spec("auto"), legacyOnly));
        assertEquals(McpProtocol.MODERN_VERSION, McpClientAdapter.protocol(spec("auto"), both));
        assertEquals(McpProtocol.MODERN_VERSION,
                McpClientAdapter.protocol(spec("modern"), legacyOnly));
    }

    @Test
    void protocolShouldProbeWhenTheCardListsOnlyAnEarlierLegacyRevision() throws Exception {
        McpServerCards.Card earlier =
                new McpServerCards.Card("https://h/mcp", List.of("2025-06-18"), false);

        assertEquals(McpProtocol.AUTO, McpClientAdapter.protocol(spec("auto"), earlier));
    }

    @Test
    void parseShouldRefuseALoopbackRemoteFromACardElsewhere() {
        String text = """
                {"remotes":[{"type":"streamable-http","url":"http://127.0.0.1:9000/mcp"}]}""";

        assertThrows(IllegalArgumentException.class,
                () -> McpServerCards.parse("ns", "https://h/card", text));
        assertEquals("http://127.0.0.1:9000/mcp",
                McpServerCards.parse("ns", "http://localhost:1/card", text).endpoint());
    }

    @Test
    void protocolShouldRefuseAnUnknownEra() throws Exception {
        assertThrows(IllegalArgumentException.class,
                () -> McpClientAdapter.protocol(spec("2025-06-18"), null));
    }

    @Test
    void loadShouldRequireAnEndpointOrACard() throws Exception {
        McpClientSpec spec = spec("auto");
        spec.setEndpoint(null);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> new McpClientAdapter(null, spec));

        assertTrue(error.getMessage().contains("discovery.card"), error.getMessage());
        assertNull(spec.getDiscoveryCard());
    }
}
