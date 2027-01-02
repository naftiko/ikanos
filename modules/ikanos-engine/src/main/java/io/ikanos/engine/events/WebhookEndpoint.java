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
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import io.ikanos.durable.store.EventRecord;
import io.ikanos.engine.util.Converter;
import io.ikanos.spec.events.EventPayloadParameterSpec;
import io.ikanos.spec.events.EventSourceSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.validation.EventExpressions;
import dev.cel.common.types.CelType;
import dev.cel.common.types.SimpleType;
import io.ikanos.validation.StepGuard;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * The inbound webhook endpoint of one consumed adapter, without its transport: verifies a
 * delivery, checks it, and turns it into the envelope of each event source it matches (plan
 * items 12 and 28). {@link WebhookServerAdapter} serves it over HTTP.
 *
 * <p>A delivery's body must be JSON. A source's {@code match}, and an {@code eventId} written in
 * CEL, read {@code headers} (names lower-cased) and {@code body} (the parsed JSON); its
 * {@code eventId}, {@code timestamp} and payload mappings written as JSONPath read the delivery
 * as {@code {"headers": ..., "body": ...}}, so {@code $.body.delivery_id}. With no declared
 * payload fields, the payload is the body.</p>
 */
final class WebhookEndpoint {

    /** Why a delivery was not accepted, with the status it is answered with. */
    static final class Rejected extends Exception {
        private static final long serialVersionUID = 1L;
        private final int status;

        Rejected(int status, String message) {
            super(message, null, false, false);
            this.status = status;
        }

        int status() {
            return status;
        }
    }

    static final String HEADERS = EventExpressions.HEADERS;
    static final String BODY = EventExpressions.BODY;

    private static final ObjectMapper MAPPER = IkanosMappers.json();

    /** The roots of {@code match} and a CEL {@code eventId}, typed as the load checks them. */
    static final Map<String, CelType> DELIVERY_TYPES = Map.of(HEADERS,
            EventExpressions.STRING_MAP, BODY, SimpleType.DYN);

    private final String namespace;
    private final WebhookVerifier verifier;
    private final List<EventSourceSpec> sources;
    private final Clock clock;
    private final long evaluationLimit;

    WebhookEndpoint(String namespace, WebhookVerifier verifier, List<EventSourceSpec> sources,
            Clock clock, long evaluationLimit) {
        this.namespace = namespace;
        this.verifier = verifier;
        this.sources = List.copyOf(sources);
        this.clock = clock;
        this.evaluationLimit = evaluationLimit;
    }

    String namespace() {
        return namespace;
    }

    /**
     * The envelopes of a delivery, one per source it matches; empty when it matches none.
     *
     * @param headers its headers, names lower-cased
     * @param body its raw body, already bounded by the transport
     * @param trace the W3C trace context it carried, given to each envelope
     * @throws Rejected 401 when it is not authentic, 400 when its body is not JSON or it lacks
     *         its event ID, 422 when its payload does not match a source's declared fields
     */
    List<EventEnvelope> receive(Map<String, String> headers, byte[] body,
            Map<String, String> trace) throws Rejected {
        if (!verifier.verify(headers, body)) {
            throw new Rejected(401, "The delivery's signature does not verify");
        }
        JsonNode parsed;
        try {
            parsed = MAPPER.readTree(new String(body, StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            parsed = null;
        }
        if (parsed == null || parsed.isMissingNode()) {
            throw new Rejected(400, "The delivery's body is not JSON");
        }
        ObjectNode delivery = JsonNodeFactory.instance.objectNode();
        ObjectNode headerNode = delivery.putObject(HEADERS);
        headers.forEach(headerNode::put);
        delivery.set(BODY, parsed);
        Map<String, Object> roots = new HashMap<>();
        roots.put(HEADERS, headers);
        roots.put(BODY, parsed);

        List<EventEnvelope> envelopes = new ArrayList<>();
        for (EventSourceSpec source : sources) {
            String match = source.getDelivery() == null ? null : source.getDelivery().getMatch();
            if (match != null && !StepGuard.holdsAs("The match of event source '"
                    + name(source) + "'", match, roots, evaluationLimit, DELIVERY_TYPES)) {
                continue;
            }
            envelopes.add(envelope(source, delivery, roots, trace));
        }
        return envelopes;
    }

    private EventEnvelope envelope(EventSourceSpec source, ObjectNode delivery,
            Map<String, Object> roots, Map<String, String> trace) throws Rejected {
        String name = name(source);
        String eventId = eventId(source, delivery, roots);
        if (eventId == null || eventId.isBlank()) {
            throw new Rejected(400, "The delivery has no event ID for event source '" + name
                    + "'");
        }
        if (eventId.length() > EventRecord.MAX_KEY_LENGTH) {
            throw new Rejected(400, "The event ID of the delivery for event source '" + name
                    + "' is longer than " + EventRecord.MAX_KEY_LENGTH + " characters");
        }
        Instant timestamp = timestamp(source, delivery, name);
        JsonNode data;
        try {
            data = data(source, delivery);
        } catch (IllegalArgumentException e) {
            throw new Rejected(422, e.getMessage());
        }
        return new EventEnvelope(eventId, name, timestamp, data, trace);
    }

    private String name(EventSourceSpec source) {
        return namespace + "." + source.getName();
    }

    private String eventId(EventSourceSpec source, ObjectNode delivery,
            Map<String, Object> roots) {
        String expression = source.getEventId();
        if (expression == null) {
            return null;
        }
        if (EventSourceSpec.isJsonPath(expression)) {
            JsonNode found = Converter.jsonPathFind(delivery, expression.strip());
            return found == null || !found.isValueNode() || found.isNull() ? null
                    : found.asString();
        }
        Object value = StepGuard.value("The eventId of event source '" + name(source) + "'",
                expression, roots, evaluationLimit, DELIVERY_TYPES);
        if (value == null) {
            return null;
        }
        // A whole number gives its digits, not 42.0
        return value instanceof Double number && number == Math.rint(number)
                ? BigDecimal.valueOf(number).toBigInteger().toString() : String.valueOf(value);
    }

    private Instant timestamp(EventSourceSpec source, ObjectNode delivery, String name)
            throws Rejected {
        if (source.getTimestamp() == null) {
            return clock.instant();
        }
        JsonNode found = Converter.jsonPathFind(delivery, source.getTimestamp().strip());
        if (found == null || found.isMissingNode() || found.isNull()) {
            return clock.instant();
        }
        Instant parsed = parseTime(found);
        if (parsed == null) {
            throw new Rejected(400, "The time of the delivery for event source '" + name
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

    private JsonNode data(EventSourceSpec source, ObjectNode delivery) {
        Map<String, EventPayloadParameterSpec> fields = source.getOutputParameters();
        String what = "event source '" + name(source) + "'";
        if (fields.isEmpty()) {
            JsonNode body = delivery.get(BODY);
            return EventPayloads.check(what, fields, body.isObject() ? body
                    : JsonNodeFactory.instance.objectNode().set("value", body));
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
