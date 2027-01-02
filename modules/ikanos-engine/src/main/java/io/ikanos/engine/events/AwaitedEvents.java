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
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

import io.ikanos.durable.ExecutionId;
import io.ikanos.durable.ExecutionRequest;
import io.ikanos.durable.NodePath;
import io.ikanos.durable.core.JournaledRunner;
import io.ikanos.durable.store.ExecutionIndex;
import io.ikanos.durable.store.ExecutionRecord;
import io.ikanos.durable.store.ExecutionStatus;
import io.ikanos.durable.store.WorkQueue;
import io.ikanos.engine.execution.StepInterpreter;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.OperationStepAwaitSpec;
import io.ikanos.validation.AwaitMatch;
import io.ikanos.validation.EventExpressions;
import io.ikanos.validation.EventsValidator;
import io.ikanos.validation.StepGuard;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The waits of {@code await} steps (plan item 22): each is an execution of the index, labelled
 * with the digest of the value an arriving event must match ({@link AwaitMatch}), holding what
 * the step's {@code match} reads, and a durable timer at its deadline. An arriving event finds
 * its waits through the label, then checks {@code match} as a whole; the first of the event and
 * the timeout is delivered to the waiting steps' execution, at the step's arrival path, and
 * wakes the execution the flow runs in.
 */
public final class AwaitedEvents {

    /** The kind of the durable timers of the waits. */
    static final String TIMER_KIND = "await";
    /** The label of a wait: the digest of the value it matches. */
    static final String LABEL = "await";
    /** The entry of a wait's execution record. */
    static final String ENTRY = "await";
    /** The label of a wait naming the flow it belongs to, for operators. */
    static final String FLOW_LABEL = "awaitFlow";
    /** The label of a wait naming, by a digest, the run it belongs to. */
    static final String RUN_LABEL = "awaitRun";

    /** The most open waits of one run looked for at once: its steps wait one at a time. */
    private static final int RUN_WAITS = 100;

    private static final String WAIT_PREFIX = "await:";

    private static final long CLOCK_SKEW_SECONDS = 5;

    /**
     * How much later than an event's arrival a wait may say it was registered and still get it:
     * the clocks of replicas and of the database differ, and a wait that misses its event
     * times out. An event that arrived that much before the wait ends it too.
     */
    private static final Duration CLOCK_SKEW = Duration.ofSeconds(CLOCK_SKEW_SECONDS);

    /** The first segment of the paths a wait marks the flow's execution at. */
    private static final String MARK = "awaited";
    private static final String ROOT = "root";
    private static final String EXECUTION = "execution";
    private static final String PATH = "path";
    private static final String STEP = "step";
    private static final String TRIGGERS = "triggers";
    private static final String WINDOW = "window";
    private static final String MATCH = "match";
    private static final String EVENTS = "events";
    private static final String PARAMETERS = "parameters";
    private static final String DEADLINE = "deadline";

    private static final Logger LOGGER = Logger.getLogger(AwaitedEvents.class.getName());
    private static final ObjectMapper MAPPER = IkanosMappers.json();

    private final JournaledRunner runner;
    private final ExecutionIndex index;
    private final Clock clock;
    private final long evaluationLimit;
    private final Consumer<ExecutionId> wake;
    /** The event-side expressions of the waits on each event, by event name. */
    private final Map<String, Set<String>> sides = new LinkedHashMap<>();
    private final WorkQueue queue;
    private volatile DurableTimers timers;

    /**
     * @param queue where the timers of the waits are kept
     * @param steps the {@code await} steps of the capability's flows
     * @param wake wakes the execution a flow runs in, once something arrived for its steps
     */
    AwaitedEvents(JournaledRunner runner, ExecutionIndex index, WorkQueue queue, Clock clock,
            Iterable<OperationStepAwaitSpec> steps, long evaluationLimit,
            Consumer<ExecutionId> wake) {
        this.runner = runner;
        this.index = index;
        this.queue = queue;
        this.clock = clock;
        this.evaluationLimit = evaluationLimit;
        this.wake = wake;
        for (OperationStepAwaitSpec step : steps) {
            AwaitMatch match = AwaitMatch.of(step.getMatch());
            if (match == null) {
                continue;
            }
            for (String event : step.getEventNames()) {
                sides.computeIfAbsent(event, e -> new LinkedHashSet<>()).add(match.eventSide());
            }
        }
    }

    /** Whether no step waits for an event. */
    boolean isEmpty() {
        return sides.isEmpty();
    }

    /** Whether a wait is open in the store, of whichever version. */
    boolean anyOpen() {
        return !index.listLabelled(ExecutionStatus.RUNNING, LABEL, null, null, 1).isEmpty();
    }

    /** Sets the timers the waits time out through: before the first wait. */
    void useTimers(DurableTimers timers) {
        this.timers = timers;
    }

