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

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonTypeInfo;

/**
 * OAuth 2.0 client authentication of a consumed HTTP or MCP adapter (#1217): the engine requests
 * an access token from the authorization server and sends it as {@code Authorization: Bearer}.
 *
 * <p>Same {@code type: oauth2} as the exposed {@link OAuth2AuthenticationSpec}, which validates the
 * tokens callers send. {@link ConsumedAuthenticationDeserializer} picks this class on
 * {@code ConsumesHttp} and {@code ConsumesMcp}.</p>
 *
 * <p>{@code clientSecret}, {@code privateKey}, {@code refreshToken} and {@code login} hold the {@code binds}
 * reference as written, such as {@code {{secrets.CLIENT_SECRET}}}, never the secret itself.
 * {@link #toString()} prints none of them.</p>
 *
 * <h2>Thread safety</h2>
 * Each field is held in an {@link AtomicReference}; the {@code scopes} list and the
 * {@code tokenRequestParameters} map are stored as immutable snapshots. This satisfies SonarQube
 * rule {@code java:S3077}.
 */
@JsonTypeInfo(use = JsonTypeInfo.Id.NONE) // read by ConsumedAuthenticationDeserializer, not by name
public class ConsumedOAuth2AuthenticationSpec extends AuthenticationSpec {

    /** Value of {@code type}. */
    public static final String TYPE = "oauth2";

    /** {@code grant: clientCredentials}. */
    public static final String GRANT_CLIENT_CREDENTIALS = "clientCredentials";

    /** {@code grant: refreshToken}. */
    public static final String GRANT_REFRESH_TOKEN = "refreshToken";

    /** {@code grant: authorizationCode}: a user signs in once, with {@code ikanos auth login}. */
    public static final String GRANT_AUTHORIZATION_CODE = "authorizationCode";

    /**
     * {@code grant: jwtBearer} (#1611): the identity of a user signed in at an enterprise identity
     * provider, exchanged there for a grant the MCP authorization server takes (RFC 7523).
     */
    public static final String GRANT_JWT_BEARER = "jwtBearer";

    /** {@code registration: dynamic}, the default. */
    public static final String REGISTRATION_DYNAMIC = "dynamic";

    /** {@code registration: none}: a client is never registered dynamically. */
    public static final String REGISTRATION_NONE = "none";

    /** {@code clientAuthentication: clientSecretBasic}. */
    public static final String CLIENT_SECRET_BASIC = "clientSecretBasic";

    /** {@code clientAuthentication: clientSecretPost}. */
    public static final String CLIENT_SECRET_POST = "clientSecretPost";

    /** {@code clientAuthentication: privateKeyJwt}. */
    public static final String PRIVATE_KEY_JWT = "privateKeyJwt";

    /** {@code clientAuthentication: none}. */
    public static final String NONE = "none";

    /** {@code propagation: service}, the default. */
    public static final String PROPAGATION_SERVICE = "service";

    /** {@code propagation: exchange} (#1631): a token per caller, for the caller's own. */
    public static final String PROPAGATION_EXCHANGE = "exchange";

    /** Seconds before expiry at which the token is renewed, when not declared. */
    public static final int DEFAULT_REFRESH_BEFORE_EXPIRY = 60;

