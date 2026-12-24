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
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.logging.Level;
import java.util.logging.Logger;

import io.ikanos.engine.observability.EngineMetrics;
import io.ikanos.engine.observability.TelemetryBootstrap;
import io.ikanos.spec.events.ScheduleSpec;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.node.ObjectNode;

/**
 * The schedule of a flow ({@code on.schedule}), as a check source whose upstream is the clock:
 * the replica that holds its lease computes the scheduled times after the checkpointed cursor,
 * the last scheduled time it handled, starts the flow on each as an event, and checkpoints it.
 * A restart, or another replica once the lease expired, goes on from the cursor, and the start,
 * idempotent by the event ID {@code <namespace>.<flow>@<scheduledAt>}, drops a time that was
 * started already.
 *
 * <p><b>Cursor.</b> {@code <hash>|<scheduledAt>}, the hash over the cron, the period and the zone
 * ({@link ScheduleTimes#hash}). A schedule never read, or one whose hash differs (its declaration
 * changed), starts from now: its first firing is the next scheduled time, and nothing is caught
 * up.</p>
 *
 * <p><b>Missed times.</b> A scheduled time is <em>missed</em> when this source was not watching
 * the clock at that time: before its first read (the process, or the replica that held the
 * lease, was down), before a read that follows the previous one by more than
 * {@link #WATCH_GAP}, or while the schedule was paused. {@code catchUp} says what the missed
 * times do: nothing ({@code none}), one firing for the latest with the count of the others in
 * {@code data.missed} ({@code one}), or one firing each, oldest first, the latest
 * {@code maxCatchUp} at most ({@code all}). The other times are <em>live</em>.</p>
 *
 * <p><b>Overlap.</b> Before a time fires, {@code overlap} asks whether a run of the flow is still
 * going: {@code skip} does not start it; {@code queue} leaves the cursor before it and asks
 * again every {@link #QUEUE_POLL}, so it starts when the run ends, and the live times that came
 * due while it waited are skipped, while missed times each wait their turn; {@code allow} starts
 * it.</p>
 *
 * <p>While the cursor stays where it is, the times found after it are kept from one read to the
 * next, so a time that waits does not make each read compute them all again.</p>
 *
 * <p>{@code jitterMs} delays a firing by an amount derived from its scheduled time, so the same
 * on every replica and every read. A read never waits longer than {@link #MAX_WAIT}, which
 * renews the lease and sees a pause.</p>
 */
final class ScheduleSource extends CheckSource {

    /** The longest wait before the next read, so that the lease is renewed and a pause seen. */
    static final Duration MAX_WAIT = Duration.ofMinutes(1);

    /** How often a time held by {@code overlap: queue} asks whether the run ended. */
    static final Duration QUEUE_POLL = Duration.ofSeconds(1);

    /** How often a paused schedule asks whether it was resumed. */
    static final Duration PAUSED_POLL = Duration.ofSeconds(5);

    /** Two reads further apart than this did not watch the clock between them. */
    static final Duration WATCH_GAP = Duration.ofMinutes(5);

    /** The most scheduled times one read looks at; past it, the schedule restarts from now. */
    static final int MAX_ENUMERATED = 1_000_000;

    /** The least time the key of a scheduled time is kept. */
    static final Duration MIN_KEY_RETENTION = Duration.ofHours(24);

    /** {@code on.when} did not hold. */
    static final String GUARD = "guard";
    /** A run of the flow was still going. */
    static final String OVERLAP = "overlap";
    /** A missed time that {@code catchUp} does not fire. */
    static final String MISSED = "missed";
    /** A missed time past {@code maxCatchUp}. */
    static final String CATCH_UP_CAP = "catch-up-cap";
    /** A time missed while the schedule was paused, that {@code catchUp} does not fire. */
    static final String PAUSED = "paused";
    /** The flow could not start on it, such as a key that gives no value. */
    static final String REFUSED = "refused";

