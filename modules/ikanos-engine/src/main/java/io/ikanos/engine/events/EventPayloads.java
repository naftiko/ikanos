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
import java.util.LinkedHashMap;
import java.util.Map;

import io.ikanos.spec.events.EventPayloadParameterSpec;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * The payload of an event: checked against the typed fields its contract or source declares,
 * and encoded for the {@link io.ikanos.durable.store.EventLog}, whose data is opaque bytes.
 *
 * <p>A stored event is the UTF-8 JSON object {@code {"data": ..., "trace": {...}}}: the payload,
 * and the W3C trace context of the work that published it, so a reader can continue the trace.
 * An event a direct route published after enrichment also holds {@code "enrichment"}, the
 * outputs of its steps by step name. {@link #decode} reads it back.</p>
 */
public final class EventPayloads {

    static final String DATA = "data";
    static final String TRACE = "trace";
    static final String ENRICHMENT = "enrichment";

    private static final ObjectMapper MAPPER = IkanosMappers.json();
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    /** The most digits, and the most decimal places, an integer given as text may have. */
    static final int MAX_INTEGER_DIGITS = 1000;

    private EventPayloads() {
    }

    /**
     * An event's payload as the log keeps it.
     *
     * @param data the payload
     * @param trace the W3C trace context ({@code traceparent}, {@code tracestate}), empty when
     *        none was recorded
     * @param enrichment the outputs of a direct route's enrichment steps, by step name; empty
     *        for any other event
     */
    public record Stored(JsonNode data, Map<String, String> trace, ObjectNode enrichment) {

        public Stored {
            data = data == null ? NODES.objectNode() : data;
            trace = trace == null ? Map.of() : Map.copyOf(trace);
            enrichment = enrichment == null ? NODES.objectNode() : enrichment;
        }
    }

    /** Encodes a payload and its trace context for the log. */
    public static byte[] encode(JsonNode data, Map<String, String> trace) {
        return encode(data, trace, null);
    }

    /** Encodes a payload, its trace context and its enrichment outputs for the log. */
    public static byte[] encode(JsonNode data, Map<String, String> trace,
            ObjectNode enrichment) {
        ObjectNode stored = NODES.objectNode();
        stored.set(DATA, data == null ? NODES.objectNode() : data);
        if (trace != null && !trace.isEmpty()) {
            ObjectNode context = stored.putObject(TRACE);
            trace.forEach(context::put);
        }
        if (enrichment != null && !enrichment.isEmpty()) {
            stored.set(ENRICHMENT, enrichment);
        }
        return MAPPER.writeValueAsBytes(stored);
    }

    /**
     * Decodes what {@link #encode} wrote.
     *
     * @throws IllegalArgumentException when the bytes are not such an object
     */
    public static Stored decode(byte[] bytes) {
        JsonNode stored;
        try {
            stored = MAPPER.readTree(new String(bytes, StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("A stored event is not JSON", e);
        }
        if (stored == null || !stored.isObject()) {
            throw new IllegalArgumentException("A stored event is not a JSON object");
        }
        Map<String, String> trace = new LinkedHashMap<>();
        stored.path(TRACE).properties().forEach(entry -> {
            if (entry.getValue().isString()) {
                trace.put(entry.getKey(), entry.getValue().asString());
            }
        });
        JsonNode enrichment = stored.get(ENRICHMENT);
        return new Stored(stored.get(DATA), trace,
                enrichment instanceof ObjectNode steps ? steps : null);
    }

    /**
     * Checks {@code values} against the declared {@code fields} and returns the payload: each
     * declared field present, read as its type, with the values that only differ in form
     * converted (a number or a boolean given as text, a scalar given for a string); undeclared
     * values are left out. Without declared fields, {@code values} is the payload as is.
     *
     * @param what what the payload is, for the error message, such as
     *        {@code "event 'voyages.ship-departed'"}
     * @param values the values, an object
     * @throws IllegalArgumentException when a required field is missing or a value does not
     *         have its field's type; the message names the field, never the value
     */
    public static ObjectNode check(String what, Map<String, EventPayloadParameterSpec> fields,
            JsonNode values) {
        if (values != null && !values.isNull() && !values.isMissingNode() && !values.isObject()) {
            throw new IllegalArgumentException("The payload of " + what + " is not an object");
        }
        ObjectNode given = values != null && values.isObject() ? (ObjectNode) values
                : NODES.objectNode();
        if (fields == null || fields.isEmpty()) {
            return given.deepCopy();
        }
        return checkObject(what, "", fields, given);
    }

    private static ObjectNode checkObject(String what, String prefix,
            Map<String, EventPayloadParameterSpec> fields, JsonNode values) {
        ObjectNode result = NODES.objectNode();
        for (Map.Entry<String, EventPayloadParameterSpec> field : fields.entrySet()) {
            String path = prefix + field.getKey();
            JsonNode value = values.get(field.getKey());
            if (value == null || value.isNull() || value.isMissingNode()) {
                if (Boolean.TRUE.equals(field.getValue().getRequired())) {
                    throw new IllegalArgumentException("Field '" + path + "' of " + what
                            + " is required");
                }
                continue;
            }
            result.set(field.getKey(), checkValue(what, path, field.getValue(), value));
        }
        return result;
    }

    static JsonNode checkValue(String what, String path, EventPayloadParameterSpec field,
            JsonNode value) {
        String type = field.getType() == null ? "" : field.getType();
        switch (type) {
            case "string":
                if (value.isValueNode()) {
                    return value.isString() ? value : NODES.stringNode(value.asString());
                }
                throw mismatch(what, path, type);
            case "boolean":
                if (value.isBoolean()) {
                    return value;
                }
                if (value.isString() && ("true".equals(value.asString())
                        || "false".equals(value.asString()))) {
                    return NODES.booleanNode(Boolean.parseBoolean(value.asString()));
                }
                throw mismatch(what, path, type);
            case "integer":
                if (value.isIntegralNumber()) {
                    return value;
                }
                if (value.isNumber() || value.isString()) {
                    try {
                        BigDecimal number = new BigDecimal(value.asString().strip());
                        // A short exponent such as 1e10000000 would expand to millions of digits
                        if (number.scale() > MAX_INTEGER_DIGITS
                                || number.precision() - number.scale() > MAX_INTEGER_DIGITS) {
                            throw mismatch(what, path, type);
                        }
                        return NODES.numberNode(number.toBigIntegerExact());
                    } catch (ArithmeticException | NumberFormatException e) {
                        throw mismatch(what, path, type);
                    }
                }
                throw mismatch(what, path, type);
            case "number":
                if (value.isNumber()) {
                    return value;
                }
                if (value.isString()) {
                    try {
                        return NODES.numberNode(new BigDecimal(value.asString().strip()));
                    } catch (NumberFormatException e) {
                        throw mismatch(what, path, type);
                    }
                }
                throw mismatch(what, path, type);
            case "object":
                if (!value.isObject()) {
                    throw mismatch(what, path, type);
                }
                return field.getProperties() == null || field.getProperties().isEmpty()
                        ? value : checkObject(what, path + ".", field.getProperties(), value);
            case "array":
                if (!value.isArray()) {
                    throw mismatch(what, path, type);
                }
                if (field.getItems() == null) {
                    return value;
                }
                ArrayNode items = NODES.arrayNode();
                int index = 0;
                for (JsonNode item : value) {
                    if (item == null || item.isNull()) {
                        items.addNull();
                    } else {
                        items.add(checkValue(what, path + "[" + index + "]", field.getItems(),
                                item));
                    }
                    index++;
                }
                return items;
            default:
                return value;
        }
    }

    private static IllegalArgumentException mismatch(String what, String path, String type) {
        return new IllegalArgumentException("Field '" + path + "' of " + what + " is not "
                + ("integer".equals(type) || "array".equals(type) || "object".equals(type)
                        ? "an " : "a ")
                + type);
    }
}