    private final AtomicReference<String> grant = new AtomicReference<>();
    private final AtomicReference<String> tokenEndpoint = new AtomicReference<>();
    private final AtomicReference<String> authorizationEndpoint = new AtomicReference<>();
    private final AtomicReference<String> clientMetadataUrl = new AtomicReference<>();
    private final AtomicReference<String> registration = new AtomicReference<>();
    private final AtomicReference<String> login = new AtomicReference<>();
    private final AtomicReference<Map<String, String>> authorizationRequestParameters =
            new AtomicReference<>();
    private final AtomicReference<String> issuer = new AtomicReference<>();
    private final AtomicReference<Boolean> allowLoopbackHttpDiscovery = new AtomicReference<>();
    private final AtomicReference<String> clientId = new AtomicReference<>();
    private final AtomicReference<String> clientAuthentication = new AtomicReference<>();
    private final AtomicReference<String> clientSecret = new AtomicReference<>();
    private final AtomicReference<String> privateKey = new AtomicReference<>();
    private final AtomicReference<String> signingAlgorithm = new AtomicReference<>();
    private final AtomicReference<String> keyId = new AtomicReference<>();
    private final AtomicReference<String> assertionAudience = new AtomicReference<>();
    private final AtomicReference<String> refreshToken = new AtomicReference<>();
    private final AtomicReference<List<String>> scopes = new AtomicReference<>();
    private final AtomicReference<String> resource = new AtomicReference<>();
    private final AtomicReference<Map<String, String>> tokenRequestParameters =
            new AtomicReference<>();
    private final AtomicReference<Integer> refreshBeforeExpiry = new AtomicReference<>();
    private final AtomicReference<String> propagation = new AtomicReference<>();
    private final AtomicReference<ConsumedTokenExchangeSpec> tokenExchange =
            new AtomicReference<>();
    private final AtomicReference<Boolean> lazy = new AtomicReference<>();
    private final AtomicReference<ConsumedIdentityProviderSpec> identityProvider =
            new AtomicReference<>();

    public ConsumedOAuth2AuthenticationSpec() {
        super(TYPE);
    }

    /**
     * @return {@code clientCredentials}, {@code refreshToken}, {@code authorizationCode} or
     *         {@code jwtBearer}; {@code null} with {@code propagation: exchange}, which is one
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getGrant() {
        return grant.get();
    }

    public void setGrant(String grant) {
        this.grant.set(grant);
    }

    /** @return whether a user signs in for this adapter ({@code grant: authorizationCode}) */
    public boolean usesLogin() {
        return GRANT_AUTHORIZATION_CODE.equals(grant.get());
    }

    /** @return whether the token is traded for a user's identity ({@code grant: jwtBearer}) */
    public boolean exchangesIdentity() {
        return GRANT_JWT_BEARER.equals(grant.get());
    }

    /**
     * What {@code ikanos auth login} signs a user in with: this authentication with
     * {@code grant: authorizationCode}, its identity provider's with {@code jwtBearer}, else
     * {@code null}. Its {@code login} is this one's.
     */
    public ConsumedOAuth2AuthenticationSpec signInSpec() {
        if (exchangesIdentity()) {
            ConsumedIdentityProviderSpec provider = identityProvider.get();
            return provider == null ? null : provider.signIn(login.get());
        }
        return usesLogin() ? this : null;
    }

    /** @return the identity provider of {@code grant: jwtBearer}, or {@code null} */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public ConsumedIdentityProviderSpec getIdentityProvider() {
        return identityProvider.get();
    }

    public void setIdentityProvider(ConsumedIdentityProviderSpec identityProvider) {
        this.identityProvider.set(identityProvider);
    }

    /**
     * @return the authorization endpoint {@code ikanos auth login} opens, declared together with
     *         the token endpoint, or {@code null} on an MCP adapter that discovers both
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getAuthorizationEndpoint() {
        return authorizationEndpoint.get();
    }

    public void setAuthorizationEndpoint(String authorizationEndpoint) {
        this.authorizationEndpoint.set(authorizationEndpoint);
    }

    /** @return the address of the Client ID Metadata Document, or {@code null} */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getClientMetadataUrl() {
        return clientMetadataUrl.get();
    }

    public void setClientMetadataUrl(String clientMetadataUrl) {
        this.clientMetadataUrl.set(clientMetadataUrl);
    }

    /** @return {@code dynamic}, {@code none}, or {@code null} for the default, {@code dynamic} */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getRegistration() {
        return registration.get();
    }

    public void setRegistration(String registration) {
        this.registration.set(registration);
    }

    /** @return whether {@code ikanos auth login} may register a client dynamically */
    public boolean allowsDynamicRegistration() {
        return !REGISTRATION_NONE.equals(registration.get());
    }

