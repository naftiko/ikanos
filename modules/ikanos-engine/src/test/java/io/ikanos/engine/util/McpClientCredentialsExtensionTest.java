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
package io.ikanos.engine.util;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import io.ikanos.spec.consumes.http.BearerAuthenticationSpec;
import io.ikanos.spec.consumes.http.ConsumedOAuth2AuthenticationSpec;
import io.ikanos.spec.consumes.http.OAuth2AuthenticationSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;

/** When each side of an MCP adapter declares the OAuth Client Credentials extension (#1294). */
class McpClientCredentialsExtensionTest {

    private static ConsumedOAuth2AuthenticationSpec consumed(String grant) {
        ConsumedOAuth2AuthenticationSpec oauth2 = new ConsumedOAuth2AuthenticationSpec();
        oauth2.setGrant(grant);
        return oauth2;
    }

    private static McpServerSpec exposed(Boolean machineClients) {
        OAuth2AuthenticationSpec oauth2 = new OAuth2AuthenticationSpec();
        oauth2.setMachineClients(machineClients);
        McpServerSpec spec = new McpServerSpec(null, 8080, "fleet", null);
        spec.setAuthentication(oauth2);
        return spec;
    }

    @Test
    void declaredByShouldBeTrueForClientCredentialsGrant() {
        assertTrue(McpClientCredentialsExtension.declaredBy(
                consumed(ConsumedOAuth2AuthenticationSpec.GRANT_CLIENT_CREDENTIALS)));
    }

    @Test
    void declaredByShouldBeFalseForRefreshTokenGrant() {
        assertFalse(McpClientCredentialsExtension.declaredBy(
                consumed(ConsumedOAuth2AuthenticationSpec.GRANT_REFRESH_TOKEN)));
    }

    @Test
    void declaredByShouldBeFalseForOtherAuthenticationOrNone() {
        assertFalse(McpClientCredentialsExtension.declaredBy(new BearerAuthenticationSpec()));
        assertFalse(McpClientCredentialsExtension.declaredBy(null));
    }

    @Test
    void advertisedByShouldBeTrueWhenHttpAdapterAcceptsMachineClients() {
        assertTrue(McpClientCredentialsExtension.advertisedBy(exposed(true)));
    }

    @Test
    void advertisedByShouldBeFalseWhenMachineClientsIsAbsentOrFalse() {
        assertFalse(McpClientCredentialsExtension.advertisedBy(exposed(null)));
        assertFalse(McpClientCredentialsExtension.advertisedBy(exposed(false)));
    }

    @Test
    void advertisedByShouldBeFalseOnStdio() {
        McpServerSpec spec = exposed(true);
        spec.setTransport("stdio");

        assertFalse(McpClientCredentialsExtension.advertisedBy(spec));
    }

    @Test
    void advertisedByShouldBeFalseWithoutOAuth2Authentication() {
        McpServerSpec spec = new McpServerSpec(null, 8080, "fleet", null);
        spec.setAuthentication(new BearerAuthenticationSpec());

        assertFalse(McpClientCredentialsExtension.advertisedBy(spec));
        assertFalse(McpClientCredentialsExtension.advertisedBy(null));
    }
}
