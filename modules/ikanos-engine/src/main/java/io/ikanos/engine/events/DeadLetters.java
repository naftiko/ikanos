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
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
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
 * execution (labels {@value TriggeredExecutions#TRIGGER} and {@value #LABEL}, the latter given
 * when it starts, so the store lists dead letters alone), and a delivery that does not fit is
 * recorded as a failed execution of its own (label {@value #LABEL}), with the delivery as its
 * input, under an ID derived from the source and the delivery, so a delivery read again is
 * recorded once. Under {@code none} they are kept in memory, at most {@value #MAX_IN_MEMORY},
 * the oldest dropped first, a delivery under the same derived ID.</p>
 *
 * <p>Only the sources whose {@code onFailure} declares {@code deadLetter: store} keep dead
 * letters: a failed flow of another source, of a contract or of a schedule is not one. The
 * exception is a run that failed because the capability changed before it ended
 * ({@link OtherVersionRuns}): it leaves a dead letter whatever started it. Its labels were given
 * when it started, so when they do not make it one, an execution of its own is recorded with its
 * envelope and inputs ({@link #ofRun}).</p>
 *
 * <p>A dead letter is replayed once: its replay (an execution {@code <id>~r1}, or under
 * {@code none} its removal) retires it, and a replay that fails in turn is a dead letter of its
 * own.</p>
 */
final class DeadLetters {

    /**
     * Label naming the source, on the execution that records a delivery that does not fit, and
     * on each execution of a flow started by a source that keeps dead letters.
     */
    static final String LABEL = "dead-letter";

    /** A flow an event started, failed after its last attempt. */
    static final String FLOW = "flow";

    /** A delivery whose payload does not fit its source. */
    static final String PAYLOAD = "payload";

    /** Failure class of a delivery that does not fit its source. */
    static final String INVALID_PAYLOAD = "invalid-payload";

    /** The most dead letters kept in memory under {@code none}. */
    static final int MAX_IN_MEMORY = 1_000;

    /** In the input of a dead letter of its own, the flow and the run it is for. */
    static final String RUN = "run";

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

    /** Thrown when a dead letter was replayed already. */
    static final class AlreadyReplayed extends IllegalArgumentException {

        private static final long serialVersionUID = 1L;

        AlreadyReplayed(String id) {
            super("Dead letter '" + id + "' was replayed already");
        }
    }

    /** How many records a listing reads per dead letter asked, to pass over the replayed ones. */
    static final int SCAN_FACTOR = 4;

    private final JournaledRunner runner;
    private final Clock clock;
    private final Set<String> kept;
    private final Deque<Entry> memory = new ArrayDeque<>();

    private volatile Consumer<String> onKept = where -> {
    };

    /**
     * @param runner the durable runner, or {@code null} under {@code none}
     * @param kept the sources ({@code namespace.source}) that keep dead letters
     */
    DeadLetters(JournaledRunner runner, Clock clock, Set<String> kept) {
        this.runner = runner;
        this.clock = clock;
        this.kept = Set.copyOf(kept);
    }

    /** Sets what is told the source or flow of each dead letter kept. */
    void onKept(Consumer<String> listener) {
        this.onKept = listener;
    }

    /** Tells the listener a flow failed for good for an event of a source that keeps them. */
    void kept(String where) {
        onKept.accept(where);
    }

    /** Whether the events of {@code source} that fail for good are kept. */
    boolean keeps(String source) {
        return kept.contains(source);
    }

    /** The ID of the execution that replays, or retires, dead letter {@code id}. */
    static ExecutionId replayOf(String id) {
        return new ExecutionId(id + "~r1");
    }

    /**
     * Keeps a delivery of {@code source} whose payload does not fit it.
     *
     * @param delivery the delivery document the source's JSONPaths read
     */
    void payload(String source, JsonNode delivery, String message) {
        Failure failure = new Failure(INVALID_PAYLOAD, message == null ? "" : message);
        ExecutionId id = new ExecutionId("dead-letter:" + TriggeredExecutions.digest(source)
                + ":" + TriggeredExecutions.digest(MAPPER.writeValueAsString(delivery)));
        if (runner == null) {
            synchronized (memory) {
                if (memory.stream().anyMatch(entry -> entry.id().equals(id.value()))) {
                    // Read again: kept once
                    return;
                }
            }
            remember(new Entry(id.value(), PAYLOAD, source, null, null, delivery, failure,
                    clock.instant()));
            onKept.accept(source);
            return;
        }
        ObjectNode input = MAPPER.createObjectNode();
        input.put(SOURCE, source);
        input.set(DELIVERY, delivery);
        if (runner.start(ExecutionRequest.of(id, input), LABEL + ":" + source,
                Map.of(LABEL, source))) {
            runner.fail(id, failure);
            // Counted once: a delivery read again finds its dead letter kept already
            onKept.accept(source);
        }
    }

    /**
     * Records the dead letter of a run about to fail with {@code failure} because the capability
     * changed, unless the failed run itself is one. Recorded once, however often it is asked, it
     * is listed only when the run did fail for that reason: a run that went on after all, on a
     * replica of its version, has none.
     *
     * @param input the run's recorded input: its envelope and the flow's inputs
     */
    void ofRun(ExecutionRecord run, JsonNode input, Failure failure) {
        if (run.labels().containsKey(LABEL)) {
            return;
        }
        String flow = run.labels().get(TriggeredExecutions.TRIGGER);
        ExecutionId id = new ExecutionId("dead-letter:run:"
                + TriggeredExecutions.digest(run.executionId().value()));
        ObjectNode letter = MAPPER.createObjectNode();
        letter.put(RUN, run.executionId().value());
        letter.put(FLOW, flow);
        letter.set(TriggeredExecutions.EVENT, input.get(TriggeredExecutions.EVENT));
        letter.set(TriggeredExecutions.INPUTS, input.get(TriggeredExecutions.INPUTS));
        // Not labelled with the flow: it is no run of it, which a schedule would wait for
        Map<String, String> labels = Map.of(LABEL,
                input.path(TriggeredExecutions.EVENT).path("name").asString(flow));
        if (!runner.start(ExecutionRequest.of(id, letter), LABEL + ":" + RUN, labels)
                && runner.input(id).isEmpty()) {
            // Cut short between its entry and its input, which nothing could replay: recorded
            // again. No other process records it meanwhile, as this one holds the run's lease
            runner.fail(id, failure);
            if (runner.purge(id)) {
                runner.start(ExecutionRequest.of(id, letter), LABEL + ":" + RUN, labels);
            }
        }
        // Asked again when a process stopped in between; does nothing once it failed
        runner.fail(id, failure);
    }

    /** Keeps, under {@code none}, an event whose flow failed after its last attempt. */
    void flow(String flow, EventEnvelope event, JsonNode inputs, Failure failure) {
        onKept.accept(flow);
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

    /**
     * At most {@code limit} dead letters, the oldest first. In a durable mode the store selects
     * the failed executions labelled {@value #LABEL}: the deliveries that did not fit, and the
     * flows of the sources that keep dead letters (labelled when they start). The ones replayed
     * already are left out after that, reading at most {@value #SCAN_FACTOR} records per dead
     * letter asked, so a run of replayed ones, until {@code durability.retention} drops them, can
     * leave a page short.
     */
    List<Entry> list(int limit) {
        List<Entry> entries = new ArrayList<>();
        if (runner == null) {
            synchronized (memory) {
                memory.stream().limit(limit).forEach(entries::add);
            }
            return entries;
        }
        int scan = (int) Math.min((long) limit * SCAN_FACTOR, Integer.MAX_VALUE);
        for (ExecutionRecord record : runner.listLabelled(ExecutionStatus.FAILED, LABEL, null,
                null, scan)) {
            if (entries.size() >= limit) {
                break;
            }
            read(record).ifPresent(entries::add);
        }
        return entries;
    }

    /**
     * Retires a dead letter kept in memory, under {@code none}, before its replay. In a durable
     * mode the replay execution, started under {@link #replayOf}, retires it.
     *
     * @throws AlreadyReplayed when it was replayed already
     */
    void retire(String id) {
        synchronized (memory) {
            if (!memory.removeIf(entry -> entry.id().equals(id))) {
                throw new AlreadyReplayed(id);
            }
        }
    }

    /**
     * Checks that dead letter {@code id} was not replayed yet.
     *
     * @throws AlreadyReplayed when it was
     */
    void checkNotReplayed(String id) {
        if (runner == null) {
            synchronized (memory) {
                if (memory.stream().noneMatch(entry -> entry.id().equals(id))) {
                    throw new AlreadyReplayed(id);
                }
            }
        } else if (runner.record(replayOf(id)).isPresent()) {
            throw new AlreadyReplayed(id);
        }
    }

    /**
     * Records the replay of a delivery that did not fit, which retires the dead letter: under
     * {@code none} its removal, in a durable mode an execution {@code <id>~r1} without labels,
     * cancelled at once.
     *
     * @throws AlreadyReplayed when another replay recorded it first
     */
    void markReplayed(String id) {
        if (runner == null) {
            retire(id);
            return;
        }
        ExecutionId marker = replayOf(id);
        if (!runner.start(ExecutionRequest.of(marker, null), LABEL + ":replayed", Map.of())) {
            throw new AlreadyReplayed(id);
        }
        runner.cancel(marker);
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
                .filter(record -> runner.record(replayOf(id)).isEmpty())
                .filter(record -> record.labels().containsKey(LABEL))
                .flatMap(this::read);
    }

    private Optional<Entry> read(ExecutionRecord record) {
        ExecutionId id = record.executionId();
        if (runner.record(replayOf(id.value())).isPresent()) {
            return Optional.empty();
        }
        Failure failure = runner.result(id)
                .filter(ExecutionResult.Failed.class::isInstance)
                .map(result -> ((ExecutionResult.Failed) result).failure())
                .orElse(new Failure("unknown", ""));
        JsonNode input = runner.input(id).map(JsonNode.class::cast).orElse(null);
        String flow = record.labels().get(TriggeredExecutions.TRIGGER);
        if (flow != null) {
            JsonNode event = input == null ? null : input.get(TriggeredExecutions.EVENT);
            if (event == null || !keeps(event.path("name").asString())
                    && !TriggeredExecutions.SPEC_CHANGED.equals(failure.errorClass())) {
                // A failed flow of a source that keeps no dead letters any more. One that failed
                // because the capability changed is kept, as that change may be the source's
                return Optional.empty();
            }
            return Optional.of(new Entry(id.value(), FLOW, flow,
                    input == null ? null : input.get(TriggeredExecutions.EVENT),
                    input == null ? null : input.get(TriggeredExecutions.INPUTS), null, failure,
                    record.createdAt()));
        }
        if (input != null && input.hasNonNull(RUN)) {
            if (!failedAsChanged(new ExecutionId(input.get(RUN).asString()))) {
                return Optional.empty();
            }
            return Optional.of(new Entry(id.value(), FLOW, input.path(FLOW).asString(),
                    input.get(TriggeredExecutions.EVENT), input.get(TriggeredExecutions.INPUTS),
                    null, failure, record.createdAt()));
        }
        return Optional.of(new Entry(id.value(), PAYLOAD, record.labels().get(LABEL), null, null,
                input == null ? null : input.get(DELIVERY), failure, record.createdAt()));
    }

    /** Whether a run failed because the capability changed, or is no longer kept. */
    private boolean failedAsChanged(ExecutionId run) {
        Optional<ExecutionRecord> record = runner.record(run);
        return record.isEmpty() || record.get().status() == ExecutionStatus.FAILED
                && runner.result(run).filter(ExecutionResult.Failed.class::isInstance)
                        .map(result -> ((ExecutionResult.Failed) result).failure().errorClass())
                        .filter(TriggeredExecutions.SPEC_CHANGED::equals).isPresent();
    }
}
