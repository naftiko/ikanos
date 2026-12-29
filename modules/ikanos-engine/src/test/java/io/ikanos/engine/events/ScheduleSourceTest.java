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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import io.ikanos.durable.store.StoreProvider;
import io.ikanos.durable.store.Stores;
import io.ikanos.spec.events.ScheduleSpec;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.node.ObjectNode;

/**
 * A flow's schedule ({@link ScheduleSource}) and its times ({@link ScheduleTimes}): the first
 * load, the cursor, catch-up, overlap, jitter, a pause and a run asked by an operator. The clock
 * is set by each test and the reads are called directly: nothing sleeps.
 */
class ScheduleSourceTest {

    private static final String REF = "voyages.nightly";
    private static final String NAME = "voyages.nightly.schedule";
    /** Every ten minutes. */
    private static final String EVERY_TEN = "cron: \"*/10 * * * *\"\n";

    private final Ticking clock = new Ticking("2026-12-23T10:03:00Z");
    private final SourceCheckpoints checkpoints = new SourceCheckpoints(null, clock, "a");
    private final Runs runs = new Runs();
    private Stores stores;

    @AfterEach
    void close() {
        if (stores != null) {
            stores.close();
        }
    }

    /** A clock the test sets. */
    private static final class Ticking extends Clock {
        private Instant now;

        Ticking(String now) {
            this.now = Instant.parse(now);
        }

        void set(String time) {
            now = Instant.parse(time);
        }

        void plus(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }

    /** The flow of the schedule: records the times it is started on. */
    private static final class Runs implements ScheduleSource.Flow {
        final List<EventEnvelope> events = new ArrayList<>();
        boolean running;
        /** Whether a start leaves a run going, as a flow that takes a while does. */
        boolean staysRunning;
        ScheduleSource.Fired outcome = ScheduleSource.Fired.STARTED;
        RuntimeException failure;

        @Override
        public ScheduleSource.Fired fire(EventEnvelope event) {
            if (failure != null) {
                throw failure;
            }
            events.add(event);
            if (staysRunning && outcome == ScheduleSource.Fired.STARTED) {
                running = true;
            }
            return outcome;
        }

        @Override
        public boolean isRunning() {
            return running;
        }

        List<String> scheduled() {
            return events.stream().map(event -> event.data().path("scheduledAt").asString())
                    .toList();
        }
    }

    private static ScheduleTimes times(String yaml) {
        return new ScheduleTimes(IkanosMappers.yaml().readValue(yaml, ScheduleSpec.class));
    }

    /** A source as a process that just started has it: it watched nothing yet. */
    private ScheduleSource source(String yaml) {
        return source(yaml, checkpoints);
    }

    private ScheduleSource source(String yaml, SourceCheckpoints kept) {
        return new ScheduleSource(REF, times(yaml), kept, runs, clock);
    }

    private Duration read(ScheduleSource source) {
        return source.read(checkpoints.read(NAME));
    }

    /** Reads at {@code time}, then every minute up to it, as a source that keeps watching. */
    private Duration readEveryMinuteUntil(ScheduleSource source, String time) {
        Instant until = Instant.parse(time);
        Duration wait = Duration.ZERO;
        while (clock.instant().isBefore(until)) {
            clock.plus(Duration.ofMinutes(1));
            wait = read(source);
        }
        return wait;
    }

    private Instant cursor(ScheduleSource source) {
        return source.scheduledAt(checkpoints.read(NAME).flatMap(c -> c).orElse(null));
    }

    // ── The times ──

    @Test
    void timesShouldCountAPeriodFromStartAt() {
        ScheduleTimes times = times("everyMs: 600000\nstartAt: \"2026-12-23T10:00:00Z\"\n");

        assertEquals(Optional.of(Instant.parse("2026-12-23T10:00:00Z")),
                times.next(Instant.parse("2026-12-23T09:00:00Z")));
        assertEquals(Optional.of(Instant.parse("2026-12-23T10:10:00Z")),
                times.next(Instant.parse("2026-12-23T10:00:00Z")));
        assertEquals(Optional.of(Instant.parse("2026-12-23T10:40:00Z")),
                times.next(Instant.parse("2026-12-23T10:33:20Z")));
    }

