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

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Map;

import dev.cel.common.types.CelType;
import io.ikanos.durable.store.EventRecord;
import io.ikanos.engine.util.Converter;
import io.ikanos.spec.events.EventPayloadParameterSpec;
import io.ikanos.spec.events.EventSourceSpec;
import io.ikanos.validation.StepGuard;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * How one delivery of a consumed event source becomes its envelope (plan items 12, 17, 18 and
 * 28): its {@code eventId}, {@code timestamp} and {@code data}, read from the delivery document
 * by the source's JSONPaths, or for {@code eventId}, by a CEL expression over the document's
 * top-level fields.
 *
 * <p>The delivery document depends on the delivery type: {@code {"headers": ..., "body": ...}}
 * for a webhook, {@code {"item": ...}} for a polled item, and the upstream envelope
 * {@code {"eventId", "name", "timestamp", "data"}} for an upstream MCP event. Without declared
 * payload fields, the payload is the document's {@link #payloadRoot} field (the body, the item or
 * the upstream {@code data}); a field that is not an object is wrapped as {@code value}.</p>
 */
final class SourceMapping {

    /** Why a delivery has no valid envelope, with the status a webhook answers it with. */
    static final class Invalid extends Exception {
        private static final long serialVersionUID = 1L;
        private final int status;

        Invalid(int status, String message) {
            super(message, null, false, false);
            this.status = status;
        }

        /** 400 for a missing or unreadable ID or time, 422 for a payload that does not fit. */
        int status() {
            return status;
        }
    }

    private final String name;
    private final EventSourceSpec source;
    private final Clock clock;
    private final long evaluationLimit;
    private final Map<String, CelType> types;
    private final String payloadRoot;
    private final String defaultEventId;
    private final String defaultTimestamp;
    private final String defaultKey;

    /**
     * @param name the source's event name, {@code namespace.source}
     * @param types the CEL types of the document's top-level fields, as the load checks them
     * @param payloadRoot the document field that is the payload when no field is declared
     * @param defaultEventId the JSONPath of the event ID when none is declared, or {@code null}
     * @param defaultTimestamp the JSONPath of the time when none is declared, or {@code null}
     *        for the receipt time
     */
    SourceMapping(String name, EventSourceSpec source, Clock clock, long evaluationLimit,
            Map<String, CelType> types, String payloadRoot, String defaultEventId,
            String defaultTimestamp) {
        this(name, source, clock, evaluationLimit, types, payloadRoot, defaultEventId,
                defaultTimestamp, null);
    }

    /**
     * @param defaultKey the JSONPath of the ordering key when none is declared, or {@code null}
     *        for none
     */
    SourceMapping(String name, EventSourceSpec source, Clock clock, long evaluationLimit,
            Map<String, CelType> types, String payloadRoot, String defaultEventId,
            String defaultTimestamp, String defaultKey) {
        this.defaultKey = defaultKey;
        this.name = name;
        this.source = source;
        this.clock = clock;
        this.evaluationLimit = evaluationLimit;
        this.types = Map.copyOf(types);
        this.payloadRoot = payloadRoot;
        this.defaultEventId = defaultEventId;
        this.defaultTimestamp = defaultTimestamp;
    }

    /** The source's event name, {@code namespace.source}. */
    String name() {
        return name;
    }

    EventSourceSpec source() {
        return source;
    }

    /**
     * The envelope of a delivery.
     *
     * @param delivery the delivery document the JSONPaths read
     * @param roots its top-level fields, as CEL reads them
     * @param trace the W3C trace context it carried
     * @throws Invalid when it has no event ID or an unreadable time (400), or a payload that
     *         does not match the source's declared fields (422)
     */
    EventEnvelope envelope(ObjectNode delivery, Map<String, Object> roots,
            Map<String, String> trace) throws Invalid {
        String eventId = eventId(delivery, roots);
        if (eventId == null || eventId.isBlank()) {
            throw new Invalid(400, "The delivery has no event ID for event source '" + name
                    + "'");
        }
        if (eventId.length() > EventRecord.MAX_KEY_LENGTH) {
            throw new Invalid(400, "The event ID of the delivery for event source '" + name
                    + "' is longer than " + EventRecord.MAX_KEY_LENGTH + " characters");
        }
        Instant timestamp = timestamp(delivery);
        JsonNode data;
        try {
            data = data(delivery);
        } catch (IllegalArgumentException e) {
            throw new Invalid(422, e.getMessage());
        }
        return new EventEnvelope(eventId, name, timestamp, data, trace, null,
                key(delivery, roots));
    }

    private String eventId(ObjectNode delivery, Map<String, Object> roots) {
        String expression = source.getEventId() != null ? source.getEventId() : defaultEventId;
        return expression == null ? null : read("eventId", expression, delivery, roots);
    }

