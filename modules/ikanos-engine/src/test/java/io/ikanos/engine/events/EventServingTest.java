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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.restlet.Request;
import org.restlet.ext.mcp.McpEventPage;
import org.restlet.ext.mcp.McpEventSubscription;

import com.nimbusds.jwt.JWTClaimsSet;

import io.ikanos.durable.store.EventLog;
import io.ikanos.durable.store.EventRecord;
import io.ikanos.durable.store.StoreProvider;
import io.ikanos.durable.store.StoredSubscription;
import io.ikanos.durable.store.Stores;
import io.ikanos.durable.store.SubscriptionStore;
import io.ikanos.durable.store.memory.MemoryStoreProvider;
import io.ikanos.engine.exposes.OAuth2AuthenticationRestlet;
import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.events.EventPayloadParameterSpec;
import io.ikanos.spec.events.McpExposedEventSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.validation.EventSchemas;
import io.modelcontextprotocol.modern.McpException;

/**
 * Serving exposed events (plan items 7, 8, 35, 37): the event log as an MCP event source, the
 * payload schemas, the scopes of an event, and the webhook subscriptions kept in the store.
 */
class EventServingTest {

    private static final long LIMIT = 10_000;
    private static final String NAME = "shipyard.departures";
    private static final String CONTRACT = "voyages.ship-departed";
    /** Webhook secrets built at runtime, so no literal looks like a leaked signing secret. */
    private static final String SECRET = webhookSecret("secret-value-that-is-long");
    private static final String REFRESHED_SECRET = webhookSecret("refreshed-secret-value-long");

    private final Stores stores = StoreProvider.find("memory").orElseThrow().open(Map.of());

    @AfterEach
    void close() {
        stores.close();
    }

    private static ServedEvent served(List<String> scopes) {
        McpExposedEventSpec spec = new McpExposedEventSpec();
        spec.setRef(CONTRACT);
        spec.setFilter("!has(args.imo) || data.imo == args.imo");
        Map<String, InputParameterSpec> inputs = new LinkedHashMap<>();
        InputParameterSpec imo = new InputParameterSpec();
        imo.setType("string");
        inputs.put("imo", imo);
        Map<String, EventPayloadParameterSpec> payload = Map.of("imo",
                new EventPayloadParameterSpec("string"));
        return new ServedEvent(NAME, CONTRACT, null, ServedEvent.named(inputs), payload,
                new SubscriberView(NAME, spec, payload, LIMIT), scopes);
    }

    private void append(String id, String imo) {
        stores.events().append(List.of(new EventRecord(id, CONTRACT, Instant.now(),
                EventPayloads.encode(IkanosMappers.json().createObjectNode().put("imo", imo),
                        Map.of()))));
    }

    // Source

    @Test
    void sourceShouldStartANewReaderAtTheHeadThenReadWhatFollows() {
        append("e-1", "IMO1");
        EventLogSource source = new EventLogSource(stores.events(), false,
                List.of(served(List.of())));

        McpEventPage now = source.read(NAME, Map.of(), null, 10, null);
        assertTrue(now.events().isEmpty());
        append("e-2", "IMO2");
        append("e-3", "IMO3");
        McpEventPage page = source.read(NAME, Map.of(), now.cursor(), 10, null);

        assertEquals(List.of("e-2", "e-3"), page.events().stream().map(e -> e.eventId())
                .toList());
        assertEquals("IMO2", page.events().get(0).data().get("imo"));
        assertFalse(page.truncated());
        assertEquals(source.format(3), page.cursor());
        assertTrue(source.read(NAME, Map.of(), page.cursor(), 10, null).events().isEmpty());
    }

    @Test
    void sourceShouldApplyEachSubscribersFilterAndStillMoveItsCursor() {
        EventLogSource source = new EventLogSource(stores.events(), true,
                List.of(served(List.of())));
        String start = source.read(NAME, Map.of(), null, 10, null).cursor();
        append("e-1", "IMO1");
        append("e-2", "IMO2");

        McpEventPage page = source.read(NAME, Map.of("imo", "IMO2"), start, 10, null);

        assertEquals(1, page.events().size());
        assertEquals("e-2", page.events().get(0).eventId());
        assertEquals("d.2", page.cursor());
    }

