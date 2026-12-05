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
import io.ikanos.engine.exposes.mcp.ResourceHandler;
import io.ikanos.engine.exposes.mcp.ResourceNotFoundException;
import io.ikanos.engine.exposes.mcp.model.HandlerFailureResult;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.ikanos.engine.exposes.mcp.model.JsonRpcError.INVALID_PARAMS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import io.ikanos.spec.util.IkanosMappers;

class ResourcesReadHandlerTest {

    ObjectMapper mapper = IkanosMappers.json();
    McpServerAdapter adapter = mock();
    McpCallHandler handler = new ResourcesReadHandler(adapter, List.of(), List.of(), List.of());

    @Test
    void handleShouldRejectWithoutParams() throws Exception {
        // Given
        JsonNode request = mapper.readTree("""
                {"jsonrpc":"2.0","id":4,"method":"resources/read"}
                """);

        // When
        HandlerFailureResult result = (HandlerFailureResult) handler.handle(request);

        // Then
        assertThat(result.rpcError()).isEqualTo(INVALID_PARAMS);
    }

    @Test
    void handleShouldPutRequestedUriInDataWhenResourceIsNotFound() throws Exception {
        // Given
        ResourceHandler resources = mock();
        when(adapter.getResourceHandler()).thenReturn(resources);
        when(resources.read("data://missing")).thenThrow(
                new ResourceNotFoundException("data://missing", "Unknown resource URI: data://missing"));
        JsonNode request = mapper.readTree("""
                {"jsonrpc":"2.0","id":5,"method":"resources/read","params":{"uri":"data://missing"}}
                """);

        // When
        HandlerFailureResult result = (HandlerFailureResult) handler.handle(request);

        // Then
        assertThat(result.rpcError()).isEqualTo(INVALID_PARAMS);
        JsonNode error = result.body().path("error");
        assertThat(error.path("code").asInt()).isEqualTo(-32602);
        assertThat(error.path("data").path("uri").asString()).isEqualTo("data://missing");
        assertThat(error.path("message").asString())
                .isEqualTo("Invalid params: Unknown resource URI: data://missing");
    }

    @Test
    void handleShouldKeepOtherInvalidParamsErrorsWithoutData() throws Exception {
        // Given
        ResourceHandler resources = mock();
        when(adapter.getResourceHandler()).thenReturn(resources);
        when(resources.read("data://docs/a b")).thenThrow(
                new IllegalArgumentException("Invalid path segment in resource URI: a b"));
        JsonNode request = mapper.readTree("""
                {"jsonrpc":"2.0","id":6,"method":"resources/read","params":{"uri":"data://docs/a b"}}
                """);

        // When
        HandlerFailureResult result = (HandlerFailureResult) handler.handle(request);

        // Then
        assertThat(result.rpcError()).isEqualTo(INVALID_PARAMS);
        assertThat(result.body().path("error").has("data")).isFalse();
    }
}
