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

import io.ikanos.spec.consumes.http.AuthenticationSpec;
import io.ikanos.spec.consumes.http.ConsumedOAuth2AuthenticationSpec;
import io.ikanos.spec.consumes.http.OAuth2AuthenticationSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;

/**
 * The MCP OAuth Client Credentials extension ({@code io.modelcontextprotocol/oauth-client-credentials},
 * ext-auth revision {@code 2026-07-28}, #1294): a machine client gets its token with the
 * {@code client_credentials} grant, with no user.
 *
 * <p>The extension adds nothing to the protocol messages but its declaration. A client declares it
 * in the client capabilities of each request,
 * {@code _meta["io.modelcontextprotocol/clientCapabilities"].extensions}, and a server lists it in
 * the {@code capabilities.extensions} of its {@code server/discover} result, both with an empty
 * object. Both sides read their adapter's declared authentication here, so that the consumed and
 * the exposed MCP adapters agree on when the extension applies.</p>
 */
public final class McpClientCredentialsExtension {

    /** Extension identifier, from the MCP extensions registry. */
    public static final String EXTENSION_ID = "io.modelcontextprotocol/oauth-client-credentials";

    private McpClientCredentialsExtension() {}

    /**
     * Whether a consumed MCP adapter with this authentication declares the extension: only an
     * {@code oauth2} authentication with {@code grant: clientCredentials}.
     *
     * @param authentication the consumed adapter's authentication, or {@code null}
     */
    public static boolean declaredBy(AuthenticationSpec authentication) {
        return authentication instanceof ConsumedOAuth2AuthenticationSpec oauth2
                && ConsumedOAuth2AuthenticationSpec.GRANT_CLIENT_CREDENTIALS
                        .equals(oauth2.getGrant());
    }

    /**
     * Whether an exposed MCP adapter lists the extension in {@code server/discover}: over HTTP, with
     * an {@code oauth2} authentication that declares {@code machineClients: true}. The flag is
     * explicit because the authorization server metadata cannot tell: {@code grant_types_supported}
     * is optional (RFC 8414 §2), and an authorization server that issues client credentials tokens
     * to some resource does not make this adapter one that machine clients are meant to call.
     *
     * @param spec the exposed adapter's spec, or {@code null}
     */
    public static boolean advertisedBy(McpServerSpec spec) {
        return spec != null && !spec.isStdio()
                && spec.getAuthentication() instanceof OAuth2AuthenticationSpec oauth2
                && oauth2.acceptsMachineClients();
    }
}
