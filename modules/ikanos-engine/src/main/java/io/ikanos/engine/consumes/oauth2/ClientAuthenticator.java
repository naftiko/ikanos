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

import java.io.IOException;
import java.io.Reader;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.interfaces.ECPrivateKey;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.data.ChallengeResponse;
import org.restlet.data.ChallengeScheme;
import org.restlet.data.CharacterSet;
import org.restlet.data.Form;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.data.Preference;
import org.restlet.representation.Representation;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.ikanos.engine.consumes.http.ConsumedAuthentication;
import io.ikanos.engine.consumes.http.IkanosHttpClientHelper;
import io.ikanos.engine.util.BoundedReader;
import io.ikanos.spec.consumes.http.ConsumedOAuth2AuthenticationSpec;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

/**
 * Sends the client's credentials to a token endpoint, the same way for the engine's token requests
 * ({@link OAuth2TokenManager}) and for the exchange of an authorization code at sign-in
 * ({@link AuthorizationCodeFlow}). Not thread safe: each has its own.
 */
final class ClientAuthenticator {

    private final String namespace;
    private final ConsumedOAuth2AuthenticationSpec spec;
    private final Map<String, Object> bindings;
    private PrivateKey signingKey;

    ClientAuthenticator(String namespace, ConsumedOAuth2AuthenticationSpec spec,
            Map<String, Object> bindings) {
        this.namespace = namespace;
        this.spec = spec;
        this.bindings = bindings;
    }

    /**
     * A token request with {@code form} and the client's credentials.
     *
     * @param secret the client secret, for the methods that send one
     */
    Request tokenRequest(String endpoint, Form form, String method, String clientId,
            String secret, Instant now) {
        Request request = new Request(Method.POST, endpoint);
        // Never followed: a 307 or 308 would repeat the form, with the client secret, at whatever
        // Location the endpoint names, and a 3xx fails the token request instead
        request.getAttributes().put(IkanosHttpClientHelper.NO_REDIRECTS, Boolean.TRUE);
        if (ConsumedOAuth2AuthenticationSpec.CLIENT_SECRET_POST.equals(method)) {
            form.add("client_id", clientId);
            form.add("client_secret", secret);
        } else if (ConsumedOAuth2AuthenticationSpec.PRIVATE_KEY_JWT.equals(method)) {
            // No client_id in the body: the assertion's sub carries it (RFC 7523 §3)
            form.add("client_assertion_type", OAuth2TokenManager.JWT_BEARER_ASSERTION);
            form.add("client_assertion", assertion(clientId, endpoint, now));
        } else if (ConsumedOAuth2AuthenticationSpec.NONE.equals(method)) {
            // A public client identifies itself and proves nothing (RFC 6749 §3.2.1)
            form.add("client_id", clientId);
        } else {
            // clientSecretBasic: RFC 6749 §2.3.1 form-encodes both parts before Base64
            ChallengeResponse basic = new ChallengeResponse(ChallengeScheme.HTTP_BASIC);
            basic.setIdentifier(formEncode(clientId));
            basic.setSecret(formEncode(secret));
            request.setChallengeResponse(basic);
        }
        request.setEntity(form.getWebRepresentation(CharacterSet.UTF_8));
        request.getClientInfo().getAcceptedMediaTypes()
                .add(new Preference<>(MediaType.APPLICATION_JSON));
        return request;
    }

