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

import java.util.List;
import java.util.Map;
import io.ikanos.engine.consumes.http.ConsumedAuthentication;
import io.ikanos.spec.consumes.http.ConsumedOAuth2AuthenticationSpec;

/**
 * Where a user signs in for a consumed adapter, and for what (#1336).
 *
 * @param server   the authorization server
 * @param resource the RFC 8707 resource the token is for, or {@code null} to send none
 * @param scopes   the scopes to request when the adapter declares none; may be empty
 * @param identity whether the sign-in is for an ID token, at an identity provider (#1611)
 */
public record SignInTarget(AuthorizationServer server, String resource, List<String> scopes,
        boolean identity) {

    public SignInTarget {
        scopes = List.copyOf(scopes);
    }

    /** A sign-in for an access token. */
    public SignInTarget(AuthorizationServer server, String resource, List<String> scopes) {
        this(server, resource, scopes, false);
    }

    /** A sign-in at the identity provider {@code server}, for an ID token. */
    public static SignInTarget identity(AuthorizationServer server) {
        return new SignInTarget(server, null, List.of(), true);
    }

    /**
     * The target of an adapter that declares its endpoints.
     *
     * @param namespace the adapter's namespace
     * @param spec      its authentication, already checked by {@code ConsumedOAuth2Checks}
     * @param bindings  what its fields render from
     * @param resource  the resource, or {@code null}
     */
    public static SignInTarget declared(String namespace, ConsumedOAuth2AuthenticationSpec spec,
            Map<String, Object> bindings, String resource) {
        String where = namespace + " oauth2 ";
        return new SignInTarget(AuthorizationServer.declared(
                ConsumedAuthentication.render(spec.getIssuer(), bindings, where + "issuer"),
                ConsumedAuthentication.render(spec.getAuthorizationEndpoint(), bindings,
                        where + "authorization endpoint"),
                ConsumedAuthentication.render(spec.getTokenEndpoint(), bindings,
                        where + "token endpoint")),
                resource, List.of());
    }
}
