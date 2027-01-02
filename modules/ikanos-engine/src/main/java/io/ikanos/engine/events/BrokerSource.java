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
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;

import dev.cel.common.types.CelType;
import dev.cel.common.types.SimpleType;
import io.ikanos.spec.events.EventDeliverySpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.validation.EventExpressions;
import io.ikanos.validation.StepGuard;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * A source read from a message broker (plan item 34), through the {@link BrokerConsumer} its
 * adapter opens ({@link BrokerClient}): a Kafka topic, read in a consumer group.
 *
 * <p>The broker shares the partitions out among the replicas of the group and keeps the cursor,
 * the group's committed offsets, so the source takes no lease and keeps no checkpoint of its own
 * ({@link #leased}). Each record is delivered as {@code {topic, partition, offset, key, headers,
 * timestamp, data}} (and {@code deleted} for a tombstone the source emits), its value read as
 * the source's {@code valueFormat}; the records {@code match} holds for start their flows (a value that does not parse is matched as text, and goes to the dead letters, or is skipped, only when {@code match} holds), and a
 * record's offset is committed once the flows it starts are recorded, after each batch of
 * records. A failure stops the batch, commits the records before it, and closes the consumer:
 * the next read opens a new one, after the backoff, from the committed offsets, so a record is
 * delivered at least once and the flows' keys drop a repeat. A value that does not parse goes to
 * the dead letters, or is skipped. The event ID is {@code <source>:topic-partition-offset} by
 * default ({@link #defaultEventId}),
 * the ordering key the record's key, and the {@code traceparent} and {@code tracestate} headers
 * are the event's trace context.</p>
 */
final class BrokerSource extends CheckSource {

    /** The roots of a CEL {@code eventId}, {@code key} or {@code match} over a record. */
    static final Map<String, CelType> TYPES = Map.of(EventExpressions.TOPIC, SimpleType.STRING,
            EventExpressions.PARTITION, SimpleType.INT, EventExpressions.OFFSET, SimpleType.INT,
            EventExpressions.KEY, SimpleType.STRING, EventExpressions.HEADERS,
            EventExpressions.STRING_MAP, EventExpressions.TIMESTAMP, SimpleType.STRING,
            EventExpressions.DELETED, SimpleType.BOOL, EventExpressions.DATA, SimpleType.DYN);

    /**
     * The default event ID of a source: the source's name and the record's place in its topic,
     * so that the records of two sources (two clusters with a topic of the same name) that start
     * one flow never share a start key.
     *
     * @param name the source's event name, {@code namespace.source}, kebab-case and dots only
     */
    static String defaultEventId(String name) {
        return "'" + name + ":' + topic + '-' + string(partition) + '-' + string(offset)";
    }

    /** The default ordering key: the record's key. */
    static final String DEFAULT_KEY = "$." + EventExpressions.KEY;

    /** The default time: the record's. */
    static final String DEFAULT_TIMESTAMP = "$." + EventExpressions.TIMESTAMP;

    /** The longest wait for records in one poll. */
    static final Duration POLL = Duration.ofSeconds(1);

    private static final Logger LOGGER = Logger.getLogger(BrokerSource.class.getName());
    private static final ObjectMapper MAPPER = IkanosMappers.json();

    /** Opens the source's consumer. */
    interface Opener {
        BrokerConsumer open() throws Exception;
    }

    private final EventDeliverySpec delivery;
    private final Opener opener;
    private final long evaluationLimit;
    private final AtomicReference<BrokerConsumer> current = new AtomicReference<>();
    private volatile boolean polling;

    BrokerSource(SourceMapping mapping, SourceCheckpoints checkpoints, Sink sink, Opener opener,
            long evaluationLimit) {
        super(mapping, checkpoints, sink);
        this.delivery = mapping.source().getDelivery();
        this.opener = opener;
        this.evaluationLimit = evaluationLimit;
    }

    @Override
    boolean leased() {
        return false;
    }

    @Override
    void interrupt() {
        BrokerConsumer consumer = current.get();
        // Only a poll waits: a wakeup left pending would fail the batch's commit instead
        if (consumer != null && polling) {
            consumer.wakeup();
        }
    }

    /**
     * Runs {@code action} with the thread's interrupt flag cleared, then sets it again: the
     * commit of a batch and the close of the consumer, which a stop's interrupt would otherwise
     * fail, losing the commit of what the flows recorded and the group's clean leave.
     */
    private static void uninterrupted(Action action) throws Exception {
        boolean interrupted = Thread.interrupted();
        try {
            action.run();
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private interface Action {
        void run() throws Exception;
    }

    @Override
    EventEnvelope complete(EventEnvelope event, ObjectNode delivery) {
        return event.withPartition(delivery.path(EventExpressions.TOPIC).asString() + "-"
                + delivery.path(EventExpressions.PARTITION).asLong());
    }

    @Override
    Map<String, String> trace(ObjectNode delivery) {
        Map<String, String> trace = new LinkedHashMap<>();
        JsonNode headers = delivery.path(EventExpressions.HEADERS);
        for (String header : EventTrace.FIELDS) {
            if (headers.path(header).isString()) {
                trace.put(header, headers.path(header).asString());
            }
        }
        return trace;
    }

    /**
     * Polls once, starts the flows of the batch, then commits it. The consumer stays open from
     * one read to the next; a failure closes it, and the next read opens a new one.
     */
    @Override
    Duration read(Optional<Optional<String>> unused) throws Exception {
        BrokerConsumer consumer = current.get();
        if (consumer == null) {
            consumer = opener.open();
            current.set(consumer);
        }
        try {
            List<BrokerRecord> records;
            polling = true;
            try {
                if (isStopping()) {
                    return Duration.ZERO;
                }
                records = consumer.poll(POLL);
            } finally {
                polling = false;
            }
            List<BrokerRecord> processed = new ArrayList<>(records.size());
            try {
                for (BrokerRecord record : records) {
                    if (isStopping()) {
                        break;
                    }
                    handle(record);
                    processed.add(record);
                }
            } finally {
                if (!processed.isEmpty()) {
                    // What the flows recorded so far, even when a later record failed
                    BrokerConsumer committing = consumer;
                    uninterrupted(() -> committing.commit(processed));
                }
            }
        } catch (Exception e) {
            closeReader();
            if (isStopping()) {
                return Duration.ZERO;
            }
            throw e;
        }
        return Duration.ZERO;
    }

    @Override
    void closeReader() {
        BrokerConsumer consumer = current.getAndSet(null);
        if (consumer != null) {
            try {
                uninterrupted(consumer::close);
            } catch (Exception e) {
                LOGGER.log(Level.FINE, e, () -> "Closing the consumer of event source '"
                        + name() + "' failed");
            }
        }
    }

    /** Starts the flows of one record, unless it is a tombstone skipped or {@code match} fails. */
    private void handle(BrokerRecord record) {
        if (record.value() == null && !EventDeliverySpec.EMIT.equals(delivery.getTombstones())) {
            return;
        }
        ObjectNode document = document(record);
        boolean parsed = true;
        try {
            document.set(EventExpressions.DATA, value(record.value()));
        } catch (IllegalArgumentException e) {
            // Kept as text, so that match can still leave out the records of another format
            document.put(EventExpressions.DATA,
                    new String(record.value(), StandardCharsets.UTF_8));
            parsed = false;
        }
        Map<String, Object> roots = documentRoots(document);
        if (!matches(roots)) {
            return;
        }
        if (parsed) {
            offer(document, roots);
        } else {
            reject(document, "Record " + record.topic() + "-" + record.partition() + "-"
                    + record.offset() + " is not JSON");
        }
    }

    /** The delivery document of a record, without its data. */
    static ObjectNode document(BrokerRecord record) {
        ObjectNode document = JsonNodeFactory.instance.objectNode();
        document.put(EventExpressions.TOPIC, record.topic());
        document.put(EventExpressions.PARTITION, record.partition());
        document.put(EventExpressions.OFFSET, record.offset());
        if (record.key() != null) {
            document.put(EventExpressions.KEY, record.key());
        } else {
            document.putNull(EventExpressions.KEY);
        }
        ObjectNode headers = document.putObject(EventExpressions.HEADERS);
        record.headers().forEach(headers::put);
        document.put(EventExpressions.TIMESTAMP, record.timestamp().toString());
        if (record.value() == null) {
            document.put(EventExpressions.DELETED, true);
        }
        return document;
    }

    /** The value as the source reads it: JSON, or text; {@code null} for a tombstone. */
    JsonNode value(byte[] value) {
        if (value == null) {
            return JsonNodeFactory.instance.nullNode();
        }
        if (EventDeliverySpec.STRING.equals(delivery.getValueFormat())) {
            return JsonNodeFactory.instance.stringNode(new String(value, StandardCharsets.UTF_8));
        }
        try {
            return MAPPER.readTree(value);
        } catch (JacksonException e) {
            throw new IllegalArgumentException("not JSON", e);
        }
    }

    @Override
    Map<String, Object> replayRoots(ObjectNode delivery) {
        return documentRoots(delivery);
    }

    static Map<String, Object> documentRoots(ObjectNode document) {
        Map<String, Object> roots = new HashMap<>();
        roots.put(EventExpressions.TOPIC, document.path(EventExpressions.TOPIC).asString());
        roots.put(EventExpressions.PARTITION, document.path(EventExpressions.PARTITION).asLong());
        roots.put(EventExpressions.OFFSET, document.path(EventExpressions.OFFSET).asLong());
        roots.put(EventExpressions.KEY, document.path(EventExpressions.KEY).asString(""));
        Map<String, String> headers = new HashMap<>();
        document.path(EventExpressions.HEADERS).properties()
                .forEach(header -> headers.put(header.getKey(), header.getValue().asString()));
        roots.put(EventExpressions.HEADERS, headers);
        roots.put(EventExpressions.TIMESTAMP,
                document.path(EventExpressions.TIMESTAMP).asString());
        roots.put(EventExpressions.DELETED, document.path(EventExpressions.DELETED)
                .asBoolean(false));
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
            LOGGER.log(Level.FINE, () -> "A record of event source '" + name()
                    + "' is skipped: " + e.getMessage());
            return false;
        }
    }
}
