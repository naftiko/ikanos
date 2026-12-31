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
package io.ikanos.validation;

import io.ikanos.spec.consumes.http.ApiKeyAuthenticationSpec;
import io.ikanos.spec.consumes.http.AuthenticationSpec;
import io.ikanos.spec.consumes.http.AwsSigV4AuthenticationSpec;
import io.ikanos.spec.consumes.http.BasicAuthenticationSpec;
import io.ikanos.spec.consumes.http.BearerAuthenticationSpec;
import io.ikanos.spec.consumes.http.ConsumedMtlsAuthenticationSpec;
import io.ikanos.spec.consumes.http.ConsumedIdentityProviderSpec;
import io.ikanos.spec.consumes.http.ConsumedOAuth2AuthenticationSpec;
import io.ikanos.spec.consumes.http.DigestAuthenticationSpec;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The credential templates of a consumed adapter's {@code authentication}, keyed by where they
 * are, as the engine renders them when it calls the adapter.
 */
public final class ConsumedCredentials {

    private ConsumedCredentials() {
    }

    /**
     * The values the engine renders as credential templates, keyed by where they are, such as
     * {@code "<where> token"}.
     *
     * @param authentication the consumed-side credential, may be null
     * @param where the prefix of each key, such as {@code "crm authentication"}
     * @return the templates in declaration order; empty for no authentication
     */
    public static Map<String, String> of(AuthenticationSpec authentication,
            String where) {
        Map<String, String> credentials = new LinkedHashMap<>();
        if (authentication instanceof BasicAuthenticationSpec basic) {
            credentials.put(where + " username", basic.getUsername());
            credentials.put(where + " password", passwordOrNull(basic.getPassword()));
        } else if (authentication instanceof DigestAuthenticationSpec digest) {
            credentials.put(where + " username", digest.getUsername());
            credentials.put(where + " password", passwordOrNull(digest.getPassword()));
        } else if (authentication instanceof BearerAuthenticationSpec bearer) {
            credentials.put(where + " token", bearer.getToken());
        } else if (authentication instanceof ApiKeyAuthenticationSpec apiKey) {
            credentials.put(where + " key", apiKey.getKey());
            credentials.put(where + " value", apiKey.getValue());
        } else if (authentication instanceof AwsSigV4AuthenticationSpec sigV4) {
            credentials.put(where + " access key ID", sigV4.getAccessKeyId());
            credentials.put(where + " secret access key",
                    passwordOrNull(sigV4.getSecretAccessKey()));
            credentials.put(where + " region", sigV4.getRegion());
            if (sigV4.getService() != null) {
                credentials.put(where + " service", sigV4.getService());
            }
            if (sigV4.getSessionToken() != null) {
                credentials.put(where + " session token", sigV4.getSessionToken());
            }
        } else if (authentication instanceof ConsumedMtlsAuthenticationSpec mtls) {
            // Rendered once, from the bindings, when the adapter is built (MtlsMaterial)
            putIfSet(credentials, where + " client certificate", mtls.getClientCertificate());
            putIfSet(credentials, where + " client private key",
                    passwordOrNull(mtls.getClientPrivateKey()));
            putIfSet(credentials, where + " client private key passphrase",
                    passwordOrNull(mtls.getClientPrivateKeyPassphrase()));
            putIfSet(credentials, where + " server certificate authorities",
                    mtls.getServerCertificateAuthorities());
        } else if (authentication instanceof ConsumedOAuth2AuthenticationSpec oauth2) {
            putIfSet(credentials, where + " token endpoint", oauth2.getTokenEndpoint());
            putIfSet(credentials, where + " issuer", oauth2.getIssuer());
            putIfSet(credentials, where + " client ID", oauth2.getClientId());
            putIfSet(credentials, where + " client secret", oauth2.getClientSecret());
            putIfSet(credentials, where + " private key", oauth2.getPrivateKey());
            putIfSet(credentials, where + " key ID", oauth2.getKeyId());
            putIfSet(credentials, where + " assertion audience", oauth2.getAssertionAudience());
            putIfSet(credentials, where + " refresh token", oauth2.getRefreshToken());
            putIfSet(credentials, where + " authorization endpoint",
                    oauth2.getAuthorizationEndpoint());
            putIfSet(credentials, where + " client metadata URL", oauth2.getClientMetadataUrl());
            putIfSet(credentials, where + " login", oauth2.getLogin());
            if (oauth2.getTokenExchange() != null) {
                String at = where + " token exchange";
                putIfSet(credentials, at + " audience", oauth2.getTokenExchange().getAudience());
                putIfSet(credentials, at + " resource", oauth2.getTokenExchange().getResource());
            }
            if (oauth2.getIdentityProvider() != null) {
                ConsumedIdentityProviderSpec provider = oauth2.getIdentityProvider();
                String at = where + " identity provider";
                putIfSet(credentials, at + " issuer", provider.getIssuer());
                putIfSet(credentials, at + " authorization endpoint",
                        provider.getAuthorizationEndpoint());
                putIfSet(credentials, at + " token endpoint", provider.getTokenEndpoint());
                putIfSet(credentials, at + " client ID", provider.getClientId());
                putIfSet(credentials, at + " client secret", provider.getClientSecret());
                putIfSet(credentials, at + " private key", provider.getPrivateKey());
                putIfSet(credentials, at + " key ID", provider.getKeyId());
                putIfSet(credentials, at + " assertion audience",
                        provider.getAssertionAudience());
            }
            if (oauth2.getAuthorizationRequestParameters() != null) {
                oauth2.getAuthorizationRequestParameters().forEach((name, value) -> putIfSet(
                        credentials, where + " authorization request parameter '" + name + "'",
                        value));
            }
            if (oauth2.getTokenRequestParameters() != null) {
                oauth2.getTokenRequestParameters().forEach((name, value) -> putIfSet(credentials,
                        where + " token request parameter '" + name + "'", value));
            }
        }
        return credentials;
    }

    private static void putIfSet(Map<String, String> credentials, String where, String template) {
        if (template != null) {
            credentials.put(where, template);
        }
    }

    private static String passwordOrNull(char[] password) {
        return password == null ? null : new String(password);
    }
}