    @Test
    void timesShouldCountAPeriodFromTheTimeBeforeWithoutStartAt() {
        ScheduleTimes times = times("everyMs: 600000\n");

        assertEquals(Optional.of(Instant.parse("2026-12-23T10:13:20Z")),
                times.next(Instant.parse("2026-12-23T10:03:20Z")));
    }

    @Test
    void timesShouldFireAtStartAtItselfAndNotAfterEndAt() {
        ScheduleTimes times = times(EVERY_TEN + "startAt: \"2026-12-23T12:00:00Z\"\n"
                + "endAt: \"2026-12-23T12:10:00Z\"\n");

        assertEquals(Optional.of(Instant.parse("2026-12-23T12:00:00Z")),
                times.next(Instant.parse("2026-12-23T10:03:00Z")));
        assertEquals(Optional.of(Instant.parse("2026-12-23T12:10:00Z")),
                times.next(Instant.parse("2026-12-23T12:00:00Z")));
        assertEquals(Optional.empty(), times.next(Instant.parse("2026-12-23T12:10:00Z")));
    }

    @Test
    void hashShouldChangeWithTheFormAndTheZoneOnly() {
        String hash = times("cron: \"0 2 * * *\"\n").hash();

        assertEquals(hash, times("cron: \" 0  2 * * * \"\ntimezone: UTC\noverlap: queue\n"
                + "catchUp: all\nstartAt: \"2026-12-23T12:00:00Z\"\n").hash());
        assertNotEquals(hash, times("cron: \"0 3 * * *\"\n").hash());
        assertNotEquals(hash, times("cron: \"0 2 * * *\"\ntimezone: Europe/Paris\n").hash());
        assertNotEquals(hash, times("everyMs: 86400000\n").hash());
    }

    @Test
    void longestPeriodShouldBeTheLongestWaitOfACron() {
        // Monday to Friday: from Friday to Monday
        assertEquals(Duration.ofDays(3), times("cron: \"0 2 * * 1-5\"\n")
                .longestPeriod(Instant.parse("2026-12-23T10:03:00Z")));
        assertEquals(Duration.ofMinutes(10), times("everyMs: 600000\n")
                .longestPeriod(Instant.parse("2026-12-23T10:03:00Z")));
    }

    @Test
    void keyRetentionShouldOutlastTheTimesCatchUpCanFireAgain() {
        Instant now = Instant.parse("2026-12-23T10:03:00Z");

        // 101 periods of a minute are less than the least retention
        assertEquals(Duration.ofHours(24),
                ScheduleSource.keyRetention(times("everyMs: 60000\n"), now));
        assertEquals(Duration.ofHours(101),
                ScheduleSource.keyRetention(times("everyMs: 3600000\n"), now));
        assertEquals(Duration.ofDays(8),
                ScheduleSource.keyRetention(times("cron: \"0 2 * * *\"\nmaxCatchUp: 7\n"), now));
    }

    @Test
    void timesShouldRefuseAScheduleThatDoesNotRead() {
        assertThrows(IllegalArgumentException.class, () -> times("overlap: skip\n"));
        assertThrows(IllegalArgumentException.class, () -> times("cron: \"0 25 * * *\"\n"));
        assertThrows(IllegalArgumentException.class,
                () -> times("cron: \"0 2 * * *\"\ntimezone: Europe/Lutece\n"));
        assertThrows(IllegalArgumentException.class, () -> times("everyMs: 1000\n"));
    }

    // ── First load, cursor ──

    @Test
    void firstReadShouldStartFromNowAndFireNothing() {
        ScheduleSource source = source(EVERY_TEN);

        Duration wait = read(source);

        assertEquals(List.of(), runs.scheduled());
        assertEquals(Instant.parse("2026-12-23T10:03:00Z"), cursor(source));
        // Seven minutes to the next time: the wait is capped, which renews the lease
        assertEquals(ScheduleSource.MAX_WAIT, wait);
    }

    @Test
    void readShouldFireTheNextScheduledTimeAsAnEvent() {
        ScheduleSource source = source(EVERY_TEN);
        read(source);

        readEveryMinuteUntil(source, "2026-12-23T10:10:00Z");

        assertEquals(1, runs.events.size());
        EventEnvelope event = runs.events.get(0);
        assertEquals("voyages.nightly@2026-12-23T10:10:00Z", event.eventId());
        assertEquals(NAME, event.name());
        assertEquals(Instant.parse("2026-12-23T10:10:00Z"), event.timestamp());
        assertEquals("2026-12-23T10:10:00Z", event.data().path("scheduledAt").asString());
        assertEquals("2026-12-23T10:03:00Z",
                event.data().path("previousScheduledAt").asString());
        assertEquals(0, event.data().path("missed").asInt(-1));
        assertFalse(event.data().path("manual").asBoolean(true));
        assertEquals(Instant.parse("2026-12-23T10:10:00Z"), cursor(source));
        assertEquals(1, source.firedCount());
    }

