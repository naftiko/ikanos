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
package io.ikanos.engine.exposes.mcp.handler;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import io.ikanos.engine.exposes.mcp.McpServerAdapter;
import io.ikanos.engine.exposes.mcp.PromptHandler;
import io.ikanos.engine.exposes.mcp.ResourceHandler;
import io.ikanos.engine.exposes.mcp.model.HandlerFailureResult;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.ikanos.engine.exposes.mcp.model.JsonRpcError.INVALID_PARAMS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import io.ikanos.spec.util.IkanosMappers;

class PromptsGetHandlerTest {

    ObjectMapper mapper = IkanosMappers.json();
    McpServerAdapter adapter = mock();
    McpCallHandler handler = new PromptsGetHandler(adapter, List.of(), List.of(), List.of());

    @Test
    void handleShouldRejectWithoutParams() throws Exception {
        // Given
        JsonNode request = mapper.readTree("""
                {"jsonrpc":"2.0","id":4,"method":"prompts/get"}
                """);

        // When
        HandlerFailureResult result = (HandlerFailureResult) handler.handle(request);

        // Then
        assertThat(result.rpcError()).isEqualTo(INVALID_PARAMS);
    }

    @Test
    void writeContentShouldWriteImageBlock() {
        ObjectNode content = mapper.createObjectNode();

        PromptsGetHandler.writeContent(content,
                PromptHandler.RenderedMessage.image("user", "iVBORw0KGgo=", "image/png"));

        assertThat(content.toString())
                .isEqualTo("{\"type\":\"image\",\"data\":\"iVBORw0KGgo=\",\"mimeType\":\"image/png\"}");
    }

    @Test
    void writeContentShouldWriteEmbeddedTextResource() {
        ObjectNode content = mapper.createObjectNode();

        PromptsGetHandler.writeContent(content, PromptHandler.RenderedMessage.resource("user",
                ResourceHandler.ResourceContent.text("test://example", "text/plain", "Hello")));

        assertThat(content.path("type").asString()).isEqualTo("resource");
        assertThat(content.path("resource").toString()).isEqualTo(
                "{\"uri\":\"test://example\",\"mimeType\":\"text/plain\",\"text\":\"Hello\"}");
    }

    @Test
    void writeContentShouldWriteEmbeddedBlobResource() {
        ObjectNode content = mapper.createObjectNode();

        PromptsGetHandler.writeContent(content, PromptHandler.RenderedMessage.resource("user",
                ResourceHandler.ResourceContent.binary("test://pixel", "image/png", "iVBORw0KGgo=")));

        assertThat(content.path("resource").path("blob").asString()).isEqualTo("iVBORw0KGgo=");
        assertThat(content.path("resource").has("text")).isFalse();
    }

    @Test
    void writeContentShouldWriteTextBlock() {
        ObjectNode content = mapper.createObjectNode();

        PromptsGetHandler.writeContent(content, new PromptHandler.RenderedMessage("user", "Hi"));

        assertThat(content.toString()).isEqualTo("{\"type\":\"text\",\"text\":\"Hi\"}");
    }
}