    /** The status of a scheduled time that started the flow. */
    static final String STARTED = "started";
    /** The status of one whose key started the flow already: read again after a restart. */
    static final String REPEATED = "repeated";
    /** What precedes the reason in the status of a skipped time. */
    static final String SKIPPED = "skipped: ";

    /** The periods a key is kept past {@code maxCatchUp}. */
    static final long PERIOD_MARGIN = 1;

    private static final Logger LOGGER = Logger.getLogger(ScheduleSource.class.getName());

    /** What became of a scheduled time handed to the flow. */
    enum Fired {
        /** An execution started. */
        STARTED,
        /** Its key started one already: a time read again after a restart. */
        REPEATED,
        /** {@code on.when} did not hold. */
        GUARDED
    }

    /** The flow a schedule starts. */
    interface Flow {

        /**
         * Starts the flow on a scheduled time.
         *
         * @throws IllegalArgumentException when the flow cannot start on it
         * @throws IllegalStateException when it cannot be recorded now: it is read again
         */
        Fired fire(EventEnvelope event);

        /** Whether a run of the flow is still going. */
        boolean isRunning();
    }

    /** The last scheduled time this replica handled, and what became of it. */
    private record Last(Instant scheduledAt, Instant at, String status) {
    }

    /** A time to fire: with {@code catchUp: one}, the count of the missed times before it. */
    private record Candidate(Instant time, long missedBefore, boolean missed) {
    }

    private final String ref;
    private final ScheduleTimes times;
    private final ScheduleSpec spec;
    private final Flow flow;
    private final Clock clock;
    private final LongAdder fired = new LongAdder();
    private final Map<String, LongAdder> skipped = new ConcurrentHashMap<>();
    private final AtomicReference<Last> last = new AtomicReference<>();
    // The reader's own state, read and written by its thread alone
    private Instant lastRead;
    private Instant watchedFrom;
    private boolean pausedSeen;
    private String gapReason = MISSED;
    /** The last time this source started the flow on, whose checkpoint may have failed. */
    private Instant lastStarted;
    // The scheduled times found after the cursor, kept from one read to the next while the
    // cursor stays where it is (a time that waits under queue), so that each read looks only
    // at the times that came since
    private Instant scanCursor;
    private Instant scanWatchedFrom;
    private Instant scanThrough;
    private final Deque<Instant> missed = new ArrayDeque<>();
    private long missedCount;
    private Instant lastDropped;
    private final List<Instant> live = new ArrayList<>();

    /**
     * @param ref the flow, as {@code namespace.flow}
     */
    ScheduleSource(String ref, ScheduleTimes times, SourceCheckpoints checkpoints, Flow flow,
            Clock clock) {
        super(FlowTrigger.scheduleName(ref), checkpoints);
        this.ref = ref;
        this.times = times;
        this.spec = times.spec();
        this.flow = flow;
        this.clock = clock;
    }

    /**
     * How long the key of a scheduled time is kept, so that a time read again is dropped: longer
     * than the {@code maxCatchUp} periods a cursor can be behind, {@value #PERIOD_MARGIN} more
     * for the time being fired, and {@link #MIN_KEY_RETENTION} at least.
     */
    static Duration keyRetention(ScheduleTimes times, Instant now) {
        Duration periods = times.longestPeriod(now)
                .multipliedBy(times.spec().catchUpLimit() + PERIOD_MARGIN);
        return periods.compareTo(MIN_KEY_RETENTION) > 0 ? periods : MIN_KEY_RETENTION;
    }

    /** The flow, as {@code namespace.flow}. */
    String ref() {
        return ref;
    }

    @Override
    EventEnvelope envelope(ObjectNode delivery, Map<String, Object> roots) {
        throw new IllegalArgumentException("A schedule has no delivery to map");
    }

    /** The cursor of a scheduled time. */
    String cursor(Instant scheduledAt) {
        return times.hash() + "|" + scheduledAt;
    }

    /** The scheduled time of a cursor of this declaration, or {@code null} for any other. */
    Instant scheduledAt(String cursor) {
        String prefix = times.hash() + "|";
        if (cursor == null || !cursor.startsWith(prefix)) {
            return null;
        }
        try {
            return Instant.parse(cursor.substring(prefix.length()));
        } catch (DateTimeException e) {
            return null;
        }
    }