    @Test
    void readShouldWaitUntilTheNextScheduledTime() {
        ScheduleSource source = source(EVERY_TEN);
        read(source);
        clock.set("2026-12-23T10:09:30Z");

        assertEquals(Duration.ofSeconds(30), read(source));
    }

    @Test
    void readShouldNotFireATimeAgainOnceItsCursorPassedIt() {
        ScheduleSource source = source(EVERY_TEN);
        read(source);
        readEveryMinuteUntil(source, "2026-12-23T10:10:00Z");

        clock.set("2026-12-23T10:10:30Z");
        read(source);
        read(source(EVERY_TEN));

        assertEquals(List.of("2026-12-23T10:10:00Z"), runs.scheduled());
    }

    @Test
    void changedDeclarationShouldRestartFromNowWithoutCatchingUp() {
        read(source(EVERY_TEN));
        clock.set("2026-12-23T10:47:00Z");
        ScheduleSource changed = source("cron: \"*/5 * * * *\"\n");

        read(changed);

        assertEquals(List.of(), runs.scheduled());
        assertEquals(Instant.parse("2026-12-23T10:47:00Z"), cursor(changed));
        readEveryMinuteUntil(changed, "2026-12-23T10:50:00Z");
        assertEquals(List.of("2026-12-23T10:50:00Z"), runs.scheduled());
    }

    @Test
    void changedPolicyShouldKeepTheCursor() {
        read(source(EVERY_TEN));
        clock.set("2026-12-23T10:47:00Z");

        read(source(EVERY_TEN + "overlap: allow\njitterMs: 0\n"));

        // catchUp: one, the default, fires the latest missed time
        assertEquals(List.of("2026-12-23T10:40:00Z"), runs.scheduled());
    }

    // ── Catch-up ──

    @Test
    void catchUpOneShouldFireTheLatestMissedTimeWithTheCountOfTheOthers() {
        read(source(EVERY_TEN));
        clock.set("2026-12-23T10:47:00Z");
        ScheduleSource restarted = source(EVERY_TEN);

        read(restarted);

        assertEquals(List.of("2026-12-23T10:40:00Z"), runs.scheduled());
        EventEnvelope event = runs.events.get(0);
        assertEquals(3, event.data().path("missed").asInt());
        // The window the firing covers starts where the schedule was up to
        assertEquals("2026-12-23T10:03:00Z",
                event.data().path("previousScheduledAt").asString());
        assertEquals(3, restarted.skippedCount(ScheduleSource.MISSED));
        assertEquals(Instant.parse("2026-12-23T10:40:00Z"), cursor(restarted));
    }

    @Test
    void catchUpNoneShouldFireNothingForTheGapThenTheNextTime() {
        String yaml = EVERY_TEN + "catchUp: none\n";
        read(source(yaml));
        clock.set("2026-12-23T10:47:00Z");
        ScheduleSource restarted = source(yaml);

        read(restarted);

        assertEquals(List.of(), runs.scheduled());
        assertEquals(4, restarted.skippedCount(ScheduleSource.MISSED));
        assertEquals(Instant.parse("2026-12-23T10:40:00Z"), cursor(restarted));
        readEveryMinuteUntil(restarted, "2026-12-23T10:50:00Z");
        assertEquals(List.of("2026-12-23T10:50:00Z"), runs.scheduled());
    }

    @Test
    void catchUpAllShouldFireEachMissedTimeOldestFirst() {
        String yaml = EVERY_TEN + "catchUp: all\noverlap: allow\n";
        read(source(yaml));
        clock.set("2026-12-23T10:47:00Z");

        read(source(yaml));

        assertEquals(List.of("2026-12-23T10:10:00Z", "2026-12-23T10:20:00Z",
                "2026-12-23T10:30:00Z", "2026-12-23T10:40:00Z"), runs.scheduled());
        assertEquals(0, runs.events.get(3).data().path("missed").asInt(-1));
        assertEquals("2026-12-23T10:30:00Z",
                runs.events.get(3).data().path("previousScheduledAt").asString());
    }

