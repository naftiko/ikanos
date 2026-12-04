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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import org.junit.jupiter.api.Test;
import io.ikanos.engine.exposes.mcp.McpServerAdapter;
import io.ikanos.engine.exposes.mcp.model.HandlerSuccessResult;
import io.ikanos.engine.util.McpClientCredentialsExtension;
import io.ikanos.spec.consumes.http.BearerAuthenticationSpec;
import io.ikanos.spec.consumes.http.OAuth2AuthenticationSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;

/**
 * {@code server/discover} lists the OAuth Client Credentials extension only for an adapter that
 * accepts machine clients (#1294).
 */
class ServerDiscoverHandlerTest {

    private static JsonNode discover(McpServerSpec spec) throws Exception {
        McpServerAdapter adapter = mock();
        when(adapter.getMcpServerSpec()).thenReturn(spec);
        ServerDiscoverHandler handler =
                new ServerDiscoverHandler(adapter, List.of(), List.of(), List.of());
        JsonNode request = IkanosMappers.json().readTree(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"server/discover\",\"params\":{}}");
        return ((HandlerSuccessResult) handler.handle(request)).result();
    }

    private static McpServerSpec oauth2(Boolean machineClients, String transport) {
        OAuth2AuthenticationSpec authentication = new OAuth2AuthenticationSpec();
        authentication.setAuthorizationServerUri("https://idp.example.org/realms/app");
        authentication.setResource("https://app.example.org/mcp");
        authentication.setMachineClients(machineClients);
        McpServerSpec spec = new McpServerSpec(null, 8080, "fleet-mcp", "Fleet tools.");
        spec.setTransport(transport);
        spec.setAuthentication(authentication);
        return spec;
    }

    @Test
    void handleShouldListClientCredentialsExtensionWhenAdapterAcceptsMachineClients()
            throws Exception {
        JsonNode result = discover(oauth2(true, "http"));

        JsonNode extension = result.path("capabilities").path("extensions")
                .path(McpClientCredentialsExtension.EXTENSION_ID);
        assertThat(extension.isObject()).as(result.toString()).isTrue();
        assertThat(extension.isEmpty()).isTrue();
    }

    @Test
    void handleShouldNotListClientCredentialsExtensionWhenMachineClientsIsNotDeclared()
            throws Exception {
        JsonNode result = discover(oauth2(null, "http"));

        assertThat(result.path("capabilities").has("extensions")).as(result.toString()).isFalse();
    }

    @Test
    void handleShouldNotListClientCredentialsExtensionWhenMachineClientsIsFalse()
            throws Exception {
        JsonNode result = discover(oauth2(false, "http"));

        assertThat(result.path("capabilities").path("extensions")
                .has(McpClientCredentialsExtension.EXTENSION_ID)).isFalse();
    }

    @Test
    void handleShouldNotListClientCredentialsExtensionOnStdio() throws Exception {
        JsonNode result = discover(oauth2(true, "stdio"));

        assertThat(result.path("capabilities").path("extensions")
                .has(McpClientCredentialsExtension.EXTENSION_ID)).isFalse();
    }

    @Test
    void handleShouldNotListClientCredentialsExtensionWithoutOAuth2Authentication()
            throws Exception {
        McpServerSpec spec = new McpServerSpec(null, 8080, "fleet-mcp", "Fleet tools.");
        spec.setAuthentication(new BearerAuthenticationSpec());

        JsonNode result = discover(spec);

        assertThat(result.path("capabilities").path("extensions")
                .has(McpClientCredentialsExtension.EXTENSION_ID)).isFalse();
    }
}