    /** How long the firing of a scheduled time is delayed: the same whoever asks. */
    Duration jitter(Instant scheduledAt) {
        long most = spec.getJitterMs() == null ? 0 : spec.getJitterMs();
        if (most <= 0) {
            return Duration.ZERO;
        }
        long spread = Long.parseUnsignedLong(TriggeredExecutions.digest(name() + "@"
                + scheduledAt).substring(0, 15), 16);
        return Duration.ofMillis(spread % (most + 1));
    }

    @Override
    Duration read(Optional<Optional<String>> checkpoint) {
        Instant now = clock.instant();
        boolean unbroken = lastRead != null
                && Duration.between(lastRead, now).compareTo(WATCH_GAP) <= 0;
        lastRead = now;
        Instant cursor = scheduledAt(checkpoint.flatMap(c -> c).orElse(null));
        if (cursor == null) {
            boolean changed = checkpoint.flatMap(c -> c).isPresent();
            LOGGER.log(Level.INFO, () -> "The schedule of flow '" + ref + "' ("
                    + times.form() + ") " + (changed ? "changed: it restarts" : "starts")
                    + " from now, and catches nothing up");
            cursor = restart(now);
        } else if (!unbroken || watchedFrom == null) {
            watchedFrom = now;
            gapReason = MISSED;
        }
        if (checkpoints.isPaused(name())) {
            pausedSeen = true;
            return PAUSED_POLL;
        }
        if (pausedSeen) {
            // What came due while it was paused is missed, and catchUp says what it does
            pausedSeen = false;
            watchedFrom = now;
            gapReason = PAUSED;
        }

        boolean all = ScheduleSpec.CATCH_UP_ALL.equals(spec.catchUpPolicy());
        int keep = all ? spec.catchUpLimit() : 1;
        if (!cursor.equals(scanCursor) || !watchedFrom.equals(scanWatchedFrom)) {
            scanCursor = cursor;
            scanWatchedFrom = watchedFrom;
            scanThrough = cursor;
            missed.clear();
            missedCount = 0;
            lastDropped = null;
            live.clear();
        }
        Instant time = scanThrough;
        while (true) {
            Optional<Instant> next = times.next(time);
            if (next.isEmpty() || next.get().isAfter(now)) {
                break;
            }
            if (missedCount + live.size() >= MAX_ENUMERATED) {
                LOGGER.log(Level.WARNING, () -> "The schedule of flow '" + ref + "' is more than "
                        + MAX_ENUMERATED + " scheduled times behind: it restarts from now");
                skip(gapReason, MAX_ENUMERATED);
                return waitFrom(restart(now));
            }
            time = next.get();
            if (time.isAfter(watchedFrom)) {
                live.add(time);
            } else {
                missedCount++;
                missed.addLast(time);
                if (missed.size() > keep) {
                    lastDropped = missed.removeFirst();
                }
            }
        }
        scanThrough = time;

        List<Candidate> candidates = new ArrayList<>();
        if (missedCount > 0) {
            if (all) {
                long dropped = missedCount - missed.size();
                if (dropped > 0) {
                    Instant oldest = missed.getFirst();
                    LOGGER.log(Level.WARNING, () -> "The schedule of flow '" + ref + "' missed "
                            + dropped + " scheduled time(s) past its maxCatchUp ("
                            + spec.catchUpLimit() + "): it catches up from " + oldest);
                    skip(CATCH_UP_CAP, dropped);
                    cursor = advance(lastDropped);
                }
                for (Instant each : missed) {
                    candidates.add(new Candidate(each, 0, true));
                }
            } else if (ScheduleSpec.CATCH_UP_ONE.equals(spec.catchUpPolicy())) {
                candidates.add(new Candidate(missed.getLast(), missedCount - 1, true));
            } else {
                long count = missedCount;
                Instant latest = missed.getLast();
                LOGGER.log(Level.INFO, () -> "The schedule of flow '" + ref + "' missed " + count
                        + " scheduled time(s), which catchUp: none does not fire");
                skip(gapReason, count);
                cursor = advance(latest);
            }
        }
        for (Instant each : live) {
            candidates.add(new Candidate(each, 0, false));
        }

        boolean allow = ScheduleSpec.OVERLAP_ALLOW.equals(spec.overlapPolicy());
        boolean queue = ScheduleSpec.OVERLAP_QUEUE.equals(spec.overlapPolicy());
        boolean startedHere = false;
        for (Candidate candidate : candidates) {
            if (isStopping()) {
                // Not checkpointed: the next read starts from the same cursor
                return Duration.ZERO;
            }
            Instant due = candidate.time().plus(jitter(candidate.time()));
            if (due.isAfter(now)) {
                return capped(Duration.between(clock.instant(), due));
            }
            // A time started already, whose checkpoint failed, is read again: its own run is
            // no overlap, and the start drops it as a repeat
            boolean startedBefore = candidate.time().equals(lastStarted);
            if (!allow && !startedBefore && flow.isRunning()) {
                // A live time that came due before the one just started waited behind it:
                // one waits at most, so it is skipped. A missed time waits its turn.
                if (queue && (candidate.missed() || !startedHere)) {
                    return QUEUE_POLL;
                }
                LOGGER.log(Level.INFO, () -> "Flow '" + ref + "' is still running: its scheduled"
                        + " time " + candidate.time() + " is skipped (overlap: "
                        + spec.overlapPolicy() + ")");
                skip(OVERLAP, 1);
                last.set(new Last(candidate.time(), clock.instant(), SKIPPED + OVERLAP));
            } else {
                if (STARTED.equals(fire(candidate.time(), cursor, candidate.missedBefore(),
                        false))) {
                    startedHere = true;
                    lastStarted = candidate.time();
                }
            }
            if (candidate.missedBefore() > 0) {
                skip(gapReason, candidate.missedBefore());
            }
            cursor = advance(candidate.time());
        }
        return waitFrom(cursor);
    }