    @Test
    void catchUpAllShouldDropAndCountTheTimesPastMaxCatchUp() {
        String yaml = EVERY_TEN + "catchUp: all\nmaxCatchUp: 2\noverlap: allow\n";
        read(source(yaml));
        clock.set("2026-12-23T10:47:00Z");
        ScheduleSource restarted = source(yaml);

        read(restarted);

        assertEquals(List.of("2026-12-23T10:30:00Z", "2026-12-23T10:40:00Z"),
                runs.scheduled());
        assertEquals(2, restarted.skippedCount(ScheduleSource.CATCH_UP_CAP));
    }

    @Test
    void timeThatComesDueWhileTheSourceWatchesShouldFireWhateverCatchUpSays() {
        ScheduleSource source = source(EVERY_TEN + "catchUp: none\n");
        read(source);
        clock.set("2026-12-23T10:09:00Z");
        read(source);

        // Three minutes later, within the watch: 10:10 is late, not missed
        clock.set("2026-12-23T10:12:00Z");
        read(source);

        assertEquals(List.of("2026-12-23T10:10:00Z"), runs.scheduled());
        assertEquals(0, source.skippedCount(ScheduleSource.MISSED));
    }

    @Test
    void timeThatComesDueBetweenTwoReadsFarApartShouldBeMissed() {
        ScheduleSource source = source(EVERY_TEN + "catchUp: none\n");
        read(source);
        clock.set("2026-12-23T10:09:00Z");
        read(source);

        // The process stalled, or another replica held the lease: nothing watched the clock
        clock.set("2026-12-23T10:21:00Z");
        read(source);

        assertEquals(List.of(), runs.scheduled());
        assertEquals(2, source.skippedCount(ScheduleSource.MISSED));
    }

    @Test
    void scheduleFarBehindShouldCatchUpWithoutFiringEachTime() {
        String yaml = "cron: \"* * * * *\"\n";
        read(source(yaml));
        clock.set("2027-06-23T10:03:30Z");
        ScheduleSource restarted = source(yaml);

        read(restarted);

        // Half a year of minutes: one firing, the others counted
        assertEquals(List.of("2027-06-23T10:03:00Z"), runs.scheduled());
        assertEquals(182L * 24 * 60 - 1, runs.events.get(0).data().path("missed").asLong());
    }

    // ── Overlap ──

    @Test
    void overlapSkipShouldNotStartATimeWhileARunIsGoing() {
        ScheduleSource source = source(EVERY_TEN);
        read(source);
        runs.running = true;

        readEveryMinuteUntil(source, "2026-12-23T10:10:00Z");

        assertEquals(List.of(), runs.scheduled());
        assertEquals(1, source.skippedCount(ScheduleSource.OVERLAP));
        assertEquals(Instant.parse("2026-12-23T10:10:00Z"), cursor(source));
        runs.running = false;
        readEveryMinuteUntil(source, "2026-12-23T10:20:00Z");
        assertEquals(List.of("2026-12-23T10:20:00Z"), runs.scheduled());
    }

    @Test
    void overlapAllowShouldStartATimeBesideARunThatIsGoing() {
        ScheduleSource source = source(EVERY_TEN + "overlap: allow\n");
        read(source);
        runs.running = true;

        readEveryMinuteUntil(source, "2026-12-23T10:10:00Z");

        assertEquals(List.of("2026-12-23T10:10:00Z"), runs.scheduled());
    }

    @Test
    void overlapQueueShouldHoldATimeUntilTheRunEnds() {
        ScheduleSource source = source(EVERY_TEN + "overlap: queue\n");
        read(source);
        runs.running = true;

        Duration wait = readEveryMinuteUntil(source, "2026-12-23T10:10:00Z");

        assertEquals(List.of(), runs.scheduled());
        assertEquals(ScheduleSource.QUEUE_POLL, wait);
        // The cursor stays before the time that waits
        assertEquals(Instant.parse("2026-12-23T10:03:00Z"), cursor(source));

        runs.running = false;
        clock.plus(Duration.ofSeconds(1));
        read(source);
        assertEquals(List.of("2026-12-23T10:10:00Z"), runs.scheduled());
        assertEquals(0, source.skippedCount(ScheduleSource.OVERLAP));
    }

