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

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * The trigger of a flow ({@code on:}): the events that start one execution each, the guard
 * evaluated before an execution exists ({@code when}), how the envelope binds to the flow's
 * inputs ({@code with}) and how duplicates are dropped ({@code key}, {@code keyTtlMs}).
 *
 * <p>With {@code ordered}, the executions of one key ({@code key}: the source's ordering key) or
 * of one Kafka partition ({@code partition}) run one at a time, in the order their events
 * arrived.</p>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class FlowTriggerSpec {

    private volatile String event;
    private volatile List<String> events;
    private volatile String when;
    private volatile Map<String, String> with;
    private volatile String key;
    private volatile Long keyTtlMs;
    private volatile String ordered;

    /** {@code ordered}: one execution at a time per ordering key of the source. */
    public static final String ORDERED_KEY = "key";

    /** {@code ordered}: one execution at a time per Kafka partition. */
    public static final String ORDERED_PARTITION = "partition";

    public String getEvent() { return event; }
    public void setEvent(String event) { this.event = event; }

    public List<String> getEvents() { return events; }
    public void setEvents(List<String> events) {
        this.events = events != null ? List.copyOf(events) : null;
    }

    /** @return the triggering events, from {@code event} or {@code events}, in order */
    @JsonIgnore
    public List<String> getEventNames() {
        List<String> names = new ArrayList<>();
        if (event != null) {
            names.add(event);
        }
        if (events != null) {
            names.addAll(events);
        }
        return names;
    }

    /** @return the guard over the envelope, or {@code null} */
    public String getWhen() { return when; }
    public void setWhen(String when) { this.when = when; }

    /** @return the JSONPath over the envelope of each input, or {@code null} */
    public Map<String, String> getWith() { return with; }
    public void setWith(Map<String, String> with) {
        this.with = with == null ? null : Collections.unmodifiableMap(new LinkedHashMap<>(with));
    }

    /** @return the CEL expression that gives the idempotency key, or {@code null} */
    public String getKey() { return key; }
    public void setKey(String key) { this.key = key; }

    public Long getKeyTtlMs() { return keyTtlMs; }
    public void setKeyTtlMs(Long keyTtlMs) { this.keyTtlMs = keyTtlMs; }

    /** @return {@code key} or {@code partition}, or {@code null} when unordered */
    public String getOrdered() { return ordered; }
    public void setOrdered(String ordered) { this.ordered = ordered; }
}
