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
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

import io.ikanos.engine.observability.EngineMetrics;
import io.ikanos.engine.observability.EventGauges;
import io.ikanos.engine.observability.TelemetryBootstrap;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.node.ObjectNode;

/**
 * What the MCP Events of a capability did since it started, for operators (plan item 25): each
 * count is kept in process, for the control port's views, and recorded as an OpenTelemetry metric
 * ({@link EngineMetrics}); and the backlog the gauges read ({@link EventGauges.Source}), a
 * snapshot the events runtime refreshes periodically, so a collection never reads the store.
 */
final class EventOperations implements EventGauges.Source {

    /** An event handed to the flows it triggers started at least one. */
    static final String STARTED = "started";
    /** Every start an event asked was a repeat of an earlier one. */
    static final String REPEATED = "repeated";
    /** No trigger let an event in, or a stateful trigger dropped it. */
    static final String IGNORED = "ignored";
    /** No flow could start on an event, such as a key that gives no value. */
    static final String REFUSED = "refused";
    /**
     * No flow started on the event, but a wait of an {@code await} step took it or a direct
     * route reads it.
     */
    static final String ROUTED = "routed";

    static final String COMPLETED = "completed";
    static final String FAILED = "failed";
    static final String PARKED = "parked";

    /** Counts by name, then by outcome. */
    private final Map<String, Map<String, LongAdder>> received = new ConcurrentHashMap<>();
    private final Map<String, Instant> lastReceived = new ConcurrentHashMap<>();
    private final Map<String, LongAdder> emitted = new ConcurrentHashMap<>();
    private final Map<String, Map<String, LongAdder>> flows = new ConcurrentHashMap<>();
    private final Map<String, LongAdder> deadLetters = new ConcurrentHashMap<>();
    private final Map<String, LongAdder> overflows = new ConcurrentHashMap<>();

    private volatile Map<String, Long> waits = Map.of();
    private volatile Map<String, Long> buffered = Map.of();
    private volatile Map<String, Long> subscriptions = Map.of();
    private volatile java.util.function.Supplier<Map<String, Long>> schedules = Map::of;

    void received(String name, String outcome, Instant at) {
        count(received, name, outcome);
        lastReceived.put(name, at);
        metrics().recordEventReceived(name, outcome);
    }

    void emitted(String contract) {
        emitted.computeIfAbsent(contract, c -> new LongAdder()).increment();
        metrics().recordEventEmitted(contract);
    }

    void flow(String flow, String outcome) {
        count(flows, flow, outcome);
        metrics().recordEventFlow(flow, outcome);
    }

    void deadLetter(String where) {
        deadLetters.computeIfAbsent(where, w -> new LongAdder()).increment();
        metrics().recordEventDeadLetter(where);
    }

    void overflow(String flow) {
        overflows.computeIfAbsent(flow, f -> new LongAdder()).increment();
        metrics().recordEventOverflow(flow);
    }

    /** Sets the backlog the gauges report until the next refresh. */
    void backlog(Map<String, Long> waits, Map<String, Long> buffered,
            Map<String, Long> subscriptions) {
        this.waits = Map.copyOf(waits);
        this.buffered = Map.copyOf(buffered);
        this.subscriptions = Map.copyOf(subscriptions);
    }

    /** Sets where the schedules callers created are counted, by flow. */
    void schedules(java.util.function.Supplier<Map<String, Long>> counts) {
        this.schedules = counts;
    }

    @Override
    public Map<String, Long> activeSchedules() {
        return schedules.get();
    }

    @Override
    public Map<String, Long> waits() {
        return waits;
    }

    @Override
    public Map<String, Long> buffered() {
        return buffered;
    }

    @Override
    public Map<String, Long> subscriptions() {
        return subscriptions;
    }

    /** What the events of {@code name} did: received by outcome, the last one's time. */
    ObjectNode receivedOf(String name) {
        ObjectNode counts = counts(received.get(name));
        Instant last = lastReceived.get(name);
        if (last != null) {
            counts.put("lastReceivedAt", last.toString());
        }
        return counts;
    }

    /** The runs of {@code flow}, by outcome. */
    ObjectNode flowsOf(String flow) {
        return counts(flows.get(flow));
    }

    long emittedOf(String contract) {
        return sum(emitted.get(contract));
    }

    long deadLettersOf(String where) {
        return sum(deadLetters.get(where));
    }

    long overflowsOf(String flow) {
        return sum(overflows.get(flow));
    }

    private static void count(Map<String, Map<String, LongAdder>> counts, String key,
            String outcome) {
        counts.computeIfAbsent(key, k -> new ConcurrentHashMap<>())
                .computeIfAbsent(outcome, o -> new LongAdder()).increment();
    }

    private static ObjectNode counts(Map<String, LongAdder> byOutcome) {
        ObjectNode node = IkanosMappers.json().createObjectNode();
        if (byOutcome != null) {
            byOutcome.entrySet().stream().sorted(Map.Entry.comparingByKey())
                    .forEach(entry -> node.put(entry.getKey(), entry.getValue().sum()));
        }
        return node;
    }

    private static long sum(LongAdder adder) {
        return adder == null ? 0 : adder.sum();
    }

    private static EngineMetrics metrics() {
        return TelemetryBootstrap.get().getMetrics();
    }
}