    @Test
    void overlapQueueShouldLetOneTimeWaitAndSkipTheLaterOnes() {
        ScheduleSource source = source(EVERY_TEN + "overlap: queue\n");
        read(source);
        runs.running = true;
        runs.staysRunning = true;
        // 10:10, 10:20 and 10:30 come due while the run goes
        readEveryMinuteUntil(source, "2026-12-23T10:31:00Z");
        assertEquals(List.of(), runs.scheduled());

        runs.running = false;
        read(source);

        assertEquals(List.of("2026-12-23T10:10:00Z"), runs.scheduled());
        assertEquals(2, source.skippedCount(ScheduleSource.OVERLAP));
        assertEquals(Instant.parse("2026-12-23T10:30:00Z"), cursor(source));
    }

    @Test
    void timeThatWaitsShouldNotMakeEachReadComputeTheTimesBeforeItAgain() {
        java.util.concurrent.atomic.AtomicInteger computed =
                new java.util.concurrent.atomic.AtomicInteger();
        ScheduleSpec spec = IkanosMappers.yaml().readValue("cron: \"* * * * *\"\noverlap: queue\n",
                ScheduleSpec.class);
        read(source("cron: \"* * * * *\"\noverlap: queue\n"));
        clock.set("2026-12-24T10:03:30Z");
        ScheduleSource restarted = new ScheduleSource(REF, new ScheduleTimes(spec) {
            @Override
            Optional<Instant> next(Instant after) {
                computed.incrementAndGet();
                return super.next(after);
            }
        }, checkpoints, runs, clock);
        runs.running = true;

        // A day of minutes missed, whose latest waits for the run to end
        assertEquals(ScheduleSource.QUEUE_POLL, read(restarted));
        int first = computed.get();
        clock.plus(Duration.ofSeconds(1));
        assertEquals(ScheduleSource.QUEUE_POLL, read(restarted));

        assertTrue(first > 1440, String.valueOf(first));
        assertEquals(first + 1, computed.get());
        runs.running = false;
        clock.plus(Duration.ofSeconds(1));
        read(restarted);
        assertEquals(List.of("2026-12-24T10:03:00Z"), runs.scheduled());
        assertEquals(1439, runs.events.get(0).data().path("missed").asInt());
    }

    @Test
    void overlapQueueShouldRunTheMissedTimesOfCatchUpAllOneAfterAnother() {
        String yaml = EVERY_TEN + "overlap: queue\ncatchUp: all\n";
        read(source(yaml));
        clock.set("2026-12-23T10:47:00Z");
        ScheduleSource restarted = source(yaml);
        runs.staysRunning = true;

        assertEquals(ScheduleSource.QUEUE_POLL, read(restarted));
        assertEquals(List.of("2026-12-23T10:10:00Z"), runs.scheduled());
        for (int i = 0; i < 3; i++) {
            runs.running = false;
            clock.plus(Duration.ofSeconds(1));
            read(restarted);
        }

        assertEquals(List.of("2026-12-23T10:10:00Z", "2026-12-23T10:20:00Z",
                "2026-12-23T10:30:00Z", "2026-12-23T10:40:00Z"), runs.scheduled());
        assertEquals(0, restarted.skippedCount(ScheduleSource.OVERLAP));
    }

    // ── What became of a firing ──

    @Test
    void timeWhoseGuardDoesNotHoldShouldBeCountedAndPassed() {
        ScheduleSource source = source(EVERY_TEN);
        read(source);
        runs.outcome = ScheduleSource.Fired.GUARDED;

        readEveryMinuteUntil(source, "2026-12-23T10:10:00Z");

        assertEquals(0, source.firedCount());
        assertEquals(1, source.skippedCount(ScheduleSource.GUARD));
        assertEquals(Instant.parse("2026-12-23T10:10:00Z"), cursor(source));
    }

    @Test
    void timeTheFlowCannotStartOnShouldBeCountedAndPassed() {
        ScheduleSource source = source(EVERY_TEN);
        read(source);
        runs.failure = new IllegalArgumentException("The key gives no value");

        readEveryMinuteUntil(source, "2026-12-23T10:10:00Z");

        assertEquals(1, source.skippedCount(ScheduleSource.REFUSED));
        assertEquals(Instant.parse("2026-12-23T10:10:00Z"), cursor(source));
    }

