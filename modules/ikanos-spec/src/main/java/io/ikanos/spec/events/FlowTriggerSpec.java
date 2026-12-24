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
 *
 * <p>A stateful trigger keeps events across one execution (phase 3 of MCP Events): a
 * correlation ({@code correlate}, {@code complete}, {@code withinMs}, {@code onTimeout}), a
 * window ({@code window}, {@code groupBy}), {@code debounce} or {@code throttle}, at most one of
 * them. A correlation and a window are bounded by {@code maxEvents} ({@code onOverflow}).</p>
 *
 * <p>With {@code schedule} instead of events, the flow starts on a clock ({@link ScheduleSpec}):
 * each scheduled time is an event named {@code <namespace>.<flow>.schedule}, which {@code when},
 * {@code with} and {@code key} read as any other.</p>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class FlowTriggerSpec {

    private volatile String event;
    private volatile List<String> events;
    private volatile ScheduleSpec schedule;
    private volatile String when;
    private volatile Map<String, String> with;
    private volatile String key;
    private volatile Long keyTtlMs;
    private volatile String ordered;
    private volatile String correlate;
    private volatile Object complete;
    private volatile Long withinMs;
    private volatile String onTimeout;
    private volatile EventWindowSpec window;
    private volatile String groupBy;
    private volatile Long debounce;
    private volatile Long throttle;
    private volatile Integer maxEvents;
    private volatile String onOverflow;

    /** {@code ordered}: one execution at a time per ordering key of the source. */
    public static final String ORDERED_KEY = "key";

    /** {@code ordered}: one execution at a time per Kafka partition. */
    public static final String ORDERED_PARTITION = "partition";

    /** {@code complete}: once every event the trigger names has arrived. */
    public static final String COMPLETE_ALL = "all";

    /** {@code onTimeout}: a correlation still incomplete at its deadline starts nothing. */
    public static final String TIMEOUT_DISCARD = "discard";

    /** {@code onTimeout}: a correlation still incomplete at its deadline starts the flow. */
    public static final String TIMEOUT_START = "start";

    /** {@code onOverflow}: an event past {@code maxEvents} is dropped. */
    public static final String OVERFLOW_DROP_NEWEST = "drop-newest";

    /** {@code onOverflow}: the oldest event is dropped to keep one past {@code maxEvents}. */
    public static final String OVERFLOW_DROP_OLDEST = "drop-oldest";

    /** The most events {@code maxEvents} may keep in one correlation or window. */
    public static final int MAX_EVENTS_LIMIT = 10_000;

    public String getEvent() { return event; }
    public void setEvent(String event) { this.event = event; }

    public List<String> getEvents() { return events; }
    public void setEvents(List<String> events) {
        this.events = events != null ? List.copyOf(events) : null;
    }

    /** @return the schedule that starts the flow, or {@code null} when events do */
    public ScheduleSpec getSchedule() { return schedule; }
    public void setSchedule(ScheduleSpec schedule) { this.schedule = schedule; }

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

    /** @return the JSONPath over the envelope that gives the correlation key, or {@code null} */
    public String getCorrelate() { return correlate; }
    public void setCorrelate(String correlate) { this.correlate = correlate; }

    /**
     * @return when a correlation is complete: {@value #COMPLETE_ALL}, a CEL predicate over
     *         {@code correlation} (both strings), or {@code {count: n}} (a map); {@code null}
     */
    public Object getComplete() { return complete; }
    public void setComplete(Object complete) { this.complete = complete; }

    /** @return whether {@code complete} is {@value #COMPLETE_ALL} */
    @JsonIgnore
    public boolean isCompleteAll() {
        return COMPLETE_ALL.equals(complete);
    }

    /** @return the {@code count} of {@code complete: {count: n}}, or {@code null} */
    @JsonIgnore
    public Integer getCompleteCount() {
        if (complete instanceof Map<?, ?> map && map.get("count") instanceof Number count) {
            return count.intValue();
        }
        return null;
    }

    /** @return the CEL predicate of {@code complete}, or {@code null} */
    @JsonIgnore
    public String getCompletePredicate() {
        return complete instanceof String text && !COMPLETE_ALL.equals(text) ? text : null;
    }

    /** @return how long a correlation waits from its first event, in milliseconds, or null */
    public Long getWithinMs() { return withinMs; }
    public void setWithinMs(Long withinMs) { this.withinMs = withinMs; }

    /** @return {@value #TIMEOUT_DISCARD} or {@value #TIMEOUT_START}, or {@code null} */
    public String getOnTimeout() { return onTimeout; }
    public void setOnTimeout(String onTimeout) { this.onTimeout = onTimeout; }

    /** @return whether an incomplete correlation starts the flow at its deadline */
    @JsonIgnore
    public boolean startsOnTimeout() {
        return TIMEOUT_START.equals(onTimeout);
    }

    public EventWindowSpec getWindow() { return window; }
    public void setWindow(EventWindowSpec window) { this.window = window; }

    /** @return the JSONPath over the envelope that keys windows, debounce and throttle, or null */
    public String getGroupBy() { return groupBy; }
    public void setGroupBy(String groupBy) { this.groupBy = groupBy; }

    /** @return the quiet period, in milliseconds, after which the last event starts the flow */
    public Long getDebounce() { return debounce; }
    public void setDebounce(Long debounce) { this.debounce = debounce; }

    /** @return the period, in milliseconds, whose first event alone starts the flow */
    public Long getThrottle() { return throttle; }
    public void setThrottle(Long throttle) { this.throttle = throttle; }

    /** @return the most events one correlation or window keeps, or {@code null} */
    public Integer getMaxEvents() { return maxEvents; }
    public void setMaxEvents(Integer maxEvents) { this.maxEvents = maxEvents; }

    /** @return {@value #OVERFLOW_DROP_NEWEST} or {@value #OVERFLOW_DROP_OLDEST}, or null */
    public String getOnOverflow() { return onOverflow; }
    public void setOnOverflow(String onOverflow) { this.onOverflow = onOverflow; }

    /** @return whether an event past {@code maxEvents} replaces the oldest one kept */
    @JsonIgnore
    public boolean dropsOldest() {
        return OVERFLOW_DROP_OLDEST.equals(onOverflow);
    }

    /**
     * @return the stateful option this trigger declares ({@code correlate}, {@code window},
     *         {@code debounce} or {@code throttle}), the first one when several are, or
     *         {@code null} for a trigger that starts one execution per event
     */
    @JsonIgnore
    public String getStatefulOption() {
        List<String> options = getStatefulOptions();
        return options.isEmpty() ? null : options.get(0);
    }

    /** @return each stateful option this trigger declares, in the order above */
    @JsonIgnore
    public List<String> getStatefulOptions() {
        List<String> options = new ArrayList<>();
        if (correlate != null) {
            options.add("correlate");
        }
        if (window != null) {
            options.add("window");
        }
        if (debounce != null) {
            options.add("debounce");
        }
        if (throttle != null) {
            options.add("throttle");
        }
        return options;
    }
}