    /** @return the {@code binds} reference of what {@code ikanos auth login} kept, or {@code null} */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getLogin() {
        return login.get();
    }

    public void setLogin(String login) {
        this.login.set(login);
    }

    /** @return the extra authorization request parameters in declaration order, or {@code null} */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Map<String, String> getAuthorizationRequestParameters() {
        return authorizationRequestParameters.get();
    }

    public void setAuthorizationRequestParameters(Map<String, String> parameters) {
        this.authorizationRequestParameters.set(parameters != null
                ? Collections.unmodifiableMap(new LinkedHashMap<>(parameters)) : null);
    }

    /** @return the token endpoint, or {@code null} on an MCP adapter that discovers it */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getTokenEndpoint() {
        return tokenEndpoint.get();
    }

    public void setTokenEndpoint(String tokenEndpoint) {
        this.tokenEndpoint.set(tokenEndpoint);
    }

    /**
     * @return the issuer of the authorization server the credentials belong to, or {@code null};
     *         required on an MCP adapter that discovers its token endpoint
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getIssuer() {
        return issuer.get();
    }

    public void setIssuer(String issuer) {
        this.issuer.set(issuer);
    }

    /**
     * @return whether discovery may follow plain {@code http://} URLs on the loopback interface,
     *         as declared, or {@code null}; for an MCP adapter whose endpoint is itself loopback
     *         (#1337)
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Boolean getAllowLoopbackHttpDiscovery() {
        return allowLoopbackHttpDiscovery.get();
    }

    public void setAllowLoopbackHttpDiscovery(Boolean allowLoopbackHttpDiscovery) {
        this.allowLoopbackHttpDiscovery.set(allowLoopbackHttpDiscovery);
    }

    /** @return {@code true} only when {@code allowLoopbackHttpDiscovery: true} is declared */
    public boolean allowsLoopbackHttpDiscovery() {
        return Boolean.TRUE.equals(allowLoopbackHttpDiscovery.get());
    }

    /** @return the client identifier, or {@code null} when {@code ikanos auth login} finds one */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getClientId() {
        return clientId.get();
    }

    public void setClientId(String clientId) {
        this.clientId.set(clientId);
    }

    /** @return the method as declared, or {@code null}; see {@link #effectiveClientAuthentication()} */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getClientAuthentication() {
        return clientAuthentication.get();
    }

    public void setClientAuthentication(String clientAuthentication) {
        this.clientAuthentication.set(clientAuthentication);
    }

    /**
     * The client authentication method that applies: the declared one, otherwise
     * {@code privateKeyJwt} when a {@code privateKey} is bound, otherwise {@code none} for the
     * {@code authorizationCode} grant without a {@code clientSecret} (a public client), otherwise
     * {@code clientSecretBasic}.
     *
     * @return never {@code null}
     */
    public String effectiveClientAuthentication() {
        String declared = clientAuthentication.get();
        if (declared != null) {
            return declared;
        }
        if (privateKey.get() != null) {
            return PRIVATE_KEY_JWT;
        }
        return usesLogin() && clientSecret.get() == null ? NONE : CLIENT_SECRET_BASIC;
    }

    /** @return the {@code binds} reference of the client secret, or {@code null} */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getClientSecret() {
        return clientSecret.get();
    }

    public void setClientSecret(String clientSecret) {
        this.clientSecret.set(clientSecret);
    }

    /** @return the {@code binds} reference of the PKCS#8 PEM private key, or {@code null} */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getPrivateKey() {
        return privateKey.get();
    }

    public void setPrivateKey(String privateKey) {
        this.privateKey.set(privateKey);
    }

    /** @return {@code RS256}, {@code RS384}, {@code ES256}, {@code ES384}, or {@code null} */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getSigningAlgorithm() {
        return signingAlgorithm.get();
    }

