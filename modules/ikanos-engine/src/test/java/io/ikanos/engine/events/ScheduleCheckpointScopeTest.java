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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import io.ikanos.durable.store.StoreProvider;
import io.ikanos.durable.store.StoredSubscription;
import io.ikanos.durable.store.Stores;
import io.ikanos.durable.store.SubscriptionStore;
import io.ikanos.spec.events.ScheduleSpec;
import io.ikanos.spec.util.IkanosMappers;

/**
 * The checkpoint and the pause of a schedule belong to a capability (#1566): two capabilities on
 * one store keep and prune their own, a capability that declares no schedule any more has what
 * it left removed ({@link StaleSchedules}), and the lease of a replica that still reads a
 * schedule keeps its state, as does a lease that is only free for a moment. Each store test runs on the memory store and on the H2 one.
 */
class ScheduleCheckpointScopeTest {

    private static final String REF = "voyages.nightly";
    private static final String NAME = "voyages.nightly.schedule";
    private static final String OTHER = "voyages.weekly.schedule";
    /** A consumed source, whose checkpoint carries no scope. */
    private static final String CONSUMED = "registry.ship-changed";
    private static final String MARITIME = SourceCheckpoints.scopeOf("Maritime");
    private static final String FINANCE = SourceCheckpoints.scopeOf("Finance");
    private static final Duration LEASE = Duration.ofMinutes(2);

    @TempDir
    Path folder;

    private Stores stores;

    @AfterEach
    void close() {
        if (stores != null) {
            stores.close();
        }
    }

    private SubscriptionStore store(String type) {
        if (stores == null) {
            stores = StoreProvider.find(type).orElseThrow().open("h2".equals(type)
                    ? Map.of("path", folder.resolve("store").toString()) : Map.of());
        }
        return stores.subscriptions();
    }

    /** The checkpoints of a replica ({@code owner}) of the capability of {@code scope}. */
    private SourceCheckpoints checkpoints(String type, String owner, String scope) {
        return new SourceCheckpoints(store(type), Clock.systemUTC(), owner, scope);
    }

    /** A schedule read once, then left by its reader, with a pause: what a stopped replica leaves. */
    private static void leave(SourceCheckpoints checkpoints, String schedule, String cursor) {
        assertTrue(checkpoints.claim(schedule, LEASE));
        checkpoints.write(schedule, cursor);
        checkpoints.pause(schedule, true);
        checkpoints.release(schedule);
    }

    // ── The scope ──

    @Test
    void scopeShouldBeTheSameForOneTitleAndDifferForAnother() {
        assertEquals(MARITIME, SourceCheckpoints.scopeOf("Maritime"));
        assertNotEquals(MARITIME, FINANCE);
        assertTrue(MARITIME.matches("[0-9a-f]{16}"), MARITIME);
    }

    @Test
    void scopeShouldExistForACapabilityWithoutTitle() {
        assertEquals(SourceCheckpoints.scopeOf(""), SourceCheckpoints.scopeOf(null));
        assertNotEquals(MARITIME, SourceCheckpoints.scopeOf(null));
    }

    @Test
    void identifierShouldCarryTheScopeForAScheduleAndNoneForAConsumedSource() {
        SourceCheckpoints checkpoints = new SourceCheckpoints(null, Clock.systemUTC(), "a",
                MARITIME);

        assertEquals("source:" + MARITIME + ":" + NAME, checkpoints.id(NAME));
        assertEquals("schedule-paused:" + MARITIME + ":" + NAME, checkpoints.pausedId(NAME));
        assertEquals("source:" + CONSUMED, checkpoints.id(CONSUMED));
    }

    // ── Two capabilities on one store ──

    @ParameterizedTest
    @ValueSource(strings = {"memory", "h2"})
    void twoCapabilitiesOnOneStoreShouldKeepTheirOwnCursorAndPauseOfTheSameSchedule(
            String type) {
        SourceCheckpoints maritime = checkpoints(type, "a", MARITIME);
        SourceCheckpoints finance = checkpoints(type, "b", FINANCE);

        // Each takes the lease of its own checkpoint, while the other holds its own
        assertTrue(maritime.claim(NAME, LEASE));
        assertTrue(finance.claim(NAME, LEASE));
        maritime.write(NAME, "m");
        finance.write(NAME, "f");
        maritime.pause(NAME, true);

        assertEquals(Optional.of(Optional.of("m")), maritime.read(NAME));
        assertEquals(Optional.of(Optional.of("f")), finance.read(NAME));
        assertTrue(maritime.isPaused(NAME));
        assertFalse(finance.isPaused(NAME));
    }

