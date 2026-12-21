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
package io.ikanos.engine.events;

import java.time.Clock;
import java.time.Instant;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;

import org.restlet.Request;
import org.restlet.ext.mcp.McpEventAuthorizer;
import org.restlet.ext.mcp.McpEventContext;
import org.restlet.ext.mcp.McpEventType;
import org.restlet.ext.mcp.McpRequestContext;

import com.nimbusds.jwt.JWTClaimsSet;

import io.ikanos.engine.exposes.AccessControl;
import io.ikanos.engine.exposes.OAuth2AuthenticationRestlet;
import io.ikanos.spec.exposes.AuthorizationSpec;
import reactor.core.publisher.Mono;

/**
 * Who may receive an exposed event (plan item 37): an event that declares {@code scopes} is
 * served only to a subscriber whose validated token holds them all, and not past the token's
 * expiry.
 *
 * <p>A request, a poll, the opening and each read of a stream, a subscription or its refresh, is
 * checked against its own token, and its grant is recorded for its principal and event: until
 * the token's {@code exp}, or for good when it has none. A webhook delivery, which runs with no
 * request, is checked against that grant: once the token that last subscribed expired, Restlet
 * ends the subscription with a {@code terminated} envelope, so access never outlives the
 * credential that gave it. The grant is kept with the subscription
 * ({@link StoredSubscriptions}), so a restart does not end it.</p>
 *
 * <p>An event without {@code scopes} is served to every caller the adapter's authentication
 * lets through.</p>
 */
public final class EventAccess implements McpEventAuthorizer {

    private final Map<String, List<String>> scopes = new LinkedHashMap<>();
    private final Map<String, Instant> grants = new ConcurrentHashMap<>();
    private final Clock clock;
    private final AtomicReference<BiConsumer<String, String>> reloader =
            new AtomicReference<>((principal, name) -> {
            });

    public EventAccess(List<ServedEvent> served, Clock clock) {
        served.forEach(event -> scopes.put(event.name(), event.scopes()));
        this.clock = clock;
    }

    @Override
    public Mono<Boolean> authorize(McpEventType type, Map<String, Object> arguments,
            McpEventContext context) {
        return Mono.fromSupplier(() -> allows(type.name(), context.principal(),
                context.requestContext().flatMap(McpRequestContext::transportRequest)
                        .orElse(null), context.request() != null));
    }

    /**
     * Whether {@code principal} may receive event {@code name}.
     *
     * @param http the HTTP request asking, or {@code null}
     * @param asked whether a request asks: {@code false} for a background webhook delivery
     */
    boolean allows(String name, String principal, Request http, boolean asked) {
        List<String> required = scopes.getOrDefault(name, List.of());
        if (required.isEmpty()) {
            return true;
        }
        Instant now = clock.instant();
        if (!asked) {
            if (principal == null) {
                return false;
            }
            if (granted(principal, name, now)) {
                return true;
            }
            // A refresh another replica served may have stored a later grant
            reloader.get().accept(principal, name);
            return granted(principal, name, now);
        }
        if (http == null || !AccessControl.allows(new AuthorizationSpec(required, Map.of()),
                http)) {
            return false;
        }
        Instant until = Instant.MAX;
        if (http.getAttributes().get(OAuth2AuthenticationRestlet.VALIDATED_CLAIMS_ATTRIBUTE)
                instanceof JWTClaimsSet claims) {
            Date expiry = claims.getExpirationTime();
            if (expiry != null) {
                until = expiry.toInstant();
                if (!until.isAfter(now)) {
                    return false;
                }
            }
        }
        if (principal != null) {
            grants.put(key(principal, name), until);
        }
        return true;
    }

    private boolean granted(String principal, String name, Instant now) {
        Instant until = grants.get(key(principal, name));
        return until != null && until.isAfter(now);
    }

    /**
     * Sets what reloads the stored grants of a principal on an event, called before a delivery
     * is refused for want of one.
     */
    void setReloader(BiConsumer<String, String> value) {
        reloader.set(value);
    }

    /** Forgets the grants that expired, so the map holds only those still in force. */
    void evictExpired() {
        Instant now = clock.instant();
        grants.values().removeIf(until -> !until.isAfter(now));
    }

    /** The grant recorded for {@code principal} on event {@code name}, or {@code null}. */
    Instant grantOf(String principal, String name) {
        return grants.get(key(principal, name));
    }

    /** Restores a grant kept with a subscription, unless a later one is known. */
    void restore(String principal, String name, Instant until) {
        if (until != null) {
            grants.merge(key(principal, name), until,
                    (known, kept) -> known.isAfter(kept) ? known : kept);
        }
    }

    private static String key(String principal, String name) {
        return principal + "\n" + name;
    }
}
