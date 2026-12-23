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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import io.ikanos.durable.store.Stores;
import io.ikanos.durable.store.memory.MemoryStoreProvider;
import io.ikanos.engine.execution.ClientState;
import io.ikanos.engine.exposes.CallerClaims;
import io.ikanos.spec.exposes.mcp.McpCacheSpec;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

class McpResponseCacheTest {

    private static final ObjectMapper JSON = IkanosMappers.json();

    /** A clock the test moves. */
    private static final class MovingClock extends Clock {
        private volatile Instant now = Instant.parse("2026-12-22T10:00:00Z");

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }

        void advance(Duration by) {
            now = now.plus(by);
        }
    }

    private final MovingClock clock = new MovingClock();

    private static ObjectNode answer(String text) {
        ObjectNode answer = JSON.createObjectNode();
        answer.putArray("content").addObject().put("type", "text").put("text", text);
        answer.put("resultType", "complete");
        return answer;
    }

    private static JsonNode arguments(String json) {
        return JSON.readTree(json);
    }

    private static <T> T asCaller(String principal, Map<String, Object> claims,
            java.util.function.Supplier<T> work) {
        return McpCallContext.as(principal,
                () -> CallerClaims.runAs(CallerClaims.of(claims), false, work));
    }

    @Test
    void getShouldServeTheKeptAnswerUntilItsTtlEnds() {
        McpResponseCache cache = new McpResponseCache(null, false, "spec", clock);
        String key = cache.keyFor("tools/call", "list-ports", arguments("{\"region\":\"eu\"}"));
        cache.put(key, answer("ports"), Duration.ofMinutes(5));

        assertEquals("ports", cache.get(key).orElseThrow().path("content").get(0)
                .path("text").asString());
        clock.advance(Duration.ofMinutes(5));
        assertTrue(cache.get(key).isEmpty());
    }

    @Test
    void getShouldReturnACopyThatTheCallerMayChange() {
        McpResponseCache cache = new McpResponseCache(null, false, "spec", clock);
        String key = cache.keyFor("tools/call", "list-ports", null);
        cache.put(key, answer("ports"), Duration.ofMinutes(5));

        cache.get(key).orElseThrow().put("ttlMs", 1);

        assertTrue(cache.get(key).orElseThrow().path("ttlMs").isMissingNode());
    }

    @Test
    void keyForShouldNotDependOnTheOrderOfTheArguments() {
        McpResponseCache cache = new McpResponseCache(null, false, "spec", clock);

        assertEquals(cache.keyFor("tools/call", "t", arguments("{\"a\":1,\"b\":{\"c\":2,\"d\":3}}")),
                cache.keyFor("tools/call", "t", arguments("{\"b\":{\"d\":3,\"c\":2},\"a\":1}")));
    }

    @Test
    void keyForShouldDifferForOtherArgumentsNamesOrMethods() {
        McpResponseCache cache = new McpResponseCache(null, false, "spec", clock);
        String key = cache.keyFor("tools/call", "t", arguments("{\"a\":1}"));

        assertNotEquals(key, cache.keyFor("tools/call", "t", arguments("{\"a\":2}")));
        assertNotEquals(key, cache.keyFor("tools/call", "u", arguments("{\"a\":1}")));
        assertNotEquals(key, cache.keyFor("resources/read", "t", arguments("{\"a\":1}")));
    }

    @Test
    void keyForShouldDifferForAnotherCaller() {
        McpResponseCache cache = new McpResponseCache(null, true, "spec", clock);
        String alice = asCaller("mcp:harbor:sub:https://idp:alice", Map.of("sub", "alice"),
                () -> cache.keyFor("tools/call", "t", null));
        String bob = asCaller("mcp:harbor:sub:https://idp:bob", Map.of("sub", "bob"),
                () -> cache.keyFor("tools/call", "t", null));

        assertNotEquals(alice, bob);
    }

    @Test
    void keyForShouldDifferWhenTheSameCallerCarriesOtherClaims() {
        McpResponseCache cache = new McpResponseCache(null, true, "spec", clock);
        String reader = asCaller("owner", Map.of("sub", "alice", "role", "reader"),
                () -> cache.keyFor("tools/call", "t", null));
        String admin = asCaller("owner", Map.of("sub", "alice", "role", "admin"),
                () -> cache.keyFor("tools/call", "t", null));

        assertNotEquals(reader, admin);
    }

    @Test
    void keyForShouldIgnoreTheClaimsThatChangeWithEachToken() {
        McpResponseCache cache = new McpResponseCache(null, true, "spec", clock);
        String first = asCaller("owner", Map.of("sub", "alice", "exp", 1, "iat", 0, "jti", "a"),
                () -> cache.keyFor("tools/call", "t", null));
        String next = asCaller("owner", Map.of("sub", "alice", "exp", 2, "iat", 1, "jti", "b"),
                () -> cache.keyFor("tools/call", "t", null));

        assertEquals(first, next);
    }

    @Test
    void keyForShouldRefuseACallerWithoutCredentialOnAnAdapterThatAuthenticates() {
        McpResponseCache cache = new McpResponseCache(null, true, "spec", clock);

        assertNull(CallerClaims.runAs(null, true,
                () -> cache.keyFor("tools/call", "t", null)));
    }

    @Test
    void keyForShouldShareOnePartitionWithoutAuthentication() {
        McpResponseCache cache = new McpResponseCache(null, false, "spec", clock);

        assertEquals(cache.keyFor("tools/call", "t", null), CallerClaims.runAs(null, true,
                () -> cache.keyFor("tools/call", "t", null)));
    }

    @Test
    void putShouldNotKeepAnAnswerLargerThanTheBound() {
        McpResponseCache cache = new McpResponseCache(null, false, "spec", clock);
        String key = cache.keyFor("tools/call", "t", null);

        boolean kept = cache.put(key, answer("x".repeat(McpResponseCache.MAX_ANSWER_BYTES)),
                Duration.ofMinutes(1)).join();

        assertTrue(!kept && cache.get(key).isEmpty());
    }

    @Test
    void putShouldForgetTheLeastRecentlyUsedAnswersBeyondTheMemoryBound() {
        McpResponseCache cache = new McpResponseCache(null, false, "spec", clock);
        String large = "x".repeat(600 * 1024);
        int count = McpResponseCache.MAX_MEMORY_BYTES / (600 * 1024) + 2;
        for (int i = 0; i < count; i++) {
            cache.put("k" + i, answer(large), Duration.ofMinutes(1));
            // Read the first one again, so the second is the least recently used
            cache.get("k0");
        }

        assertTrue(cache.get("k0").isPresent());
        assertTrue(cache.get("k1").isEmpty());
        assertTrue(cache.get("k" + (count - 1)).isPresent());
    }

    @Test
    void keyForShouldDifferForAnotherSpec() {
        assertNotEquals(new McpResponseCache(null, false, "spec-1", clock)
                .keyFor("tools/call", "t", null),
                new McpResponseCache(null, false, "spec-2", clock)
                        .keyFor("tools/call", "t", null));
    }

    @Test
    void getShouldServeAnAnswerAnotherReplicaKeptInTheStore() throws Exception {
        Stores stores = MemoryStoreProvider.openStores(Clock.systemUTC());
        javax.crypto.SecretKey key = McpRequestState.randomKey();
        McpResponseCache podA = new McpResponseCache(
                ClientState.over(stores.clients(), "exposes/harbor", key, "pod-a"), false, "spec", clock);
        McpResponseCache podB = new McpResponseCache(
                ClientState.over(stores.clients(), "exposes/harbor", key, "pod-b"), false, "spec", clock);
        String entry = podA.keyFor("tools/call", "list-ports", null);

        assertTrue(podA.put(entry, answer("ports"), Duration.ofMinutes(5))
                .get(5, TimeUnit.SECONDS));

        assertEquals("ports", podB.get(entry).orElseThrow().path("content").get(0)
                .path("text").asString());
    }

    @Test
    void getShouldNotServeAStoredAnswerPastItsOwnEnd() throws Exception {
        Stores stores = MemoryStoreProvider.openStores(Clock.systemUTC());
        McpResponseCache cache = new McpResponseCache(ClientState.over(stores.clients(),
                "exposes/harbor", McpRequestState.randomKey(), "pod-a"), false, "spec", clock);
        String entry = cache.keyFor("tools/call", "list-ports", null);
        cache.put(entry, answer("ports"), Duration.ofMinutes(5)).get(5, TimeUnit.SECONDS);

        clock.advance(Duration.ofMinutes(6));

        assertTrue(cache.get(entry).isEmpty());
    }

    @Test
    void storedAnswerShouldLiveAtMostADay() throws Exception {
        Stores stores = MemoryStoreProvider.openStores(Clock.systemUTC());
        McpResponseCache cache = new McpResponseCache(ClientState.over(stores.clients(),
                "exposes/harbor", McpRequestState.randomKey(), "pod-a"), false, "spec", clock);
        String entry = cache.keyFor("tools/call", "list-ports", null);
        cache.put(entry, answer("ports"), Duration.ofDays(365)).get(5, TimeUnit.SECONDS);

        clock.advance(Duration.ofHours(25));

        assertTrue(cache.get(entry).isEmpty());
    }

    @Test
    void memoryShouldCountEachAnswerWithItsKey() {
        McpResponseCache cache = new McpResponseCache(null, false, "spec", clock);
        String first = cache.keyFor("tools/call", "t", null);
        cache.put(first, answer(""), Duration.ofMinutes(1));
        // Tiny answers: without their keys and bookkeeping counted, far more would fit
        int count = McpResponseCache.MAX_MEMORY_BYTES
                / (McpResponseCache.ENTRY_OVERHEAD + 2 * first.length()) + 1;
        for (int i = 0; i < count; i++) {
            cache.put(String.format("%0" + first.length() + "d", i), answer(""),
                    Duration.ofMinutes(1));
        }

        assertTrue(cache.get(first).isEmpty());
    }

    @Test
    void ttlOfShouldCutAVeryLongDurationToAYear() {
        assertEquals(McpResponseCache.MAX_TTL,
                McpResponseCache.ttlOf(new McpCacheSpec("P200000000000D"), "tool 't'"));
    }

    @Test
    void ttlOfShouldRefuseAZeroOrInvalidDuration() {
        assertThrows(IllegalArgumentException.class,
                () -> McpResponseCache.ttlOf(new McpCacheSpec("PT0S"), "tool 't'"));
        assertThrows(IllegalArgumentException.class,
                () -> McpResponseCache.ttlOf(new McpCacheSpec("five minutes"), "tool 't'"));
        assertThrows(IllegalArgumentException.class,
                () -> McpResponseCache.ttlOf(new McpCacheSpec(), "tool 't'"));
    }

    @Test
    void ttlOfShouldReadAPositiveDuration() {
        assertEquals(Duration.ofMinutes(5),
                McpResponseCache.ttlOf(new McpCacheSpec("PT5M"), "tool 't'"));
        assertNull(McpResponseCache.ttlOf(null, "tool 't'"));
    }
}
