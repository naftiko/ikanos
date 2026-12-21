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

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

import io.ikanos.durable.ExecutionId;
import io.ikanos.durable.ExecutionRequest;
import io.ikanos.durable.ExecutionResult;
import io.ikanos.durable.Failure;
import io.ikanos.durable.core.JournaledRunner;
import io.ikanos.durable.store.ExecutionRecord;
import io.ikanos.durable.store.ExecutionStatus;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The events that could not be processed (plan item 30): the flows an event started that failed
 * for good, after every attempt their source's {@code onFailure} allows, and the deliveries of a
 * polled or upstream MCP source whose payload does not fit the source.
 *
 * <p>In a durable mode they are executions of the journal, so they stay as long as
 * {@code durability.retention} keeps a finished execution: a failed flow is its own failed
 * execution (label {@value TriggeredExecutions#TRIGGER}), and a delivery that does not fit is
 * recorded as a failed execution of its own (label {@value #LABEL}), with the delivery as its
 * input, under an ID derived from the source and the delivery, so a delivery read again is
 * recorded once. Under {@code none} they are kept in memory, at most {@value #MAX_IN_MEMORY},
 * the oldest dropped first.</p>
 */
final class DeadLetters {

    /** Label naming the source, on the execution that records a delivery that does not fit. */
    static final String LABEL = "dead-letter";

    /** A flow an event started, failed after its last attempt. */
    static final String FLOW = "flow";

    /** A delivery whose payload does not fit its source. */
    static final String PAYLOAD = "payload";

    /** Failure class of a delivery that does not fit its source. */
    static final String INVALID_PAYLOAD = "invalid-payload";

    /** The most dead letters kept in memory under {@code none}. */
    static final int MAX_IN_MEMORY = 1_000;

    static final String SOURCE = "source";
    static final String DELIVERY = "delivery";

    private static final Logger LOGGER = Logger.getLogger(DeadLetters.class.getName());
    private static final ObjectMapper MAPPER = IkanosMappers.json();

    /**
     * One dead letter.
     *
     * @param id its identifier: the execution's, in a durable mode
     * @param kind {@value #FLOW} or {@value #PAYLOAD}
     * @param where the flow ({@code namespace.flow}) or the source ({@code namespace.source})
     * @param event the envelope of a flow's event, or {@code null}
     * @param inputs the flow's inputs, or {@code null}
     * @param delivery the delivery that does not fit, or {@code null}
     * @param failure why it failed
     * @param at when it was recorded
     */
    record Entry(String id, String kind, String where, JsonNode event, JsonNode inputs,
            JsonNode delivery, Failure failure, Instant at) {

        /** The entry as the control port lists it. */
        ObjectNode toJson() {
            ObjectNode node = MAPPER.createObjectNode();
            node.put("id", id);
            node.put("kind", kind);
            node.put(FLOW.equals(kind) ? "flow" : SOURCE, where);
            if (event != null) {
                node.set("event", event);
            }
            if (delivery != null) {
                node.set(DELIVERY, delivery);
            }
            ObjectNode why = node.putObject("failure");
            why.put("class", failure.errorClass());
            why.put("message", failure.message());
            node.put("at", at.toString());
            return node;
        }
    }

    private final JournaledRunner runner;
    private final Clock clock;
    private final Deque<Entry> memory = new ArrayDeque<>();

    /** @param runner the durable runner, or {@code null} under {@code none} */
    DeadLetters(JournaledRunner runner, Clock clock) {
        this.runner = runner;
        this.clock = clock;
    }

    /**
     * Keeps a delivery of {@code source} whose payload does not fit it.
     *
     * @param delivery the delivery document the source's JSONPaths read
     */
    void payload(String source, JsonNode delivery, String message) {
        Failure failure = new Failure(INVALID_PAYLOAD, message == null ? "" : message);
        if (runner == null) {
            remember(new Entry(UUID.randomUUID().toString(), PAYLOAD, source, null, null,
                    delivery, failure, clock.instant()));
            return;
        }
        ObjectNode input = MAPPER.createObjectNode();
        input.put(SOURCE, source);
        input.set(DELIVERY, delivery);
        ExecutionId id = new ExecutionId("dead-letter:" + TriggeredExecutions.digest(source)
                + ":" + TriggeredExecutions.digest(MAPPER.writeValueAsString(delivery)));
        if (runner.start(ExecutionRequest.of(id, input), LABEL + ":" + source,
                Map.of(LABEL, source))) {
            runner.fail(id, failure);
        }
    }

    /** Keeps, under {@code none}, an event whose flow failed after its last attempt. */
    void flow(String flow, EventEnvelope event, JsonNode inputs, Failure failure) {
        remember(new Entry(UUID.randomUUID().toString(), FLOW, flow, event.toJson(), inputs,
                null, failure, clock.instant()));
    }

    private void remember(Entry entry) {
        synchronized (memory) {
            memory.addLast(entry);
            while (memory.size() > MAX_IN_MEMORY) {
                memory.removeFirst();
            }
        }
        LOGGER.log(Level.WARNING, () -> "Dead letter " + entry.id() + " of " + entry.where()
                + ": " + entry.failure().errorClass() + ": " + entry.failure().message());
    }

    /** At most {@code limit} dead letters, the oldest first. */
    List<Entry> list(int limit) {
        List<Entry> entries = new ArrayList<>();
        if (runner == null) {
            synchronized (memory) {
                memory.stream().limit(limit).forEach(entries::add);
            }
            return entries;
        }
        List<ExecutionRecord> records = new ArrayList<>();
        records.addAll(runner.listLabelled(ExecutionStatus.FAILED, TriggeredExecutions.TRIGGER,
                null, null, limit));
        records.addAll(runner.listLabelled(ExecutionStatus.FAILED, LABEL, null, null, limit));
        records.sort(Comparator.comparing(ExecutionRecord::createdAt));
        for (ExecutionRecord record : records) {
            if (entries.size() >= limit) {
                break;
            }
            read(record).ifPresent(entries::add);
        }
        return entries;
    }

    /** The dead letter {@code id}, or empty when there is none. */
    Optional<Entry> get(String id) {
        if (runner == null) {
            synchronized (memory) {
                return memory.stream().filter(entry -> entry.id().equals(id)).findFirst();
            }
        }
        return runner.record(new ExecutionId(id))
                .filter(record -> record.status() == ExecutionStatus.FAILED)
                .filter(record -> record.labels().containsKey(TriggeredExecutions.TRIGGER)
                        || record.labels().containsKey(LABEL))
                .flatMap(this::read);
    }

    private Optional<Entry> read(ExecutionRecord record) {
        ExecutionId id = record.executionId();
        Failure failure = runner.result(id)
                .filter(ExecutionResult.Failed.class::isInstance)
                .map(result -> ((ExecutionResult.Failed) result).failure())
                .orElse(new Failure("unknown", ""));
        JsonNode input = runner.input(id).map(JsonNode.class::cast).orElse(null);
        String flow = record.labels().get(TriggeredExecutions.TRIGGER);
        if (flow != null) {
            return Optional.of(new Entry(id.value(), FLOW, flow,
                    input == null ? null : input.get(TriggeredExecutions.EVENT),
                    input == null ? null : input.get(TriggeredExecutions.INPUTS), null, failure,
                    record.createdAt()));
        }
        return Optional.of(new Entry(id.value(), PAYLOAD, record.labels().get(LABEL), null, null,
                input == null ? null : input.get(DELIVERY), failure, record.createdAt()));
    }
}
