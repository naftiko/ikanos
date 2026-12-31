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

/**
 * Finds the authorization server of a consumed adapter that declares no {@code tokenEndpoint}
 * (#1220). {@link OAuth2TokenManager} calls it once, on the first token request, and keeps the
 * result for the adapter's lifetime: the client's credentials are then bound to that issuer and
 * never sent to another, whatever a later challenge says.
 */
public interface TokenEndpointDiscovery {

    /**
     * @return what was found
     * @throws DiscoveryException naming the URL tried and the check that failed
     */
    Discovered discover();

    /**
     * {@link #discover()} from the {@code Bearer} challenge the API already answered a call with,
     * so it need not be asked for one.
     *
     * @param challenge its parameters, or empty when there was none
     */
    default Discovered discover(Map<String, String> challenge) {
        return discover();
    }

    /**
     * What discovery found.
     *
     * @param issuer         the authorization server's issuer, checked against its metadata
     * @param tokenEndpoint  its token endpoint
     * @param scopes         the scopes to request when none is declared: those of the server's
     *                       challenge, otherwise its {@code scopes_supported}; may be empty
     * @param authMethods    {@code token_endpoint_auth_methods_supported}, in RFC 7591 names;
     *                       {@code client_secret_basic} alone when the metadata leaves it out
     * @param signingAlgorithms {@code token_endpoint_auth_signing_alg_values_supported}; empty
     *                       when the metadata leaves it out
     * @param resource       the {@code resource} the server's metadata names (RFC 9728) when it
     *                       is not the endpoint but its origin, or {@code null}
     * @param published      the {@code resource} exactly as that metadata writes it, or
     *                       {@code null}: what an identity provider must be given (#1611)
     */
    record Discovered(String issuer, String tokenEndpoint, List<String> scopes,
            List<String> authMethods, List<String> signingAlgorithms, String resource,
            String published) {

        public Discovered(String issuer, String tokenEndpoint, List<String> scopes,
                List<String> authMethods, List<String> signingAlgorithms, String resource) {
            this(issuer, tokenEndpoint, scopes, authMethods, signingAlgorithms, resource, resource);
        }

        public Discovered(String issuer, String tokenEndpoint, List<String> scopes,
                List<String> authMethods, List<String> signingAlgorithms) {
            this(issuer, tokenEndpoint, scopes, authMethods, signingAlgorithms, null);
        }

        public Discovered {
            scopes = scopes == null ? List.of() : List.copyOf(scopes);
            authMethods = authMethods == null || authMethods.isEmpty()
                    ? List.of("client_secret_basic") : List.copyOf(authMethods);
            signingAlgorithms =
                    signingAlgorithms == null ? List.of() : List.copyOf(signingAlgorithms);
        }
    }

    /** Discovery failed; the message names the URL tried and the check, never a credential. */
    class DiscoveryException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        public DiscoveryException(String message) {
            super(message);
        }
    }
}
