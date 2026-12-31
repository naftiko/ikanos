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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import io.ikanos.spec.util.IkanosMappers;

/**
 * The pieces of {@code discovery: search} and of the files extension (experimental) that read an
 * upstream's answers: the definitions a search lists, the document a download target gives, and
 * the capabilities a call declares through the call customizer.
 */
class McpClientSearchFilesTest {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final String FILES = "io.modelcontextprotocol/files";

    private static JsonNode read(String json) {
        return JSON.readTree(json);
    }

    private static List<String> names(List<JsonNode> definitions) {
        return definitions.stream().map(definition -> definition.path("name").asString())
                .toList();
    }

    @Test
    void searchResultsShouldReadIkanosToolsInStructuredContent() {
        JsonNode result = read("{\"structuredContent\":{\"tools\":[{\"name\":\"a\"},"
                + "{\"name\":\"b\"}]}}");

        assertEquals(List.of("a", "b"), names(McpClientAdapter.searchResults(result)));
    }

    @Test
    void searchResultsShouldReadAFastMcpResultList() {
        JsonNode result = read("{\"structuredContent\":{\"result\":[{\"name\":\"a\"}]}}");

        assertEquals(List.of("a"), names(McpClientAdapter.searchResults(result)));
    }

    @Test
    void searchResultsShouldReadAJsonListInTheSingleTextContent() {
        JsonNode result = read("{\"content\":[{\"type\":\"text\",\"text\":"
                + "\"[{\\\"name\\\":\\\"a\\\"},\\\"not a tool\\\"]\"}]}");

        assertEquals(List.of("a"), names(McpClientAdapter.searchResults(result)),
                "Only objects are definitions");
    }

    @Test
    void searchResultsShouldBeEmptyForAnAnswerThatListsNoTools() {
        JsonNode result = read("{\"content\":[{\"type\":\"text\",\"text\":\"Markdown list\"}]}");

        assertTrue(McpClientAdapter.searchResults(result).isEmpty());
    }

    @Test
    void downloadDocumentShouldBeNullForAResultThatListsNoTarget() {
        assertNull(McpClientAdapter.downloadDocument(read("{\"content\":[]}"), "ns.t"));
        assertNull(McpClientAdapter.downloadDocument(read("{\"_meta\":{\"" + FILES
                + "\":{\"downloads\":[]}}}"), "ns.t"));
    }

    @Test
    void downloadDocumentShouldGiveTheSingleUrlTargetWithoutItsCredentialsMode() {
        JsonNode result = read("{\"structuredContent\":{\"rows\":1},\"_meta\":{\"" + FILES
                + "\":{\"downloads\":[{\"url\":\"https://s.example.com/f\",\"size\":10,"
                + "\"mimeType\":\"text/csv\",\"name\":\"f.csv\",\"credentials\":\"omit\","
                + "\"expiresAt\":\"2027-01-01T00:00:00Z\"}]}}}");

        JsonNode document = McpClientAdapter.downloadDocument(result, "ns.t");

        assertEquals("https://s.example.com/f", document.path("url").asString());
        assertEquals(10, document.path("size").asInt());
        assertEquals("f.csv", document.path("name").asString());
        assertEquals("2027-01-01T00:00:00Z", document.path("expiresAt").asString());
        assertFalse(document.has("credentials"), document.toString());
        assertFalse(document.has("rows"), "The target wins over structuredContent");
    }

    private static McpClientException refused(String targets) {
        JsonNode result = read("{\"_meta\":{\"" + FILES + "\":{\"downloads\":" + targets
                + "}}}");
        return assertThrows(McpClientException.class,
                () -> McpClientAdapter.downloadDocument(result, "ns.t"));
    }

    @Test
    void downloadDocumentShouldRefuseSeveralTargets() {
        McpClientException error = refused("[{\"url\":\"https://a\",\"credentials\":\"omit\"},"
                + "{\"url\":\"https://b\",\"credentials\":\"omit\"}]");

        assertTrue(error.getMessage().contains("2 download targets"), error.getMessage());
    }

