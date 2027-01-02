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

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;

import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.node.ObjectNode;

/**
 * A consumed event source that Ikanos reads from a cursor (a <em>check</em> source of the
 * design): a {@code poll} or an {@code mcp} delivery, or the clock of a schedule
 * ({@link ScheduleSource}). One thread per source, in the replica that
 * holds the source's lease ({@link SourceCheckpoints#claim}), reads the upstream from the
 * checkpointed cursor, starts the flows on each delivery, and checkpoints the cursor once they
 * are recorded (committed in a durable mode), so a restart, or another replica once the lease
 * expired, reads on from there and the idempotent start drops what was started already.
 *
 * <p>A delivery whose payload does not fit the source, or that no flow can start on, is kept as
 * a dead letter when the source declares {@code onFailure}, and skipped (logged) otherwise. A
 * failed read is tried again after a delay that doubles up to {@value #MAX_BACKOFF_SECONDS} s,
 * from the same cursor.</p>
 */
abstract class CheckSource {

    /** How long a replica holds a source's lease without renewing it. */
    static final Duration LEASE = Duration.ofMinutes(2);

    /** The longest delay before reading again after failures. */
    static final long MAX_BACKOFF_SECONDS = 300;

    /** The delay before reading again after a first failure. */
    static final Duration FIRST_BACKOFF = Duration.ofSeconds(1);

    /**
     * The reads in a row a delivery's enrichment steps may fail, through the backoff, before it
     * goes to the dead letters or is skipped.
     */
    static final int MAX_ENRICHMENT_READS = 5;

    private static final Logger LOGGER = Logger.getLogger(CheckSource.class.getName());

    /** What a check source hands its deliveries to: the events runtime. */
    interface Sink {

        /**
         * Starts the flows on an event, and publishes its direct routes.
         *
         * @throws IllegalArgumentException when no flow can start on it
         * @throws IllegalStateException when it cannot be recorded now: it is read again
         */
        void deliver(EventEnvelope event);

        /** Keeps a delivery that cannot be processed as a dead letter. */
        void deadLetter(String source, ObjectNode delivery, String message);
    }

    /** How the source maps its deliveries, or {@code null} for one that has none to map. */
    protected final SourceMapping mapping;
    private final String name;
    protected final SourceCheckpoints checkpoints;
    private final Sink sink;
    private volatile boolean stopping;
    private final AtomicReference<Thread> thread = new AtomicReference<>();
    private final CountDownLatch stopped = new CountDownLatch(1);
    private final AtomicReference<EnrichmentFailures> enrichmentFailures =
            new AtomicReference<>();

    CheckSource(SourceMapping mapping, SourceCheckpoints checkpoints, Sink sink) {
        this.mapping = mapping;
        this.name = mapping.name();
        this.checkpoints = checkpoints;
        this.sink = sink;
    }

    /**
     * A source that maps no upstream delivery and hands its events over itself, as a schedule,
     * whose upstream is the clock.
     */
    CheckSource(String name, SourceCheckpoints checkpoints) {
        this.mapping = null;
        this.name = name;
        this.checkpoints = checkpoints;
        this.sink = null;
    }

    /** The source's event name, {@code namespace.source}. */
    String name() {
        return name;
    }

    SourceMapping mapping() {
        return mapping;
    }

    /**
     * Reads the upstream once from {@code cursor}, hands each delivery over with
     * {@link #offer}, and checkpoints where it got to.
     *
     * @param cursor where the source is up to: empty when it was never read, else the cursor,
     *        empty when the upstream gave none
     * @return how long to wait before the next read
     */
    abstract Duration read(Optional<Optional<String>> cursor) throws Exception;

    /**
     * Whether the source is read under a lease of the store, by one replica at a time, from a
     * checkpoint the store keeps. A source whose upstream shares the reads out and keeps the
     * cursor itself, as a Kafka consumer group does, needs neither.
     */
    boolean leased() {
        return true;
    }

    /** The W3C trace context a delivery carries: none by default. */
    Map<String, String> trace(ObjectNode delivery) {
        return Map.of();
    }

    /**
     * The CEL roots of a delivery read back from the dead letters: its top-level fields, values
     * as Java values and the rest as JSON.
     */
    Map<String, Object> replayRoots(ObjectNode delivery) {
        Map<String, Object> roots = new HashMap<>();
        delivery.properties().forEach(field -> roots.put(field.getKey(),
                field.getValue().isValueNode() ? IkanosMappers.json().convertValue(
                        field.getValue(), Object.class) : field.getValue()));
        return roots;
    }

    /**
     * The envelope of a delivery, as the source maps it: live ({@link #offer}) and when a dead
     * letter of it is replayed.
     *
     * @throws SourceMapping.Invalid when the delivery does not fit the source
     */
    EventEnvelope envelope(ObjectNode delivery, Map<String, Object> roots)
            throws SourceMapping.Invalid {
        return complete(mapping.envelope(delivery, roots, trace(delivery)), delivery);
    }

    /** Completes the envelope of a delivery with what the source alone knows. */
    EventEnvelope complete(EventEnvelope event, ObjectNode delivery) {
        return event;
    }

    /**
     * Closes, on the reader's thread, what the reads keep open from one to the next, once the
     * source stopped reading.
     */
    void closeReader() {
        // Nothing by default
    }

    /** Releases what a read holds open, such as a stream, when the source stops. */
    void interrupt() {
        // Nothing by default
    }

    /** Starts reading on a thread of its own. */
    void start() {
        Thread reader = Thread.ofVirtual().name("ikanos-source-" + name()).unstarted(this::run);
        thread.set(reader);
        reader.start();
    }

