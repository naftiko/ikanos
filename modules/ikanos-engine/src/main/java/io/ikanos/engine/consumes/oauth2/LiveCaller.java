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

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.restlet.Request;
import com.nimbusds.jwt.JWTClaimsSet;
import io.ikanos.engine.exposes.AccessControl;
import io.ikanos.engine.exposes.OAuth2AuthenticationRestlet;
import io.ikanos.engine.util.Digests;

/**
 * The caller of the request being served, with the access token it came with: what a consumed
 * adapter with {@code propagation: exchange} (#1631) trades for a token of its API.
 *
 * <p>Built only from what {@link OAuth2AuthenticationRestlet} validated on that request
 * ({@link #of}), never from a header read elsewhere. It lives as long as the request: the exposed
 * adapter binds it to the thread that serves it ({@link #runAs}), and the engine carries it to the
 * threads it starts for that same request ({@link #carry}), and nowhere else. A task, a resumed
 * run, a start-up call or an application that calls a handler itself has none, and a call to such
 * an adapter then fails.</p>
 *
 * <p>No template, log, span, error or record reads the token: only {@link OAuth2TokenManager}, for
 * the time of an exchange.</p>
 */
public final class LiveCaller {

    private static final ThreadLocal<LiveCaller> CURRENT = new ThreadLocal<>();

    private final String token;
    private final String issuer;
    private final String subject;
    private final String authorizedParty;
    private final Instant expiresAt;
    private final Set<String> scopes;

    LiveCaller(String token, String issuer, String subject, String authorizedParty,
            Instant expiresAt, Set<String> scopes) {
        this.token = token;
        this.issuer = issuer;
        this.subject = subject;
        this.authorizedParty = authorizedParty;
        this.expiresAt = expiresAt;
        this.scopes = Set.copyOf(scopes);
    }

    /**
     * @return the caller of {@code request}, or {@code null} when it carries no validated OAuth 2.1
     *         token
     */
    public static LiveCaller of(Request request) {
        if (request == null
                || !(request.getAttributes().get(OAuth2AuthenticationRestlet
                        .VALIDATED_CLAIMS_ATTRIBUTE) instanceof JWTClaimsSet claims)
                || !(request.getAttributes().get(OAuth2AuthenticationRestlet
                        .VALIDATED_TOKEN_ATTRIBUTE) instanceof String token) || token.isBlank()) {
            return null;
        }
        // azp (OpenID Connect), client_id (RFC 9068), appid (Microsoft Entra ID, v1.0 tokens)
        Object party = Stream.of("azp", "client_id", "appid").map(claims::getClaim)
                .filter(Objects::nonNull).findFirst().orElse(null);
        return new LiveCaller(token, claims.getIssuer(), claims.getSubject(),
                party == null ? null : party.toString(), claims.getExpirationTime() == null ? null
                        : claims.getExpirationTime().toInstant(),
                AccessControl.tokenScopes(claims));
    }

    /** @return the caller bound to this thread, or {@code null} */
    public static LiveCaller current() {
        return CURRENT.get();
    }

    /**
     * Runs {@code work} with {@code caller} as the caller of this thread, whatever it had before,
     * then restores that.
     *
     * @param caller the caller, or {@code null} for work that serves none
     */
    public static <T> T runAs(LiveCaller caller, Supplier<T> work) {
        LiveCaller previous = CURRENT.get();
        set(caller);
        try {
            return work.get();
        } finally {
            set(previous);
        }
    }

    /** {@link #runAs(LiveCaller, Supplier)} for work that returns nothing. */
    public static void runAs(LiveCaller caller, Runnable work) {
        runAs(caller, () -> {
            work.run();
            return null;
        });
    }

    /** {@code work}, to run on another thread for the caller of this one. */
    public static <T> Callable<T> carry(Callable<T> work) {
        return carry(CURRENT.get(), work);
    }

    /** {@code work}, to run on another thread for {@code caller}, {@code null} for none. */
    public static <T> Callable<T> carry(LiveCaller caller, Callable<T> work) {
        return () -> {
            LiveCaller previous = CURRENT.get();
            set(caller);
            try {
                return work.call();
            } finally {
                set(previous);
            }
        };
    }

    private static void set(LiveCaller caller) {
        if (caller == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(caller);
        }
    }

    /** Whether the token names who it was issued by and for, without which it has no key. */
    boolean isIdentified() {
        return issuer != null && !issuer.isBlank() && subject != null && !subject.isBlank();
    }

    boolean isExpired(Instant now) {
        return expiresAt != null && !now.isBefore(expiresAt);
    }

    /** @return when the token expires, or {@code null} when it does not say */
    Instant expiresAt() {
        return expiresAt;
    }

    /** @return the client the token was issued to, or {@code null} when it does not say */
    public String authorizedParty() {
        return authorizedParty;
    }

    /** @return the scopes of the token, read as {@code authorization} reads them */
    public Set<String> scopes() {
        return scopes;
    }

    /** @return the token itself, for the exchange only */
    String token() {
        return token;
    }

    /**
     * @param scopes the scopes the adapter requests
     * @return what this caller's token is kept under: another token of the same user has another
     *         key, so one with fewer rights never gets what one with more obtained
     */
    CallerKey key(List<String> scopes) {
        return new CallerKey(issuer, subject, authorizedParty, scopes, Digests.sha256Hex(token));
    }

    /** Never the token, nor who it is. */
    @Override
    public String toString() {
        return "LiveCaller[]";
    }
}
