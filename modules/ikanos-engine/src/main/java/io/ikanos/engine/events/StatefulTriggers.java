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

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

import io.ikanos.durable.ExecutionId;
import io.ikanos.durable.NodePath;
import io.ikanos.durable.store.SignalInbox;
import io.ikanos.spec.events.EventWindowSpec;
import io.ikanos.spec.events.FlowTriggerSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.validation.EventsValidator;
import io.ikanos.validation.StepGuard;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The stateful triggers of MCP Events (phase 3, plan items 20 and 21): {@code correlate},
 * {@code window}, {@code debounce} and {@code throttle}.
 *
 * <p>The events a trigger keeps for one key (the value of {@code correlate} or
 * {@code groupBy}) are its <em>buffer</em>: the entries of the durability store's
 * {@link SignalInbox} under {@code buffer:<flow digest>:<key digest>}, one per event, at the
 * path {@code e/<digest of the event's key>} (the trigger's {@code key}; by default the event ID,
 * or the event name and ID when the trigger names several events), so a repeat of an event the
 * buffer holds is dropped, and each holding the envelope
 * and the time the engine received it. The buffer outlives the process under {@code local} and
 * is shared under {@code distributed}. An event leaves the buffer once acknowledged: when a start
 * took it, or a correlation discarded it.</p>
 *
 * <p>Each start is keyed by what it collected (the window's start, the first event of a
 * correlation or session, the last event of a debounce, the period of a throttle), so a start
 * asked again, after a crash or by two replicas at once, is dropped as a repeat
 * ({@link TriggeredExecutions#startCollected}); it records the events it took, which a repeat
 * acknowledges, so the buffer never loses an event to a start it did not make.</p>
 *
 * <p>Time is processing time: the time the engine received each event. Windows close, sessions
 * and debounces go quiet and correlations expire through {@link DurableTimers}, one timer per
 * buffer (and per window end of a tumbling or hopping window).</p>
 *
 * <p>Bounds (open issue B7): a correlation or a window buffer holds at most {@code maxEvents}
 * events; past it, the next event is dropped ({@code drop-newest}) or replaces the oldest
 * ({@code drop-oldest}), and the drop is logged. A session window starts its flow instead once it
 * holds {@code maxEvents}. A debounce keeps only its key's latest event. The count is kept per
 * process and checked against the store when it reaches the bound, so under {@code distributed}
 * a buffer holds at most {@code maxEvents} more per replica than it should, until it is read.</p>
 */
final class StatefulTriggers {

    /** The kind of {@link DurableTimers} these triggers use. */
    static final String TIMER_KIND = "state";

    /** The prefix of each buffer's ID in the signal inbox. */
    static final String BUFFER_PREFIX = "buffer:";

    /** The prefix of each event's path in its buffer. */
    static final String EVENT_PATH = "e/";

    /** Most buffers whose count this process remembers; the oldest is forgotten first. */
    static final int MAX_COUNTS = 100_000;

    /** The locks the buffers share, by the hash of their ID. */
    private static final int BUFFER_GUARDS = 64;

    /**
     * How long a timer of a buffer no trigger of this replica keeps is left to the others (a
     * replica running another version of the capability, during a rolling deploy) after this
     * one first saw it and after the buffer's newest event, before it is dropped.
     */
    static final Duration UNKNOWN_GRACE = Duration.ofHours(1);

    /** When such a timer is looked at again, by any replica. */
    static final Duration UNKNOWN_RETRY = Duration.ofSeconds(30);

    private static final String ARRIVED = "arrivedAt";
    private static final String TIMED_OUT = "timedOut";

    private static final Logger LOGGER = Logger.getLogger(StatefulTriggers.class.getName());
    private static final ObjectMapper MAPPER = IkanosMappers.json();

    /** One event of a buffer: its path, when it arrived, and its envelope. */
    record Buffered(String path, Instant arrivedAt, EventEnvelope event) {
    }

    private final SignalInbox inbox;
    private final Clock clock;
    private final TriggeredExecutions executions;
    private final long evaluationLimit;
    /** The stateful triggers, by the digest of their flow, as their buffers name them. */
    private final Map<String, FlowTrigger> byDigest = new HashMap<>();
    private final Object[] guards = new Object[BUFFER_GUARDS];
    private final Map<String, Integer> counts = new LinkedHashMap<>(16, 0.75f, true) {
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Integer> eldest) {
            return size() > MAX_COUNTS;
        }
    };
    /** A timer of no trigger of this replica, seen first {@code since} with that newest event. */
    private record Unknown(Instant since, Instant newest) {
    }

    /** Those timers, by name, in memory; one forgotten past the limit is counted from anew. */
    private final Map<String, Unknown> unknowns = new LinkedHashMap<>(16, 0.75f, true) {
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Unknown> eldest) {
            return size() > MAX_COUNTS;
        }
    };
    private volatile DurableTimers timers;
    private volatile Consumer<String> overflowed = flow -> {
    };

    /**
     * @param triggers every trigger, of which the stateful ones are kept
     * @param evaluationLimit the cost limit of a {@code complete} predicate, as of a guard
     */
    StatefulTriggers(SignalInbox inbox, Clock clock, TriggeredExecutions executions,
            Iterable<FlowTrigger> triggers, long evaluationLimit) {
        this.inbox = inbox;
        this.clock = clock;
        this.executions = executions;
        this.evaluationLimit = evaluationLimit;
        for (FlowTrigger trigger : triggers) {
            if (trigger.isStateful()) {
                byDigest.put(TriggeredExecutions.digest(trigger.ref()), trigger);
            }
        }
        java.util.Arrays.setAll(guards, i -> new Object());
    }

    /** Whether any trigger keeps state. */
    boolean isEmpty() {
        return byDigest.isEmpty();
    }

    /** Sets the timers these triggers fire through: before the first event. */
    void useTimers(DurableTimers timers) {
        this.timers = timers;
    }

    /** Sets what is told the flow of each event dropped past {@code maxEvents}. */
    void onOverflow(Consumer<String> overflowed) {
        this.overflowed = overflowed;
    }

    /**
     * Takes an event of a stateful trigger in: keeps it in its key's buffer, or for a throttle
     * starts the flow if it is the first of its period. An event that passed the trigger's
     * {@code when} only.
     *
     * @return {@link Offer#TAKEN} when kept (or started), {@link Offer#REPEATED} for a repeat of
     *         an event the buffer holds, {@link Offer#DROPPED} for one whose key the event lacks,
     *         one past {@code maxEvents} or one a throttle drops
     */
    Offer offer(FlowTrigger trigger, EventEnvelope event) {
        String key = trigger.stateKey(event);
        if (key == null) {
            LOGGER.log(Level.FINE, () -> "Event '" + event.eventId() + "' of '" + event.name()
                    + "' has no key for flow '" + trigger.ref() + "': dropped");
            return Offer.DROPPED;
        }
        FlowTriggerSpec spec = trigger.spec();
        String buffer = bufferId(trigger, key);
        String path = EVENT_PATH + TriggeredExecutions.digest(trigger.key(event));
        if (spec.getThrottle() != null) {
            return throttle(trigger, buffer, path, key, event);
        }
        synchronized (guard(buffer)) {
            // Read in the guard: a window this process closes meanwhile does not get the event
            Instant now = clock.instant();
            if (isSliding(spec)) {
                // What no sliding window holds any more leaves room under maxEvents
                expire(buffer, now.minusMillis(spec.getWindow().getSizeMs()));
            }
            Offer added = add(trigger, buffer, path, now, event);
            if (added == Offer.REPEATED) {
                // Sent again: it may have been kept before its timer was armed (a crash between
                // the two), so the timer is armed again from what the buffer holds
                rearm(trigger, buffer, key, path);
            }
            if (added != Offer.TAKEN) {
                return added;
            }
            if (spec.getCorrelate() != null) {
                correlate(trigger, buffer, key, now).ifPresent(due -> schedule(buffer, due));
            } else if (spec.getDebounce() != null) {
                for (Buffered older : events(buffer)) {
                    if (!older.path().equals(path)) {
                        acknowledge(buffer, List.of(older.path()));
                    }
                }
                schedule(buffer, now.plusMillis(spec.getDebounce()));
            } else {
                windowed(trigger, buffer, key, path, now);
            }
        }
        return Offer.TAKEN;
    }

    /**
     * Starts a throttle's flow if the event is the first of its period. The event is marked in
     * the key's buffer first, with its period, and the mark acknowledged once asked to start: a
     * repeat in a later period starts nothing, and one after a crash between the two asks the
     * start of the period it was marked with again.
     */
    private Offer throttle(FlowTrigger trigger, String buffer, String path, String key,
            EventEnvelope event) {
        ExecutionId id = new ExecutionId(buffer);
        NodePath mark = NodePath.of(path);
        synchronized (guard(buffer)) {
            long period = Math.floorDiv(clock.instant().toEpochMilli(),
                    trigger.spec().getThrottle());
            boolean first = inbox.deliver(id, mark,
                    Long.toString(period).getBytes(StandardCharsets.US_ASCII));
            if (!first) {
                byte[] marked = inbox.pending(id).get(mark);
                if (marked == null) {
                    return Offer.REPEATED;
                }
                period = Long.parseLong(new String(marked, StandardCharsets.US_ASCII));
            }
            boolean started = executions.startCollected(trigger,
                    "throttle\n" + key + "\n" + period, event, trigger.inputs(event), List.of());
            inbox.acknowledge(id, mark);
            return !first ? Offer.REPEATED : started ? Offer.TAKEN : Offer.DROPPED;
        }
    }

    /** What became of an event a stateful trigger was offered. */
    enum Offer {
        /** Kept in its key's buffer, or, for a throttle, started its flow. */
        TAKEN,
        /** A repeat of an event the buffer holds already. */
        REPEATED,
        /** Not kept: its key missing, past {@code maxEvents}, or within a throttle's period. */
        DROPPED
    }

    /**
     * Arms again the timer of the buffer an event sent again is in, from the time it arrived
     * first; for a sliding window, starts its flow again, a repeat if it started.
     */
    private void rearm(FlowTrigger trigger, String buffer, String key, String path) {
        List<Buffered> events = events(buffer);
        Buffered kept = events.stream().filter(event -> event.path().equals(path)).findFirst()
                .orElse(null);
        if (kept == null) {
            // A start took it already
            return;
        }
        FlowTriggerSpec spec = trigger.spec();
        Instant last = events.get(events.size() - 1).arrivedAt();
        if (spec.getCorrelate() != null) {
            correlate(trigger, buffer, key, clock.instant())
                    .ifPresent(due -> schedule(buffer, due));
        } else if (spec.getDebounce() != null) {
            schedule(buffer, last.plusMillis(spec.getDebounce()));
        } else {
            EventWindowSpec window = spec.getWindow();
            switch (window.getKind()) {
                case EventWindowSpec.SLIDING -> {
                    sliding(trigger, buffer, key, path, kept.arrivedAt());
                    schedule(buffer, last.plusMillis(window.getSizeMs()));
                }
                case EventWindowSpec.SESSION -> schedule(buffer,
                        last.plusMillis(window.getSizeMs()));
                default -> scheduleWindows(buffer, window, kept.arrivedAt());
            }
        }
    }

    private static boolean isSliding(FlowTriggerSpec spec) {
        return spec.getWindow() != null
                && EventWindowSpec.SLIDING.equals(spec.getWindow().getKind());
    }

    /** After an event joined a window buffer: arms its windows' timers, or starts the flow. */
    private void windowed(FlowTrigger trigger, String buffer, String key, String path,
            Instant now) {
        EventWindowSpec window = trigger.spec().getWindow();
        long size = window.getSizeMs();
        switch (window.getKind()) {
            case EventWindowSpec.SLIDING -> {
                sliding(trigger, buffer, key, path, now);
                // Empties the buffer once its key is quiet
                schedule(buffer, now.plusMillis(size));
            }
            case EventWindowSpec.SESSION -> {
                schedule(buffer, now.plusMillis(size));
                if (count(buffer) >= trigger.spec().getMaxEvents()) {
                    // Full: the session closes now, whatever comes next
                    session(trigger, buffer, key, now, true);
                }
            }
            default -> scheduleWindows(buffer, window, now);
        }
    }

    /** Arms the timer of every tumbling or hopping window an event that arrived at holds. */
    private void scheduleWindows(String buffer, EventWindowSpec window, Instant arrived) {
        long size = window.getSizeMs();
        long advance = advanceOf(window);
        long at = arrived.toEpochMilli();
        // Every window [start, start + size) holding the event, starts aligned on advance
        for (long start = Math.floorDiv(at, advance) * advance; start > at - size;
                start -= advance) {
            scheduleWindow(buffer, start + size);
        }
    }

    private void scheduleWindow(String buffer, long end) {
        timers.schedule(TIMER_KIND, buffer + "|" + end, Instant.ofEpochMilli(end));
    }

    private static long advanceOf(EventWindowSpec window) {
        return EventWindowSpec.HOPPING.equals(window.getKind()) ? window.getAdvanceMs()
                : window.getSizeMs();
    }

    /**
     * Fires a timer of these triggers: closes a tumbling or hopping window, or checks whether a
     * session, a debounce or a correlation of the buffer the timer names is due.
     *
     * @return when to look again, or empty when the timer is done
     */
    Optional<Instant> fire(String name) {
        int split = name.indexOf('|');
        String buffer = split < 0 ? name : name.substring(0, split);
        FlowTrigger trigger = triggerOf(buffer);
        Instant now = clock.instant();
        if (trigger == null) {
            return unknown(name, buffer, now);
        }
        synchronized (guard(buffer)) {
            List<Buffered> events = events(buffer);
            if (events.isEmpty()) {
                return Optional.empty();
            }
            String key = trigger.stateKey(events.get(0).event());
            if (key == null) {
                acknowledge(buffer, paths(events));
                return Optional.empty();
            }
            FlowTriggerSpec spec = trigger.spec();
            if (spec.getCorrelate() != null) {
                return correlate(trigger, buffer, key, now);
            }
            if (spec.getDebounce() != null) {
                return debounce(trigger, buffer, key, events, now);
            }
            if (EventWindowSpec.SESSION.equals(spec.getWindow().getKind())) {
                return session(trigger, buffer, key, now, false);
            }
            if (EventWindowSpec.SLIDING.equals(spec.getWindow().getKind())) {
                // Takes out what no window holds any more, until the buffer is empty
                List<Buffered> left = expire(buffer,
                        now.minusMillis(spec.getWindow().getSizeMs()));
                return left.isEmpty() ? Optional.empty()
                        : Optional.of(left.get(left.size() - 1).arrivedAt()
                                .plusMillis(spec.getWindow().getSizeMs()));
            }
            if (split < 0) {
                return Optional.empty();
            }
            long end = Long.parseLong(name.substring(split + 1));
            window(trigger, buffer, key, events, end);
            return Optional.empty();
        }
    }

    /**
     * A timer of a buffer no trigger of this replica keeps: left to another replica, which may
     * run a version of the capability that has it, until {@link #UNKNOWN_GRACE} after this
     * replica first saw it, and after the buffer's newest event; then its flow no longer keeps
     * state, and the timer is dropped. Counted from the first sight since a window may be longer
     * than that, and its key quiet: its replicas get that long to fire it all the same.
     */
    private synchronized Optional<Instant> unknown(String name, String buffer, Instant now) {
        if (!buffer.startsWith(BUFFER_PREFIX)) {
            return Optional.empty();
        }
        List<Buffered> events = events(buffer);
        if (events.isEmpty()) {
            unknowns.remove(name);
            return Optional.empty();
        }
        Instant newest = events.get(events.size() - 1).arrivedAt();
        Unknown seen = unknowns.get(name);
        if (seen == null || !seen.newest().equals(newest)) {
            seen = new Unknown(now, newest);
            unknowns.put(name, seen);
        }
        if (seen.since().plus(UNKNOWN_GRACE).isAfter(now)) {
            return Optional.of(now.plus(UNKNOWN_RETRY));
        }
        unknowns.remove(name);
        LOGGER.log(Level.INFO, () -> "Timer '" + name + "' names no stateful trigger of this"
                + " capability since " + UNKNOWN_GRACE + "; dropped");
        return Optional.empty();
    }

    /**
     * Closes the tumbling or hopping window that ends at {@code end}, after the earlier windows
     * that hold a buffered event: the timer of one may have failed, or its replica stopped, and
     * come due again after this one, so each starts first with its own events (a repeat, which
     * takes nothing more, when it started already).
     */
    private void window(FlowTrigger trigger, String buffer, String key, List<Buffered> events,
            long end) {
        EventWindowSpec window = trigger.spec().getWindow();
        long size = window.getSizeMs();
        long advance = advanceOf(window);
        TreeSet<Long> earlier = new TreeSet<>();
        for (Buffered event : events) {
            long at = event.arrivedAt().toEpochMilli();
            for (long start = Math.floorDiv(at, advance) * advance; start > at - size;
                    start -= advance) {
                if (start + size < end) {
                    earlier.add(start + size);
                }
            }
        }
        for (long before : earlier) {
            close(trigger, buffer, key, events(buffer), before, false);
        }
        close(trigger, buffer, key, earlier.isEmpty() ? events : events(buffer), end, true);
    }

    /**
     * Closes the tumbling or hopping window that ends at {@code end}: starts the flow with the
     * events that arrived before it, those of earlier windows left over included (one that
     * joined a window as it closed), and takes out of the buffer those no later window holds.
     *
     * @param armNext whether to arm the next window's timer when this one started already and
     *        left events: not while catching earlier windows up, which this one follows
     */
    private void close(FlowTrigger trigger, String buffer, String key, List<Buffered> events,
            long end, boolean armNext) {
        EventWindowSpec window = trigger.spec().getWindow();
        long start = end - window.getSizeMs();
        long nextStart = start + advanceOf(window);
        List<Buffered> held = events.stream()
                .filter(event -> event.arrivedAt().toEpochMilli() < end).toList();
        if (held.isEmpty()) {
            return;
        }
        List<String> taken = held.stream()
                .filter(event -> event.arrivedAt().toEpochMilli() < nextStart)
                .map(Buffered::path).toList();
        ObjectNode document = windowDocument(key, Instant.ofEpochMilli(start),
                Instant.ofEpochMilli(end), held);
        if (!start(trigger, buffer, "window\n" + key + "\n" + start, held, document, taken)
                && armNext && events(buffer).stream()
                        .anyMatch(event -> event.arrivedAt().toEpochMilli() < nextStart)) {
            // The window started already, without what joined it as it closed: the next
            // window takes those, so its timer is armed even when no event of its own comes
            scheduleWindow(buffer, end + advanceOf(window));
        }
    }

    /**
     * Starts the flow of a sliding window on its newest event, with the events of the
     * {@code sizeMs} before it, and takes out of the buffer those no later window can hold.
     */
    private void sliding(FlowTrigger trigger, String buffer, String key, String path,
            Instant now) {
        long size = trigger.spec().getWindow().getSizeMs();
        Instant from = now.minusMillis(size);
        List<Buffered> held = expire(buffer, from).stream()
                .filter(event -> !event.arrivedAt().isAfter(now)).toList();
        if (held.isEmpty()) {
            return;
        }
        start(trigger, buffer, "sliding\n" + key + "\n" + path, held,
                windowDocument(key, from, now, held), List.of());
    }

    /**
     * Takes out of a sliding window's buffer the events that arrived at {@code from} or before,
     * which no window holds any more.
     *
     * @return the events left
     */
    private List<Buffered> expire(String buffer, Instant from) {
        List<String> expired = new ArrayList<>();
        List<Buffered> left = new ArrayList<>();
        for (Buffered event : events(buffer)) {
            if (event.arrivedAt().isAfter(from)) {
                left.add(event);
            } else {
                expired.add(event.path());
            }
        }
        acknowledge(buffer, expired);
        return left;
    }

    /**
     * Closes the session of the buffer once no event came for {@code sizeMs}, or at once when
     * {@code full}: starts the flow with its events.
     *
     * @return when to look again, while it is open
     */
    private Optional<Instant> session(FlowTrigger trigger, String buffer, String key, Instant now,
            boolean full) {
        List<Buffered> events = events(buffer);
        if (events.isEmpty()) {
            return Optional.empty();
        }
        long gap = trigger.spec().getWindow().getSizeMs();
        Instant last = events.get(events.size() - 1).arrivedAt();
        Instant end = last.plusMillis(gap);
        if (!full && end.isAfter(now)) {
            return Optional.of(end);
        }
        if (full && events.size() > trigger.spec().getMaxEvents()) {
            events = events.subList(0, trigger.spec().getMaxEvents());
        }
        start(trigger, buffer, "session\n" + key + "\n" + events.get(0).path(), events,
                windowDocument(key, events.get(0).arrivedAt(), full ? now : end, events),
                paths(events));
        // What it did not take (past maxEvents, or joined a session that started already)
        // opens the next one
        List<Buffered> left = events(buffer);
        return left.isEmpty() ? Optional.empty()
                : Optional.of(left.get(left.size() - 1).arrivedAt().plusMillis(gap));
    }

    /**
     * Starts the flow with the last event of the buffer once none came for {@code debounce}.
     *
     * @return when to look again, while the key is not quiet yet
     */
    private Optional<Instant> debounce(FlowTrigger trigger, String buffer, String key,
            List<Buffered> events, Instant now) {
        Buffered last = events.get(events.size() - 1);
        Instant due = last.arrivedAt().plusMillis(trigger.spec().getDebounce());
        if (due.isAfter(now)) {
            return Optional.of(due);
        }
        start(trigger, buffer, "debounce\n" + key + "\n" + last.path(), events, null,
                paths(events));
        List<Buffered> left = events(buffer);
        return left.isEmpty() ? Optional.empty()
                : Optional.of(left.get(left.size() - 1).arrivedAt()
                        .plusMillis(trigger.spec().getDebounce()));
    }

    /**
     * Looks at the correlation of the buffer: one that passed its deadline is discarded or
     * started with {@code timedOut} ({@code onTimeout}); one that is complete starts the flow;
     * the events past it form the next correlation of the key.
     *
     * @return when the open correlation expires, or empty when none is open
     */
    private Optional<Instant> correlate(FlowTrigger trigger, String buffer, String key,
            Instant now) {
        FlowTriggerSpec spec = trigger.spec();
        // Each round takes the first event out of the buffer; bounded all the same
        for (int round = 0; round <= FlowTriggerSpec.MAX_EVENTS_LIMIT; round++) {
            List<Buffered> events = events(buffer);
            if (events.isEmpty()) {
                return Optional.empty();
            }
            Instant deadline = events.get(0).arrivedAt().plusMillis(spec.getWithinMs());
            List<Buffered> current = events.stream()
                    .filter(event -> event.arrivedAt().isBefore(deadline)).toList();
            boolean expired = !deadline.isAfter(now);
            List<Buffered> complete = complete(trigger, key, current);
            if (complete != null) {
                start(trigger, buffer, "correlate\n" + key + "\n" + current.get(0).path(),
                        complete, correlationDocument(trigger, key, complete, false),
                        paths(complete));
            } else if (expired) {
                if (spec.startsOnTimeout()) {
                    start(trigger, buffer, "correlate\n" + key + "\n" + current.get(0).path(),
                            current, correlationDocument(trigger, key, current, true),
                            paths(current));
                } else {
                    LOGGER.log(Level.FINE, () -> "A correlation of flow '" + trigger.ref()
                            + "' expired incomplete with " + current.size()
                            + " event(s): discarded");
                    acknowledge(buffer, paths(current));
                }
            } else {
                return Optional.of(deadline);
            }
        }
        return Optional.of(now);
    }

    /**
     * The events of a complete correlation, or {@code null} while it is not complete: all of
     * them for {@code all} or a predicate, the first {@code n} for {@code count: n}.
     */
    private List<Buffered> complete(FlowTrigger trigger, String key, List<Buffered> current) {
        FlowTriggerSpec spec = trigger.spec();
        if (current.isEmpty()) {
            return null;
        }
        if (spec.isCompleteAll()) {
            Set<String> seen = new LinkedHashSet<>();
            current.forEach(event -> seen.add(event.event().name()));
            return seen.containsAll(spec.getEventNames()) ? current : null;
        }
        Integer count = spec.getCompleteCount();
        if (count != null) {
            return current.size() >= count ? current.subList(0, count) : null;
        }
        String predicate = spec.getCompletePredicate();
        if (predicate == null) {
            return null;
        }
        try {
            return StepGuard.holdsAs("The complete of the trigger of flow '" + trigger.ref()
                    + "'", predicate, Map.of(EventsValidator.CORRELATION,
                            correlation(trigger, key, current)), evaluationLimit) ? current : null;
        } catch (RuntimeException e) {
            LOGGER.log(Level.WARNING, "The complete of the trigger of flow '" + trigger.ref()
                    + "' could not be evaluated; the correlation stays open", e);
            return null;
        }
    }

    /**
     * Starts the flow for what the buffer collected under {@code startKey}, then takes
     * {@code taken} out of the buffer; when the start is a repeat, what the start that did run
     * recorded it took instead.
     *
     * @param document what the flow's {@code with} reads, or {@code null} to read the last
     *        event's envelope (a debounce)
     * @return whether it started, {@code false} for a repeat
     */
    private boolean start(FlowTrigger trigger, String buffer, String startKey,
            List<Buffered> events, ObjectNode document, List<String> taken) {
        EventEnvelope last = events.get(events.size() - 1).event();
        EventEnvelope recorded;
        Map<String, Object> inputs;
        if (document == null) {
            recorded = last;
            inputs = trigger.inputs(last);
        } else {
            recorded = new EventEnvelope(startKey.replace('\n', ':'), last.name(),
                    clock.instant(), document, last.trace(), null, last.key(), last.partition());
            inputs = trigger.inputsFrom(document);
        }
        if (executions.startCollected(trigger, startKey, recorded, inputs, taken)) {
            acknowledge(buffer, taken);
            return true;
        }
        List<String> took = executions.collected(trigger, startKey);
        acknowledge(buffer, took.isEmpty() ? taken : took);
        return false;
    }

    /** {@code $.window}: the key, start, end, count and events of a window. */
    private static ObjectNode windowDocument(String key, Instant start, Instant end,
            List<Buffered> events) {
        ObjectNode document = MAPPER.createObjectNode();
        ObjectNode window = document.putObject("window");
        window.put("key", key);
        window.put("start", start.toString());
        window.put("end", end.toString());
        window.put("count", events.size());
        ArrayNode list = window.putArray("events");
        events.forEach(event -> list.add(event.event().toJson()));
        return document;
    }

    /** {@code {correlation, timedOut}}, what a correlating flow's {@code with} reads. */
    private static ObjectNode correlationDocument(FlowTrigger trigger, String key,
            List<Buffered> events, boolean timedOut) {
        ObjectNode document = MAPPER.createObjectNode();
        document.set(EventsValidator.CORRELATION, correlation(trigger, key, events));
        document.put(TIMED_OUT, timedOut);
        return document;
    }

    /**
     * {@code $.correlation}: the key, the count, the events in arrival order, and the latest
     * event of each source or contract under its name after the namespace.
     */
    static ObjectNode correlation(FlowTrigger trigger, String key, List<Buffered> events) {
        ObjectNode correlation = MAPPER.createObjectNode();
        correlation.put("key", key);
        correlation.put("count", events.size());
        ArrayNode list = correlation.putArray("events");
        for (Buffered event : events) {
            ObjectNode envelope = event.event().toJson();
            list.add(envelope);
            String name = event.event().name();
            correlation.set(name.substring(name.indexOf('.') + 1), envelope);
        }
        return correlation;
    }

    /**
     * Adds an event to a buffer within its bound: past {@code maxEvents}, the event is dropped,
     * or the oldest one is.
     *
     * @return {@link Offer#TAKEN}, {@link Offer#REPEATED} or {@link Offer#DROPPED}
     */
    private Offer add(FlowTrigger trigger, String buffer, String path, Instant now,
            EventEnvelope event) {
        Integer max = trigger.spec().getMaxEvents();
        if (max != null && count(buffer) >= max) {
            // The count is this process's: read the store before dropping
            List<Buffered> held = events(buffer);
            setCount(buffer, held.size());
            if (held.stream().anyMatch(each -> each.path().equals(path))) {
                return Offer.REPEATED;
            }
            if (held.size() >= max) {
                overflowed.accept(trigger.ref());
                if (!trigger.spec().dropsOldest()) {
                    LOGGER.log(Level.WARNING, () -> "Flow '" + trigger.ref() + "' keeps " + max
                            + " events per key (maxEvents): event '" + event.eventId() + "' of '"
                            + event.name() + "' dropped");
                    return Offer.DROPPED;
                }
                Buffered oldest = held.get(0);
                LOGGER.log(Level.WARNING, () -> "Flow '" + trigger.ref() + "' keeps " + max
                        + " events per key (maxEvents): its oldest, '" + oldest.event().eventId()
                        + "', dropped for event '" + event.eventId() + "'");
                acknowledge(buffer, List.of(oldest.path()));
            }
        }
        ObjectNode entry = MAPPER.createObjectNode();
        entry.put(ARRIVED, now.toEpochMilli());
        entry.set(TriggeredExecutions.EVENT, event.toJson());
        boolean added = inbox.deliver(new ExecutionId(buffer), NodePath.of(path),
                MAPPER.writeValueAsBytes(entry));
        if (!added) {
            return Offer.REPEATED;
        }
        synchronized (counts) {
            counts.merge(buffer, 1, Integer::sum);
        }
        return Offer.TAKEN;
    }

    /** The events of a buffer, oldest first; an entry that does not read is dropped. */
    List<Buffered> events(String buffer) {
        ExecutionId id = new ExecutionId(buffer);
        List<Buffered> events = new ArrayList<>();
        for (Map.Entry<NodePath, byte[]> entry : inbox.pending(id).entrySet()) {
            try {
                JsonNode node = MAPPER.readTree(entry.getValue());
                events.add(new Buffered(entry.getKey().value(),
                        Instant.ofEpochMilli(node.path(ARRIVED).asLong()),
                        EventEnvelope.fromJson(node.get(TriggeredExecutions.EVENT))));
            } catch (RuntimeException e) {
                LOGGER.log(Level.WARNING, "An event kept for a stateful trigger does not read;"
                        + " dropped", e);
                inbox.acknowledge(id, entry.getKey());
            }
        }
        events.sort(Comparator.comparing(Buffered::arrivedAt));
        return events;
    }

    /** The number of events of a buffer, as this process counts them. */
    private int count(String buffer) {
        synchronized (counts) {
            Integer count = counts.get(buffer);
            if (count != null) {
                return count;
            }
        }
        int read = inbox.pending(new ExecutionId(buffer)).size();
        setCount(buffer, read);
        return read;
    }

    private void setCount(String buffer, int count) {
        synchronized (counts) {
            counts.put(buffer, count);
        }
    }

    private void acknowledge(String buffer, List<String> paths) {
        ExecutionId id = new ExecutionId(buffer);
        for (String path : paths) {
            inbox.acknowledge(id, NodePath.of(path));
        }
        if (!paths.isEmpty()) {
            synchronized (counts) {
                counts.computeIfPresent(buffer, (b, count) -> Math.max(0, count - paths.size()));
            }
        }
    }

    private void schedule(String buffer, Instant due) {
        timers.schedule(TIMER_KIND, buffer, due);
    }

    private static List<String> paths(List<Buffered> events) {
        return events.stream().map(Buffered::path).toList();
    }

    /**
     * A page of buffers, as the control port lists them: each with its flow (or none, for a
     * buffer no trigger of this capability keeps any more), its counts and its ages.
     *
     * @param after the ID of the last buffer of the previous page, or {@code null}
     */
    List<ObjectNode> list(String after, int limit) {
        List<ObjectNode> buffers = new ArrayList<>();
        for (SignalInbox.Summary summary : inbox.summaries(BUFFER_PREFIX,
                after, limit)) {
            String buffer = summary.executionId().value();
            FlowTrigger trigger = triggerOf(buffer);
            ObjectNode view = MAPPER.createObjectNode();
            view.put("id", buffer);
            if (trigger == null) {
                view.putNull("flow");
                view.put("stale", true);
            } else {
                view.put("flow", trigger.ref());
                view.put("option", trigger.spec().getStatefulOption());
            }
            view.put("pending", summary.pending());
            view.put("acknowledged", summary.acknowledged());
            if (summary.oldestPending() != null) {
                view.put("oldestPending", summary.oldestPending().toString());
            }
            view.put("lastDelivered", summary.lastDelivered().toString());
            buffers.add(view);
        }
        return buffers;
    }

    /**
     * The events the buffers hold, pending, by flow (a stale buffer under {@code null}), read a
     * page at a time up to {@code cap} buffers.
     */
    Map<String, Long> pendingByFlow(int cap) {
        Map<String, Long> counts = new LinkedHashMap<>();
        String after = null;
        int read = 0;
        while (read < cap) {
            List<SignalInbox.Summary> page = inbox.summaries(
                    BUFFER_PREFIX, after, Math.min(PAGE, cap - read));
            for (SignalInbox.Summary summary : page) {
                FlowTrigger trigger = triggerOf(summary.executionId().value());
                counts.merge(trigger == null ? STALE : trigger.ref(), summary.pending(),
                        Long::sum);
                after = summary.executionId().value();
            }
            read += page.size();
            if (page.size() < PAGE) {
                break;
            }
        }
        return counts;
    }

    /**
     * Purges what the buffers no longer need: their acknowledged events delivered before
     * {@code before} (a repeat of one is then taken as new), and every event of a buffer no
     * trigger of this capability keeps any more whose latest event came before it, read up to
     * {@code cap} buffers.
     *
     * @return how many events were removed
     */
    long purge(Instant before, int cap) {
        long removed = inbox.purgeAcknowledged(BUFFER_PREFIX, before);
        String after = null;
        int read = 0;
        while (read < cap) {
            List<SignalInbox.Summary> page = inbox.summaries(
                    BUFFER_PREFIX, after, Math.min(PAGE, cap - read));
            for (SignalInbox.Summary summary : page) {
                String buffer = summary.executionId().value();
                after = buffer;
                if (triggerOf(buffer) == null && summary.lastDelivered().isBefore(before)) {
                    synchronized (guard(buffer)) {
                        removed += inbox.clear(summary.executionId());
                    }
                    synchronized (counts) {
                        counts.remove(buffer);
                    }
                }
            }
            read += page.size();
            if (page.size() < PAGE) {
                break;
            }
        }
        return removed;
    }

    /** The flow name under which the events of stale buffers are counted. */
    static final String STALE = "(stale)";

    /** Buffers read at once by the views, counts and purges. */
    static final int PAGE = 500;

    /** The buffer of a trigger's key. */
    static String bufferId(FlowTrigger trigger, String key) {
        return BUFFER_PREFIX + TriggeredExecutions.digest(trigger.ref()) + ":"
                + TriggeredExecutions.digest(key);
    }

    /** The trigger a buffer belongs to, or {@code null} when none keeps state any more. */
    private FlowTrigger triggerOf(String buffer) {
        if (!buffer.startsWith(BUFFER_PREFIX)) {
            return null;
        }
        int split = buffer.indexOf(':', BUFFER_PREFIX.length());
        return split < 0 ? null : byDigest.get(buffer.substring(BUFFER_PREFIX.length(), split));
    }

    private Object guard(String buffer) {
        return guards[Math.floorMod(buffer.hashCode(), BUFFER_GUARDS)];
    }
}