    @Test
    void timeAlreadyStartedShouldNotCountAsFired() {
        ScheduleSource source = source(EVERY_TEN);
        read(source);
        runs.outcome = ScheduleSource.Fired.REPEATED;

        readEveryMinuteUntil(source, "2026-12-23T10:10:00Z");

        assertEquals(0, source.firedCount());
        assertEquals(Instant.parse("2026-12-23T10:10:00Z"), cursor(source));
    }

    @Test
    void timeThatCannotBeRecordedShouldBeReadAgainFromTheSameCursor() {
        ScheduleSource source = source(EVERY_TEN + "catchUp: none\n");
        read(source);
        readEveryMinuteUntil(source, "2026-12-23T10:09:00Z");
        runs.failure = new IllegalStateException("The store is down");
        clock.set("2026-12-23T10:10:00Z");

        assertThrows(IllegalStateException.class, () -> read(source));
        assertEquals(Instant.parse("2026-12-23T10:03:00Z"), cursor(source));

        // Read again after the backoff: still a live time, though catchUp is none
        runs.failure = null;
        clock.plus(Duration.ofSeconds(1));
        read(source);
        assertEquals(List.of("2026-12-23T10:10:00Z"), runs.scheduled());
    }

    @Test
    void timeStartedWhoseCheckpointFailedShouldNotCountAsAnOverlapOfItsOwnRun() {
        if (stores == null) {
            stores = StoreProvider.find("memory").orElseThrow().open(Map.of());
        }
        boolean[] down = new boolean[1];
        io.ikanos.durable.store.SubscriptionStore store = stores.subscriptions();
        // The store, whose writes fail while it is down
        io.ikanos.durable.store.SubscriptionStore failing =
                (io.ikanos.durable.store.SubscriptionStore) java.lang.reflect.Proxy
                        .newProxyInstance(getClass().getClassLoader(),
                                new Class<?>[] {io.ikanos.durable.store.SubscriptionStore.class},
                                (proxy, method, arguments) -> {
                                    if (down[0] && method.getName().equals("put")) {
                                        throw new IllegalStateException("The store is down");
                                    }
                                    try {
                                        return method.invoke(store, arguments);
                                    } catch (java.lang.reflect.InvocationTargetException e) {
                                        throw e.getCause();
                                    }
                                });
        SourceCheckpoints kept = new SourceCheckpoints(failing, clock, "a");
        assertTrue(kept.claim(NAME, Duration.ofMinutes(2)));
        ScheduleSource source = source(EVERY_TEN, kept);
        source.read(kept.read(NAME));
        clock.set("2026-12-23T10:07:00Z");
        source.read(kept.read(NAME));
        runs.staysRunning = true;
        clock.set("2026-12-23T10:10:00Z");
        down[0] = true;
        assertThrows(IllegalStateException.class, () -> source.read(kept.read(NAME)));
        assertEquals(List.of("2026-12-23T10:10:00Z"), runs.scheduled());

        // Read again: the flow answers that the time started it already
        down[0] = false;
        runs.outcome = ScheduleSource.Fired.REPEATED;
        clock.plus(Duration.ofSeconds(1));
        source.read(kept.read(NAME));

        assertEquals(0, source.skippedCount(ScheduleSource.OVERLAP));
        assertEquals(1, source.firedCount());
        assertEquals(Instant.parse("2026-12-23T10:10:00Z"),
                source.scheduledAt(kept.read(NAME).flatMap(c -> c).orElse(null)));
    }

    @Test
    void scheduleShouldFireNothingAfterEndAt() {
        ScheduleSource source = source(EVERY_TEN + "endAt: \"2026-12-23T10:10:00Z\"\n");
        read(source);
        readEveryMinuteUntil(source, "2026-12-23T10:10:00Z");

        Duration wait = readEveryMinuteUntil(source, "2026-12-23T10:21:00Z");

        assertEquals(List.of("2026-12-23T10:10:00Z"), runs.scheduled());
        assertEquals(ScheduleSource.MAX_WAIT, wait);
        assertFalse(source.view().has("next"));
    }

    // ── Jitter ──

