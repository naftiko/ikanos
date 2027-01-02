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

import java.io.IOException;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

import dev.cel.common.types.CelType;
import dev.cel.common.types.SimpleType;
import io.ikanos.engine.util.Converter;
import io.ikanos.spec.events.EventDeliverySpec;
import io.ikanos.validation.EventExpressions;
import io.ikanos.validation.StepGuard;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * A source delivered by {@code stream} (plan item 19): a Server-Sent Events or WebSocket stream
 * the upstream keeps open, opened from an operation of an HTTP adapter ({@link StreamConnections})
 * and read by the replica that holds the source's lease. Each message is a delivery
 * {@code {"id", "event", "data"}} (the SSE event ID and type, absent on a WebSocket), handed over
 * when the source's {@code match} holds for it.
 *
 * <p>The resume point ({@code cursor}, the SSE event ID by default) is checkpointed after the
 * flows of a message are recorded, at most every {@link #CHECKPOINT_EVERY} and when the stream
 * ends, and the next connection resumes from it. A stream without one starts from now when it
 * is opened again after a restart: the messages sent meanwhile are lost to the flows. The lease
 * is renewed every {@link #RENEW_EVERY}, so a quiet stream keeps it; once another replica took
 * it, the stream is closed.</p>
 */
final class StreamSource extends CheckSource {

    /** The roots of a CEL {@code eventId}, {@code key} or {@code match} over a message. */
    static final Map<String, CelType> TYPES = Map.of(EventExpressions.ID, SimpleType.STRING,
            EventExpressions.STREAM_EVENT, SimpleType.STRING, EventExpressions.DATA,
            SimpleType.DYN);

    /** The pause before a stream that ended normally is opened again. */
    static final Duration STREAM_PAUSE = Duration.ofSeconds(1);

    /** How often the lease is renewed while the stream is open. */
    static final Duration RENEW_EVERY = LEASE.dividedBy(4);

    /** The longest time between a message's flows being recorded and its cursor checkpointed. */
    static final Duration CHECKPOINT_EVERY = Duration.ofSeconds(1);

    private static final Logger LOGGER = Logger.getLogger(StreamSource.class.getName());

    /** The messages of one open stream. */
    interface Messages extends AutoCloseable {

        /**
         * The next message, blocking until one arrives.
         *
         * @return the delivery document, or {@code null} once the stream ended
         * @throws IOException when the stream fails, or is closed from another thread
         */
        ObjectNode next() throws IOException;

        /** Closes the stream; a {@link #next} in progress ends. */
        @Override
        void close();
    }

    /** Opens the stream. */
    interface Opener {

        /**
         * @param cursor the latest checkpoint, read on each connection, {@code null} before any
         * @throws IOException when the stream cannot be opened
         */
        Messages open(Supplier<String> cursor) throws IOException;
    }

    private final EventDeliverySpec delivery;
    private final Opener opener;
    private final long evaluationLimit;
    private final AtomicReference<Messages> current = new AtomicReference<>();
    private volatile String cursor;

    StreamSource(SourceMapping mapping, SourceCheckpoints checkpoints, Sink sink, Opener opener,
            long evaluationLimit) {
        super(mapping, checkpoints, sink);
        this.delivery = mapping.source().getDelivery();
        this.opener = opener;
        this.evaluationLimit = evaluationLimit;
    }

    /** The JSONPath of the resume point: the declared {@code cursor}, else the SSE event ID. */
    String cursorPath() {
        if (delivery.getCursor() != null) {
            return delivery.getCursor().strip();
        }
        return EventDeliverySpec.SSE.equals(delivery.getProtocol()) ? "$." + EventExpressions.ID
                : null;
    }

    @Override
    void interrupt() {
        Messages messages = current.get();
        if (messages != null) {
            messages.close();
        }
    }

    @Override
    Duration read(Optional<Optional<String>> checkpoint) throws IOException {
        cursor = checkpoint.flatMap(c -> c).orElse(null);
        AtomicBoolean lost = new AtomicBoolean();
        Thread keeper = Thread.ofVirtual().name("ikanos-source-lease-" + name())
                .start(() -> keepLease(lost));
        String recorded = cursor;
        long lastWrite = System.nanoTime();
        int received = 0;
        try (Messages messages = opener.open(() -> cursor)) {
            current.set(messages);
            if (isStopping()) {
                return Duration.ZERO;
            }
            while (!isStopping() && !lost.get()) {
                ObjectNode document;
                try {
                    document = messages.next();
                } catch (IOException e) {
                    if (isStopping() || lost.get()) {
                        break;
                    }
                    throw e;
                }
                if (document == null) {
                    break;
                }
                received++;
                Map<String, Object> roots = roots(document);
                if (matches(roots)) {
                    offer(document, roots);
                }
                String next = cursorOf(document);
                if (next != null) {
                    cursor = next;
                }
                if (cursor != null && !cursor.equals(recorded) && !lost.get()
                        && System.nanoTime() - lastWrite >= CHECKPOINT_EVERY.toNanos()) {
                    checkpoints.write(name(), cursor);
                    recorded = cursor;
                    lastWrite = System.nanoTime();
                }
            }
        } finally {
            current.set(null);
            keeper.interrupt();
            // Once the lease is lost, the checkpoint is the new reader's: writing it would move
            // it back, and that reader would read again what it already delivered
            if (cursor != null && !cursor.equals(recorded) && !lost.get()) {
                // What the flows recorded so far, even when a later message failed: the cursor
                // only moves past a message once its flows are recorded
                try {
                    checkpoints.write(name(), cursor);
                } catch (RuntimeException e) {
                    LOGGER.log(Level.FINE, e, () -> "Checkpointing event source '" + name()
                            + "' failed: the next connection resumes from the one before");
                }
            }
        }
        if (lost.get()) {
            LOGGER.log(Level.INFO, () -> "Event source '" + name() + "' is read by another"
                    + " replica now");
            return Duration.ZERO;
        }
        if (received == 0 && !isStopping()) {
            throw new IllegalStateException("The upstream closed the stream of event source '"
                    + name() + "' before any message");
        }
        return STREAM_PAUSE;
    }

    /** Renews the lease while the stream is open, and closes it once another replica took it. */
    private void keepLease(AtomicBoolean lost) {
        try {
            while (!Thread.currentThread().isInterrupted()) {
                Thread.sleep(RENEW_EVERY);
                boolean held;
                try {
                    held = checkpoints.claim(name(), LEASE);
                } catch (RuntimeException e) {
                    // The store is down: the stream stays open, the lease is renewed next time
                    LOGGER.log(Level.FINE, e, () -> "Renewing the lease of event source '"
                            + name() + "' failed");
                    continue;
                }
                if (!held) {
                    lost.set(true);
                    interrupt();
                    return;
                }
            }
        } catch (InterruptedException e) {
            // The stream ended
        }
    }

    /** The names CEL reads over a message: {@code id}, {@code event} and {@code data}. */
    static Map<String, Object> roots(ObjectNode document) {
        Map<String, Object> roots = new HashMap<>();
        roots.put(EventExpressions.ID, document.path(EventExpressions.ID).asString(""));
        roots.put(EventExpressions.STREAM_EVENT,
                document.path(EventExpressions.STREAM_EVENT).asString(""));
        roots.put(EventExpressions.DATA, document.get(EventExpressions.DATA));
        return roots;
    }

    private boolean matches(Map<String, Object> roots) {
        String match = delivery.getMatch();
        if (match == null) {
            return true;
        }
        try {
            return StepGuard.holdsAs("The match of event source '" + name() + "'", match, roots,
                    evaluationLimit, TYPES);
        } catch (IllegalArgumentException e) {
            LOGGER.log(Level.FINE, () -> "A message of event source '" + name()
                    + "' is skipped: " + e.getMessage());
            return false;
        }
    }

    private String cursorOf(ObjectNode document) {
        String path = cursorPath();
        if (path == null) {
            return null;
        }
        JsonNode found = Converter.jsonPathFind(document, path);
        return found == null || !found.isValueNode() || found.isNull()
                || found.asString().isEmpty() ? null : found.asString();
    }
}