    @Test
    void sourceShouldReadAForeignOrFutureCursorAsAGapFromTheStart() {
        append("e-1", "IMO1");
        EventLogSource source = new EventLogSource(stores.events(), false,
                List.of(served(List.of())));
        EventLogSource earlier = new EventLogSource(stores.events(), false,
                List.of(served(List.of())));

        for (String cursor : new String[] {earlier.format(1), source.format(99), "nonsense",
                "d.1"}) {
            McpEventPage page = source.read(NAME, Map.of(), cursor, 10, null);
            assertTrue(page.truncated(), cursor);
            assertEquals(1, page.events().size(), cursor);
        }
    }

    @Test
    void sourceShouldSkipEventsOlderThanTheClientsFloorAndRefuseAnUnknownName() {
        EventLogSource source = new EventLogSource(stores.events(), true,
                List.of(served(List.of())));
        String start = source.read(NAME, Map.of(), null, 10, null).cursor();
        append("e-1", "IMO1");

        assertTrue(source.read(NAME, Map.of(), start, 10, Instant.now().plusSeconds(60))
                .events().isEmpty());
        assertThrows(McpException.class, () -> source.read("other", Map.of(), null, 10, null));
    }

    @Test
    void sourceShouldSayThereIsMoreWhenAPageIsFull() {
        EventLogSource source = new EventLogSource(stores.events(), true,
                List.of(served(List.of())));
        String start = source.read(NAME, Map.of(), null, 10, null).cursor();
        append("e-1", "IMO1");
        append("e-2", "IMO2");

        McpEventPage page = source.read(NAME, Map.of(), start, 1, null);

        assertEquals(1, page.events().size());
        assertTrue(page.hasMore());
    }

    // Schemas

    @Test
    void payloadSchemaShouldDescribeFieldsRequiredOnesAndNestedShapes() {
        EventPayloadParameterSpec imo = new EventPayloadParameterSpec("string");
        imo.setRequired(true);
        imo.setDescription("The ship");
        EventPayloadParameterSpec crew = new EventPayloadParameterSpec("array");
        EventPayloadParameterSpec member = new EventPayloadParameterSpec("object");
        member.setProperties(Map.of("name", new EventPayloadParameterSpec("string")));
        crew.setItems(member);
        Map<String, EventPayloadParameterSpec> fields = new LinkedHashMap<>();
        fields.put("imo", imo);
        fields.put("crew", crew);

        Map<String, Object> schema = EventSchemas.payloadSchema(fields);

        assertEquals("object", schema.get("type"));
        assertEquals(List.of("imo"), schema.get("required"));
        Map<?, ?> properties = (Map<?, ?>) schema.get("properties");
        assertEquals(Map.of("type", "string", "description", "The ship"), properties.get("imo"));
        Map<?, ?> items = (Map<?, ?>) ((Map<?, ?>) properties.get("crew")).get("items");
        assertEquals("object", items.get("type"));
        assertEquals(Map.of("type", "object"), EventSchemas.payloadSchema(Map.of()));
    }

    // Access

    private static Request withToken(String scope, Instant expiry) {
        Request request = new Request();
        JWTClaimsSet.Builder claims = new JWTClaimsSet.Builder().subject("agent")
                .claim("scope", scope);
        if (expiry != null) {
            claims.expirationTime(Date.from(expiry));
        }
        request.getAttributes().put(OAuth2AuthenticationRestlet.VALIDATED_CLAIMS_ATTRIBUTE,
                claims.build());
        return request;
    }

    @Test
    void accessShouldServeAnEventWithoutScopesToEveryone() {
        EventAccess access = new EventAccess(List.of(served(List.of())), Clock.systemUTC());

        assertTrue(access.allows(NAME, null, null, true));
        assertTrue(access.allows(NAME, null, null, false));
    }

