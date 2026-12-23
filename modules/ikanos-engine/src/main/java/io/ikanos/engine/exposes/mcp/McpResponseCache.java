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
package io.ikanos.engine.exposes.mcp;

import io.ikanos.engine.util.Digests;
import java.time.Clock;
import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.CallerClaims;
import io.ikanos.engine.execution.ClientState;
import io.ikanos.spec.exposes.mcp.McpCacheSpec;
import io.ikanos.spec.exposes.mcp.McpServerResourceSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.exposes.mcp.McpServerToolSpec;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The server-side response cache of an MCP adapter: the answers of the tools and resources that
 * declare {@code cache}, kept for its {@code ttl} and served again to the same caller for the same
 * arguments (FastMCP's {@code ResponseCachingMiddleware}).
 *
 * <p>An answer is kept under a digest of the method, the tool name or resource URI, the full
 * arguments and the caller: the owner the authentication names ({@link McpCallContext#principal},
 * which holds the issuer and subject, client id or forwarded identity) and a digest of the
 * caller's validated token claims, the ones that change with every token left out, so a tool that
 * reads a claim never serves another token's answer. A caller let through without a credential
 * ({@code access: anonymous}) on an adapter with {@code authentication} gets no key, so is never
 * served from the cache; on an adapter without one, every caller is the same anonymous one.
 * Callers that the adapter's {@code bearer}, {@code basic} or {@code apikey} lets through share
 * that one credential, so one partition.</p>
 *
 * <p>Access is not checked here: the cache sits behind the {@code authorization} check, which runs
 * on every request, a hit included. What may not be cached (an error, a task, a call that asks)
 * is the handlers' to leave out.</p>
 *
 * <p>Under a durability mode the answers are kept in its store ({@link ClientState}, namespace
 * {@code exposes/<namespace>}, sealed), shared by the replicas, written off the call path; under
 * {@code none}, in this process, at most {@link #MAX_ENTRIES} of them. An answer larger than
 * {@link #MAX_ANSWER_BYTES} is not kept.</p>
 */
public final class McpResponseCache {

    /** The most answers kept in process, under durability {@code none}. */
    static final int MAX_ENTRIES = 1024;

    /** The largest answer kept, serialized. */
    static final int MAX_ANSWER_BYTES = 1024 * 1024;

    /** The claims that change with each token of the same caller, left out of the key. */
    static final Set<String> TOKEN_CLAIMS = Set.of("exp", "iat", "nbf", "jti", "auth_time");

    private static final ObjectMapper JSON = IkanosMappers.json();

    /** An answer kept, until {@code expiresAt} (epoch millis). */
    private record Kept(ObjectNode answer, long expiresAt) {
    }

    private final ClientState state;
    private final boolean authenticated;
    private final Clock clock;
    private final Map<String, Kept> memory = Collections.synchronizedMap(
            new LinkedHashMap<>(16, 0.75f, true) {
                private static final long serialVersionUID = 1L;

                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Kept> eldest) {
                    return size() > MAX_ENTRIES;
                }
            });

    McpResponseCache(ClientState state, boolean authenticated, Clock clock) {
        this.state = state;
        this.authenticated = authenticated;
        this.clock = clock;
    }

    /**
     * The response cache of {@code server}, or {@code null} when none of its tools and resources
     * declares {@code cache}.
     *
     * @throws IllegalArgumentException when a {@code cache.ttl} is not a positive ISO 8601
     *         duration
     */
    public static McpResponseCache of(Capability capability, McpServerSpec server) {
        boolean declared = false;
        for (McpServerToolSpec tool : server.getTools().values()) {
            declared |= ttlOf(tool.getCache(), "tool '" + tool.getName() + "'") != null;
        }
        for (Map.Entry<String, McpServerResourceSpec> resource : server.getResources()
                .entrySet()) {
            declared |= ttlOf(resource.getValue().getCache(),
                    "resource '" + resource.getKey() + "'") != null;
        }
        if (!declared) {
            return null;
        }
        return new McpResponseCache(
                ClientState.of(capability, "exposes/" + server.getNamespace()),
                server.getAuthentication() != null, Clock.systemUTC());
    }

    /**
     * How long the answers of what declares {@code cache} are kept, or {@code null} when it
     * declares none.
     *
     * @param what the tool or resource, for the error message
     * @throws IllegalArgumentException when {@code ttl} is missing, not an ISO 8601 duration, or
     *         not positive
     */
    public static Duration ttlOf(McpCacheSpec cache, String what) {
        if (cache == null) {
            return null;
        }
        Duration ttl;
        try {
            ttl = cache.getTtl() == null ? null : Duration.parse(cache.getTtl());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("The cache.ttl of " + what
                    + " is not an ISO 8601 duration: " + cache.getTtl(), e);
        }
        if (ttl == null || ttl.isNegative() || ttl.isZero()) {
            throw new IllegalArgumentException("The cache.ttl of " + what
                    + " must be a positive ISO 8601 duration, such as PT5M");
        }
        return ttl;
    }

    /**
     * The key of a request of the current caller, or {@code null} when this caller is never
     * served from the cache: one let through without a credential on an adapter that
     * authenticates.
     *
     * @param method the MCP method, such as {@code tools/call}
     * @param name the tool name or resource URI
     * @param arguments the request's arguments, or {@code null}
     */
    public String keyFor(String method, String name, JsonNode arguments) {
        if (authenticated && CallerClaims.isAnonymous()) {
            return null;
        }
        ObjectNode key = JSON.createObjectNode();
        key.put("method", method);
        key.put("name", name);
        key.set("arguments", arguments == null || arguments.isNull()
                ? JSON.createObjectNode() : arguments);
        key.put("caller", McpCallContext.principal());
        Map<String, Object> claims = CallerClaims.currentValidatedClaims();
        if (claims != null) {
            Map<String, Object> kept = new TreeMap<>(claims);
            kept.keySet().removeAll(TOKEN_CLAIMS);
            key.set("claims", JSON.valueToTree(kept));
        }
        return "response/" + Digests.sha256Hex(canonical(key));
    }

    /** The answer kept under {@code key}, a copy, or empty when none is kept or it expired. */
    public Optional<ObjectNode> get(String key) {
        long now = clock.millis();
        if (state == null) {
            Kept kept = memory.get(key);
            if (kept == null || kept.expiresAt() <= now) {
                return Optional.empty();
            }
            return Optional.of(kept.answer().deepCopy());
        }
        // The store judges the expiry too; the entry's own end keeps the store's short
        // in-process cache from serving it longer
        return state.read(key)
                .filter(entry -> entry.value().path("expiresAt").asLong(0) > now)
                .map(entry -> entry.value().get("answer"))
                .filter(JsonNode::isObject)
                .map(answer -> ((ObjectNode) answer).deepCopy());
    }

    /**
     * Keeps {@code answer} under {@code key} for {@code ttl}, unless it is larger than
     * {@link #MAX_ANSWER_BYTES}.
     *
     * @return the write, done when the store has it (at once under {@code none})
     */
    public CompletableFuture<Boolean> put(String key, ObjectNode answer, Duration ttl) {
        if (JSON.writeValueAsBytes(answer).length > MAX_ANSWER_BYTES) {
            return CompletableFuture.completedFuture(false);
        }
        long expiresAt = clock.millis() + ttl.toMillis();
        if (state == null) {
            memory.put(key, new Kept(answer.deepCopy(), expiresAt));
            return CompletableFuture.completedFuture(true);
        }
        ObjectNode entry = JSON.createObjectNode();
        entry.put("expiresAt", expiresAt);
        entry.set("answer", answer.deepCopy());
        return state.writeLater(key, entry, ttl);
    }

    /** {@code node} as JSON with its object members in name order, at every depth. */
    static String canonical(JsonNode node) {
        return JSON.writeValueAsString(sorted(node));
    }

    private static JsonNode sorted(JsonNode node) {
        if (node.isObject()) {
            ObjectNode sorted = JSON.createObjectNode();
            Map<String, JsonNode> members = new TreeMap<>();
            node.properties().forEach(entry -> members.put(entry.getKey(), entry.getValue()));
            members.forEach((name, value) -> sorted.set(name, sorted(value)));
            return sorted;
        }
        if (node.isArray()) {
            tools.jackson.databind.node.ArrayNode sorted = JSON.createArrayNode();
            node.forEach(item -> sorted.add(sorted(item)));
            return sorted;
        }
        return node;
    }

}
