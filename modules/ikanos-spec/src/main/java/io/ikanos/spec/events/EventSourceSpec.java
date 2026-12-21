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
package io.ikanos.spec.events;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * An event source of a consumed adapter ({@code consumes[].events.<name>}): a fact the upstream
 * reports, how its deliveries arrive, and how each one maps to the envelope
 * {@code {eventId, name, timestamp, data}}.
 *
 * <p>The engine runs the sources delivered by {@code webhook}, {@code poll}, {@code mcp} and
 * {@code stream}. A source may name each event's ordering {@code key}, on which a trigger with
 * {@code on.ordered: key} runs one execution at a time.</p>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class EventSourceSpec {

    private volatile String name;
    private volatile String description;
    private volatile EventDeliverySpec delivery;
    private volatile String eventId;
    private volatile String timestamp;
    private volatile String key;
    private volatile Map<String, EventPayloadParameterSpec> outputParameters;
    private volatile OnFailureSpec onFailure;
    private volatile String from;

    public EventSourceSpec() {}

    /** @return the source name, the key of the {@code events} map */
    @JsonIgnore
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }

    public EventDeliverySpec getDelivery() { return delivery; }
    public void setDelivery(EventDeliverySpec delivery) { this.delivery = delivery; }

    /** @return a JSONPath (starting with {@code $}) or a CEL expression, or {@code null} */
    public String getEventId() { return eventId; }
    public void setEventId(String eventId) { this.eventId = eventId; }

    /** @return the JSONPath to the time of the event, or {@code null} for the receipt time */
    public String getTimestamp() { return timestamp; }
    public void setTimestamp(String timestamp) { this.timestamp = timestamp; }

    /**
     * @return a JSONPath (starting with {@code $}) or a CEL expression over the delivery that
     *         gives the event's ordering key, or {@code null}
     */
    public String getKey() { return key; }
    public void setKey(String key) { this.key = key; }

    /** @return the typed payload fields, each with its {@code mapping}; empty when none */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public Map<String, EventPayloadParameterSpec> getOutputParameters() {
        return outputParameters != null ? outputParameters : Map.of();
    }
    public void setOutputParameters(Map<String, EventPayloadParameterSpec> outputParameters) {
        this.outputParameters = outputParameters == null ? null
                : Collections.unmodifiableMap(new LinkedHashMap<>(outputParameters));
    }

    /** @return the retry and dead-letter policy of the source's events, or {@code null} */
    public OnFailureSpec getOnFailure() { return onFailure; }
    public void setOnFailure(OnFailureSpec onFailure) { this.onFailure = onFailure; }

    /**
     * @return on a {@code type: async} adapter, the {@code operationId} of the AsyncAPI
     *         operation this entry overrides the generated source of, or {@code null}
     */
    public String getFrom() { return from; }
    public void setFrom(String from) { this.from = from; }

    /** @return whether a {@code eventId} is a JSONPath rather than a CEL expression */
    public static boolean isJsonPath(String eventId) {
        return eventId != null && eventId.strip().startsWith("$");
    }
}
