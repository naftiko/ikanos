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

import java.text.ParseException;
import java.time.Instant;
import java.util.List;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

/**
 * An OpenID Connect ID token an identity provider's token endpoint answered (#1611). Its signature
 * is not checked: it comes from that endpoint directly, whose TLS certificate stands for it (OpenID
 * Connect Core §3.1.3.7, point 6), and the engine only hands it back to the same provider.
 *
 * @param value     the token
 * @param subject   its {@code sub}
 * @param expiresAt its {@code exp}
 */
record IdToken(String value, String subject, Instant expiresAt) {

    /**
     * Reads {@code value} and checks who issued it, for whom and until when.
     *
     * @param nonce the one the sign-in sent, or {@code null} when it sent none
     * @throws IllegalArgumentException naming the check that failed, never the token
     */
    static IdToken read(String value, String issuer, String clientId, String nonce, Instant now) {
        JWTClaimsSet claims;
        String party;
        String sentNonce;
        try {
            claims = SignedJWT.parse(value).getJWTClaimsSet();
            party = claims.getStringClaim("azp");
            sentNonce = claims.getStringClaim("nonce");
        } catch (ParseException e) {
            // Without the cause, whose message may quote the token
            throw new IllegalArgumentException("the ID token is not a signed JWT");
        }
        if (!issuer.equals(claims.getIssuer())) {
            throw new IllegalArgumentException("the ID token names another issuer");
        }
        List<String> audience = claims.getAudience();
        if (!audience.contains(clientId) || (party == null ? audience.size() > 1
                : !party.equals(clientId))) {
            throw new IllegalArgumentException("the ID token is for another client");
        }
        if (nonce != null && !nonce.equals(sentNonce)) {
            throw new IllegalArgumentException("the ID token is not of this sign-in (nonce)");
        }
        if (claims.getSubject() == null || claims.getSubject().isBlank()) {
            throw new IllegalArgumentException("the ID token has no sub");
        }
        if (claims.getExpirationTime() == null
                || !now.isBefore(claims.getExpirationTime().toInstant())) {
            throw new IllegalArgumentException("the ID token has expired");
        }
        return new IdToken(value, claims.getSubject(), claims.getExpirationTime().toInstant());
    }

    /** Never the token, nor who it is about. */
    @Override
    public String toString() {
        return "IdToken[expiresAt=" + expiresAt + "]";
    }
}