    @Test
    void accessShouldNeedEveryScopeAndAnUnexpiredToken() {
        Instant now = Instant.parse("2026-12-21T08:00:00Z");
        EventAccess access = new EventAccess(List.of(served(List.of("ships:read"))),
                Clock.fixed(now, ZoneOffset.UTC));

        assertFalse(access.allows(NAME, "p", null, true));
        assertFalse(access.allows(NAME, "p", withToken("other", null), true));
        assertFalse(access.allows(NAME, "p", withToken("ships:read", now.minusSeconds(1)), true));
        // No grant yet: a delivery is refused
        assertFalse(access.allows(NAME, "p", null, false));

        assertTrue(access.allows(NAME, "p", withToken("ships:read", now.plusSeconds(60)), true));
        assertTrue(access.allows(NAME, "p", null, false));
        assertFalse(access.allows(NAME, "q", null, false));
    }

    @Test
    void accessShouldRefuseADeliveryOnceTheGrantingTokenExpired() {
        Instant now = Instant.parse("2026-12-21T08:00:00Z");
        MutableClock clock = new MutableClock(now);
        EventAccess access = new EventAccess(List.of(served(List.of("ships:read"))), clock);
        assertTrue(access.allows(NAME, "p", withToken("ships:read", now.plusSeconds(60)), true));

        clock.now = now.plusSeconds(61);

        assertFalse(access.allows(NAME, "p", null, false));
    }

    @Test
    void accessShouldKeepTheLaterOfARestoredAndAKnownGrant() {
        EventAccess access = new EventAccess(List.of(served(List.of("ships:read"))),
                Clock.systemUTC());
        Instant later = Instant.now().plus(Duration.ofHours(2));

        access.restore("p", NAME, later);
        access.restore("p", NAME, Instant.now());
        access.restore("p", NAME, null);

        assertEquals(later, access.grantOf("p", NAME));
    }

    // Subscriptions

    private static SecretKey key() throws Exception {
        KeyGenerator generator = KeyGenerator.getInstance("AES");
        generator.init(128);
        return generator.generateKey();
    }

    private static String webhookSecret(String key) {
        return "whsec_" + Base64.getEncoder().encodeToString(key.getBytes(StandardCharsets.UTF_8));
    }

    private static McpEventSubscription subscription(String id) {
        return new McpEventSubscription(id, "principal", NAME, Map.of("imo", "IMO1"),
                "https://hooks.example/a", SECRET, null,
                null, Instant.parse("2026-12-22T08:00:00Z"),
                Instant.parse("2026-12-21T08:00:00Z"), "d.4");
    }

    @Test
    void subscriptionsShouldKeepEachFieldSealedAndItsGrant() throws Exception {
        EventAccess access = new EventAccess(List.of(served(List.of("ships:read"))),
                Clock.systemUTC());
        Instant grant = Instant.now().plus(Duration.ofHours(1));
        access.restore("principal", NAME, grant);
        SecretKey key = key();
        StoredSubscriptions store = new StoredSubscriptions(stores.subscriptions(), key, true,
                "replica-a", access);
        McpEventSubscription subscription = subscription("s-1");

        store.put(subscription).block();

        assertEquals(subscription, store.get("s-1").block());
        StoredSubscription stored = stores.subscriptions().get("s-1").orElseThrow();
        String raw = new String(stored.value(), java.nio.charset.StandardCharsets.ISO_8859_1);
        assertFalse(raw.contains("whsec_"), "the secret is sealed");
        assertFalse(raw.contains("hooks.example"), "the URL is sealed");
        EventAccess restarted = new EventAccess(List.of(served(List.of("ships:read"))),
                Clock.systemUTC());
        new StoredSubscriptions(stores.subscriptions(), key, true, "replica-a", restarted)
                .get("s-1").block();
        assertEquals(grant, restarted.grantOf("principal", NAME));
        assertTrue(store.isDurable());
        assertTrue(store.delete("s-1").block());
        assertEquals(null, store.get("s-1").block());
    }