    /** Stops reading, and waits at most {@code timeout} for the read in progress. */
    void stop(Duration timeout) {
        requestStop();
        awaitStopped(timeout);
    }

    /** Asks the reader to stop, without waiting: the read in progress ends at its next step. */
    void requestStop() {
        stopping = true;
        interrupt();
        Thread reader = thread.get();
        if (reader != null) {
            reader.interrupt();
        }
    }

    /**
     * Waits at most {@code timeout} for the reader to stop.
     *
     * @return whether it stopped, or never started
     */
    boolean awaitStopped(Duration timeout) {
        if (thread.get() == null) {
            return true;
        }
        try {
            return stopped.await(Math.max(0, timeout.toMillis()), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    boolean isStopping() {
        return stopping;
    }

    private void run() {
        int failures = 0;
        try {
            while (!stopping) {
                Duration wait;
                try {
                    if (leased() && !checkpoints.claim(name(), LEASE)) {
                        // Another replica reads it; take over once its lease expires
                        wait = LEASE.dividedBy(4);
                    } else {
                        wait = read(leased() ? checkpoints.read(name()) : Optional.empty());
                        if (failures > 0) {
                            LOGGER.log(Level.INFO, () -> "Event source '" + name()
                                    + "' is read again");
                        }
                        failures = 0;
                    }
                } catch (InterruptedException e) {
                    return;
                } catch (Exception e) {
                    if (stopping) {
                        return;
                    }
                    failures++;
                    wait = backoff(failures);
                    if (failures == 1 || failures % 10 == 0) {
                        int count = failures;
                        Duration delay = wait;
                        LOGGER.log(Level.WARNING, e, () -> "Reading event source '" + name()
                                + "' failed (" + count + " in a row); reading again in "
                                + delay.toSeconds() + " s from the same cursor");
                    }
                }
                pause(wait);
            }
        } catch (InterruptedException e) {
            // Stopping
        } finally {
            closeReader();
            try {
                // So that a restart, or another replica, reads on without waiting for it
                if (leased()) {
                    checkpoints.release(name());
                }
            } catch (RuntimeException e) {
                LOGGER.log(Level.FINE, e, () -> "Releasing event source '" + name() + "' failed");
            }
            stopped.countDown();
        }
    }

    /** The delay after {@code failures} failed reads in a row. */
    static Duration backoff(int failures) {
        long seconds = FIRST_BACKOFF.toSeconds() << Math.min(failures - 1, 20);
        return Duration.ofSeconds(Math.min(seconds, MAX_BACKOFF_SECONDS));
    }

    private void pause(Duration wait) throws InterruptedException {
        if (!wait.isZero() && !wait.isNegative() && !stopping) {
            Thread.sleep(wait);
        }
    }

    /**
     * Hands a delivery over: maps it to its envelope and starts the flows on it. One that does
     * not fit (its event ID or time cannot be read, or its payload does not match), or that no
     * flow can start on, goes to the dead letters, or is skipped: reading it again would fail
     * the same way, and hold the source up for good. One whose direct routes' enrichment steps
     * fail is read again, through the source's backoff, and goes there once it failed
     * {@value #MAX_ENRICHMENT_READS} reads in a row. The flows a delivery started before its
     * enrichment failed stay started, so a new read or a replay starts them no second time.
     *
     * @param delivery the delivery document the source's JSONPaths read
     * @param roots its top-level fields, as CEL reads them
     * @throws IllegalStateException when it cannot be recorded now, as when the store is down:
     *         the read stops before its checkpoint, so it is read again
     */
    void offer(ObjectNode delivery, Map<String, Object> roots) {
        EventEnvelope event;
        try {
            event = envelope(delivery, roots);
        } catch (SourceMapping.Invalid e) {
            reject(delivery, e.getMessage());
            return;
        } catch (IllegalStateException e) {
            throw e;
        } catch (RuntimeException e) {
            // A CEL eventId that fails on this delivery, a time that does not parse, ...
            reject(delivery, e.getMessage());
            return;
        }
        try {
            sink.deliver(event);
            // Only the failing event's own success ends its count: the deliveries before it on
            // the same page, read again with it, succeed every time
            EnrichmentFailures tracked = enrichmentFailures.get();
            if (tracked != null && tracked.eventId().equals(event.eventId())) {
                enrichmentFailures.set(null);
            }
        } catch (IllegalArgumentException e) {
            reject(delivery, e.getMessage());
        } catch (DirectRoute.EnrichmentFailed e) {
            // Maybe a passing failure of the steps' upstream: read again, as a webhook would
            // be redelivered, until the same event failed MAX_ENRICHMENT_READS reads in a row
            EnrichmentFailures last = enrichmentFailures.get();
            int count = last != null && last.eventId().equals(event.eventId())
                    ? last.count() + 1 : 1;
            if (count < MAX_ENRICHMENT_READS) {
                enrichmentFailures.set(new EnrichmentFailures(event.eventId(), count));
                throw e;
            }
            enrichmentFailures.set(null);
            reject(delivery, "After " + count + " reads: " + e.getMessage());
        }
    }

    /** The reads in a row whose enrichment failed on the same event. */
    private record EnrichmentFailures(String eventId, int count) {
    }

    /** Keeps a delivery that cannot be processed as a dead letter, or logs and skips it. */
    void reject(ObjectNode delivery, String message) {
        if (mapping.source().getOnFailure() != null) {
            sink.deadLetter(name(), delivery, message);
        } else {
            LOGGER.log(Level.WARNING, () -> "A delivery of event source '" + name()
                    + "' is skipped: " + message);
        }
    }
}