    /**
     * Registers the wait of an {@code await} step: its record, labelled with the value an
     * arriving event must match, and its timer. Registering again, as a replay after a crash
     * does, keeps the first record and moves the timer.
     *
     * @param root the execution the flow runs in, which an event or the timeout wakes
     * @param execution the execution of the waiting steps
     * @param arrival where the event or the timeout is delivered
     * @param parameters the flow's inputs and the outputs of the steps before the await
     * @return the wait's deadline, recorded as the registration's outcome
     */
    public JsonNode register(OperationStepAwaitSpec step, ExecutionId root, ExecutionId execution,
            NodePath arrival, Map<String, Object> parameters) {
        String flow = runner.record(root)
                .map(record -> record.labels().get(TriggeredExecutions.TRIGGER)).orElse(null);
        if (flow == null) {
            throw new IllegalStateException("Step '" + step.getName() + "' awaits an event,"
                    + " which only a flow started by an event (on) does: this run was started"
                    + " otherwise, such as by a tool");
        }
        AwaitMatch match = AwaitMatch.of(step.getMatch());
        Object expected = StepGuard.value("The match of step '" + step.getName() + "'",
                match.fixedSide(), parameters, evaluationLimit);
        if (expected == null) {
            throw new IllegalStateException("The match of step '" + step.getName() + "' compares"
                    + " the event with " + match.fixedSide() + ", which has no value in this"
                    + " run: no event could match");
        }
        Instant deadline = clock.instant().plusMillis(step.getTimeoutMs());
        ObjectNode wait = MAPPER.createObjectNode();
        wait.put(ROOT, root.value());
        Set<String> seen = triggering(root);
        seen.addAll(awaited(parameters));
        seen.forEach(wait.putArray(TRIGGERS)::add);
        wait.put(EXECUTION, execution.value());
        wait.put(PATH, arrival.value());
        wait.put(STEP, step.getName());
        wait.put(MATCH, step.getMatch());
        step.getEventNames().forEach(wait.putArray(EVENTS)::add);
        wait.set(PARAMETERS, MAPPER.valueToTree(parameters));
        wait.put(DEADLINE, deadline.toEpochMilli());
        ExecutionId id = waitId(execution, arrival);
        runner.start(ExecutionRequest.of(id, wait), ENTRY,
                Map.of(LABEL, TriggeredExecutions.digest(canonical(expected)), FLOW_LABEL, flow,
                        RUN_LABEL, TriggeredExecutions.digest(root.value())));
        timers.schedule(TIMER_KIND, id.value(), deadline);
        ObjectNode registered = MAPPER.createObjectNode();
        registered.put(DEADLINE, deadline.toString());
        return registered;
    }

    /**
     * Offers an arriving event to the waits on it: each registered before it arrived whose
     * value it matches, and whose {@code match} it holds, gets it, unless its timeout or another
     * event came first. A wait does not look back ({@code lookbackMs} is not run): an event
     * the log replays after a restart ends no wait registered after it.
     *
     * @param arrivedAt when the event was received or recorded in the log, by a clock that may
     *        not be the one that dated the wait (another replica's, the database's): a wait
     *        registered up to {@value #CLOCK_SKEW_SECONDS} seconds after it still gets it
     * @return the waits it was delivered to
     */
    int offer(EventEnvelope event, Instant arrivedAt) {
        Set<String> eventSides = sides.get(event.name());
        if (eventSides == null) {
            return 0;
        }
        JsonNode envelope = event.toJson();
        Map<String, Object> roots = Map.of(EventExpressions.EVENT,
                MAPPER.convertValue(envelope, Object.class));
        int delivered = 0;
        for (String side : eventSides) {
            Object value;
            try {
                value = StepGuard.value("The match of an await on " + event.name(), side, roots,
                        evaluationLimit);
            } catch (IllegalArgumentException e) {
                continue;
            }
            if (value == null) {
                continue;
            }
            for (ExecutionRecord record : index.findByLabel(LABEL,
                    TriggeredExecutions.digest(canonical(value)))) {
                if (record.status() == ExecutionStatus.RUNNING
                        && !record.createdAt().isAfter(arrivedAt.plus(CLOCK_SKEW))
                        && matches(record, event, roots)) {
                    ObjectNode arrived = MAPPER.createObjectNode();
                    arrived.put(StepInterpreter.TIMED_OUT, false);
                    arrived.set(EventExpressions.EVENT, envelope);
                    if (resolve(record.executionId(), arrived)) {
                        delivered++;
                    }
                }
            }
        }
        return delivered;
    }