    @ParameterizedTest
    @ValueSource(strings = {"memory", "h2"})
    void pruneShouldLeaveTheSchedulesOfAnotherCapabilityOnTheSameStore(String type) {
        SourceCheckpoints maritime = checkpoints(type, "a", MARITIME);
        SourceCheckpoints finance = checkpoints(type, "b", FINANCE);
        // Finance stopped longer than its lease: nothing holds its entries but their scope
        leave(finance, NAME, "f");
        leave(finance, OTHER, "f2");
        leave(maritime, OTHER, "m2");

        // Maritime declares none of these schedules any more
        SourceCheckpoints.Pruned pruned = maritime.prune(source -> true, Duration.ZERO);

        assertEquals(new SourceCheckpoints.Pruned(2, 0, 0), pruned);
        assertEquals(Optional.empty(), maritime.read(OTHER));
        assertFalse(maritime.isPaused(OTHER));
        assertEquals(Optional.of(Optional.of("f")), finance.read(NAME));
        assertEquals(Optional.of(Optional.of("f2")), finance.read(OTHER));
        assertTrue(finance.isPaused(NAME));
        assertTrue(finance.isPaused(OTHER));
    }

    @ParameterizedTest
    @ValueSource(strings = {"memory", "h2"})
    void pruneShouldNotTakeTheLeaseOfAnotherCapabilitysSchedule(String type) {
        SourceCheckpoints maritime = checkpoints(type, "a", MARITIME);
        SourceCheckpoints finance = checkpoints(type, "b", FINANCE);
        leave(finance, NAME, "f");

        maritime.prune(source -> true, Duration.ZERO);

        // A prune never leases an entry of another scope: Finance's reader is not held back
        assertTrue(finance.claim(NAME, LEASE));
    }

    @ParameterizedTest
    @ValueSource(strings = {"memory", "h2"})
    void pruneShouldLeaveAConsumedSourcesCheckpointWhateverThePredicate(String type) {
        SourceCheckpoints maritime = checkpoints(type, "a", MARITIME);
        assertTrue(maritime.claim(CONSUMED, Duration.ZERO));
        maritime.write(CONSUMED, "c");

        assertEquals(new SourceCheckpoints.Pruned(0, 0, 0),
                maritime.prune(source -> true, Duration.ZERO));

        assertEquals(Optional.of(Optional.of("c")), maritime.read(CONSUMED));
    }

    @ParameterizedTest
    @ValueSource(strings = {"memory", "h2"})
    void consumedSourceShouldKeepItsCursorWhenTheCapabilitysTitleChanges(String type) {
        SourceCheckpoints before = checkpoints(type, "a", MARITIME);
        assertTrue(before.claim(CONSUMED, Duration.ZERO));
        before.write(CONSUMED, "c");

        SourceCheckpoints renamed = checkpoints(type, "a", SourceCheckpoints.scopeOf("Fleet"));

        assertEquals(Optional.of(Optional.of("c")), renamed.read(CONSUMED));
        // While its schedules start again: their state is the capability's
        before.write(NAME, "m");
        assertEquals(Optional.empty(), renamed.read(NAME));
    }

    // ── Entries without a scope, as written before #1566 ──

    @ParameterizedTest
    @ValueSource(strings = {"memory", "h2"})
    void entriesWithoutAScopeShouldBeNeitherReadNorPruned(String type) {
        SubscriptionStore store = store(type);
        Instant now = Instant.now();
        store.put(new StoredSubscription("source:" + NAME, SourceCheckpoints.NAME,
                "{\"polled\":true,\"cursor\":\"old\"}".getBytes(), null, now));
        store.put(new StoredSubscription("schedule-paused:" + NAME,
                SourceCheckpoints.PAUSED_NAME, new byte[0], null, now));
        SourceCheckpoints maritime = checkpoints(type, "a", MARITIME);

        // The schedule starts as one never read, not paused
        assertEquals(Optional.empty(), maritime.read(NAME));
        assertFalse(maritime.isPaused(NAME));
        assertTrue(maritime.claim(NAME, LEASE));
        maritime.release(NAME);
        maritime.prune(source -> !source.equals(NAME), Duration.ZERO);
        maritime.prune(source -> true, Duration.ZERO);

        assertTrue(store.get("source:" + NAME).isPresent());
        assertTrue(store.get("schedule-paused:" + NAME).isPresent());
    }

    // ── A lease held by a replica ──

