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

import java.io.File;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.mcp.McpServerAdapter;
import io.ikanos.engine.exposes.mcp.model.HandlerSuccessResult;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The legacy {@code initialize} answer (#747), on the {@code mcp-capability.yaml} fixture: one
 * tool, no resource or prompt, no {@code info.version}.
 */
class LegacyInitializeHandlerTest {

    private final ObjectMapper mapper = IkanosMappers.json();
    private McpCallHandler handler;

    @BeforeEach
    void loadAdapter() throws Exception {
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(
                new File("src/test/resources/mcp/mcp-capability.yaml"), IkanosSpec.class);
        McpServerAdapter adapter = (McpServerAdapter) new Capability(spec).getServerAdapters()
                .getFirst();
        handler = new LegacyInitializeHandler(adapter);
    }

    @Test
    void handleShouldAnswerWithTheRequestedVersionWhenItIsServed() throws Exception {
        assertThat(initialize("2025-06-18").path("protocolVersion").asString())
                .isEqualTo("2025-06-18");
    }

    @Test
    void handleShouldOfferTheNewestLegacyVersionWhenTheRequestedOneIsNotServed()
            throws Exception {
        assertThat(initialize("2025-03-26").path("protocolVersion").asString())
                .isEqualTo("2025-11-25");
    }

    @Test
    void handleShouldOfferTheNewestLegacyVersionWhenNoneIsRequested() throws Exception {
        JsonNode request = mapper.readTree("""
                {"jsonrpc":"2.0","id":"init-1","method":"initialize"}
                """);

        JsonNode result = ((HandlerSuccessResult) handler.handle(request)).result();

        assertThat(result.path("protocolVersion").asString()).isEqualTo("2025-11-25");
    }

    @Test
    void handleShouldAdvertiseOnlyTheDeclaredFeaturesWithoutListChanged() throws Exception {
        JsonNode capabilities = initialize("2025-11-25").path("capabilities");

        assertThat(capabilities.propertyNames()).containsExactly("tools");
        assertThat(capabilities.path("tools").isEmpty())
                .as("no listChanged: the server sends no notifications").isTrue();
    }

    @Test
    void handleShouldCarryServerInfoAndInstructions() throws Exception {
        JsonNode result = initialize("2025-11-25");

        assertThat(result.path("serverInfo").path("name").asString()).isEqualTo("test-mcp");
        assertThat(result.path("serverInfo").path("version").asString()).isEqualTo("unspecified");
        assertThat(result.path("instructions").asString())
                .startsWith("Test MCP server for validating adapter deserialization");
    }

    private JsonNode initialize(String version) throws Exception {
        JsonNode request = mapper.readTree("""
                {"jsonrpc":"2.0","id":0,"method":"initialize",
                 "params":{"protocolVersion":"%s","capabilities":{},
                           "clientInfo":{"name":"legacy-client","version":"1.0.0"}}}
                """.formatted(version));
        return ((HandlerSuccessResult) handler.handle(request)).result();
    }
}
