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
import io.ikanos.engine.exposes.mcp.McpServerAdapter;
import io.ikanos.engine.exposes.mcp.model.HandlerFailureResult;
import org.junit.jupiter.api.Test;

import static io.ikanos.engine.exposes.mcp.ProtocolDispatcher.MCP_PROTOCOL_VERSION;
import static io.ikanos.engine.exposes.mcp.model.JsonRpcError.METHOD_NOT_FOUND;
import static io.ikanos.engine.exposes.mcp.model.JsonRpcError.UNSUPPORTED_PROTOCOL_VERSION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import io.ikanos.spec.util.IkanosMappers;

class LegacyInitializeHandlerTest {

    ObjectMapper mapper = IkanosMappers.json();
    McpServerAdapter adapter = mock();
    McpCallHandler handler = new LegacyInitializeHandler(adapter);

    @Test
    void handleShouldRejectWithUnsupportedProtocolVersionNamingSupportedAndRequested()
            throws Exception {
        // Given
        JsonNode request = mapper.readTree("""
                {"jsonrpc":"2.0","id":0,"method":"initialize",
                 "params":{"protocolVersion":"2025-11-25","capabilities":{}}}
                """);

        // When
        HandlerFailureResult result = (HandlerFailureResult) handler.handle(request);

        // Then
        JsonNode error = result.body().path("error");
        assertThat(result.rpcError()).isEqualTo(UNSUPPORTED_PROTOCOL_VERSION);
        assertThat(result.body().path("id").asInt()).isZero();
        assertThat(error.path("code").asInt()).isEqualTo(UNSUPPORTED_PROTOCOL_VERSION.getCode());
        assertThat(error.path("data").path("supported").get(0).asString())
                .isEqualTo(MCP_PROTOCOL_VERSION);
        assertThat(error.path("data").path("requested").asString()).isEqualTo("2025-11-25");
        assertThat(error.path("message").asString())
                .contains("2025-11-25")
                .contains(MCP_PROTOCOL_VERSION);
    }

    @Test
    void handleShouldNameSupportedVersionWhenRequestedVersionIsMissing() throws Exception {
        // Given
        JsonNode request = mapper.readTree("""
                {"jsonrpc":"2.0","id":"init-1","method":"initialize"}
                """);

        // When
        HandlerFailureResult result = (HandlerFailureResult) handler.handle(request);

        // Then
        JsonNode error = result.body().path("error");
        assertThat(result.body().path("id").asString()).isEqualTo("init-1");
        assertThat(error.path("data").path("requested").asString()).isEmpty();
        assertThat(error.path("message").asString())
                .startsWith("Unsupported protocol version:")
                .contains(MCP_PROTOCOL_VERSION);
    }

    @Test
    void handleShouldAnswerAStatelessClientWithMethodNotFound() throws Exception {
        // Given: a 2026-07-28 client names its version in _meta, which a legacy client never does
        JsonNode request = mapper.readTree("""
                {"jsonrpc":"2.0","id":4,"method":"initialize","params":{"_meta":{
                  "io.modelcontextprotocol/protocolVersion":"%s",
                  "io.modelcontextprotocol/clientCapabilities":{}}}}
                """.formatted(MCP_PROTOCOL_VERSION));

        // When
        HandlerFailureResult result = (HandlerFailureResult) handler.handle(request);

        // Then: SEP-2575 removed initialize (#1304)
        assertThat(result.rpcError()).isEqualTo(METHOD_NOT_FOUND);
        JsonNode error = result.body().path("error");
        assertThat(error.path("code").asInt()).isEqualTo(-32601);
        assertThat(error.path("message").asString())
                .startsWith("Method not found: initialize")
                .contains("server/discover");
        assertThat(result.body().path("id").asInt()).isEqualTo(4);
    }
}