    @Test
    void downloadDocumentShouldRefuseAPathTarget() {
        McpClientException error = refused("[{\"path\":\"/files/x\",\"credentials\":"
                + "\"include\"}]");

        assertTrue(error.getMessage().contains("without a url"), error.getMessage());
    }

    @Test
    void downloadDocumentShouldRefuseATargetThatNeedsTheUpstreamsCredential() {
        McpClientException error = refused("[{\"url\":\"https://a\",\"credentials\":"
                + "\"include\"}]");

        assertTrue(error.getMessage().contains("credentials: include"), error.getMessage());
    }

    @Test
    void downloadDocumentShouldRefuseATargetWhoseUrlIsNotHttps() {
        for (String url : List.of("http://intranet.example.com/x", "ftp://a/x", "file:///etc/x",
                "https://user@a/x", "x")) {
            McpClientException error = refused("[{\"url\":\"" + url
                    + "\",\"credentials\":\"omit\"}]");

            assertTrue(error.getMessage().contains("not an absolute https URL"),
                    url + ": " + error.getMessage());
        }
    }

    @Test
    void downloadDocumentShouldAcceptHttpOnALoopbackHost() {
        assertTrue(McpClientAdapter.isPassableUrl("http://localhost:8080/x"));
        assertTrue(McpClientAdapter.isPassableUrl("http://127.0.0.1/x"));
    }

    @Test
    void isPassableUrlShouldAcceptEveryLoopbackFormSecureUrisAccepts() {
        assertTrue(McpClientAdapter.isPassableUrl("http://127.0.0.2/x"));
        assertTrue(McpClientAdapter.isPassableUrl("http://LOCALHOST/x"));
        assertTrue(McpClientAdapter.isPassableUrl("http://[::1]:8080/x"));
    }

    @Test
    void isPassableUrlShouldRefuseHttpOnAHostThatOnlyLooksLikeLoopback() {
        assertFalse(McpClientAdapter.isPassableUrl("http://localhost.evil.com/x"));
        assertFalse(McpClientAdapter.isPassableUrl("http://127.0.0.1.nip.io/x"));
        assertFalse(McpClientAdapter.isPassableUrl("https://user@cdn.example.com/x"));
    }

    @Test
    void downloadDocumentShouldRefuseATargetWithoutCredentials() {
        McpClientException error = refused("[{\"url\":\"https://a\"}]");

        assertTrue(error.getMessage().contains("neither omit nor include"), error.getMessage());
    }

    @Test
    void downloadDocumentShouldRefuseMalformedHeaders() {
        McpClientException error = refused("[{\"url\":\"https://a\",\"credentials\":\"omit\","
                + "\"headers\":\"X-Sig: 1\"}]");

        assertTrue(error.getMessage().contains("headers"), error.getMessage());
    }

    @Test
    void downloadDocumentShouldRefuseATargetThatNeedsHeaders() {
        McpClientException error = refused("[{\"url\":\"https://a\",\"credentials\":\"omit\","
                + "\"headers\":{\"X-Sig\":\"1\"}}]");

        assertTrue(error.getMessage().contains("headers"), error.getMessage());
    }

    @Test
    void declaredByCallShouldKeepOnlySamplingAndRoots() {
        ObjectNode params = (ObjectNode) read("{\"_meta\":{\"io.modelcontextprotocol/"
                + "clientCapabilities\":{\"sampling\":{},\"roots\":{},\"elicitation\":{},"
                + "\"extensions\":{\"io.modelcontextprotocol/tasks\":{}}}}}");

        ObjectNode declared = RestletUpstreamTransport.declaredByCall(params);

        assertEquals(List.of("sampling", "roots"), List.copyOf(declared.propertyNames()));
    }

    @Test
    void declaredByCallShouldBeNullWhenTheCallDeclaresNeither() {
        ObjectNode params = (ObjectNode) read("{\"_meta\":{\"io.modelcontextprotocol/"
                + "clientCapabilities\":{\"elicitation\":{}}}}");

        assertNull(RestletUpstreamTransport.declaredByCall(params));
        assertNull(RestletUpstreamTransport.declaredByCall(JSON.createObjectNode()));
    }
}
