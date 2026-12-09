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
 * Issue #1212, over real HTTP: {@code prompts/get} renders a prompt message declared with
 * {@code image} as an MCP image content block, and one declared with {@code resource} as an
 * embedded resource read from the same adapter, text or blob.
 */
class McpPromptContentIntegrationTest {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final String FIXTURE = "src/test/resources/mcp/mcp-prompt-content-capability.yaml";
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
    void promptsGetShouldRenderStaticImageAsImageContent() throws Exception {
        JsonNode messages = messages(client.getPrompt("review_diagram", JSON.createObjectNode()));

        JsonNode image = messages.path(0).path("content");
        assertEquals("image", image.path("type").asString());
        assertEquals(PIXEL, image.path("data").asString());
        assertEquals("image/png", image.path("mimeType").asString());
        assertEquals("Please analyze the image above.",
                messages.path(1).path("content").path("text").asString());
    }

    @Test
    void promptsGetShouldRenderImageDataPassedAsArgument() throws Exception {
        ObjectNode arguments = JSON.createObjectNode().put("diagram", PIXEL);

        JsonNode image = messages(client.getPrompt("review_uploaded_diagram", arguments))
                .path(0).path("content");

        assertEquals("image", image.path("type").asString());
        assertEquals(PIXEL, image.path("data").asString());
    }

    @Test
    void promptsGetShouldRejectImageArgumentThatIsNotBase64() throws Exception {
        ObjectNode arguments = JSON.createObjectNode().put("diagram", "not an image!");

        JsonNode error = error(client.getPrompt("review_uploaded_diagram", arguments));

        assertEquals(-32602, error.path("code").asInt());
        assertTrue(error.path("message").asString().contains("base64"), error.toString());
    }

    @Test
    void promptsGetShouldEmbedTextFileOfStaticResource() throws Exception {
        JsonNode messages =
                messages(client.getPrompt("review_against_guidelines", JSON.createObjectNode()));

        JsonNode content = messages.path(0).path("content");
        assertEquals("resource", content.path("type").asString());
        JsonNode resource = content.path("resource");
        assertEquals("docs://guidelines/guidelines.md", resource.path("uri").asString());
        assertEquals("text/markdown", resource.path("mimeType").asString());
        assertEquals(Files.readString(Path.of("src/test/resources/mcp/prompt-content/guidelines.md")),
                resource.path("text").asString());
        assertFalse(resource.has("blob"));
    }

    @Test
    void promptsGetShouldEmbedBinaryResourceNamedByArgumentAsBlob() throws Exception {
        ObjectNode arguments =
                JSON.createObjectNode().put("resourceUri", "docs://guidelines/pixel.png");

        JsonNode message = messages(client.getPrompt("embed_resource", arguments)).path(0);

        assertEquals("assistant", message.path("role").asString());
        JsonNode resource = message.path("content").path("resource");
        assertEquals("docs://guidelines/pixel.png", resource.path("uri").asString());
        assertEquals("image/png", resource.path("mimeType").asString());
        assertEquals(Base64.getEncoder().encodeToString(
                Files.readAllBytes(Path.of("src/test/resources/mcp/prompt-content/pixel.png"))),
                resource.path("blob").asString());
    }

    @Test
    void promptsGetShouldRejectResourceTheAdapterDoesNotServe() throws Exception {
        ObjectNode arguments = JSON.createObjectNode().put("resourceUri", "docs://elsewhere");

        JsonNode error = error(client.getPrompt("embed_resource", arguments));

        assertEquals(-32602, error.path("code").asInt());
        assertTrue(error.path("message").asString().contains("docs://elsewhere"),
                error.toString());
        // SEP-2164: the requested URI goes in data.uri, as resources/read answers it
        assertEquals("docs://elsewhere", error.path("data").path("uri").asString(),
                error.toString());
    }

    @Test
    void promptsGetShouldAnswerUpstreamErrorWhenEmbeddedResourceUpstreamFails() throws Exception {
        ObjectNode arguments = JSON.createObjectNode().put("resourceUri", "docs://pages/naming");

        JsonNode error = error(client.getPrompt("embed_resource", arguments));

        // As resources/read reports the same failed read, not as a generic internal error
        assertEquals(-32603, error.path("code").asInt());
        assertTrue(error.path("message").asString().startsWith("An upstream call failed"),
                error.toString());
    }

    @Test
    void promptsGetShouldRefuseEmbeddedResourceThatMayAskForInput() throws Exception {
        ObjectNode arguments = JSON.createObjectNode().put("resourceUri", "docs://confirm");

        HttpResponse<String> response = client.getPrompt("embed_resource", arguments);

        JsonNode error = error(response);
        assertEquals(-32603, error.path("code").asInt());
        assertFalse(response.body().contains("inputRequests"),
                "The resource's elicit step never runs: " + response.body());
    }

    @Test
    void promptsGetShouldEmbedSkillFileAsTheSkillsSnapshotServesIt() throws Exception {
        String uri = "skill://reviewing/SKILL.md";
        ObjectNode arguments = JSON.createObjectNode().put("resourceUri", uri);

        JsonNode resource = messages(client.getPrompt("embed_resource", arguments))
                .path(0).path("content").path("resource");

        ResourceHandler.ResourceContent expected = client.adapter().getSkillHandler().read(uri);
        assertEquals(uri, resource.path("uri").asString());
        assertEquals(expected.mimeType, resource.path("mimeType").asString());
        assertEquals(expected.text, resource.path("text").asString());
        assertTrue(expected.text.contains("reviewing"), expected.text);
    }

    @Test
    void loadShouldFailWhenPromptEmbedsLiteralUriOfResourceThatMayAsk() {
        Exception error = assertThrows(Exception.class, () -> McpHttpTestClient.start(
                "src/test/resources/mcp/mcp-prompt-asking-resource-capability.yaml"));

        assertTrue(messages(error).contains("embeds resource 'docs://confirm', which may ask"),
                messages(error));
    }

    private static String messages(Throwable error) {
        StringBuilder all = new StringBuilder();
        for (Throwable t = error; t != null; t = t.getCause()) {
            all.append(t.getMessage()).append(" | ");
        }
        return all.toString();
    }

    private static JsonNode messages(HttpResponse<String> response) throws Exception {
        assertEquals(200, response.statusCode(), response.body());
        JsonNode body = JSON.readTree(response.body());
        assertFalse(body.has("error"), response.body());
        return body.path("result").path("messages");
    }

    private static JsonNode error(HttpResponse<String> response) throws Exception {
        JsonNode body = JSON.readTree(response.body());
        assertTrue(body.has("error"), response.body());
        return body.path("error");
    }
}