    /**
     * The ordering key of the delivery ({@code key}, else the delivery type's own, such as a
     * Kafka record's key), or {@code null} when there is none. When it gives no value here, the
     * key is empty: the event then shares the empty key with the other events that have none,
     * so an ordered trigger still runs them one at a time.
     */
    private String key(ObjectNode delivery, Map<String, Object> roots) {
        String expression = source.getKey() != null ? source.getKey() : defaultKey;
        if (expression == null) {
            return null;
        }
        try {
            String key = read("key", expression, delivery, roots);
            return key == null ? "" : key;
        } catch (RuntimeException e) {
            // A CEL key that fails on this delivery orders the event with the others that have
            // no key, rather than refusing it
            return "";
        }
    }

    /** The value of a JSONPath or CEL field over the delivery, as text, or {@code null}. */
    private String read(String field, String expression, ObjectNode delivery,
            Map<String, Object> roots) {
        if (EventSourceSpec.isJsonPath(expression)) {
            JsonNode found = Converter.jsonPathFind(delivery, expression.strip());
            return found == null || !found.isValueNode() || found.isNull() ? null
                    : found.asString();
        }
        Object value = StepGuard.value("The " + field + " of event source '" + name + "'",
                expression, roots, evaluationLimit, types);
        return text(value);
    }

    /**
     * A value CEL gave, as text: a whole number gives its digits, not {@code 42.0}, and a JSON
     * value read whole from the delivery ({@code data.imo}) its text, without quotes; {@code null}
     * for none.
     */
    static String text(Object value) {
        if (value instanceof JsonNode node) {
            if (node.isNull() || node.isMissingNode()) {
                return null;
            }
            if (node.isString()) {
                return node.asString();
            }
            if (node.isIntegralNumber()) {
                return node.bigIntegerValue().toString();
            }
            return node.toString();
        }
        if (value == null) {
            return null;
        }
        return value instanceof Double number && number == Math.rint(number)
                ? BigDecimal.valueOf(number).toBigInteger().toString() : String.valueOf(value);
    }

    private Instant timestamp(ObjectNode delivery) throws Invalid {
        String path = source.getTimestamp() != null ? source.getTimestamp() : defaultTimestamp;
        if (path == null) {
            return clock.instant();
        }
        JsonNode found = Converter.jsonPathFind(delivery, path.strip());
        if (found == null || found.isMissingNode() || found.isNull()) {
            return clock.instant();
        }
        Instant parsed = parseTime(found);
        if (parsed == null) {
            throw new Invalid(400, "The time of the delivery for event source '" + name
                    + "' is neither ISO 8601 nor epoch seconds or milliseconds");
        }
        return parsed;
    }

    /**
     * An event time: ISO 8601 text, with an offset or in UTC, or a number of epoch seconds, or
     * milliseconds when it is past the year 33658 in seconds.
     */
    static Instant parseTime(JsonNode value) {
        if (value.isNumber() || (value.isString() && value.asString().strip().matches("\\d+"))) {
            long number = value.isNumber() ? value.asLong()
                    : Long.parseLong(value.asString().strip());
            return number >= 1_000_000_000_000L ? Instant.ofEpochMilli(number)
                    : Instant.ofEpochSecond(number);
        }
        if (!value.isString()) {
            return null;
        }
        String text = value.asString().strip();
        try {
            return Instant.parse(text);
        } catch (DateTimeParseException e) {
            try {
                return OffsetDateTime.parse(text).toInstant();
            } catch (DateTimeParseException again) {
                return null;
            }
        }
    }

    private JsonNode data(ObjectNode delivery) {
        Map<String, EventPayloadParameterSpec> fields = source.getOutputParameters();
        String what = "event source '" + name + "'";
        if (fields.isEmpty()) {
            JsonNode payload = delivery.get(payloadRoot);
            if (payload == null || payload.isNull() || payload.isMissingNode()) {
                return EventPayloads.check(what, fields, JsonNodeFactory.instance.objectNode());
            }
            return EventPayloads.check(what, fields, payload.isObject() ? payload
                    : JsonNodeFactory.instance.objectNode().set("value", payload));
        }
        ObjectNode values = JsonNodeFactory.instance.objectNode();
        for (Map.Entry<String, EventPayloadParameterSpec> field : fields.entrySet()) {
            String mapping = field.getValue().getMapping();
            if (mapping == null) {
                continue;
            }
            JsonNode found = Converter.jsonPathFind(delivery, mapping.strip());
            if (found != null && !found.isMissingNode()) {
                values.set(field.getKey(), found);
            }
        }
        return EventPayloads.check(what, fields, values);
    }
}