    @Test
    void jitterShouldDelayAFiringByAnAmountItsTimeGives() {
        String yaml = EVERY_TEN + "jitterMs: 30000\n";
        ScheduleSource source = source(yaml);
        Instant scheduled = Instant.parse("2026-12-23T10:10:00Z");
        Duration jitter = source.jitter(scheduled);
        // The same on another replica, and within the bound
        assertEquals(jitter, source(yaml).jitter(scheduled));
        // Of this flow and time, a digest gives a delay that is not zero
        assertTrue(jitter.compareTo(Duration.ZERO) > 0
                && jitter.compareTo(Duration.ofSeconds(30)) <= 0, jitter.toString());
        read(source);
        readEveryMinuteUntil(source, "2026-12-23T10:09:00Z");

        clock.set("2026-12-23T10:10:00Z");
        clock.plus(jitter.minusMillis(1));
        Duration wait = read(source);
        assertEquals(List.of(), runs.scheduled());
        assertEquals(Duration.ofMillis(1), wait);
        clock.plus(wait);
        read(source);

        assertEquals(List.of("2026-12-23T10:10:00Z"), runs.scheduled());
        assertEquals(clock.instant(), runs.events.get(0).timestamp());
    }

    // ── Pause, run now, view ──

    @Test
    void pausedScheduleShouldFireNothingThenCatchUpOnceResumed() {
        ScheduleSource source = source(EVERY_TEN);
        read(source);
        checkpoints.pause(NAME, true);

        Duration wait = readEveryMinuteUntil(source, "2026-12-23T10:25:00Z");

        assertEquals(List.of(), runs.scheduled());
        assertEquals(ScheduleSource.PAUSED_POLL, wait);
        assertTrue(source.view().path("paused").asBoolean());
        assertFalse(source.view().has("next"));

        checkpoints.pause(NAME, false);
        read(source);

        // catchUp: one fires the latest of the two times that came due while paused
        assertEquals(List.of("2026-12-23T10:20:00Z"), runs.scheduled());
        assertEquals(1, runs.events.get(0).data().path("missed").asInt());
        assertEquals(1, source.skippedCount(ScheduleSource.PAUSED));
        assertEquals(0, source.skippedCount(ScheduleSource.MISSED));
    }

    @Test
    void runNowShouldStartTheFlowWithoutMovingTheCursor() {
        ScheduleSource source = source(EVERY_TEN);
        read(source);
        clock.set("2026-12-23T10:05:07Z");

        ObjectNode answer = source.runNow();

        assertTrue(answer.path("started").asBoolean(), answer.toString());
        assertEquals("voyages.nightly@2026-12-23T10:05:07Z", answer.path("eventId").asString());
        EventEnvelope event = runs.events.get(0);
        assertEquals("voyages.nightly@2026-12-23T10:05:07Z", event.eventId());
        assertTrue(event.data().path("manual").asBoolean());
        assertEquals("2026-12-23T10:05:07Z", event.data().path("scheduledAt").asString());
        assertEquals("2026-12-23T10:03:00Z",
                event.data().path("previousScheduledAt").asString());
        assertEquals(Instant.parse("2026-12-23T10:03:00Z"), cursor(source));
        // The scheduled time still fires
        readEveryMinuteUntil(source, "2026-12-23T10:10:00Z");
        assertEquals(2, runs.events.size());
    }

    @Test
    void runNowShouldBeRefusedWhileARunIsGoingUnlessOverlapAllows() {
        ScheduleSource source = source(EVERY_TEN);
        runs.running = true;

        ObjectNode answer = source.runNow();

        assertFalse(answer.path("started").asBoolean(), answer.toString());
        assertEquals(ScheduleSource.OVERLAP, answer.path("reason").asString());
        assertEquals(List.of(), runs.scheduled());
        assertTrue(source(EVERY_TEN + "overlap: allow\n").runNow().path("started").asBoolean());
    }

    @Test
    void runNowShouldSayWhyAGuardedFiringDidNotStart() {
        ScheduleSource source = source(EVERY_TEN);
        runs.outcome = ScheduleSource.Fired.GUARDED;

        ObjectNode answer = source.runNow();

        assertFalse(answer.path("started").asBoolean(), answer.toString());
        assertEquals(ScheduleSource.GUARD, answer.path("reason").asString());
        // Never read: there is no scheduled time before it
        assertNull(runs.events.get(0).data().get("previousScheduledAt"));
    }

