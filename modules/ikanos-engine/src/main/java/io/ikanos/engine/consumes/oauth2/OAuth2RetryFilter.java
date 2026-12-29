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
package io.ikanos.engine.consumes.oauth2;

import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;

/**
 * A client-side filter in front of the connector of a consumed {@code oauth2} MCP adapter
 * (#1218): it sends the request through the adapter's client and, when the upstream refuses the
 * token with {@code 401}, or for want of a scope, gets another and sends the request once more
 * ({@link OAuth2Retry}).
 *
 * <p>Whatever sends the request is behind the filter, so the retry survives a change of
 * transport: a Restlet {@code Client}, as the MCP client's
 * ({@code RestletUpstreamTransport.AuthorizingClient}, through {@code McpAuthorizationFilter}),
 * and a connector that sends the request itself and only lets Ikanos customize it before the
 * send. The caller sees one response, as for any request: the retry's answer is copied into
 * the response it passed, so nothing of the refused one reaches it.</p>
 */
public final class OAuth2RetryFilter extends Restlet {

    private final Restlet next;
    private final OAuth2TokenManager tokens;

    /**
     * @param next   what sends the request: the adapter's Restlet client
     * @param tokens the adapter's token manager
     */
    public OAuth2RetryFilter(Restlet next, OAuth2TokenManager tokens) {
        this.next = next;
        this.tokens = tokens;
    }

    @Override
    public void handle(Request request, Response response) {
        Response result = OAuth2Retry.handle(next, request, response, tokens);
        if (result != response) {
            copy(result, response);
        }
    }

    /** Makes {@code to} the answer {@code from} is: status, entity and what describes it. */
    private static void copy(Response from, Response to) {
        to.setStatus(from.getStatus());
        to.setEntity(from.getEntity());
        to.setLocationRef(from.getLocationRef());
        to.setRetryAfter(from.getRetryAfter());
        to.setServerInfo(from.getServerInfo());
        to.setAge(from.getAge());
        to.setAllowedMethods(from.getAllowedMethods());
        to.setDimensions(from.getDimensions());
        to.setAuthenticationInfo(from.getAuthenticationInfo());
        to.setChallengeRequests(from.getChallengeRequests());
        to.setProxyChallengeRequests(from.getProxyChallengeRequests());
        to.setCookieSettings(from.getCookieSettings());
        to.getAttributes().clear();
        to.getAttributes().putAll(from.getAttributes());
        // The raw headers live in the attributes: the refused answer's are gone with them
        to.setDate(from.getDate());
        to.setCacheDirectives(from.getCacheDirectives());
        to.setWarnings(from.getWarnings());
    }
}