    @Test
    void subscriptionsShouldReadAsNoneUnderAnotherKey() throws Exception {
        EventAccess access = new EventAccess(List.of(served(List.of())), Clock.systemUTC());
        new StoredSubscriptions(stores.subscriptions(), key(), true, "a", access)
                .put(subscription("s-1")).block();

        StoredSubscriptions other = new StoredSubscriptions(stores.subscriptions(), key(), true, "a",
                access);

        assertEquals(null, other.get("s-1").block());
        assertTrue(other.list(NAME).collectList().block().isEmpty());
    }

    @Test
    void listShouldListEveryStoredSubscriptionWithoutTakingItsLease() throws Exception {
        EventAccess access = new EventAccess(List.of(served(List.of())), Clock.systemUTC());
        SecretKey key = key();
        StoredSubscriptions a = new StoredSubscriptions(stores.subscriptions(), key, true, "a", access);
        StoredSubscriptions b = new StoredSubscriptions(stores.subscriptions(), key, true, "b", access);
        storeUnleased(a, subscription("s-1"));

        // Restlet claims each one before delivering it: listing takes no lease
        assertEquals(List.of(subscription("s-1")), b.list(NAME).collectList().block());
        assertTrue(a.claim("s-1").block());
        assertFalse(b.claim("s-1").block());
    }

    @Test
    void subscriptionsShouldNotCallThemselvesDurableWithoutADeclaredKey() throws Exception {
        EventAccess access = new EventAccess(List.of(served(List.of())), Clock.systemUTC());

        assertFalse(new StoredSubscriptions(stores.subscriptions(), key(), false, "a", access)
                .isDurable());
    }

    // Two replicas sharing one store, called as Restlet's events extension calls them

    /** A replica's store of the subscriptions, on {@code shared}, its leases timed by clock. */
    private static StoredSubscriptions replicaOn(Stores shared, SecretKey key, String owner,
            Clock clock) {
        StoredSubscriptions store = new StoredSubscriptions(shared.subscriptions(), key, true,
                owner, new EventAccess(List.of(served(List.of())), clock));
        store.setClock(clock);
        return store;
    }

    /** What Restlet does on a refresh: reads, rotates the secret, extends, stores back. */
    private static McpEventSubscription refresh(StoredSubscriptions replica, String id,
            Instant now) {
        McpEventSubscription refreshed = replica.get(id).block()
                .withSecret(REFRESHED_SECRET, now.plusSeconds(60))
                .withExpiry(now.plus(Duration.ofHours(2)));
        replica.put(refreshed).block();
        return refreshed;
    }

    @Test
    void claimShouldLetOnlyTheDeliveringReplicaDeliverAfterARefreshOnTheOther()
            throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-21T08:00:00Z"));
        Stores shared = MemoryStoreProvider.openStores(clock);
        SecretKey key = key();
        StoredSubscriptions a = replicaOn(shared, key, "a", clock);
        StoredSubscriptions b = replicaOn(shared, key, "b", clock);
        // Subscribe on a: claimed before it is stored, then stored
        assertTrue(a.claim("s-1").block());
        a.put(subscription("s-1")).block();

        // Refresh on b, which delivers nothing yet: it asks before starting a pump
        refresh(b, "s-1", clock.now);