    /**
     * A new client assertion (#1102): {@code iss} and {@code sub} the client ID, {@code aud} the
     * declared {@code assertionAudience} or the token endpoint, a random {@code jti}, issued now
     * and valid for {@link OAuth2TokenManager#ASSERTION_LIFETIME}.
     */
    String assertion(String clientId, String endpoint, Instant now) {
        PrivateKey key = signingKey();
        String audience = spec.getAssertionAudience() != null
                ? render(spec.getAssertionAudience(), "assertion audience") : endpoint;
        JWSHeader.Builder header =
                new JWSHeader.Builder(JWSAlgorithm.parse(spec.getSigningAlgorithm()))
                        .type(JOSEObjectType.JWT);
        if (spec.getKeyId() != null) {
            header.keyID(render(spec.getKeyId(), "key ID"));
        }
        JWTClaimsSet claims = new JWTClaimsSet.Builder().issuer(clientId).subject(clientId)
                .audience(audience).jwtID(UUID.randomUUID().toString())
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plus(OAuth2TokenManager.ASSERTION_LIFETIME)))
                .build();
        SignedJWT jwt = new SignedJWT(header.build(), claims);
        try {
            jwt.sign(key instanceof ECPrivateKey ec ? new ECDSASigner(ec)
                    : new RSASSASigner(key));
        } catch (JOSEException e) {
            // The class only: a JOSE message may describe the key
            throw new IllegalStateException(
                    "could not sign the client assertion (" + e.getClass().getSimpleName() + ")");
        }
        return jwt.serialize();
    }

    /** The parsed key, read from the bindings on first use. */
    private PrivateKey signingKey() {
        if (signingKey == null) {
            signingKey = ClientAssertionKeys.read(render(spec.getPrivateKey(), "private key"),
                    spec.getSigningAlgorithm());
        }
        return signingKey;
    }

    /**
     * The client authentication method of a declared client: the declared one, which the server
     * must list (with its signing algorithm), or, when left out, the first of
     * {@code privateKeyJwt} (a key is bound), {@code clientSecretBasic} and
     * {@code clientSecretPost} that it lists; {@code none} for a sign-in without either.
     *
     * @throws IllegalArgumentException naming the server and what it lists
     */
    static String chooseMethod(ConsumedOAuth2AuthenticationSpec spec, String issuer,
            List<String> listed, List<String> signingAlgorithms) {
        String declared = spec.getClientAuthentication();
        String method = declared;
        if (declared == null) {
            boolean key = spec.getPrivateKey() != null;
            boolean secret = spec.getClientSecret() != null;
            if (!key && !secret && spec.usesLogin()) {
                return ConsumedOAuth2AuthenticationSpec.NONE;
            }
            if (key && listed.contains("private_key_jwt")) {
                method = ConsumedOAuth2AuthenticationSpec.PRIVATE_KEY_JWT;
            } else if (secret && listed.contains("client_secret_basic")) {
                method = ConsumedOAuth2AuthenticationSpec.CLIENT_SECRET_BASIC;
            } else if (secret && listed.contains("client_secret_post")) {
                method = ConsumedOAuth2AuthenticationSpec.CLIENT_SECRET_POST;
            } else {
                throw new IllegalArgumentException("authorization server " + issuer
                        + " accepts none of the client authentication methods "
                        + "this adapter has credentials for (it lists " + ServerText.list(listed)
                        + ")");
            }
        } else if (!listed.contains(OAuth2TokenManager.wireName(declared))) {
            throw new IllegalArgumentException("authorization server " + issuer
                    + " does not accept clientAuthentication " + declared + " (it lists "
                    + ServerText.list(listed) + ")");
        }
        if (ConsumedOAuth2AuthenticationSpec.PRIVATE_KEY_JWT.equals(method)
                && !signingAlgorithms.isEmpty()
                && !signingAlgorithms.contains(spec.getSigningAlgorithm())) {
            throw new IllegalArgumentException("authorization server " + issuer
                    + " does not accept signingAlgorithm " + spec.getSigningAlgorithm()
                    + " (it lists " + ServerText.list(signingAlgorithms) + ")");
        }
        return method;
    }

    /** The answer's text, or {@code null} when it has none, or more than is read of one. */
    static String readBody(Response response) {
        Representation entity = response.getEntity();
        if (entity == null) {
            return null;
        }
        try {
            if (entity.getSize() > OAuth2TokenManager.MAX_RESPONSE_CHARS) {
                return null;
            }
            Reader reader = entity.getReader();
            // Bounded while reading: a chunked answer has no size to check first
            return reader == null ? null
                    : BoundedReader.readAll(reader, OAuth2TokenManager.MAX_RESPONSE_CHARS);
        } catch (IOException e) {
            return null;
        } finally {
            entity.release();
        }
    }

    /** The JSON object of an answer's text, or {@code null}. */
    static JsonNode object(String body) {
        try {
            JsonNode node = body == null ? null : IkanosMappers.json().readTree(body);
            return node != null && node.isObject() ? node : null;
        } catch (JacksonException e) {
            return null;
        }
    }

    private String render(String template, String what) {
        return ConsumedAuthentication.render(template, bindings, namespace + " oauth2 " + what);
    }

    private static String formEncode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