    /** Starts the schedule from now: nothing before it is caught up. */
    private Instant restart(Instant now) {
        watchedFrom = now;
        gapReason = MISSED;
        return advance(now);
    }

    private Instant advance(Instant scheduledAt) {
        checkpoints.write(name(), cursor(scheduledAt));
        return scheduledAt;
    }

    /** The wait to the scheduled time after {@code cursor}, its jitter included. */
    private Duration waitFrom(Instant cursor) {
        Optional<Instant> next = times.next(cursor);
        if (next.isEmpty()) {
            // Past endAt: nothing more to fire, but a pause or a stop is still seen
            return MAX_WAIT;
        }
        return capped(Duration.between(clock.instant(), next.get().plus(jitter(next.get()))));
    }

    private static Duration capped(Duration wait) {
        if (wait.isNegative()) {
            return Duration.ZERO;
        }
        return wait.compareTo(MAX_WAIT) > 0 ? MAX_WAIT : wait;
    }

    /**
     * Starts the flow on a scheduled time, and counts what became of it.
     *
     * @param previous the scheduled time handled before it, or {@code null}
     * @return what became of it: {@value #STARTED}, {@value #REPEATED}, or
     *         {@code skipped: <reason>}
     */
    private String fire(Instant scheduledAt, Instant previous, long missed, boolean manual) {
        Instant at = clock.instant();
        ObjectNode data = IkanosMappers.json().createObjectNode();
        data.put("scheduledAt", scheduledAt.toString());
        if (previous != null) {
            data.put("previousScheduledAt", previous.toString());
        }
        data.put("missed", missed);
        data.put("manual", manual);
        EventEnvelope event = new EventEnvelope(ref + "@" + scheduledAt, name(), at, data,
                Map.of());
        String status;
        try {
            switch (flow.fire(event)) {
                case STARTED -> {
                    fired.increment();
                    metrics().recordScheduleFired(ref, Math.max(0,
                            Duration.between(scheduledAt, at).toMillis()) / 1000.0);
                    status = STARTED;
                }
                case GUARDED -> {
                    skip(GUARD, 1);
                    status = SKIPPED + GUARD;
                }
                default -> status = REPEATED;
            }
        } catch (IllegalArgumentException e) {
            LOGGER.log(Level.WARNING, () -> "Flow '" + ref + "' does not start on its scheduled"
                    + " time " + scheduledAt + ": " + e.getMessage());
            skip(REFUSED, 1);
            status = SKIPPED + REFUSED;
        }
        last.set(new Last(scheduledAt, at, status));
        return status;
    }

