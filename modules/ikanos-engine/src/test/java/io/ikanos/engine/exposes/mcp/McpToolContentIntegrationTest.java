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
package io.ikanos.engine.exposes.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Issue #1214, over real HTTP: a tool that declares {@code content} returns those blocks, text,
 * image, audio and embedded resources together, in order, rendered against its arguments and
 * output; a tool without it keeps its default result.
 */
class McpToolContentIntegrationTest {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final String FIXTURE = "src/test/resources/mcp/mcp-tool-content-capability.yaml";
    private static final String PIXEL =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==";

    private static McpHttpTestClient client;

    @BeforeAll
    static void startServer() throws Exception {
        client = McpHttpTestClient.start(FIXTURE);
    }

    @AfterAll
    static void stopServer() throws Exception {
        client.close();
    }

    @Test
    void toolsCallShouldReturnTextImageAndEmbeddedResourceInDeclaredOrder() throws Exception {
        JsonNode content = content(call("ship-report",
                JSON.createObjectNode().put("ship-id", "IMO-9321483")));

        assertEquals(3, content.size(), content.toString());
        assertEquals("text", content.path(0).path("type").asString());
        assertEquals("Report for IMO-9321483", content.path(0).path("text").asString());
        assertEquals("image", content.path(1).path("type").asString());
        assertEquals(PIXEL, content.path(1).path("data").asString());
        assertEquals("image/png", content.path(1).path("mimeType").asString());
        assertEquals("resource", content.path(2).path("type").asString());
        JsonNode resource = content.path(2).path("resource");
        assertEquals("docs://guidelines/guidelines.md", resource.path("uri").asString());
        assertEquals("text/markdown", resource.path("mimeType").asString());
        assertEquals(
                Files.readString(Path.of("src/test/resources/mcp/prompt-content/guidelines.md")),
                resource.path("text").asString());
    }

    @Test
    void toolsCallShouldReturnAudioBlock() throws Exception {
        JsonNode content = content(call("chime", JSON.createObjectNode()));

        assertEquals("Chime", content.path(0).path("text").asString());
        assertEquals("audio", content.path(1).path("type").asString());
        assertEquals("audio/wav", content.path(1).path("mimeType").asString());
        assertTrue(content.path(1).path("data").asString().startsWith("UklGR"));
    }

    @Test
    void toolsCallShouldEmbedBinaryResourceNamedByArgumentAsBlob() throws Exception {
        JsonNode content = content(call("embed",
                JSON.createObjectNode().put("resourceUri", "docs://guidelines/pixel.png")));

        JsonNode resource = content.path(1).path("resource");
        assertEquals("docs://guidelines/pixel.png", resource.path("uri").asString());
        assertEquals("image/png", resource.path("mimeType").asString());
        assertEquals(Base64.getEncoder().encodeToString(
                Files.readAllBytes(Path.of("src/test/resources/mcp/prompt-content/pixel.png"))),
                resource.path("blob").asString());
    }

    @Test
    void toolsCallShouldReturnErrorResultForResourceTheAdapterDoesNotServe() throws Exception {
        JsonNode result = result(call("embed",
                JSON.createObjectNode().put("resourceUri", "docs://elsewhere")));

        assertTrue(result.path("isError").asBoolean(), result.toString());
        assertEquals(1, result.path("content").size(), "Never a partial result");
        assertTrue(result.path("content").path(0).path("text").asString()
                .contains("docs://elsewhere"), result.toString());
    }

    @Test
    void toolsCallShouldRefuseEmbeddedResourceThatMayAskForInput() throws Exception {
        HttpResponse<String> response = call("embed",
                JSON.createObjectNode().put("resourceUri", "docs://confirm"));

        JsonNode result = result(response);
        assertTrue(result.path("isError").asBoolean(), result.toString());
        assertFalse(response.body().contains("inputRequests"),
                "The resource's elicit step never runs: " + response.body());
    }

    @Test
    void toolsCallShouldKeepDefaultResultWithoutDeclaredContent() throws Exception {
        JsonNode content = content(call("plain", JSON.createObjectNode()));

        assertEquals(1, content.size());
        assertEquals("text", content.path(0).path("type").asString());
        assertEquals("Plain result",
                JSON.readTree(content.path(0).path("text").asString()).path("note").asString());
    }

    @Test
    void loadShouldFailWhenToolContentEmbedsLiteralUriOfResourceThatMayAsk() {
        Exception error = assertThrows(Exception.class, () -> McpHttpTestClient.start(
                "src/test/resources/mcp/mcp-tool-content-asking-resource-capability.yaml"));

        assertTrue(messages(error).contains(
                "MCP tool 'embed' embeds resource 'docs://confirm', which may ask"),
                messages(error));
    }

    private static HttpResponse<String> call(String tool, ObjectNode arguments)
            throws Exception {
        return client.callTool(null, tool, arguments);
    }

    private static String messages(Throwable error) {
        StringBuilder all = new StringBuilder();
        for (Throwable t = error; t != null; t = t.getCause()) {
            all.append(t.getMessage()).append(" | ");
        }
        return all.toString();
    }

    private static JsonNode result(HttpResponse<String> response) throws Exception {
        assertEquals(200, response.statusCode(), response.body());
        JsonNode body = JSON.readTree(response.body());
        assertFalse(body.has("error"), response.body());
        return body.path("result");
    }

    private static JsonNode content(HttpResponse<String> response) throws Exception {
        JsonNode result = result(response);
        assertFalse(result.path("isError").asBoolean(false), result.toString());
        return result.path("content");
    }
}