    @ParameterizedTest
    @ValueSource(strings = {"memory", "h2"})
    void pruneShouldNeverRemoveAScheduleWhoseLeaseALiveReplicaHolds(String type) {
        SourceCheckpoints removing = checkpoints(type, "new", MARITIME);
        SourceCheckpoints live = checkpoints(type, "live", MARITIME);
        // A replica of the version that declares the schedule still reads it
        assertTrue(live.claim(NAME, LEASE));
        live.write(NAME, "c");
        live.pause(NAME, true);

        for (int pass = 0; pass < 3; pass++) {
            assertEquals(new SourceCheckpoints.Pruned(0, 2, 0),
                    removing.prune(source -> true, Duration.ZERO));
        }

        assertEquals(Optional.of(Optional.of("c")), live.read(NAME));
        assertTrue(live.isPaused(NAME));
        // The passes took nothing from it: it renews its lease
        assertTrue(live.claim(NAME, LEASE));
        // And once it stops, the next pass removes both
        live.release(NAME);
        assertEquals(new SourceCheckpoints.Pruned(2, 0, 0),
                removing.prune(source -> true, Duration.ZERO));
    }

    // ── A lease that is free for a moment ──

    /** A clock the test sets. */
    private static final class Ticking extends Clock {
        private Instant now = Instant.parse("2026-12-23T10:00:00Z");

        void plus(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public java.time.ZoneId getZone() {
            return java.time.ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }
    }

    private static final Duration GRACE = SourceCheckpoints.PRUNE_GRACE;
    private static final Duration MINUTE = Duration.ofMinutes(1);

    @ParameterizedTest
    @ValueSource(strings = {"memory", "h2"})
    void pruneShouldRemoveAScheduleOnlyOnceItsLeaseWasSeenFreeForTheGrace(String type) {
        Ticking clock = new Ticking();
        SourceCheckpoints removing = new SourceCheckpoints(store(type), clock, "new", MARITIME);
        SourceCheckpoints stopped = checkpoints(type, "old", MARITIME);
        leave(stopped, NAME, "c");

        // Looked at every minute: nothing goes before the grace has passed
        for (int minute = 0; minute < GRACE.toMinutes(); minute++) {
            assertEquals(new SourceCheckpoints.Pruned(0, 0, 2),
                    removing.prune(source -> true, GRACE), "after " + minute + " min");
            clock.plus(MINUTE);
        }

        assertEquals(new SourceCheckpoints.Pruned(2, 0, 0),
                removing.prune(source -> true, GRACE));
        assertEquals(Optional.empty(), stopped.read(NAME));
        assertFalse(stopped.isPaused(NAME));
    }

    @ParameterizedTest
    @ValueSource(strings = {"memory", "h2"})
    void pruneShouldKeepAScheduleAnotherReplicaTakesOverAfterItsReaderStopped(String type) {
        Ticking clock = new Ticking();
        SourceCheckpoints removing = new SourceCheckpoints(store(type), clock, "new", MARITIME);
        SourceCheckpoints first = checkpoints(type, "old-1", MARITIME);
        SourceCheckpoints second = checkpoints(type, "old-2", MARITIME);
        assertTrue(first.claim(NAME, LEASE));
        first.write(NAME, "c");
        first.pause(NAME, true);
        assertEquals(new SourceCheckpoints.Pruned(0, 2, 0),
                removing.prune(source -> true, GRACE));

        // The reader stops; the other replica of its version has not asked for the lease yet
        first.release(NAME);
        clock.plus(MINUTE);
        assertEquals(new SourceCheckpoints.Pruned(0, 0, 2),
                removing.prune(source -> true, GRACE));
        // The look took nothing: the other replica takes the schedule over where it was
        assertTrue(second.claim(NAME, LEASE));
        assertEquals(Optional.of(Optional.of("c")), second.read(NAME));
        assertTrue(second.isPaused(NAME));

        // However long the passes go on, each finds the lease held and starts counting again
        for (int minute = 0; minute < 2 * GRACE.toMinutes(); minute++) {
            clock.plus(MINUTE);
            assertTrue(second.claim(NAME, LEASE));
            assertEquals(new SourceCheckpoints.Pruned(0, 2, 0),
                    removing.prune(source -> true, GRACE));
        }
        assertEquals(Optional.of(Optional.of("c")), second.read(NAME));
        assertTrue(second.isPaused(NAME));
    }