    private boolean matches(ExecutionRecord record, EventEnvelope event,
            Map<String, Object> roots) {
        JsonNode wait = wait(record.executionId());
        if (wait == null) {
            return false;
        }
        for (JsonNode trigger : wait.path(TRIGGERS)) {
            if (trigger.asString().equals(identity(event.name(), event.eventId()))) {
                // An event that started the flow, delivered again or read from the log late
                return false;
            }
        }
        boolean awaited = false;
        for (JsonNode name : wait.path(EVENTS)) {
            awaited |= name.asString().equals(event.name());
        }
        if (!awaited) {
            return false;
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> parameters = new LinkedHashMap<>(
                MAPPER.convertValue(wait.path(PARAMETERS), Map.class));
        parameters.putAll(roots);
        String label = "The match of step '" + wait.path(STEP).asString() + "'";
        try {
            return StepGuard.holdsAs(label, wait.path(MATCH).asString(), parameters,
                    evaluationLimit);
        } catch (RuntimeException e) {
            LOGGER.log(Level.WARNING, label + " could not be evaluated on event '"
                    + event.eventId() + "'; it does not match", e);
            return false;
        }
    }

    /**
     * Fires the timer of a wait: delivers its timeout, unless an event came first.
     *
     * @return when to look again: the deadline, when a registration moved it later
     */
    Optional<Instant> fire(String name) {
        ExecutionId id = new ExecutionId(name);
        if (index.find(id).map(ExecutionRecord::status).orElse(null)
                != ExecutionStatus.RUNNING) {
            return Optional.empty();
        }
        JsonNode wait = wait(id);
        if (wait == null) {
            index.updateStatus(id, ExecutionStatus.COMPLETED);
            return Optional.empty();
        }
        Instant deadline = Instant.ofEpochMilli(wait.path(DEADLINE).asLong());
        if (deadline.isAfter(clock.instant())) {
            return Optional.of(deadline);
        }
        ObjectNode timedOut = MAPPER.createObjectNode();
        timedOut.put(StepInterpreter.TIMED_OUT, true);
        resolve(id, timedOut);
        return Optional.empty();
    }

    /**
     * Delivers what arrived to the waiting steps, ends the wait, and wakes the flow's
     * execution. A mark is delivered to the flow's execution first, then what arrived to its
     * steps: a crash before the wake leaves the flow's execution with an update, which the
     * store finds among however many parked executions (TriggeredExecutions#wakeArrived), and
     * the run it starts reads the mark. A crash between the two wakes a flow that parks again,
     * its wait still open.
     *
     * @return whether it was the first to arrive
     */
    private boolean resolve(ExecutionId id, ObjectNode arrived) {
        JsonNode wait = wait(id);
        if (wait == null) {
            return false;
        }
        ExecutionId root = new ExecutionId(wait.path(ROOT).asString());
        runner.deliver(root, mark(id), Boolean.TRUE);
        boolean first = runner.deliver(new ExecutionId(wait.path(EXECUTION).asString()),
                new NodePath(wait.path(PATH).asString()), arrived);
        index.updateStatus(id, ExecutionStatus.COMPLETED);
        if (first) {
            wake.accept(root);
        }
        return first;
    }

    /**
     * Ends the open waits of a run that ended without them, and their timers.
     *
     * @param root the execution the flow ran in
     * @return how many were ended
     */
    int end(ExecutionId root) {
        int ended = 0;
        for (ExecutionRecord record : runner.listLabelled(ExecutionStatus.RUNNING, RUN_LABEL,
                TriggeredExecutions.digest(root.value()), null, RUN_WAITS)) {
            ExecutionId id = record.executionId();
            if (!index.compareAndSetStatus(id, ExecutionStatus.RUNNING,
                    ExecutionStatus.COMPLETED)) {
                continue;
            }
            ended++;
            JsonNode wait = wait(id);
            if (wait != null) {
                // Kept when it was set for another time or claimed: it then finds the wait ended
                queue.dequeue(DurableTimers.entry(TIMER_KIND, id.value()),
                        Instant.ofEpochMilli(wait.path(DEADLINE).asLong()));
            }
        }
        return ended;
    }

    /** Where a wait marks the flow's execution it resolved: one path per wait. */
    static NodePath mark(ExecutionId wait) {
        return NodePath.of(MARK).child(wait.value().substring(WAIT_PREFIX.length()));
    }

    /**
     * The events that started the flow running in {@code root}, as {@code name\nid}: the one
     * its execution was started with, and, for a correlation or a window, which start the flow
     * with an envelope of their own, the events it collected ({@code data.correlation.events},
     * {@code data.window.events}).
     */
    private Set<String> triggering(ExecutionId root) {
        Set<String> triggers = new LinkedHashSet<>();
        try {
            JsonNode input = runner.input(root).map(value -> MAPPER.valueToTree(value))
                    .map(JsonNode.class::cast).orElse(null);
            JsonNode event = input == null ? null : input.get(TriggeredExecutions.EVENT);
            if (event == null) {
                return triggers;
            }
            add(triggers, event);
            JsonNode data = event.path(EventExpressions.DATA);
            for (String collected : List.of(EventsValidator.CORRELATION, WINDOW)) {
                for (JsonNode each : data.path(collected).path(EVENTS)) {
                    add(triggers, each);
                }
            }
        } catch (RuntimeException e) {
            // An input that does not read: no event is left out
        }
        return triggers;
    }

    /**
     * The events earlier awaits of the run got, as {@code name\nid}: the outputs among
     * {@code parameters} with {@code timedOut} and an {@code event}. Delivered again, as a
     * source does after a failed answer, one would otherwise end this wait too.
     */
    private static Set<String> awaited(Map<String, Object> parameters) {
        Set<String> events = new LinkedHashSet<>();
        if (parameters == null) {
            return events;
        }
        for (Object value : parameters.values()) {
            try {
                JsonNode output = value instanceof JsonNode node ? node
                        : value instanceof Map<?, ?> ? MAPPER.valueToTree(value) : null;
                if (output != null && output.has(StepInterpreter.TIMED_OUT)
                        && output.path(EventExpressions.EVENT).isObject()) {
                    add(events, output.get(EventExpressions.EVENT));
                }
            } catch (RuntimeException e) {
                // Not an await's output: nothing to leave out
            }
        }
        return events;
    }

    private static void add(Set<String> triggers, JsonNode event) {
        String name = event.path(EventExpressions.NAME).asString(null);
        String id = event.path(EventExpressions.EVENT_ID).asString(null);
        if (name != null && id != null) {
            triggers.add(identity(name, id));
        }
    }

    private static String identity(String name, String eventId) {
        return name + "\n" + eventId;
    }

    private JsonNode wait(ExecutionId id) {
        return runner.input(id).map(input -> MAPPER.valueToTree(input)).map(JsonNode.class::cast)
                .orElse(null);
    }

    /** The wait of the steps of {@code execution} at {@code arrival}. */
    static ExecutionId waitId(ExecutionId execution, NodePath arrival) {
        return new ExecutionId(WAIT_PREFIX + TriggeredExecutions.digest(execution.value() + "\n"
                + arrival.value()));
    }

    /**
     * The value an event field and a run's value are compared on: a number by its decimal
     * value, so {@code 5} and {@code 5.0} match as {@code ==} does; a string as itself; any
     * other value as its JSON.
     */
    static String canonical(Object value) {
        JsonNode node = MAPPER.valueToTree(value);
        if (node.isNumber()) {
            return "n:" + node.decimalValue().stripTrailingZeros().toPlainString();
        }
        if (node.isString()) {
            return "s:" + node.asString();
        }
        return "j:" + node;
    }

    /**
     * At most {@code limit} open waits, the oldest first, as the control port lists them: the
     * flow, the step, the events awaited, the match and the deadline, never the run's values.
     */
    List<ObjectNode> list(int limit) {
        List<ObjectNode> waits = new ArrayList<>();
        for (ExecutionRecord record : runner.listLabelled(ExecutionStatus.RUNNING, LABEL, null,
                null, limit)) {
            JsonNode wait = wait(record.executionId());
            if (wait == null) {
                continue;
            }
            ObjectNode view = MAPPER.createObjectNode();
            view.put("id", record.executionId().value());
            view.put("flow", record.labels().get(FLOW_LABEL));
            view.put("execution", wait.path(ROOT).asString());
            view.put("step", wait.path(STEP).asString());
            view.set("events", wait.path(EVENTS).deepCopy());
            view.put("match", wait.path(MATCH).asString());
            view.put("registeredAt", record.createdAt().toString());
            view.put("deadline", Instant.ofEpochMilli(wait.path(DEADLINE).asLong()).toString());
            waits.add(view);
        }
        return waits;
    }

    /**
     * The number of open waits of {@code flow}, counted up to {@code cap}: waits registered
     * before their flow was labelled on them are not counted.
     */
    int count(String flow, int cap) {
        return runner.listLabelled(ExecutionStatus.RUNNING, FLOW_LABEL, flow, null, cap).size();
    }

    /**
     * Removes up to {@code limit} waits that ended (an event or the timeout came), registered
     * before {@code before}: once ended, a wait only answers a late event or timer, which find
     * nothing either way.
     *
     * @return how many were removed
     */
    int purgeEnded(Instant before, int limit) {
        if (!index.deletes()) {
            return 0;
        }
        int purged = 0;
        for (ExecutionRecord record : runner.listLabelled(ExecutionStatus.COMPLETED, LABEL, null,
                before, limit)) {
            if (runner.purge(record.executionId())) {
                purged++;
            }
        }
        return purged;
    }

    /** The wait records a test can list. */
    List<ExecutionRecord> waits(String value) {
        return index.findByLabel(LABEL, TriggeredExecutions.digest(canonical(value)));
    }
}