    public void setSigningAlgorithm(String signingAlgorithm) {
        this.signingAlgorithm.set(signingAlgorithm);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getKeyId() {
        return keyId.get();
    }

    public void setKeyId(String keyId) {
        this.keyId.set(keyId);
    }

    /** @return the {@code aud} of the client assertion as declared, or {@code null} */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getAssertionAudience() {
        return assertionAudience.get();
    }

    public void setAssertionAudience(String assertionAudience) {
        this.assertionAudience.set(assertionAudience);
    }

    /** @return the {@code binds} reference of the starting refresh token, or {@code null} */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getRefreshToken() {
        return refreshToken.get();
    }

    public void setRefreshToken(String refreshToken) {
        this.refreshToken.set(refreshToken);
    }

    /** @return the scopes requested, or {@code null} */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public List<String> getScopes() {
        return scopes.get();
    }

    public void setScopes(List<String> scopes) {
        this.scopes.set(scopes != null ? List.copyOf(scopes) : null);
    }

    /** @return the RFC 8707 resource indicator of an MCP adapter, or {@code null} */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getResource() {
        return resource.get();
    }

    public void setResource(String resource) {
        this.resource.set(resource);
    }

    /** @return the extra token request fields in declaration order, or {@code null} */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Map<String, String> getTokenRequestParameters() {
        return tokenRequestParameters.get();
    }

    public void setTokenRequestParameters(Map<String, String> tokenRequestParameters) {
        this.tokenRequestParameters.set(tokenRequestParameters != null
                ? Collections.unmodifiableMap(new LinkedHashMap<>(tokenRequestParameters))
                : null);
    }

    /** @return the refresh margin in seconds as declared, or {@code null} */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Integer getRefreshBeforeExpiry() {
        return refreshBeforeExpiry.get();
    }

    public void setRefreshBeforeExpiry(Integer refreshBeforeExpiry) {
        this.refreshBeforeExpiry.set(refreshBeforeExpiry);
    }

    /** @return the refresh margin in seconds, {@value #DEFAULT_REFRESH_BEFORE_EXPIRY} by default */
    public int effectiveRefreshBeforeExpiry() {
        Integer declared = refreshBeforeExpiry.get();
        return declared != null ? declared : DEFAULT_REFRESH_BEFORE_EXPIRY;
    }

    /** @return the propagation as declared, or {@code null} for {@code service} */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getPropagation() {
        return propagation.get();
    }

    public void setPropagation(String propagation) {
        this.propagation.set(propagation);
    }

    /**
     * @return whether each caller's token is exchanged for one of the API
     *         ({@code propagation: exchange}), rather than one token shared by every caller
     */
    public boolean exchangesCallerToken() {
        return PROPAGATION_EXCHANGE.equals(propagation.get());
    }

    /** @return how the caller's token is exchanged, as declared, or {@code null} */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public ConsumedTokenExchangeSpec getTokenExchange() {
        return tokenExchange.get();
    }

    public void setTokenExchange(ConsumedTokenExchangeSpec tokenExchange) {
        this.tokenExchange.set(tokenExchange);
    }

    /** @return how the caller's token is exchanged, with the defaults of a block left out */
    public ConsumedTokenExchangeSpec effectiveTokenExchange() {
        ConsumedTokenExchangeSpec declared = tokenExchange.get();
        return declared != null ? declared : new ConsumedTokenExchangeSpec();
    }

    /** @return whether the token waits for a {@code 401} (#1611), as declared, or {@code null} */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Boolean getLazy() {
        return lazy.get();
    }

    public void setLazy(Boolean lazy) {
        this.lazy.set(lazy);
    }

    /** @return {@code true} only when {@code lazy: true} is declared */
    public boolean waitsForChallenge() {
        return Boolean.TRUE.equals(lazy.get());
    }

    /** Names the grant and the endpoint, never a secret or a {@code binds} reference to one. */
    @Override
    public String toString() {
        return "ConsumedOAuth2AuthenticationSpec[grant=" + grant.get() + ", propagation="
                + propagation.get() + ", tokenEndpoint="
                + tokenEndpoint.get() + ", clientAuthentication="
                + effectiveClientAuthentication() + "]";
    }

}
