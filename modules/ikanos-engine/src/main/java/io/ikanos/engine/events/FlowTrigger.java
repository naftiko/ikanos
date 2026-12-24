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
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import io.ikanos.engine.aggregates.AggregateFlow;
import io.ikanos.engine.util.Converter;
import io.ikanos.spec.events.FlowTriggerSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.validation.StepGuard;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The {@code on:} trigger of one flow (plan item 11): which events start it, the guard each
 * event must pass before an execution exists ({@code when}), the inputs it gets from the
 * envelope ({@code with}), the key that makes its start idempotent ({@code key}, by default
 * the event ID, kept {@code keyTtlMs}), and the lane its executions run one at a time in
 * ({@code ordered}).
 */
final class FlowTrigger {

    /** How long the key of an event from a webhook source is kept, by default: 72 hours. */
    static final Duration DEFAULT_EMIT_SOURCE_TTL = Duration.ofHours(72);

    /** How long the key of an event read from the event log is kept, by default: 24 hours. */
    static final Duration DEFAULT_LOG_TTL = Duration.ofHours(24);

    private static final ObjectMapper MAPPER = IkanosMappers.json();

    private final String ref;
    private final AggregateFlow flow;
    private final FlowTriggerSpec spec;
    private final long evaluationLimit;
    /** How long a schedule keeps the key of a scheduled time, or {@code null} for events. */
    private final Duration scheduleKeyTtl;

    FlowTrigger(AggregateFlow flow, FlowTriggerSpec spec, long evaluationLimit) {
        this.flow = Objects.requireNonNull(flow, "flow");
        this.spec = Objects.requireNonNull(spec, "spec");
        this.ref = flow.getRef();
        this.evaluationLimit = evaluationLimit;
        this.scheduleKeyTtl = spec.getSchedule() == null ? null
                : ScheduleSource.keyRetention(new ScheduleTimes(spec.getSchedule()),
                        Instant.now());
    }

    /**
     * The trigger of a flow agents create schedules on ({@code schedulable}): each scheduled
     * time of each schedule starts the flow once, with the inputs the schedule keeps, over which
     * {@code schedulable.with} binds what it reads from the firing's envelope. The key of a
     * time is kept longer than any schedule lives, so a time read again never starts twice.
     */
    static FlowTrigger schedulable(AggregateFlow flow,
            io.ikanos.spec.events.SchedulableSpec schedulable, long evaluationLimit) {
        FlowTriggerSpec spec = new FlowTriggerSpec();
        spec.setWith(schedulable.getWith());
        spec.setKeyTtlMs(schedulable.getMaxLifetimeMs()
                + ScheduleSource.MIN_KEY_RETENTION.toMillis());
        return new FlowTrigger(flow, spec, evaluationLimit);
    }

    /** The name of the events of a flow's schedule: {@code <namespace>.<flow>.schedule}. */
    static String scheduleName(String ref) {
        return ref + ".schedule";
    }

    /** The flow, as {@code namespace.flow}. */
    String ref() {
        return ref;
    }

    AggregateFlow flow() {
        return flow;
    }

    FlowTriggerSpec spec() {
        return spec;
    }

    /**
     * How long the start key of an event is kept: {@code keyTtlMs}, or the default for the kind
     * of its source. A schedule's is derived from its period, so that it outlasts every time
     * {@code catchUp} can fire again ({@link ScheduleSource#keyRetention}).
     *
     * @param fromLog whether the event is read from the event log (an aggregate contract), whose
     *        reader holds a cursor, rather than pushed by a webhook
     */
    Duration keyTtl(boolean fromLog) {
        if (scheduleKeyTtl != null) {
            return scheduleKeyTtl;
        }
        if (spec.getKeyTtlMs() != null) {
            return Duration.ofMillis(spec.getKeyTtlMs());
        }
        return fromLog ? DEFAULT_LOG_TTL : DEFAULT_EMIT_SOURCE_TTL;
    }

    /** Whether the event passes {@code when}: every event does without it. */
    boolean admits(EventEnvelope event) {
        return spec.getWhen() == null || StepGuard.holdsAs("The 'when' of the trigger of flow '"
                + ref + "'", spec.getWhen(), event.guardParameters(), evaluationLimit);
    }

    /**
     * The idempotency key of the event for this flow: {@code key}, a CEL expression over the
     * envelope, or the event ID, after the event's name when the trigger names several events,
     * whose upstreams may give the same IDs.
     *
     * @throws IllegalArgumentException when {@code key} gives nothing
     */
    String key(EventEnvelope event) {
        if (spec.getKey() == null) {
            return spec.getEventNames().size() > 1 ? event.name() + "\n" + event.eventId()
                    : event.eventId();
        }
        Object value = StepGuard.value("The key of the trigger of flow '" + ref + "'",
                spec.getKey(), event.guardParameters(), evaluationLimit);
        String key = SourceMapping.text(value);
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("The key of the trigger of flow '" + ref
                    + "' gives no value for event '" + event.name() + "'");
        }
        return key;
    }

    /** Whether the trigger keeps state across events: a correlation, a window, ... */
    boolean isStateful() {
        return spec.getStatefulOption() != null;
    }

    /**
     * The key a stateful trigger keeps the event's state under: the value of {@code correlate},
     * or of {@code groupBy}, as text; empty without {@code groupBy}; {@code null} when the
     * JSONPath finds nothing in the event, which is then dropped.
     */
    String stateKey(EventEnvelope event) {
        String path = spec.getCorrelate() != null ? spec.getCorrelate() : spec.getGroupBy();
        if (path == null) {
            return "";
        }
        JsonNode found = Converter.jsonPathFind(event.toJson(), path.strip());
        if (found == null || found.isMissingNode() || found.isNull()) {
            return null;
        }
        return SourceMapping.text(found);
    }

    /** Whether the flow's executions run one at a time per lane ({@code ordered}). */
    boolean isOrdered() {
        return spec.getOrdered() != null;
    }

    /**
     * The lane an execution for the event runs in, one at a time and in the order the events
     * arrived, or {@code null} when the trigger is not ordered: the flow and the event's ordering
     * key ({@code key}) or partition ({@code partition}), empty for an event that has none.
     */
    String lane(EventEnvelope event) {
        if (!isOrdered()) {
            return null;
        }
        String by = FlowTriggerSpec.ORDERED_PARTITION.equals(spec.getOrdered())
                ? event.partition() : event.key();
        return ref + "\n" + spec.getOrdered() + "\n" + (by == null ? "" : by);
    }

    /** The flow's inputs, each read by its {@code with} JSONPath from the envelope. */
    Map<String, Object> inputs(EventEnvelope event) {
        return inputsFrom(event.toJson());
    }

    /**
     * The flow's inputs, each read by its {@code with} JSONPath from {@code document}: an
     * envelope, or what a stateful trigger collected ({@code {correlation, timedOut}} or
     * {@code {window}}).
     */
    Map<String, Object> inputsFrom(JsonNode document) {
        Map<String, Object> inputs = new LinkedHashMap<>();
        if (spec.getWith() == null) {
            return inputs;
        }
        for (Map.Entry<String, String> binding : spec.getWith().entrySet()) {
            JsonNode found = Converter.jsonPathFind(document, binding.getValue().strip());
            if (found != null && !found.isMissingNode() && !found.isNull()) {
                inputs.put(binding.getKey(), MAPPER.convertValue(found, Object.class));
            }
        }
        return inputs;
    }
}
