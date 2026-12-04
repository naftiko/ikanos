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
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import io.ikanos.engine.util.McpClientCredentialsExtension;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/** The client capabilities the transport declares in each request's {@code _meta} (#1294). */
class McpStreamableHttpTransportTest {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final String CAPABILITIES = McpStreamableHttpTransport.META_CLIENT_CAPABILITIES;

    @Test
    void declareClientCapabilitiesShouldAddEmptyCapabilitiesWithoutClientCredentials() {
        ObjectNode meta = JSON.createObjectNode();

        McpStreamableHttpTransport.declareClientCapabilities(meta, false);

        assertEquals(JSON.createObjectNode(), meta.get(CAPABILITIES));
    }

    @Test
    void declareClientCapabilitiesShouldAddTheExtensionWithClientCredentials() {
        ObjectNode meta = JSON.createObjectNode();

        McpStreamableHttpTransport.declareClientCapabilities(meta, true);

        ObjectNode expected = JSON.createObjectNode();
        expected.putObject("extensions").putObject(McpClientCredentialsExtension.EXTENSION_ID);
        assertEquals(expected, meta.get(CAPABILITIES));
    }

    @Test
    void declareClientCapabilitiesShouldKeepWhatTheCallDeclared() {
        ObjectNode meta = JSON.createObjectNode();
        ObjectNode declared = meta.putObject(CAPABILITIES);
        declared.putObject("elicitation");
        declared.putObject("extensions").putObject("io.modelcontextprotocol/tasks");

        McpStreamableHttpTransport.declareClientCapabilities(meta, true);

        ObjectNode capabilities = (ObjectNode) meta.get(CAPABILITIES);
        assertTrue(capabilities.has("elicitation"), capabilities.toString());
        assertTrue(capabilities.path("extensions").has("io.modelcontextprotocol/tasks"),
                capabilities.toString());
        assertTrue(capabilities.path("extensions")
                .has(McpClientCredentialsExtension.EXTENSION_ID), capabilities.toString());
    }
}
