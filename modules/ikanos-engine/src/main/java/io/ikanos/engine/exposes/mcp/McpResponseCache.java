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

import java.time.Clock;
import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.CallerClaims;
import io.ikanos.engine.execution.ClientState;
import io.ikanos.engine.util.Digests;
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
 * <p>An answer is kept under a digest of the capability's spec digest (so a changed spec never
 * serves an answer of the previous one), the method, the tool name or resource URI, the full
 * arguments ({@link McpRequestState#digest}, which sorts object members) and the caller: the
 * owner the authentication names ({@link McpCallContext#principal}, which holds the issuer and
 * subject, client id or forwarded identity) and its validated token claims, the ones that change
 * with every token left out, so a tool that reads a claim never serves another token's answer. A
 * caller let through without a credential ({@code access: anonymous}) on an adapter with
 * {@code authentication} gets no key, so is never served from the cache; on an adapter without
 * one, every caller is the same anonymous one. Callers that the adapter's {@code bearer},
 * {@code basic} or {@code apikey} lets through share that one credential, so one partition.</p>
 *
 * <p>Access is not checked here: the cache sits behind the {@code authorization} check, which runs
 * on every request, a hit included. What may not be cached (an error, a task, a call that asks)
 * is the handlers' to leave out.</p>
 *
 * <p>Under durability {@code local} or {@code distributed} the answers are kept in its store ({@link ClientState}, namespace
 * {@code exposes/<namespace>}, sealed), shared by the replicas, written off the call path; a
 * store that fails means no caching, not a fall back to memory. Under {@code none},
 * {@code memory}, whose store is unbounded, or a {@code store.poolSize} of 1, which leaves no
 * connection for these writes ({@link ClientState#writtenLater}), in this
 * process, serialized, at most {@link #MAX_MEMORY_BYTES} for this adapter, the least recently used out
 * first. An answer larger than {@link #MAX_ANSWER_BYTES} is not kept.</p>
 */
public final class McpResponseCache {

    /**
     * The most bytes of answers kept in process, under durability {@code none} or
     * {@code memory} or a {@code store.poolSize} of 1, each counted with its key and
     * bookkeeping ({@link #ENTRY_OVERHEAD}).
     */
    static final int MAX_MEMORY_BYTES = 32 * 1024 * 1024;

    /** The bytes counted for each answer kept in process beyond its own and its key's. */
    static final int ENTRY_OVERHEAD = 160;

    /** The longest an answer lives in the store, whatever its {@code ttl}. */
    static final Duration MAX_STORED_TTL = Duration.ofHours(24);

    /** The largest answer kept, serialized. */
    static final int MAX_ANSWER_BYTES = 1024 * 1024;

    /** The claims that change with each token of the same caller, left out of the key. */
    static final Set<String> TOKEN_CLAIMS = Set.of("exp", "iat", "nbf", "jti", "auth_time",
            "nonce", "at_hash", "c_hash", "uti", "aio", "rh");

    /** The longest {@code ttl} honored: a longer one is cut to it. */
    static final Duration MAX_TTL = Duration.ofDays(365);

    private static final ObjectMapper JSON = IkanosMappers.json();

    /** An answer kept, serialized, until {@code expiresAt} (epoch millis). */
    private record Kept(byte[] answer, long expiresAt) {
    }

    private final ClientState state;
    private final boolean authenticated;
    private final String specDigest;
    private final Clock clock;
    /** The answers kept in process, in access order; guarded by itself. */
    private final LinkedHashMap<String, Kept> memory = new LinkedHashMap<>(16, 0.75f, true);
    /** The bytes {@link #memory} holds; guarded by {@link #memory}. */
    private long memoryBytes;

    McpResponseCache(ClientState state, boolean authenticated, String specDigest, Clock clock) {
        this.state = state;
        this.authenticated = authenticated;
        this.specDigest = specDigest == null ? "" : specDigest;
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
                ClientState.writtenLater(capability, "exposes/" + server.getNamespace()),
                server.getAuthentication() != null,
                capability != null ? capability.getSpecDigest() : null, Clock.systemUTC());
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
        return ttl.compareTo(MAX_TTL) > 0 ? MAX_TTL : ttl;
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
        StringBuilder key = new StringBuilder(specDigest).append('\n')
                .append(McpRequestState.digest(method, name, arguments == null
                        || arguments.isNull() ? JSON.createObjectNode() : arguments))
                .append('\n')
                .append(McpCallContext.principal()).append('\n');
        Map<String, Object> claims = CallerClaims.currentValidatedClaims();
        if (claims != null) {
            Map<String, Object> kept = new TreeMap<>(claims);
            kept.keySet().removeAll(TOKEN_CLAIMS);
            McpRequestState.canonical(JSON.valueToTree(kept), key);
        }
        // Keyed under the store, whose keys are stored in clear; plain in process
        return "response/" + (state != null ? state.keyDigest(key.toString())
                : Digests.sha256Hex(key.toString()));
    }

    /** The answer kept under {@code key}, a copy, or empty when none is kept or it expired. */
    public Optional<ObjectNode> get(String key) {
        long now = clock.millis();
        if (state == null) {
            Kept kept;
            synchronized (memory) {
                kept = memory.get(key);
                if (kept != null && kept.expiresAt() <= now) {
                    // Dead: out at once, rather than first in line to stay
                    memory.remove(key);
                    memoryBytes -= weight(key, kept);
                }
            }
            if (kept == null || kept.expiresAt() <= now) {
                return Optional.empty();
            }
            return Optional.of((ObjectNode) JSON.readTree(kept.answer()));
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
     * @return the write, done when the store has it (at once under {@code none}), with whether
     *         it was kept
     */
    public CompletableFuture<Boolean> put(String key, ObjectNode answer, Duration ttl) {
        byte[] bytes = JSON.writeValueAsBytes(answer);
        if (bytes.length > MAX_ANSWER_BYTES) {
            return CompletableFuture.completedFuture(false);
        }
        long expiresAt = clock.millis() + ttl.toMillis();
        if (state == null) {
            remember(key, new Kept(bytes, expiresAt));
            return CompletableFuture.completedFuture(true);
        }
        // Bounded in life: callers may pick the arguments, and each pair is an entry
        Duration stored = ttl.compareTo(MAX_STORED_TTL) > 0 ? MAX_STORED_TTL : ttl;
        ObjectNode entry = JSON.createObjectNode();
        entry.put("expiresAt", clock.millis() + stored.toMillis());
        entry.set("answer", answer.deepCopy());
        return state.writeLater(key, entry, stored);
    }

    /** The bytes an answer kept in process counts for: its own, its key's and the rest. */
    private static long weight(String key, Kept kept) {
        return kept.answer().length + 2L * key.length() + ENTRY_OVERHEAD;
    }

    /** Keeps an answer in process, the least recently used ones out until it fits. */
    private void remember(String key, Kept kept) {
        synchronized (memory) {
            Kept previous = memory.put(key, kept);
            memoryBytes += weight(key, kept) - (previous != null ? weight(key, previous) : 0);
            Iterator<Map.Entry<String, Kept>> eldest = memory.entrySet().iterator();
            while (memoryBytes > MAX_MEMORY_BYTES && eldest.hasNext()) {
                Map.Entry<String, Kept> next = eldest.next();
                memoryBytes -= weight(next.getKey(), next.getValue());
                eldest.remove();
            }
        }
    }
}