    @Test
    void viewShouldGiveTheFormTheNextTimeAndTheCounts() {
        ScheduleSource source = source("cron: \"*/10 * * * *\"\ntimezone: Europe/Paris\n");
        read(source);
        readEveryMinuteUntil(source, "2026-12-23T10:10:00Z");

        ObjectNode view = source.view();

        assertEquals(REF, view.path("flow").asString());
        assertEquals("cron */10 * * * * (Europe/Paris)", view.path("form").asString());
        assertEquals("skip", view.path("overlap").asString());
        assertEquals("one", view.path("catchUp").asString());
        assertFalse(view.path("paused").asBoolean(true));
        assertEquals("2026-12-23T10:10:00Z", view.path("cursor").asString());
        assertEquals("2026-12-23T10:20:00Z", view.path("next").asString());
        assertEquals("2026-12-23T10:10:00Z", view.path("last").path("scheduledAt").asString());
        assertEquals(ScheduleSource.STARTED, view.path("last").path("status").asString());
        assertEquals(1, view.path("fired").asInt());
    }

    // ── The store ──

    private SourceCheckpoints stored(String owner) {
        if (stores == null) {
            stores = StoreProvider.find("memory").orElseThrow().open(Map.of());
        }
        return new SourceCheckpoints(stores.subscriptions(), clock, owner);
    }

    @Test
    void anotherReplicaShouldGoOnFromTheStoredCursorAndSeeThePause() {
        SourceCheckpoints first = stored("a");
        SourceCheckpoints second = stored("b");
        assertTrue(first.claim(NAME, Duration.ofSeconds(1)));
        ScheduleSource source = source(EVERY_TEN, first);
        source.read(first.read(NAME));
        clock.set("2026-12-23T10:10:00Z");
        source.read(first.read(NAME));
        assertTrue(first.pause(NAME, true));
        assertFalse(first.pause(NAME, true));

        clock.set("2026-12-23T10:20:00Z");
        ScheduleSource other = source(EVERY_TEN, second);
        assertEquals(ScheduleSource.PAUSED_POLL, other.read(second.read(NAME)));
        assertTrue(second.pause(NAME, false));
        other.read(second.read(NAME));

        assertEquals(List.of("2026-12-23T10:10:00Z", "2026-12-23T10:20:00Z"),
                runs.scheduled());
    }

    @Test
    void pruneShouldRemoveTheCheckpointAndThePauseOfARemovedScheduleOnly() {
        SourceCheckpoints kept = stored("a");
        for (String name : List.of(NAME, "voyages.removed.schedule", "registry.ship-changed")) {
            assertTrue(kept.claim(name, Duration.ZERO));
            kept.write(name, "c");
        }
        kept.pause("voyages.removed.schedule", true);
        kept.pause(NAME, true);

        SourceCheckpoints.Pruned pruned = kept.prune(source -> !source.equals(NAME),
                Duration.ZERO);

        assertEquals(new SourceCheckpoints.Pruned(2, 0, 0), pruned);
        assertEquals(Optional.empty(), kept.read("voyages.removed.schedule"));
        assertFalse(kept.isPaused("voyages.removed.schedule"));
        assertEquals(Optional.of(Optional.of("c")), kept.read(NAME));
        assertTrue(kept.isPaused(NAME));
        assertEquals(Optional.of(Optional.of("c")), kept.read("registry.ship-changed"));
    }

    @Test
    void pruneShouldKeepTheCheckpointAndThePauseOfAScheduleAnotherReplicaReads() {
        SourceCheckpoints old = stored("old");
        SourceCheckpoints updated = stored("new");
        // A replica of the next version reads a schedule this one does not declare
        assertTrue(updated.claim(NAME, Duration.ofMinutes(2)));
        updated.write(NAME, "c");
        updated.pause(NAME, true);

        // Neither is removed: both are counted as left to the replica that reads the schedule
        assertEquals(new SourceCheckpoints.Pruned(0, 2, 0),
                old.prune(source -> true, Duration.ZERO));

        assertEquals(Optional.of(Optional.of("c")), updated.read(NAME));
        assertTrue(updated.isPaused(NAME));
    }

    @Test
    void scheduleNameShouldBeToldFromAConsumedSourceName() {
        assertTrue(EventsRuntime.isScheduleName(NAME));
        assertFalse(EventsRuntime.isScheduleName("registry.ship-changed"));
        assertFalse(EventsRuntime.isScheduleName("registry.schedule"));
    }
}
