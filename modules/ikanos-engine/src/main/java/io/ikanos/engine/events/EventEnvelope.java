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

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import io.ikanos.durable.store.EventRecord;
import io.ikanos.durable.store.LoggedEvent;
import io.ikanos.validation.EventExpressions;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * One event as flows see it: the SEP-3415 envelope {@code {eventId, name, timestamp, data}},
 * without the cursor, and the W3C trace context of the work that produced it.
 *
 * @param eventId the event's identity, the default idempotency key of the flows it starts
 * @param name the event's name: a consumed source ({@code namespace.source}) or an aggregate
 *        contract ({@code namespace.contract})
 * @param timestamp when the event happened, as its producer reports it
 * @param data the typed payload
 * @param trace the trace context ({@code traceparent}, {@code tracestate}), empty when none
 * @param enrichment the outputs of the enrichment steps of a direct route, by step name, which
 *        the {@code mappings} of its subscribers read beside the envelope ({@code $.get-ship});
 *        empty for any other event
 * @param key the ordering key of an event of a consumed source that declares one ({@code key}),
 *        on which a trigger with {@code on.ordered: key} runs one execution at a time, or
 *        {@code null}
 * @param partition the partition of an event of a Kafka source ({@code topic-partition}), on
 *        which a trigger with {@code on.ordered: partition} runs one execution at a time, or
 *        {@code null}
 */
public record EventEnvelope(String eventId, String name, Instant timestamp, JsonNode data,
        Map<String, String> trace, ObjectNode enrichment, String key, String partition) {

    static final String TRACE = "trace";

    /** The field of {@link #toJson} that holds the ordering key, when there is one. */
    public static final String KEY = "key";

    /** The field of {@link #toJson} that holds the partition, when there is one. */
    public static final String PARTITION = "partition";

    public EventEnvelope {
        Objects.requireNonNull(eventId, "eventId");
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(timestamp, "timestamp");
        data = data == null ? JsonNodeFactory.instance.objectNode() : data;
        trace = trace == null ? Map.of() : Map.copyOf(trace);
        enrichment = enrichment == null ? JsonNodeFactory.instance.objectNode() : enrichment;
    }

    /** An event without partition. */
    public EventEnvelope(String eventId, String name, Instant timestamp, JsonNode data,
            Map<String, String> trace, ObjectNode enrichment, String key) {
        this(eventId, name, timestamp, data, trace, enrichment, key, null);
    }

    /** This event, of the partition {@code partition}. */
    public EventEnvelope withPartition(String partition) {
        return new EventEnvelope(eventId, name, timestamp, data, trace, enrichment, key,
                partition);
    }

    /** An event without ordering key. */
    public EventEnvelope(String eventId, String name, Instant timestamp, JsonNode data,
            Map<String, String> trace, ObjectNode enrichment) {
        this(eventId, name, timestamp, data, trace, enrichment, null, null);
    }

    /** An event without enrichment or ordering key. */
    public EventEnvelope(String eventId, String name, Instant timestamp, JsonNode data,
            Map<String, String> trace) {
        this(eventId, name, timestamp, data, trace, null, null, null);
    }

    /** The envelope of an event read from the log. */
    public static EventEnvelope of(LoggedEvent logged) {
        EventRecord event = logged.event();
        EventPayloads.Stored stored = EventPayloads.decode(event.data());
        return new EventEnvelope(event.eventId(), event.name(), event.timestamp(), stored.data(),
                stored.trace(), stored.enrichment());
    }

    /** This event as the log records it. */
    public EventRecord toRecord() {
        return new EventRecord(eventId, name, timestamp,
                EventPayloads.encode(data, trace, enrichment));
    }

    /**
     * The roots a guard over the envelope reads ({@code on.when}, a direct route's {@code when},
     * an exposed {@code filter}): {@code data}, {@code eventId}, {@code name} and
     * {@code timestamp}, the time as ISO 8601 text, as the load typed it.
     */
    public Map<String, Object> guardParameters() {
        Map<String, Object> roots = new HashMap<>();
        roots.put(EventExpressions.DATA, data);
        roots.put(EventExpressions.EVENT_ID, eventId);
        roots.put(EventExpressions.NAME, name);
        roots.put(EventExpressions.TIMESTAMP, timestamp.toString());
        return roots;
    }

    /**
     * The envelope as JSON, which a trigger's {@code with} reads as {@code $}, with the ordering
     * key as {@value #KEY} and the partition as {@value #PARTITION} when there are.
     */
    public ObjectNode toJson() {
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        node.put(EventExpressions.EVENT_ID, eventId);
        node.put(EventExpressions.NAME, name);
        node.put(EventExpressions.TIMESTAMP, timestamp.toString());
        node.set(EventExpressions.DATA, data);
        if (key != null) {
            node.put(KEY, key);
        }
        if (partition != null) {
            node.put(PARTITION, partition);
        }
        if (!trace.isEmpty()) {
            ObjectNode context = node.putObject(TRACE);
            trace.forEach(context::put);
        }
        return node;
    }

    /**
     * What the {@code mappings} of a subscriber read as {@code $}: the envelope, and beside it
     * the output of each enrichment step under the step's name, unless the name is one of the
     * envelope's.
     */
    public ObjectNode mappingRoot() {
        ObjectNode node = toJson();
        enrichment.properties().forEach(step -> {
            if (!node.has(step.getKey())) {
                node.set(step.getKey(), step.getValue());
            }
        });
        return node;
    }

    /**
     * Reads what {@link #toJson} wrote, as a triggered execution's journal keeps it.
     *
     * @throws IllegalArgumentException when a field is missing or the time does not parse
     */
    public static EventEnvelope fromJson(JsonNode node) {
        if (node == null || !node.isObject() || !node.path(EventExpressions.EVENT_ID).isString()
                || !node.path(EventExpressions.NAME).isString()) {
            throw new IllegalArgumentException("Not an event envelope");
        }
        Instant timestamp;
        try {
            timestamp = Instant.parse(node.path(EventExpressions.TIMESTAMP).asString());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("The time of an event envelope does not parse", e);
        }
        Map<String, String> trace = new LinkedHashMap<>();
        node.path(TRACE).properties().forEach(entry -> trace.put(entry.getKey(),
                entry.getValue().asString()));
        JsonNode key = node.get(KEY);
        JsonNode partition = node.get(PARTITION);
        return new EventEnvelope(node.get(EventExpressions.EVENT_ID).asString(),
                node.get(EventExpressions.NAME).asString(), timestamp,
                node.get(EventExpressions.DATA), trace, null,
                key != null && key.isString() ? key.asString() : null,
                partition != null && partition.isString() ? partition.asString() : null);
    }
}
