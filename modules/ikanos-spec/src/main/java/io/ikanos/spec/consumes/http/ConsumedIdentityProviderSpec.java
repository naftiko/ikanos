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
package io.ikanos.spec.consumes.http;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * The enterprise identity provider of a consumed MCP adapter with {@code grant: jwtBearer}
 * (#1611): where a user signs in with {@code ikanos auth login}, and where the engine exchanges
 * that identity for the grant it trades at the MCP authorization server. Its client is another one
 * than the adapter's, and the credentials of each go to their own server only.
 *
 * <p>Thread safety: as {@link ConsumedOAuth2AuthenticationSpec}.</p>
 */
public class ConsumedIdentityProviderSpec {

    private final AtomicReference<String> issuer = new AtomicReference<>();
    private final AtomicReference<String> authorizationEndpoint = new AtomicReference<>();
    private final AtomicReference<String> tokenEndpoint = new AtomicReference<>();
    private final AtomicReference<String> clientId = new AtomicReference<>();
    private final AtomicReference<String> clientAuthentication = new AtomicReference<>();
    private final AtomicReference<String> clientSecret = new AtomicReference<>();
    private final AtomicReference<String> privateKey = new AtomicReference<>();
    private final AtomicReference<String> signingAlgorithm = new AtomicReference<>();
    private final AtomicReference<String> keyId = new AtomicReference<>();
    private final AtomicReference<String> assertionAudience = new AtomicReference<>();
    private final AtomicReference<List<String>> scopes = new AtomicReference<>();

    /** @return the issuer of the identity provider, compared exactly */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getIssuer() {
        return issuer.get();
    }

    public void setIssuer(String issuer) {
        this.issuer.set(issuer);
    }

    /** @return its authorization endpoint, or {@code null} to have it discovered */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getAuthorizationEndpoint() {
        return authorizationEndpoint.get();
    }

    public void setAuthorizationEndpoint(String authorizationEndpoint) {
        this.authorizationEndpoint.set(authorizationEndpoint);
    }

    /** @return its token endpoint, or {@code null} to have it discovered */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getTokenEndpoint() {
        return tokenEndpoint.get();
    }

    public void setTokenEndpoint(String tokenEndpoint) {
        this.tokenEndpoint.set(tokenEndpoint);
    }

    /** @return the client registered there */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getClientId() {
        return clientId.get();
    }

    public void setClientId(String clientId) {
        this.clientId.set(clientId);
    }

    /** @return how that client authenticates there, or {@code null} */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getClientAuthentication() {
        return clientAuthentication.get();
    }

    public void setClientAuthentication(String clientAuthentication) {
        this.clientAuthentication.set(clientAuthentication);
    }

    /** @return the {@code binds} reference of its secret, or {@code null} */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getClientSecret() {
        return clientSecret.get();
    }

    public void setClientSecret(String clientSecret) {
        this.clientSecret.set(clientSecret);
    }

    /** @return the {@code binds} reference of its PKCS#8 PEM key, or {@code null} */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getPrivateKey() {
        return privateKey.get();
    }

    public void setPrivateKey(String privateKey) {
        this.privateKey.set(privateKey);
    }

    /** @return the algorithm of its client assertion, or {@code null} */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getSigningAlgorithm() {
        return signingAlgorithm.get();
    }

    public void setSigningAlgorithm(String signingAlgorithm) {
        this.signingAlgorithm.set(signingAlgorithm);
    }

    /** @return the {@code kid} of its client assertion, or {@code null} */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getKeyId() {
        return keyId.get();
    }

    public void setKeyId(String keyId) {
        this.keyId.set(keyId);
    }

    /** @return the {@code aud} of its client assertion, or {@code null} */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getAssertionAudience() {
        return assertionAudience.get();
    }

    public void setAssertionAudience(String assertionAudience) {
        this.assertionAudience.set(assertionAudience);
    }

    /** @return the scopes of the sign-in as declared, or {@code null} */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public List<String> getScopes() {
        return scopes.get();
    }

    public void setScopes(List<String> scopes) {
        this.scopes.set(scopes != null ? List.copyOf(scopes) : null);
    }

    /**
     * The sign-in at this identity provider, as an authentication with
     * {@code grant: authorizationCode}. It always asks for {@code openid}, without which there is
     * no ID token.
     *
     * @param login the {@code binds} reference of what the sign-in leaves
     */
    ConsumedOAuth2AuthenticationSpec signIn(String login) {
        ConsumedOAuth2AuthenticationSpec spec = new ConsumedOAuth2AuthenticationSpec();
        spec.setGrant(ConsumedOAuth2AuthenticationSpec.GRANT_AUTHORIZATION_CODE);
        spec.setLogin(login);
        spec.setIssuer(issuer.get());
        spec.setAuthorizationEndpoint(authorizationEndpoint.get());
        spec.setTokenEndpoint(tokenEndpoint.get());
        spec.setClientId(clientId.get());
        spec.setClientAuthentication(clientAuthentication.get());
        spec.setClientSecret(clientSecret.get());
        spec.setPrivateKey(privateKey.get());
        spec.setSigningAlgorithm(signingAlgorithm.get());
        spec.setKeyId(keyId.get());
        spec.setAssertionAudience(assertionAudience.get());
        List<String> asked = new ArrayList<>(List.of("openid"));
        if (scopes.get() != null) {
            scopes.get().stream().filter(scope -> !asked.contains(scope)).forEach(asked::add);
        }
        spec.setScopes(asked);
        return spec;
    }

    /** Names the issuer only. */
    @Override
    public String toString() {
        return "ConsumedIdentityProviderSpec[issuer=" + issuer.get() + "]";
    }
}
