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

/**
 * An authorization server a user signs in at (#1336): what its metadata says (RFC 8414 or OpenID
 * Connect discovery), or only its endpoints when the operator declares them.
 *
 * @param issuer                its issuer, checked against its metadata when that was read
 * @param authorizationEndpoint where the user is sent, or {@code null} when it has none
 * @param tokenEndpoint         where the code is exchanged
 * @param registrationEndpoint  where a client registers (RFC 7591), or {@code null}
 * @param scopesSupported       {@code scopes_supported}
 * @param authMethods           {@code token_endpoint_auth_methods_supported}, empty when left out
 * @param signingAlgorithms     {@code token_endpoint_auth_signing_alg_values_supported}
 * @param codeChallengeMethods  {@code code_challenge_methods_supported}, empty when left out
 * @param metadataDocuments     {@code client_id_metadata_document_supported}
 * @param sendsIssuer           {@code authorization_response_iss_parameter_supported} (RFC 9207)
 * @param discovered            whether all this comes from its metadata
 */
public record AuthorizationServer(String issuer, String authorizationEndpoint,
        String tokenEndpoint, String registrationEndpoint, List<String> scopesSupported,
        List<String> authMethods, List<String> signingAlgorithms,
        List<String> codeChallengeMethods, boolean metadataDocuments, boolean sendsIssuer,
        boolean discovered) {

    public AuthorizationServer {
        scopesSupported = List.copyOf(scopesSupported);
        authMethods = List.copyOf(authMethods);
        signingAlgorithms = List.copyOf(signingAlgorithms);
        codeChallengeMethods = List.copyOf(codeChallengeMethods);
    }

    /** An authorization server known by the endpoints the operator declares only. */
    public static AuthorizationServer declared(String issuer, String authorizationEndpoint,
            String tokenEndpoint) {
        return new AuthorizationServer(issuer, authorizationEndpoint, tokenEndpoint, null,
                List.of(), List.of(), List.of(), List.of(), false, false, false);
    }
}