    @ParameterizedTest
    @ValueSource(strings = {"memory", "h2"})
    void pruneShouldStartCountingAgainWhenALeaseHeldInBetweenIsFreeAgain(String type) {
        Ticking clock = new Ticking();
        SourceCheckpoints removing = new SourceCheckpoints(store(type), clock, "new", MARITIME);
        SourceCheckpoints reader = checkpoints(type, "old", MARITIME);
        leave(reader, NAME, "c");
        for (int minute = 0; minute < GRACE.toMinutes() - 1; minute++) {
            removing.prune(source -> true, GRACE);
            clock.plus(MINUTE);
        }

        // A reader held the lease at one look, such as one that reads again after failures
        assertTrue(reader.claim(NAME, LEASE));
        assertEquals(new SourceCheckpoints.Pruned(0, 2, 0),
                removing.prune(source -> true, GRACE));
        reader.release(NAME);
        clock.plus(MINUTE);

        // The grace is counted from the look after it, not from the first
        assertEquals(new SourceCheckpoints.Pruned(0, 0, 2),
                removing.prune(source -> true, GRACE));
        assertEquals(Optional.of(Optional.of("c")), reader.read(NAME));
    }

    @ParameterizedTest
    @ValueSource(strings = {"memory", "h2"})
    void pruneShouldNotCountTwoLooksFarApartAsOneRow(String type) {
        Ticking clock = new Ticking();
        SourceCheckpoints removing = new SourceCheckpoints(store(type), clock, "new", MARITIME);
        SourceCheckpoints reader = checkpoints(type, "old", MARITIME);
        leave(reader, NAME, "c");
        removing.prune(source -> true, GRACE);

        // An hour later: a reader may have held the lease all the while in between
        clock.plus(Duration.ofHours(1));

        assertEquals(new SourceCheckpoints.Pruned(0, 0, 2),
                removing.prune(source -> true, GRACE));
        assertEquals(Optional.of(Optional.of("c")), reader.read(NAME));
    }

    @ParameterizedTest
    @ValueSource(strings = {"memory", "h2"})
    void pruneShouldForgetAScheduleThatIsDeclaredAgain(String type) {
        Ticking clock = new Ticking();
        SourceCheckpoints removing = new SourceCheckpoints(store(type), clock, "new", MARITIME);
        leave(checkpoints(type, "old", MARITIME), NAME, "c");
        // Looked at every minute, its lease free, until one minute before the grace has passed
        for (int minute = 0; minute < GRACE.toMinutes() - 1; minute++) {
            removing.prune(source -> true, GRACE);
            clock.plus(MINUTE);
        }

        // Declared again at that look, then gone again at the next, a minute later
        assertEquals(new SourceCheckpoints.Pruned(0, 0, 0),
                removing.prune(source -> false, GRACE));
        clock.plus(MINUTE);

        // The grace has passed since the first look, but it is counted from this one
        assertEquals(new SourceCheckpoints.Pruned(0, 0, 2),
                removing.prune(source -> true, GRACE));
    }

    @ParameterizedTest
    @ValueSource(strings = {"memory", "h2"})
    void staleSchedulesShouldGoOnLookingUntilTheGraceHasPassedThenRemove(String type)
            throws Exception {
        SourceCheckpoints stopped = checkpoints(type, "old", MARITIME);
        leave(stopped, NAME, "c");
        StaleSchedules stale = new StaleSchedules(checkpoints(type, "pruner", MARITIME),
                Duration.ofMillis(50), Duration.ofSeconds(4));
        try {
            stale.start();

            // Not at the start: the lease was seen free once only
            assertEquals(Optional.of(Optional.of("c")), stopped.read(NAME));
            assertTrue(stopped.isPaused(NAME));
            await(() -> stopped.read(NAME).isEmpty() && !stopped.isPaused(NAME),
                    "the entries being removed once the grace has passed");
        } finally {
            stale.stop();
        }
    }

    // ── A capability that declares no schedule any more ──

    /** What removes the stale schedules of a capability, at the first look that finds them free. */
    private StaleSchedules stale(String type, String scope, Duration retry) {
        return new StaleSchedules(checkpoints(type, "pruner", scope), retry, Duration.ZERO);
    }