    private void skip(String reason, long count) {
        skipped.computeIfAbsent(reason, r -> new LongAdder()).add(count);
        metrics().recordScheduleSkipped(ref, reason, count);
    }

    /**
     * Starts the flow now, as an operator asks: a firing with {@code data.manual} true, whose
     * scheduled time is now, which does not move the cursor. It follows {@code overlap}, except
     * that {@code queue} does not make it wait: a run still going refuses it.
     *
     * @return {@code {"started": true|false, "eventId", "scheduledAt"}}, with the
     *         {@code reason} when it did not start
     * @throws IllegalStateException when the start cannot be recorded now
     */
    ObjectNode runNow() {
        Instant now = clock.instant();
        ObjectNode answer = IkanosMappers.json().createObjectNode();
        answer.put("flow", ref);
        if (!ScheduleSpec.OVERLAP_ALLOW.equals(spec.overlapPolicy()) && flow.isRunning()) {
            skip(OVERLAP, 1);
            answer.put("started", false);
            answer.put("reason", OVERLAP);
            return answer;
        }
        Instant previous = scheduledAt(checkpoints.read(name()).flatMap(c -> c).orElse(null));
        String status = fire(now, previous, 0, true);
        answer.put("started", STARTED.equals(status));
        answer.put("eventId", ref + "@" + now);
        answer.put("scheduledAt", now.toString());
        if (!STARTED.equals(status)) {
            answer.put("reason", status.startsWith(SKIPPED) ? status.substring(SKIPPED.length())
                    : status);
        }
        return answer;
    }

    /**
     * The schedule as operators see it: its form, whether it is paused, the cursor and the next
     * time, read from the store so that any replica answers, and what this replica fired and
     * skipped since it started.
     */
    ObjectNode view() {
        ObjectNode view = IkanosMappers.json().createObjectNode();
        view.put("flow", ref);
        view.put("name", name());
        view.put("form", times.form());
        view.put("overlap", spec.overlapPolicy());
        view.put("catchUp", spec.catchUpPolicy());
        boolean paused = checkpoints.isPaused(name());
        view.put("paused", paused);
        Instant cursor = scheduledAt(checkpoints.read(name()).flatMap(c -> c).orElse(null));
        if (cursor != null) {
            view.put("cursor", cursor.toString());
        }
        // Never read yet, or by another declaration: it starts from now
        Optional<Instant> next = times.next(cursor == null ? clock.instant() : cursor);
        if (!paused && next.isPresent()) {
            view.put("next", next.get().toString());
        }
        Last handled = last.get();
        if (handled != null) {
            ObjectNode firing = view.putObject("last");
            firing.put("scheduledAt", handled.scheduledAt().toString());
            firing.put("at", handled.at().toString());
            firing.put("status", handled.status());
        }
        view.put("fired", fired.sum());
        ObjectNode reasons = view.putObject("skipped");
        skipped.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .forEach(entry -> reasons.put(entry.getKey(), entry.getValue().sum()));
        return view;
    }

    /** How many scheduled times started the flow, in this process. */
    long firedCount() {
        return fired.sum();
    }

    /** How many scheduled times were skipped for {@code reason}, in this process. */
    long skippedCount(String reason) {
        LongAdder count = skipped.get(reason);
        return count == null ? 0 : count.sum();
    }

    private static EngineMetrics metrics() {
        return TelemetryBootstrap.get().getMetrics();
    }
}
