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

import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import io.ikanos.engine.consumes.oauth2.BearerChallenge;
import io.ikanos.engine.consumes.oauth2.OAuth2RetryFilter;
import io.ikanos.engine.consumes.oauth2.OAuth2TokenManager;

/**
 * The client-side filter in front of the connector of a consumed {@code oauth2} MCP adapter
 * (#1218, #1220). It gets another token and sends the request once more when the server refuses
 * the one sent, or asks for more scopes ({@link OAuth2RetryFilter}). When the server still answers
 * {@code 403} with {@code error="insufficient_scope"} (RFC 6750 §3.1), it throws an
 * {@link InsufficientScopeException} that names the scopes, so the call says so rather than report
 * an upstream failure.
 *
 * <p>Both behaviours sit here, not in the transport, so they survive a change of what sends the
 * request: the filter only needs a Restlet that handles a request and fills a response.</p>
 */
final class McpAuthorizationFilter extends Restlet {

    private final Restlet retrying;
    private final OAuth2TokenManager tokens;

    /**
     * @param next   what sends the request: the adapter's Restlet client
     * @param tokens the adapter's token manager
     */
    McpAuthorizationFilter(Restlet next, OAuth2TokenManager tokens) {
        this.retrying = new OAuth2RetryFilter(next, tokens);
        this.tokens = tokens;
    }

    @Override
    public void handle(Request request, Response response) {
        retrying.handle(request, response);
        refuseInsufficientScope(response);
    }

    private void refuseInsufficientScope(Response response) {
        if (!BearerChallenge.isInsufficientScope(response)) {
            return;
        }
        if (response.getEntity() != null) {
            response.getEntity().release();
        }
        // Logged with what the operator can do by OAuth2Retry
        throw new InsufficientScopeException(tokens.getNamespace(), BearerChallenge.scopes(
                BearerChallenge.parameters(response).get("scope")));
    }
}