    @ParameterizedTest
    @ValueSource(strings = {"memory", "h2"})
    void staleSchedulesShouldRemoveEveryScheduleEntryOfItsCapabilityOnly(String type) {
        SourceCheckpoints maritime = checkpoints(type, "a", MARITIME);
        SourceCheckpoints finance = checkpoints(type, "b", FINANCE);
        leave(maritime, NAME, "m");
        leave(maritime, OTHER, "m2");
        leave(finance, NAME, "f");
        assertTrue(maritime.claim(CONSUMED, Duration.ZERO));
        maritime.write(CONSUMED, "c");

        SourceCheckpoints.Pruned pruned = stale(type, MARITIME, LEASE).prune();

        assertEquals(new SourceCheckpoints.Pruned(4, 0, 0), pruned);
        assertEquals(Optional.empty(), maritime.read(NAME));
        assertFalse(maritime.isPaused(NAME));
        assertEquals(Optional.empty(), maritime.read(OTHER));
        assertEquals(Optional.of(Optional.of("c")), maritime.read(CONSUMED));
        assertEquals(Optional.of(Optional.of("f")), finance.read(NAME));
        assertTrue(finance.isPaused(NAME));
    }

    @ParameterizedTest
    @ValueSource(strings = {"memory", "h2"})
    void staleSchedulesShouldWaitForTheReplicaThatStillReadsAScheduleThenRemoveIt(String type)
            throws Exception {
        SourceCheckpoints live = checkpoints(type, "live", MARITIME);
        assertTrue(live.claim(NAME, LEASE));
        live.write(NAME, "c");
        live.pause(NAME, true);
        StaleSchedules stale = stale(type, MARITIME, Duration.ofMillis(20));
        try {
            stale.start();

            // Looked at several times while the replica holds its lease
            Thread.sleep(200);
            assertEquals(Optional.of(Optional.of("c")), live.read(NAME));
            assertTrue(live.isPaused(NAME));
            assertTrue(live.claim(NAME, LEASE));

            // The replica stops
            live.release(NAME);
            await(() -> live.read(NAME).isEmpty() && !live.isPaused(NAME),
                    "the entries being removed once their lease is free");
        } finally {
            stale.stop();
        }
    }

    @Test
    void staleSchedulesShouldBeBuiltOnlyForAStoreThatKeepsSubscriptions() {
        assertEquals(null, StaleSchedules.of(null,
                io.ikanos.engine.execution.Durability.none()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"memory", "h2"})
    void scheduleDeclaredAgainAfterItsStateWasRemovedShouldStartFromNowWithoutCatchingUp(
            String type) {
        Instant[] now = {Instant.parse("2026-12-23T10:03:00Z")};
        Clock clock = new Clock() {
            @Override
            public Instant instant() {
                return now[0];
            }

            @Override
            public java.time.ZoneId getZone() {
                return java.time.ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }
        };
        List<String> started = new ArrayList<>();
        ScheduleSource.Flow flow = new ScheduleSource.Flow() {
            @Override
            public ScheduleSource.Fired fire(EventEnvelope event) {
                started.add(event.data().path("scheduledAt").asString());
                return ScheduleSource.Fired.STARTED;
            }

            @Override
            public boolean isRunning() {
                return false;
            }
        };
        ScheduleTimes everyTen = new ScheduleTimes(IkanosMappers.yaml().readValue(
                "cron: \"*/10 * * * *\"\ncatchUp: all\n", ScheduleSpec.class));
        // The first version declares the schedule, reads it, is paused, then stops
        SourceCheckpoints first = new SourceCheckpoints(store(type), clock, "v1", MARITIME);
        assertTrue(first.claim(NAME, LEASE));
        new ScheduleSource(REF, everyTen, first, flow, clock).read(first.read(NAME));
        first.pause(NAME, true);
        first.release(NAME);

        // The next version declares no MCP Events: what the first left is removed
        now[0] = Instant.parse("2026-12-23T11:00:00Z");
        assertEquals(new SourceCheckpoints.Pruned(2, 0, 0),
                stale(type, MARITIME, LEASE).prune());

        // A later version declares the same schedule again, hours later
        now[0] = Instant.parse("2026-12-23T18:03:00Z");
        SourceCheckpoints third = new SourceCheckpoints(store(type), clock, "v3", MARITIME);
        assertTrue(third.claim(NAME, LEASE));
        ScheduleSource again = new ScheduleSource(REF, everyTen, third, flow, clock);
        again.read(third.read(NAME));

        // Nothing of the eight hours in between is caught up, and the old pause is gone
        assertEquals(List.of(), started);
        assertFalse(third.isPaused(NAME));
        assertEquals(now[0], again.scheduledAt(third.read(NAME).flatMap(c -> c).orElse(null)));
        now[0] = Instant.parse("2026-12-23T18:10:00Z");
        again.read(third.read(NAME));
        assertEquals(List.of("2026-12-23T18:10:00Z"), started);
    }

    private static void await(BooleanSupplier condition, String what) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertTrue(condition.getAsBoolean(), what);
    }
}