        assertFalse(b.claim("s-1").block(), "b starts no second pump");
        assertTrue(a.claim("s-1").block(), "a keeps delivering on its next recovery pass");
        shared.close();
    }

    @Test
    void claimShouldStopTheReplicaWhoseLeaseAnotherTookOver() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-21T08:00:00Z"));
        Stores shared = MemoryStoreProvider.openStores(clock);
        SecretKey key = key();
        StoredSubscriptions a = replicaOn(shared, key, "a", clock);
        StoredSubscriptions b = replicaOn(shared, key, "b", clock);
        a.put(subscription("s-1")).block();
        // a stalls past its lease; b's recovery pass takes the subscription over
        clock.now = clock.now.plus(StoredSubscriptions.LEASE).plusSeconds(1);
        assertTrue(b.claim("s-1").block());

        assertFalse(a.claim("s-1").block(), "a stops its pump on its next recovery pass");
        shared.close();
    }

    @Test
    void releaseShouldLetAnotherReplicaTakeTheSubscriptionAtOnce() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-21T08:00:00Z"));
        Stores shared = MemoryStoreProvider.openStores(clock);
        SecretKey key = key();
        StoredSubscriptions a = replicaOn(shared, key, "a", clock);
        StoredSubscriptions b = replicaOn(shared, key, "b", clock);
        a.put(subscription("s-1")).block();

        a.release();

        assertTrue(b.claim("s-1").block(), "taken over on b's next pass, not a lease later");
        shared.close();
    }

    @Test
    void subscriptionOwnerShouldBeTheSameForEveryProcessOfAnUnsharedStore() {
        assertEquals(EventsRuntime.subscriptionOwner(false), EventsRuntime.subscriptionOwner(false));
        assertFalse(EventsRuntime.subscriptionOwner(true)
                .equals(EventsRuntime.subscriptionOwner(true)));
    }

    @Test
    void claimShouldAnswerYesForASubscriptionNotStoredYet() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-21T08:00:00Z"));
        StoredSubscriptions a = replicaOn(stores, key(), "a", clock);

        assertTrue(a.claim("s-new").block());
    }

    @Test
    void claimShouldFailWhileTheLeaseMayStillBeHeldThenAnswerNo() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-21T08:00:00Z"));
        Stores shared = MemoryStoreProvider.openStores(clock);
        boolean[] down = {false};
        SubscriptionStore failing = failingWhen(shared.subscriptions(),
                down);
        StoredSubscriptions a = new StoredSubscriptions(failing, key(), true, "a",
                new EventAccess(List.of(served(List.of())), clock));
        a.setClock(clock);
        a.put(subscription("s-1")).block();
        down[0] = true;

        clock.now = clock.now.plusSeconds(60);
        assertThrows(IllegalStateException.class, () -> a.claim("s-1").block(),
                "an error keeps the running pump while the lease may still be held");
        clock.now = clock.now.plus(StoredSubscriptions.LEASE)
                .minus(StoredSubscriptions.CLAIM_MARGIN).minusSeconds(60);
        assertFalse(a.claim("s-1").block(),
                "stops two recovery periods before another replica may take the lease");
        shared.close();
    }

    @Test
    void claimShouldAnswerNoBeforeTheLeaseEndsWhenRecoveryPassesRunLate() throws Exception {
        Instant held = Instant.parse("2026-12-21T08:00:00Z");
        MutableClock clock = new MutableClock(held);
        boolean[] down = {false};
        StoredSubscriptions a = new StoredSubscriptions(failingWhen(stores.subscriptions(), down),
                key(), true, "a", new EventAccess(List.of(served(List.of())), clock));
        a.setClock(clock);
        a.put(subscription("s-1")).block();
        down[0] = true;
        // Restlet's passes start a minute after the previous one ends; each claim blocks until
        // the failing store gives up, here 30 seconds. Only the claim is replayed: Restlet m5
        // reads the subscription first on a pass and keeps the pump when that read fails
        Duration pass = Duration.ofSeconds(90);
        Instant at = held;
        boolean delivering = true;
        while (delivering && at.isBefore(held.plus(StoredSubscriptions.LEASE))) {
            at = at.plus(pass);
            clock.now = at;
            try {
                delivering = a.claim("s-1").block();
            } catch (IllegalStateException e) {
                // kept while the lease may still be held
            }
        }

        assertTrue(at.isBefore(held.plus(StoredSubscriptions.LEASE)),
                "stopped at " + at + ", before another replica may take the lease");
    }

    @Test
    void claimShouldAnswerNoWhenTheStoreFailsAndNoLeaseWasHeld() throws Exception {
        boolean[] down = {true};
        StoredSubscriptions a = new StoredSubscriptions(failingWhen(stores.subscriptions(), down),
                key(), true, "a", new EventAccess(List.of(served(List.of())), Clock.systemUTC()));

        assertFalse(a.claim("s-1").block());
    }

    @Test
    void updateCursorShouldKeepARefreshAnotherReplicaStoredMeanwhile() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-21T08:00:00Z"));
        Stores shared = MemoryStoreProvider.openStores(clock);
        SecretKey key = key();
        StoredSubscriptions a = replicaOn(shared, key, "a", clock);
        StoredSubscriptions b = replicaOn(shared, key, "b", clock);
        a.put(subscription("s-1")).block();
        // b reads for a refresh, a saves its position, b stores the refresh with what it read
        McpEventSubscription read = b.get("s-1").block();
        a.updateCursor("s-1", "d.9").block();
        McpEventSubscription refreshed = read
                .withSecret(REFRESHED_SECRET, clock.now)
                .withExpiry(clock.now.plus(Duration.ofHours(2)));
        b.put(refreshed).block();

        McpEventSubscription stored = a.get("s-1").block();
        assertEquals(refreshed.withCursor("d.9"), stored);
        shared.close();
    }

    @Test
    void updateCursorShouldNotSaveForAReplicaAnotherTookOver() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-21T08:00:00Z"));
        Stores shared = MemoryStoreProvider.openStores(clock);
        SecretKey key = key();
        StoredSubscriptions a = replicaOn(shared, key, "a", clock);
        StoredSubscriptions b = replicaOn(shared, key, "b", clock);
        a.put(subscription("s-1")).block();
        clock.now = clock.now.plus(StoredSubscriptions.LEASE).plusSeconds(1);
        assertTrue(b.claim("s-1").block());
        b.updateCursor("s-1", "d.7").block();

        a.updateCursor("s-1", "d.5").block();

        assertEquals("d.7", b.get("s-1").block().cursor());
        shared.close();
    }

    @Test
    void getShouldReadTheCursorSealedInASubscriptionStoredBeforeItWasKeptApart()
            throws Exception {
        StoredSubscriptions a = replicaOn(stores, key(), "a", Clock.systemUTC());
        storeUnleased(a, subscription("s-1"));

        assertEquals("d.4", a.get("s-1").block().cursor());
    }

    /** A subscription store that fails each call while {@code down[0]}. */
    private static SubscriptionStore failingWhen(
            SubscriptionStore store, boolean[] down) {
        return (SubscriptionStore) Proxy.newProxyInstance(
                EventServingTest.class.getClassLoader(),
                new Class<?>[] {SubscriptionStore.class},
                (proxy, method, args) -> {
                    if (down[0]) {
                        throw new IllegalStateException("store unreachable");
                    }
                    try {
                        return method.invoke(store, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    private static StoredSubscriptions.Schemas schemas(String payload, String input) {
        return new StoredSubscriptions.Schemas(IkanosMappers.json().readTree(input),
                IkanosMappers.json().readTree(payload));
    }

    private static final String WITH_IMO = """
            {"type":"object","properties":{"imo":{"type":"string"},"berth":{"type":"string"}},
             "required":["imo"]}""";
    private static final String WITHOUT_BERTH = """
            {"type":"object","properties":{"imo":{"type":"string"}},"required":["imo"]}""";
    private static final String WITH_FLAG = """
            {"type":"object","properties":{"imo":{"type":"string"},"berth":{"type":"string"},
             "flag":{"type":"string"}},"required":["imo"]}""";
    private static final String ARGS = """
            {"type":"object","properties":{"imo":{"type":"string"}}}""";

    /** A replica's store of the subscriptions, under the current schemas, telling broken ones. */
    private StoredSubscriptions replica(SecretKey key, String owner, String payload,
            List<StoredSubscriptions.Broken> broken) {
        EventAccess access = new EventAccess(List.of(served(List.of())), Clock.systemUTC());
        StoredSubscriptions store = new StoredSubscriptions(stores.subscriptions(), key, true,
                owner, access);
        store.setSchemas(Map.of(NAME, schemas(payload, ARGS)));
        store.onBroken(broken::add);
        return store;
    }

    /** Stores a subscription sealed by {@code store}, its lease free, as after its holder left. */
    private void storeUnleased(StoredSubscriptions store, McpEventSubscription subscription) {
        stores.subscriptions().put(new StoredSubscription(subscription.id(), subscription.name(),
                store.seal(subscription), subscription.expiresAt(), subscription.createdAt()));
    }

    @Test
    void claimShouldTellASubscriptionWhosePayloadLostAFieldWhenItTakesItOver() throws Exception {
        SecretKey key = key();
        List<StoredSubscriptions.Broken> broken = new ArrayList<>();
        storeUnleased(replica(key, "a", WITH_IMO, broken), subscription("s-1"));

        StoredSubscriptions next = replica(key, "b", WITHOUT_BERTH, broken);
        next.claim("s-1").block();
        next.claim("s-1").block();

        assertEquals(1, broken.size(), "told once: " + broken);
        assertEquals("s-1", broken.get(0).id());
        assertEquals("principal", broken.get(0).principal());
        assertEquals("payloadSchema", broken.get(0).feature());
    }

    @Test
    void claimShouldNotTellASubscriptionItCannotTakeOverYet() throws Exception {
        SecretKey key = key();
        List<StoredSubscriptions.Broken> broken = new ArrayList<>();
        // Replica a still holds its lease, as for a few minutes after a restart
        replica(key, "a", WITH_IMO, broken).put(subscription("s-1")).block();

        replica(key, "b", WITHOUT_BERTH, broken).claim("s-1").block();

        assertTrue(broken.isEmpty(), broken.toString());
    }

    @Test
    void claimShouldTellNothingWhenThePayloadOnlyGainedAField() throws Exception {
        SecretKey key = key();
        List<StoredSubscriptions.Broken> broken = new ArrayList<>();
        storeUnleased(replica(key, "a", WITH_IMO, broken), subscription("s-1"));

        replica(key, "b", WITH_FLAG, broken).claim("s-1").block();

        assertTrue(broken.isEmpty(), broken.toString());
    }

    @Test
    void putShouldKeepTheSchemasASubscriptionWasMadeAgainstWhenWritingItBack() throws Exception {
        SecretKey key = key();
        List<StoredSubscriptions.Broken> broken = new ArrayList<>();
        storeUnleased(replica(key, "a", WITH_IMO, broken), subscription("s-1"));

        // The new process writes the cursor back under the new schemas
        StoredSubscriptions next = replica(key, "b", WITHOUT_BERTH, broken);
        next.put(next.get("s-1").block()).block();
        next.claim("s-1").block();

        assertEquals(1, broken.size(), broken.toString());
    }

    @Test
    void putShouldSealANewSubscriptionUnderAnEndedOnesIdWithTheCurrentSchemas()
            throws Exception {
        SecretKey key = key();
        List<StoredSubscriptions.Broken> broken = new ArrayList<>();
        storeUnleased(replica(key, "a", WITH_IMO, broken), subscription("s-1"));
        StoredSubscriptions next = replica(key, "b", WITHOUT_BERTH, broken);
        // Read for its grants, then ended elsewhere, and subscribed again under the same ID
        next.get("s-1").block();
        stores.subscriptions().delete("s-1");
        McpEventSubscription again = subscription("s-1");
        next.put(new McpEventSubscription(again.id(), again.principal(), again.name(),
                again.arguments(), again.url(), again.secret(), null, null, again.expiresAt(),
                again.createdAt().plusSeconds(60), again.cursor())).block();

        next.claim("s-1").block();

        assertTrue(broken.isEmpty(), broken.toString());
    }

    @Test
    void claimShouldNotJudgeASubscriptionMadeBeforeSchemasWereSealed() throws Exception {
        SecretKey key = key();
        List<StoredSubscriptions.Broken> broken = new ArrayList<>();
        StoredSubscriptions unsealed = new StoredSubscriptions(stores.subscriptions(), key, true,
                "a", new EventAccess(List.of(served(List.of())), Clock.systemUTC()));
        storeUnleased(unsealed, subscription("s-1"));

        replica(key, "b", WITHOUT_BERTH, broken).claim("s-1").block();

        assertTrue(broken.isEmpty(), broken.toString());
    }

    @Test
    void accessShouldReloadALaterGrantAnotherReplicaStoredBeforeRefusingADelivery()
            throws Exception {
        Instant now = Instant.parse("2026-12-21T08:00:00Z");
        MutableClock clock = new MutableClock(now);
        SecretKey key = key();
        List<ServedEvent> served = List.of(served(List.of("ships:read")));
        // Replica a delivers, with the grant of the token that subscribed
        EventAccess a = new EventAccess(served, clock);
        StoredSubscriptions storeA = new StoredSubscriptions(stores.subscriptions(), key, true,
                "a", a);
        assertTrue(a.allows(NAME, "principal", withToken("ships:read", now.plusSeconds(60)),
                true));
        storeA.put(subscription("s-1")).block();
        // Replica b serves the refresh, with a later token, and stores its grant
        EventAccess b = new EventAccess(served, clock);
        StoredSubscriptions storeB = new StoredSubscriptions(stores.subscriptions(), key, true,
                "b", b);
        assertTrue(b.allows(NAME, "principal", withToken("ships:read", now.plusSeconds(3600)),
                true));
        storeB.put(subscription("s-1")).block();

        clock.now = now.plusSeconds(61);

        assertTrue(a.allows(NAME, "principal", null, false));
        clock.now = now.plusSeconds(3601);
        assertFalse(a.allows(NAME, "principal", null, false));
    }

    @Test
    void accessShouldForgetExpiredGrants() {
        Instant now = Instant.parse("2026-12-21T08:00:00Z");
        MutableClock clock = new MutableClock(now);
        EventAccess access = new EventAccess(List.of(served(List.of("ships:read"))), clock);
        access.restore("p", NAME, now.plusSeconds(10));
        access.restore("q", NAME, now.plusSeconds(100));

        clock.now = now.plusSeconds(11);
        access.evictExpired();

        assertEquals(null, access.grantOf("p", NAME));
        assertEquals(now.plusSeconds(100), access.grantOf("q", NAME));
    }

    // Retention

    @Test
    void retentionShouldKeepAWeekOnADurableLogAndADayOrTenThousandEventsInMemory() {
        EventLog.Retention durable = EventsRuntime.retention(true);
        EventLog.Retention memory = EventsRuntime.retention(false);

        assertEquals(Duration.ofDays(7), durable.window());
        assertEquals(0, durable.maxEvents());
        assertEquals(Duration.ofDays(1), memory.window());
        assertEquals(10_000, memory.maxEvents());
        assertEquals(Duration.ofHours(1), durable.floor());
        assertEquals(Duration.ofHours(1), memory.floor());
    }

    @Test
    void sourceShouldReadACursorRetentionPassedAsAGap() {
        EventLogSource source = new EventLogSource(stores.events(), false,
                List.of(served(List.of())));
        String start = source.read(NAME, Map.of(), null, 10, null).cursor();
        append("e-1", "IMO1");
        append("e-2", "IMO2");
        String afterFirst = source.read(NAME, Map.of(), start, 1, null).cursor();
        append("e-3", "IMO3");

        stores.events().prune(Instant.now().plus(Duration.ofDays(2)),
                name -> EventsRuntime.retention(false));

        assertTrue(source.read(NAME, Map.of(), afterFirst, 10, null).truncated());
    }

    // Callback origins

    @Test
    void callbackOriginsShouldBeReadFromTheEnvironmentThenTheProperty() {
        assertEquals(Set.of("http://127.0.0.1:9000", "https://hooks.local"),
                EventsRuntime.callbackOrigins(
                        name -> " http://127.0.0.1:9000/ , https://hooks.local ,", name -> null));
        assertEquals(Set.of("http://localhost:1"), EventsRuntime.callbackOrigins(name -> null,
                name -> "http://localhost:1"));
        assertTrue(EventsRuntime.callbackOrigins(name -> null, name -> null).isEmpty());
    }

    private static final class MutableClock extends Clock {
        Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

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
    }
}
