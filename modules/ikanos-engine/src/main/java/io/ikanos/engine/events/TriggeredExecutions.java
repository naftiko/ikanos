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

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;

import io.ikanos.durable.ActionFailedException;
import io.ikanos.durable.ActionOutcome;
import io.ikanos.durable.Command;
import io.ikanos.durable.ExecutionId;
import io.ikanos.durable.ExecutionRequest;
import io.ikanos.durable.ExecutionResult;
import io.ikanos.durable.Failure;
import io.ikanos.durable.Interpreter;
import io.ikanos.durable.NodePath;
import io.ikanos.durable.RetryPolicy;
import io.ikanos.durable.core.ExecutionBusyException;
import io.ikanos.durable.core.JournaledRunner;
import io.ikanos.durable.store.ExecutionIndex;
import io.ikanos.durable.store.ExecutionRecord;
import io.ikanos.durable.store.ExecutionStatus;
import io.ikanos.durable.store.UnleasedQuery;
import io.ikanos.engine.aggregates.AggregateFlow;
import io.ikanos.engine.aggregates.FlowResult;
import io.ikanos.engine.consumes.mcp.InsufficientScopeException;
import io.ikanos.engine.execution.DurableScope;
import io.ikanos.engine.execution.StepOutcomes;
import io.ikanos.engine.observability.TelemetryBootstrap;
import io.ikanos.engine.util.OperationStepExecutor;
import io.ikanos.spec.util.IkanosMappers;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.context.Scope;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The executions that events start (plan item 11): one per flow and event that passes its
 * trigger's {@code when}, started idempotently by key.
 *
 * <p>In a durable mode ({@code memory}, {@code local}, {@code distributed}), the start is an
 * execution of the {@link JournaledRunner} whose ID derives from the flow and the key, recorded
 * with the envelope and the flow's inputs before {@link #start} returns: a second start with the
 * same key finds it and is dropped while the key is kept ({@code keyTtlMs}, counted from the
 * first start); past it, the key starts a new execution, numbered after the last
 * ({@link KeyGenerations}), as often as it comes back. The flow runs
 * as the execution's one action, on a virtual thread, its steps journaled under it, so a restart
 * ({@link #resume}), or another replica once the lease expired ({@link #takeOverPeriodically}),
 * resumes it from its last journaled step. An execution started by another version of the
 * capability is not run by this one, nor woken: {@link OtherVersionRuns} leaves it to the
 * replicas of its version, if the store has any, then fails it with {@code spec-changed}.</p>
 *
 * <p>Under {@code none}, nothing is recorded: the keys seen are kept in memory, at most
 * {@value #MAX_KEYS_IN_MEMORY}, and the flow runs at once, unjournaled, so an event is lost when
 * the process stops.</p>
 *
 * <p>A flow that fails is run again, as a whole, as its source's {@code onFailure.retry} allows
 * (plan item 30): each attempt is an action of the execution ({@code flow}, {@code flow-2}, ...),
 * its steps journaled in a scope of their own, after an in-process delay that a restart does not
 * keep. Past the last attempt the execution fails, and stays as a dead letter
 * ({@link DeadLetters}); under {@code none} the attempts run in the same way, unjournaled, and
 * the event is kept in memory as a dead letter.</p>
 *
 * <p>The executions of an ordered trigger ({@code on.ordered}, plan item 33) run one at a time
 * per lane, the flow and the event's ordering key ({@link OrderedLanes}), in the order they were
 * started, and a restart resumes them in that order. Each is labelled with its lane
 * ({@value #LANE}), so that on a shared store another replica takes a lane over only once no
 * replica runs it: when no unfinished execution of the lane is leased.
 * A new execution whose lane has another unfinished one that this process does not run is left
 * for that takeover, and a replica that finds an execution of its lane taken over
 * gives up the rest of the lane queued behind it. An execution of another version holds its lane
 * until a replica of that version ran it or it is failed: those behind it wait, and those before
 * it run here. One race remains, needing a replica that stalls past its lease: it can still run
 * while another took its lane over.</p>
 */
final class TriggeredExecutions {

    /** Label naming the flow an execution runs, on each triggered execution. */
    static final String TRIGGER = "trigger";

    /** Label naming, by a digest, the lane an execution of an ordered trigger runs in. */
    static final String LANE = "lane";

    /** The older executions of its lane a new ordered execution looks at, at most. */
    static final int LANE_SCAN = 64;

    /** The locks that lanes share, by the hash of their digest. */
    private static final int LANE_GUARDS = 64;

    /** The entry recorded with an execution: {@code event:<namespace>.<flow>}. */
    static final String ENTRY_PREFIX = "event:";

    /** Failure class of an execution started by another version of the capability. */
    static final String SPEC_CHANGED = "spec-changed";

    /** Failure class of an execution whose envelope was never recorded. */
    static final String INCOMPLETE = "incomplete-creation";

    /** Path of the action that runs the flow. */
    static final NodePath FLOW = NodePath.of("flow");

    /** Most keys a start without a journal remembers; the oldest is forgotten first. */
    static final int MAX_KEYS_IN_MEMORY = 100_000;

    /** The slices a delay between attempts is waited in, so a stop is seen soon. */
    static final Duration BACKOFF_SLICE = Duration.ofMillis(200);

    /** Most unfinished executions resumed at once. */
    static final int RESUME_LIMIT = 10_000;

    /** The latest generation of a key, before it is read. */
    private static final long UNREAD = -1;

    static final String EVENT = "event";
    static final String INPUTS = "inputs";

    /** What a stateful trigger's state took in for an execution, recorded with its input. */
    static final String COLLECTED = "collected";

    /**
     * How long the key of a stateful trigger's start is kept: as long as the store keeps the
     * execution, since the key names what its state collected, never a later event.
     */
    static final Duration COLLECTED_TTL = Duration.ofDays(36_500);

    private static final Logger LOGGER = Logger.getLogger(TriggeredExecutions.class.getName());
    private static final ObjectMapper MAPPER = IkanosMappers.json();
    private static final AttributeKey<String> ATTR_EVENT_NAME =
            AttributeKey.stringKey("ikanos.event.name");
    private static final AttributeKey<String> ATTR_EVENT_ID =
            AttributeKey.stringKey("ikanos.event.id");

    private final JournaledRunner runner;
    private final Clock clock;
    /** The latest execution of each key that started several, or {@code null} under {@code none}. */
    private final KeyGenerations generations;
    private final Map<String, FlowTrigger> triggers;
    private final Map<String, RetryPolicy> retries;
    private final DeadLetters deadLetters;
    private final ExecutorService workers;
    private final OrderedLanes lanes;
    /** What other versions of the capability left, or {@code null} under {@code none}. */
    private final OtherVersionRuns otherVersions;
    /** Make a lane's check and dispatch one step with giving the lane up. */
    private final Object[] laneGuards = new Object[LANE_GUARDS];
    private final Map<ExecutionId, Future<?>> running = new ConcurrentHashMap<>();
    /** The unjournaled runs in progress, by flow: what {@code none} knows of its runs. */
    private final Map<String, AtomicInteger> direct = new ConcurrentHashMap<>();
    private final AtomicBoolean draining = new AtomicBoolean();
    private final Map<String, Instant> seen = new LinkedHashMap<>(16, 0.75f, false) {
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Instant> eldest) {
            return size() > MAX_KEYS_IN_MEMORY;
        }
    };
    private volatile ScheduledExecutorService takeovers;
    private volatile boolean sweepFailing;

    /**
     * @param runner the durable runner, or {@code null} under {@code none}
     * @param triggers the triggers, by flow
     */
    TriggeredExecutions(JournaledRunner runner, Clock clock, Map<String, FlowTrigger> triggers) {
        this(runner, clock, triggers, Map.of(), new DeadLetters(runner, clock, java.util.Set.of()));
    }

    /**
     * @param retries the retry policy of the flows each source's events start, by event name;
     *        a single attempt for the others
     * @param deadLetters where an event whose flow failed for good is kept under {@code none}
     */
    TriggeredExecutions(JournaledRunner runner, Clock clock, Map<String, FlowTrigger> triggers,
            Map<String, RetryPolicy> retries, DeadLetters deadLetters) {
        this(runner, clock, triggers, retries, deadLetters,
                Executors.newVirtualThreadPerTaskExecutor());
    }

    TriggeredExecutions(JournaledRunner runner, Clock clock, Map<String, FlowTrigger> triggers,
            Map<String, RetryPolicy> retries, DeadLetters deadLetters, ExecutorService workers) {
        this.runner = runner;
        this.clock = clock;
        this.generations = runner == null ? null : new KeyGenerations(runner.inbox(), clock);
        this.triggers = Map.copyOf(triggers);
        this.retries = Map.copyOf(retries);
        this.deadLetters = deadLetters;
        this.workers = workers;
        this.lanes = new OrderedLanes(workers);
        this.otherVersions = runner == null ? null
                : new OtherVersionRuns(runner, clock, deadLetters, draining::get);
        java.util.Arrays.setAll(laneGuards, i -> new Object());
    }

    private volatile BiConsumer<String, String> onRun = (flow, outcome) -> {
    };

    /**
     * Sets what is told each run of a flow and its outcome: {@code completed}, {@code failed}
     * (after its last attempt) or {@code parked} (an {@code await} step waits).
     */
    void onRun(BiConsumer<String, String> listener) {
        this.onRun = listener;
        if (otherVersions != null) {
            otherVersions.onFailed(flow -> listener.accept(flow, EventOperations.FAILED));
        }
    }

    /** Sets what ends the open waits of a run that failed while it was parked. */
    void onRunEnded(Consumer<ExecutionId> listener) {
        if (otherVersions != null) {
            otherVersions.onEnded(listener);
        }
    }

    /** The attempts of the flows the events of {@code name} start. */
    RetryPolicy retryOf(String name) {
        return retries.getOrDefault(name, RetryPolicy.NONE);
    }

    /** The action that runs attempt {@code attempt} of the flow: {@code flow}, {@code flow-2}. */
    static NodePath attemptPath(int attempt) {
        return attempt == 1 ? FLOW : NodePath.of(FLOW.value() + "-" + attempt);
    }

    /** The attempt an action of {@link #attemptPath} runs. */
    static int attemptOf(NodePath path) {
        String value = path.value();
        return value.equals(FLOW.value()) ? 1
                : Integer.parseInt(value.substring(FLOW.value().length() + 1));
    }

    /**
     * Runs the flow's attempts, one action each, until one succeeds or {@code maxAttempts} have
     * failed: the last failure, naming the attempts, ends the execution.
     */
    static Interpreter interpreter(int maxAttempts) {
        return view -> {
            for (int attempt = 1;; attempt++) {
                NodePath path = attemptPath(attempt);
                Optional<ActionOutcome> outcome = view.outcome(path);
                if (outcome.isEmpty()) {
                    return List.of(new Command.ScheduleAction(path, path.value(), null));
                }
                if (outcome.get() instanceof ActionOutcome.Succeeded succeeded) {
                    return List.of(new Command.Complete(succeeded.value()));
                }
                Failure failure = ((ActionOutcome.Failed) outcome.get()).failure();
                if (attempt >= maxAttempts) {
                    return List.of(new Command.Fail(attempt == 1 ? failure
                            : new Failure(failure.errorClass(), "After " + attempt
                                    + " attempts: " + failure.message())));
                }
            }
        };
    }

    /** Whether starts are recorded before they are acknowledged. */
    boolean isDurable() {
        return runner != null;
    }

    /**
     * Starts the trigger's flow for an event, unless its key started one within the key's
     * lifetime. In a durable mode the start is recorded when this returns.
     *
     * @param checked whether the event comes from a source a cursor re-reads (the event log, a
     *        polled or an upstream MCP source) rather than one that pushes it (a webhook)
     * @return whether an execution was started
     */
    boolean start(FlowTrigger trigger, EventEnvelope event, boolean checked) {
        return start(trigger, event, checked, null);
    }

    /**
     * Starts the trigger's flow for an event of the event log, as {@link #start} does, unless its
     * key was kept when the event was recorded: the log is read again after a restart, and by
     * each replica, and an event dropped as a repeat stays one however late it is read.
     */
    boolean startLogged(FlowTrigger trigger, EventEnvelope event, Instant recordedAt) {
        return start(trigger, event, true, recordedAt);
    }

    private boolean start(FlowTrigger trigger, EventEnvelope event, boolean checked,
            Instant recordedAt) {
        if (draining.get()) {
            throw new IllegalStateException("The capability is stopping: no execution starts");
        }
        String key = trigger.key(event);
        Duration ttl = trigger.keyTtl(checked);
        Map<String, Object> inputs = trigger.inputs(event);
        String lane = trigger.lane(event);
        if (runner == null) {
            return startDirect(trigger, key, ttl, event, inputs, lane);
        }
        return startRecorded(trigger, key, ttl, event, inputs, lane, List.of(), recordedAt);
    }

    /**
     * Starts the flow of a stateful trigger once for {@code key}, which identifies what its
     * state collected (a window, a correlation, a period), whenever asked again: a repeat is
     * dropped for as long as the store keeps the execution. Recorded when this returns.
     *
     * @param event the envelope recorded with the execution: one the state built, or the event
     *        that started it
     * @param inputs the flow's inputs, already read from what the state collected
     * @param collected what the state took in for this start, recorded with it so that a repeat
     *        can find it ({@link #collected})
     * @return whether an execution was started
     */
    boolean startCollected(FlowTrigger trigger, String key, EventEnvelope event,
            Map<String, Object> inputs, List<String> collected) {
        if (draining.get()) {
            throw new IllegalStateException("The capability is stopping: no execution starts");
        }
        if (runner == null) {
            throw new IllegalStateException("A stateful trigger needs a durability store");
        }
        return startRecorded(trigger, key, COLLECTED_TTL, event, inputs, trigger.lane(event),
                collected);
    }

    /**
     * What the execution {@link #startCollected} started for {@code key} recorded it collected;
     * empty when there is none, or it recorded nothing.
     */
    List<String> collected(FlowTrigger trigger, String key) {
        if (runner == null) {
            return List.of();
        }
        JsonNode input = runner.input(new ExecutionId(baseId(trigger.ref(), key)))
                .map(JsonNode.class::cast).orElse(null);
        List<String> collected = new ArrayList<>();
        if (input != null) {
            input.path(COLLECTED).forEach(path -> collected.add(path.asString()));
        }
        return collected;
    }

    private boolean startRecorded(FlowTrigger trigger, String key, Duration ttl,
            EventEnvelope event, Map<String, Object> inputs, String lane,
            List<String> collected) {
        return startRecorded(trigger, key, ttl, event, inputs, lane, collected, null);
    }

    /**
     * @param recordedAt when the event was recorded in the event log, the time at which its key
     *        is looked at, or {@code null} for now
     */
    private boolean startRecorded(FlowTrigger trigger, String key, Duration ttl,
            EventEnvelope event, Map<String, Object> inputs, String lane,
            List<String> collected, Instant recordedAt) {
        ObjectNode input = MAPPER.createObjectNode();
        input.set(EVENT, event.toJson());
        input.set(INPUTS, MAPPER.valueToTree(inputs));
        if (!collected.isEmpty()) {
            input.set(COLLECTED, MAPPER.valueToTree(collected));
        }
        String base = baseId(trigger.ref(), key);
        // The latest generation recorded for the key, read once the first does not decide
        long latest = UNREAD;
        for (long generation = 1;; generation = Math.max(generation + 1, latest)) {
            ExecutionId id = new ExecutionId(generation == 1 ? base : base + "~" + generation);
            // A repeat of an execution fully recorded is decided without its lock: while the
            // flow runs, its run holds the lock (and, on a shared store, the lease), so a start
            // would wait for the flow to end, or fail on another replica, rather than drop the
            // repeat
            Optional<ExecutionRecord> recorded = runner.record(id);
            boolean complete = recorded.isPresent() && runner.input(id).isPresent();
            if (complete && recorded.get().createdAt().plus(ttl)
                    .isAfter(recordedAt == null ? clock.instant() : recordedAt)) {
                if (latest != UNREAD && generation > latest) {
                    // Its start stopped before its number was recorded
                    recordGeneration(trigger, base, generation);
                }
                return false;
            }
            if (latest == UNREAD) {
                latest = generations.latest(base);
            }
            if (complete || generation < latest
                    || generation == latest && recorded.isEmpty()) {
                // Its key is no longer kept, or a later generation started, or retention removed
                // it: an ID that started once is never started again
                continue;
            }
            if (generation - 1 > latest) {
                // The one before started, and its number is not recorded: the first, or one whose
                // process stopped. Recorded now, and failing the start when it cannot be, so the
                // number is one behind at most, and the one before is never started again once
                // retention removes it
                latest = generation - 1;
                generations.record(base, latest);
            }
            boolean started;
            boolean busy = false;
            try {
                started = runner.start(ExecutionRequest.of(id, input),
                        ENTRY_PREFIX + trigger.ref(), labels(trigger, event, lane));
            } catch (ExecutionBusyException e) {
                // Another replica holds it: decided below from what it recorded
                started = false;
                busy = true;
            }
            if (started) {
                submitInLane(id, trigger, lane);
                // Last, and never failing the start, which is recorded: the next one looks one
                // further, and records it
                recordGeneration(trigger, base, generation);
                return true;
            }
            Optional<ExecutionRecord> record = runner.record(id);
            if (record.isEmpty() && busy) {
                // Leased by another replica's start that has not indexed it yet
                throw new IllegalStateException("The start of flow '" + trigger.ref()
                        + "' for this event is in progress elsewhere; try again later");
            }
            if (record.isEmpty()) {
                // Removed since, by retention: its key is no longer kept, and the next
                // generation starts
                continue;
            }
            Instant created = record.get().createdAt();
            Instant now = clock.instant();
            if (runner.input(id).isEmpty()) {
                // A start cut short before its envelope was recorded, which was never
                // acknowledged: the redelivery starts the next one. While that start may still
                // be in progress on another replica, this one fails, so the upstream redelivers
                // (or the follower reads the event again) rather than the event being taken
                // for a repeat and lost.
                if (created.plus(runner.leaseFor()).isAfter(now)) {
                    throw new IllegalStateException("The start of flow '" + trigger.ref()
                            + "' for this event is in progress elsewhere; try again later");
                }
                continue;
            }
            if (created.plus(ttl).isAfter(recordedAt == null ? now : recordedAt)) {
                return false;
            }
        }
    }

    /** Records the latest generation of a key; the first is found without it. */
    private void recordGeneration(FlowTrigger trigger, String base, long generation) {
        if (generation == 1) {
            return;
        }
        try {
            generations.record(base, generation);
        } catch (RuntimeException e) {
            LOGGER.log(Level.WARNING, "The number of the last start of flow '" + trigger.ref()
                    + "' for a key could not be recorded; the next one looks for it", e);
        }
    }

    /**
     * Removes the numbers of the key generations that a later one replaced, which nothing reads.
     *
     * @return how many were removed
     */
    long purgeGenerations() {
        return generations == null ? 0 : generations.purge(clock.instant());
    }

    /** The ID of the first execution of a key: the flow and a digest of the key. */
    static String baseId(String ref, String key) {
        String flow = ref.length() <= 150 ? ref : digest(ref);
        return "on:" + flow + ":" + digest(key);
    }

    private boolean startDirect(FlowTrigger trigger, String key, Duration ttl,
            EventEnvelope event, Map<String, Object> inputs, String lane) {
        String remembered = trigger.ref() + "\n" + key;
        Instant now = clock.instant();
        synchronized (seen) {
            Instant expires = seen.get(remembered);
            if (expires != null && expires.isAfter(now)) {
                return false;
            }
            seen.put(remembered, now.plus(ttl));
        }
        // Tracked like a journaled run, so drain waits for it
        ExecutionId id = new ExecutionId("direct:" + java.util.UUID.randomUUID());
        AtomicInteger inProgress = direct.computeIfAbsent(trigger.ref(),
                ref -> new AtomicInteger());
        FutureTask<Void> task = new FutureTask<>(() -> {
            try {
                runAttempts(trigger, event, inputs);
            } finally {
                running.remove(id);
                inProgress.decrementAndGet();
            }
            return null;
        });
        running.put(id, task);
        // Counted before it is dispatched: a schedule that asks next finds its run going
        inProgress.incrementAndGet();
        try {
            dispatch(lane, task);
        } catch (RuntimeException e) {
            running.remove(id, task);
            inProgress.decrementAndGet();
            throw e;
        }
        return true;
    }

    /**
     * Whether an execution of the flow {@code ref} is still going, which a schedule's
     * {@code overlap} asks before it fires: one that runs, waits for its next attempt or is
     * parked on an {@code await} step. Journaled executions are read from the store, so every
     * replica's count; under {@code none}, only the runs of this process are known.
     */
    boolean isRunning(String ref) {
        if (runner == null) {
            AtomicInteger inProgress = direct.get(ref);
            return inProgress != null && inProgress.get() > 0;
        }
        return !runner.listLabelled(ExecutionStatus.RUNNING, TRIGGER, ref, null, 1).isEmpty()
                || !runner.listLabelled(ExecutionStatus.SUSPENDED, TRIGGER, ref, null, 1)
                        .isEmpty();
    }

    /** Runs a task at once, or in its lane behind the ones started before it. */
    private void dispatch(String lane, FutureTask<Void> task) {
        if (lane == null) {
            workers.execute(task);
        } else {
            lanes.execute(lane, task);
        }
    }

    /**
     * Runs the flow under {@code none}, as many times as its source's retry policy allows, and
     * keeps the event as a dead letter when the last attempt fails.
     */
    private void runAttempts(FlowTrigger trigger, EventEnvelope event,
            Map<String, Object> inputs) throws InterruptedException {
        RetryPolicy policy = retryOf(event.name());
        for (int attempt = 1; attempt <= policy.maxAttempts(); attempt++) {
            if (!backoff(policy, attempt)) {
                return;
            }
            try {
                runFlow(trigger, event, inputs);
                onRun.accept(trigger.ref(), EventOperations.COMPLETED);
                return;
            } catch (Exception e) {
                if (attempt == policy.maxAttempts()) {
                    onRun.accept(trigger.ref(), EventOperations.FAILED);
                }
                LOGGER.log(Level.WARNING, "Flow '" + trigger.ref() + "' failed for event '"
                        + event.eventId() + "' of '" + event.name() + "' (attempt " + attempt
                        + " of " + policy.maxAttempts() + ")", e);
                if (attempt == policy.maxAttempts() && deadLetters.keeps(event.name())) {
                    deadLetters.flow(trigger.ref(), event, MAPPER.valueToTree(inputs),
                            new Failure(e.getClass().getSimpleName(), "After " + attempt
                                    + (attempt == 1 ? " attempt: " : " attempts: ")
                                    + (e.getMessage() == null ? "" : e.getMessage())));
                }
            }
        }
    }

    /**
     * The labels of an execution of {@code trigger}: the flow, the event's source when it keeps
     * dead letters, so that the store lists the failed ones that are dead letters alone, and the
     * lane of an ordered trigger.
     */
    private Map<String, String> labels(FlowTrigger trigger, EventEnvelope event, String lane) {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put(TRIGGER, trigger.ref());
        if (deadLetters.keeps(event.name())) {
            labels.put(DeadLetters.LABEL, event.name());
        }
        if (lane != null) {
            labels.put(LANE, digest(lane));
        }
        return Map.copyOf(labels);
    }

    /**
     * Waits the delay before attempt {@code attempt}, in slices, so a stop is not held up.
     *
     * @return {@code false} when the capability started stopping meanwhile
     */
    private boolean backoff(RetryPolicy policy, int attempt) throws InterruptedException {
        long nanos = policy.backoffBefore(attempt).toNanos();
        long deadline = System.nanoTime() + nanos;
        while (!draining.get()) {
            long left = deadline - System.nanoTime();
            if (left <= 0) {
                return true;
            }
            TimeUnit.NANOSECONDS.sleep(Math.min(left, BACKOFF_SLICE.toNanos()));
        }
        return false;
    }

    /**
     * Replays a flow that failed for good: a new execution of the trigger with the event and
     * inputs of the failed one ({@code <id>~r1}), or under {@code none} a new run of the flow.
     * A dead letter is replayed once; a replay that fails is a dead letter of its own.
     *
     * @return the ID of the execution started
     * @throws IllegalArgumentException when the flow is no longer triggered
     * @throws DeadLetters.AlreadyReplayed when it was replayed already
     */
    String replay(DeadLetters.Entry entry) {
        if (draining.get()) {
            throw new IllegalStateException("The capability is stopping: no execution starts");
        }
        FlowTrigger trigger = triggers.get(entry.where());
        if (trigger == null || entry.event() == null) {
            throw new IllegalArgumentException("Flow '" + entry.where() + "' is not started by"
                    + " events any more");
        }
        EventEnvelope event = EventEnvelope.fromJson(entry.event());
        @SuppressWarnings("unchecked")
        Map<String, Object> inputs = entry.inputs() == null ? Map.of()
                : MAPPER.convertValue(entry.inputs(), Map.class);
        String lane = trigger.lane(event);
        if (runner == null) {
            deadLetters.retire(entry.id());
            ExecutionId id = new ExecutionId("direct:" + java.util.UUID.randomUUID());
            FutureTask<Void> task = new FutureTask<>(() -> {
                try {
                    runAttempts(trigger, event, inputs);
                } finally {
                    running.remove(id);
                }
                return null;
            });
            running.put(id, task);
            dispatch(lane, task);
            return id.value();
        }
        ObjectNode input = MAPPER.createObjectNode();
        input.set(EVENT, event.toJson());
        input.set(INPUTS, MAPPER.valueToTree(inputs));
        ExecutionId id = DeadLetters.replayOf(entry.id());
        if (!runner.start(ExecutionRequest.of(id, input), ENTRY_PREFIX + trigger.ref(),
                labels(trigger, event, lane))) {
            throw new DeadLetters.AlreadyReplayed(entry.id());
        }
        submitInLane(id, trigger, lane);
        return id.value();
    }

    /**
     * Starts again the unfinished executions this process can run: on a store of one process,
     * every one; on a shared store, those whose lease expired. Before that, fails those of
     * another version that no process can go on with ({@link OtherVersionRuns#sweep}).
     *
     * @return the number started again
     */
    int resume() {
        if (runner == null || draining.get()) {
            return 0;
        }
        otherVersions.sweep();
        // This version's alone, so those of another, left where they are, never take their place
        List<ExecutionRecord> unfinished = runner.listUnowned(UnleasedQuery
                .of(ExecutionStatus.RUNNING, TRIGGER).ofSpec(runner.specDigest()), RESUME_LIMIT);
        if (runner.isShared()) {
            unfinished = freeLanes(unfinished);
        }
        int resumed = wakeArrived();
        for (ExecutionRecord record : unfinished) {
            try {
                if (restart(record)) {
                    resumed++;
                }
            } catch (ExecutionBusyException e) {
                // Another replica runs it
            }
        }
        return resumed;
    }

    /**
     * Fails again the runs of another version that could not be at the start, on a store of one
     * process. Does nothing on a shared store, which each {@link #resume} sweeps.
     */
    void retryOtherVersions() {
        if (runner != null && !runner.isShared() && !draining.get()) {
            otherVersions.retry();
        }
    }

    /**
     * Of the unowned executions of this version on a shared store, oldest first, those this
     * replica may run: an unordered one, or one of a lane that no replica runs, which is when
     * every unfinished execution of the lane is unowned (of a longer lane, the oldest
     * {@value #LANE_SCAN} and one more looked at: those a replica runs first), up to the lane's
     * first execution of another version, which has to end before those behind it. A lane one of
     * whose executions another replica runs is left to it, with the executions waiting there.
     */
    private List<ExecutionRecord> freeLanes(List<ExecutionRecord> unowned) {
        Map<String, Predicate<ExecutionRecord>> free = new java.util.HashMap<>();
        List<ExecutionRecord> runnable = new ArrayList<>();
        for (ExecutionRecord record : unowned) {
            String lane = record.labels().get(LANE);
            if (lane == null || free.computeIfAbsent(lane, this::freeIn).test(record)) {
                runnable.add(record);
            }
        }
        return runnable;
    }

    /** Which executions of a lane this replica may run now, all of them unowned. */
    private Predicate<ExecutionRecord> freeIn(String lane) {
        UnleasedQuery query = UnleasedQuery.of(ExecutionStatus.RUNNING, LANE).labelled(lane);
        List<ExecutionRecord> all = runner.listLabelled(ExecutionStatus.RUNNING, LANE, lane,
                null, LANE_SCAN + 1);
        java.util.Set<ExecutionId> ids = new java.util.HashSet<>();
        runner.listUnowned(query, LANE_SCAN + 1).forEach(each -> ids.add(each.executionId()));
        if (!all.stream().allMatch(each -> ids.contains(each.executionId()))) {
            return each -> false;
        }
        List<ExecutionRecord> others = runner.listUnowned(
                query.ofOtherSpecs(runner.specDigest()), 1);
        return each -> others.isEmpty()
                || ExecutionIndex.OLDEST_FIRST.compare(each, others.get(0)) < 0;
    }

    /**
     * Every lease period, on a shared store, starts again the executions of replicas that
     * stopped. Does nothing on a store of one process.
     */
    void takeOverPeriodically() {
        if (runner == null || !runner.isShared() || draining.get()) {
            return;
        }
        synchronized (this) {
            if (takeovers != null) {
                return;
            }
            takeovers = Executors.newSingleThreadScheduledExecutor(task -> {
                Thread thread = new Thread(task, "ikanos-trigger-takeover");
                thread.setDaemon(true);
                return thread;
            });
        }
        long period = runner.leaseFor().toMillis();
        takeovers.scheduleWithFixedDelay(() -> {
            try {
                resume();
                sweepFailing = false;
            } catch (RuntimeException e) {
                if (!sweepFailing) {
                    sweepFailing = true;
                    LOGGER.log(Level.WARNING, "The takeover sweep of triggered executions failed: "
                            + e + ". Retrying every " + period + " ms", e);
                }
            }
        }, period, period, TimeUnit.MILLISECONDS);
    }

    private boolean restart(ExecutionRecord record) {
        ExecutionId id = record.executionId();
        if (isRunning(id)) {
            return false;
        }
        FlowTrigger trigger = triggers.get(record.labels().get(TRIGGER));
        if (runner.input(id).isEmpty()) {
            // Decided again under the execution's lock: a delivery accepted since the listeners
            // opened may be recording its envelope right now, and is not failed once it has
            runner.failIf(id, ExecutionStatus.RUNNING, view -> runner.input(id).isEmpty(),
                    new Failure(INCOMPLETE,
                            "The execution was not fully recorded before the process stopped"));
            return false;
        }
        if (trigger == null) {
            // Not expected of this version, whose triggers are those that started it
            otherVersions.fail(record);
            return false;
        }
        String lane = null;
        if (trigger.isOrdered()) {
            JsonNode input = runner.input(id).map(JsonNode.class::cast).orElse(null);
            try {
                lane = trigger.lane(EventEnvelope.fromJson(input == null ? null
                        : input.get(EVENT)));
            } catch (IllegalArgumentException e) {
                // Its envelope does not read: it fails in its run, without holding a lane
            }
        }
        submit(id, trigger, lane);
        return true;
    }

    private boolean isRunning(ExecutionId id) {
        Future<?> future = running.get(id);
        return future != null && !future.isDone();
    }

    /**
     * Runs a new execution, unless, on a shared store, its lane has another unfinished execution
     * that this process does not run: another replica runs the lane, or it is waiting to be
     * taken over. The execution then stays unowned, and the replica that takes the lane over runs
     * it in order ({@link #freeLanes}). Each replica records its execution before it looks, so
     * of two replicas starting the same lane at once, at least one sees the other's and waits.
     */
    private void submitInLane(ExecutionId id, FlowTrigger trigger, String lane) {
        if (lane == null || !runner.isShared()) {
            submit(id, trigger, lane);
            return;
        }
        // With yieldLane: a lane given up is never queued to again in between
        synchronized (laneGuard(lane)) {
            if (!othersElsewhere(id, digest(lane))) {
                submit(id, trigger, lane);
            }
        }
    }

    /**
     * Whether the lane has an unfinished execution other than {@code id}, older or newer, that
     * this process does not run or queue. Past {@value #LANE_SCAN} of them, all its own, it
     * counts as having one, so the execution waits for the takeover rather than risk running
     * out of order.
     */
    private boolean othersElsewhere(ExecutionId id, String laneLabel) {
        List<ExecutionRecord> lane = runner.listLabelled(ExecutionStatus.RUNNING, LANE,
                laneLabel, null, LANE_SCAN + 1);
        return lane.size() > LANE_SCAN || lane.stream()
                .anyMatch(record -> !record.executionId().equals(id)
                        && !running.containsKey(record.executionId()));
    }

    /**
     * Gives a lane up to the replica that runs or took over its execution {@code id}: that one,
     * and the executions queued here behind it, are no longer this process's, so they stay
     * unowned for that replica's takeover rather than run beside it.
     */
    private void yieldLane(ExecutionId id, String lane) {
        synchronized (laneGuard(lane)) {
            running.remove(id);
            for (Runnable task : lanes.drop(lane)) {
                if (task instanceof FutureTask<?> future) {
                    future.cancel(false);
                    running.values().removeIf(each -> each == future);
                }
            }
        }
    }

    /** The lock of a lane: only a start and a yield of the same lane exclude each other. */
    private Object laneGuard(String lane) {
        return laneGuards[Math.floorMod(lane.hashCode(), LANE_GUARDS)];
    }

    private void submit(ExecutionId id, FlowTrigger trigger, String lane) {
        FutureTask<Void> task = new FutureTask<>(() -> {
            DurableScope.Parked parked = null;
            try {
                RetryPolicy policy = runner.input(id).map(JsonNode.class::cast)
                        .map(input -> input.path(EVENT).path(io.ikanos.validation.EventExpressions.NAME).asString(""))
                        .map(this::retryOf).orElse(RetryPolicy.NONE);
                ExecutionResult result = runner.run(ExecutionRequest.of(id, null),
                        interpreter(policy.maxAttempts()),
                        request -> execute(id, trigger, policy, attemptOf(request.path())));
                if (result instanceof ExecutionResult.Completed) {
                    onRun.accept(trigger.ref(), EventOperations.COMPLETED);
                } else if (result instanceof ExecutionResult.Failed) {
                    onRun.accept(trigger.ref(), EventOperations.FAILED);
                    if (runner.record(id).map(record -> record.labels()
                            .containsKey(DeadLetters.LABEL)).orElse(false)) {
                        deadLetters.kept(trigger.ref());
                    }
                }
            } catch (ExecutionBusyException | DurableScope.Superseded e) {
                // Another replica runs it, or took it over: the rest of its lane goes there too
                if (lane != null) {
                    yieldLane(id, lane);
                }
            } catch (DurableScope.Parked e) {
                parked = e;
                onRun.accept(trigger.ref(), EventOperations.PARKED);
            } finally {
                running.remove(id);
            }
            if (parked != null) {
                park(id, parked.steps(), trigger, lane);
            }
            return null;
        });
        running.put(id, task);
        try {
            dispatch(lane, task);
        } catch (RuntimeException e) {
            running.remove(id, task);
            throw e;
        }
    }

    /**
     * Parks an execution whose steps wait for an event: {@code SUSPENDED}, so no resume or
     * takeover runs it again until an event or a timeout wakes it. Something that arrived while
     * it was being parked, whose wake found it still running, runs it again at once.
     */
    private void park(ExecutionId id, ExecutionId steps, FlowTrigger trigger, String lane) {
        if (!runner.compareAndSetStatus(id, ExecutionStatus.RUNNING,
                ExecutionStatus.SUSPENDED)) {
            return;
        }
        if (runner.hasPendingUpdates(steps) && runner.compareAndSetStatus(id,
                ExecutionStatus.SUSPENDED, ExecutionStatus.RUNNING)) {
            submit(id, trigger, lane);
        }
    }

    /**
     * Wakes a parked execution once something arrived for its steps: runs it again, on this
     * replica, unless it is not parked (still being parked, which then sees what arrived, or
     * already woken). One of another version stays parked, with what arrived, for a replica of
     * that version ({@link #wakeArrived}); on a store of one process, where none can come, it is
     * failed.
     *
     * @return whether it was woken here
     */
    boolean wake(ExecutionId id) {
        if (runner == null || draining.get()) {
            // Stopping: left parked, the next start finds what arrived (wakeArrived)
            return false;
        }
        Optional<ExecutionRecord> record = runner.record(id)
                .filter(parked -> parked.status() == ExecutionStatus.SUSPENDED);
        if (record.isEmpty()) {
            return false;
        }
        // Decided before its status changes: undone after, a wake could leave it running nowhere
        if (otherVersions.isOther(record.get())) {
            if (!runner.isShared()) {
                otherVersions.fail(record.get());
            }
            return false;
        }
        if (!runner.compareAndSetStatus(id, ExecutionStatus.SUSPENDED,
                ExecutionStatus.RUNNING)) {
            return false;
        }
        try {
            return restart(record.get());
        } catch (ExecutionBusyException e) {
            return false;
        }
    }

    /**
     * Wakes the parked executions of this version something arrived for that were not woken, as
     * when a replica of another version delivered it, or a process
     * stopped between delivering an event to a wait and waking its execution. A wait marks the
     * flow's execution before it delivers to its steps (AwaitedEvents#resolve), so the parked
     * executions with an update are those: a store that sees its inbox from its index filters
     * them before the limit, however many others are parked; another lists them all and each
     * is checked here.
     *
     * @return the number woken
     */
    int wakeArrived() {
        if (runner == null || draining.get()) {
            return 0;
        }
        int woken = 0;
        for (ExecutionRecord parked : runner.listUnowned(UnleasedQuery
                .of(ExecutionStatus.SUSPENDED, TRIGGER).ofSpec(runner.specDigest())
                .havingUpdates(), RESUME_LIMIT)) {
            if (runner.hasPendingUpdates(parked.executionId()) && wake(parked.executionId())) {
                woken++;
            }
        }
        return woken;
    }

    private Object execute(ExecutionId id, FlowTrigger trigger, RetryPolicy policy, int attempt)
            throws Exception {
        // An attempt run again, as when its flow wakes from an await, waited its delay already:
        // its steps' execution exists once it started one. A flow that is a single call has no
        // such execution, unless it calls an MCP tool or a flow with steps (DurableScope.steps),
        // so an attempt cut short during the call waits its delay again; it never wakes from an
        // await, which is a step
        boolean started = attempt > 1
                && runner.status(DurableScope.steps(id, attempt)).isPresent();
        if (!started && !backoff(policy, attempt)) {
            // Stopping: no outcome is journaled, the next process runs this attempt
            throw new DurableScope.Stopped();
        }
        JsonNode input = runner.input(id).map(JsonNode.class::cast).orElseThrow(
                () -> new IllegalStateException("Execution " + id + " has no recorded input"));
        EventEnvelope event = EventEnvelope.fromJson(input.get(EVENT));
        @SuppressWarnings("unchecked")
        Map<String, Object> inputs = input.hasNonNull(INPUTS)
                ? MAPPER.convertValue(input.get(INPUTS), Map.class) : Map.of();
        try {
            return DurableScope.with(runner, id, attempt, draining::get,
                    () -> runFlow(trigger, event, inputs));
        } catch (Exception e) {
            throw new ActionFailedException(new Failure(e.getClass().getSimpleName(),
                    e.getMessage() == null ? "" : e.getMessage()), e);
        }
    }

    /**
     * Runs the flow with its inputs, in a span that continues the event's trace, and returns
     * its mapped output, or {@code null} when it has none. The upstream error that a flow with a
     * single {@code call} returns for its caller to answer (#879) has no one to be answered to
     * here, so it fails the run as a failed step does (#1625).
     */
    JsonNode runFlow(FlowTrigger trigger, EventEnvelope event, Map<String, Object> inputs)
            throws Exception {
        TelemetryBootstrap telemetry = TelemetryBootstrap.get();
        Span span = telemetry.isEnabled()
                ? telemetry.getTracer().spanBuilder("event.trigger")
                        .setParent(EventTrace.extract(event.trace()))
                        .setSpanKind(SpanKind.CONSUMER)
                        .setAttribute(TelemetryBootstrap.ATTR_AGGREGATE_REF, trigger.ref())
                        .setAttribute(ATTR_EVENT_NAME, event.name())
                        .setAttribute(ATTR_EVENT_ID, event.eventId())
                        .startSpan()
                : Span.getInvalid();
        try (Scope scope = span.makeCurrent()) {
            FlowResult result = runToSuccess(trigger.flow(), inputs);
            if (result == null) {
                return null;
            }
            if (result.mockOutput != null) {
                return result.mockOutput;
            }
            return result.mappedOutput == null ? null : MAPPER.readTree(result.mappedOutput);
        } catch (Exception e) {
            TelemetryBootstrap.recordError(span, e);
            throw e;
        } finally {
            TelemetryBootstrap.endSpan(span);
        }
    }

    /**
     * Runs the flow and releases what its last call returned, failing when that is the error of
     * a single {@code call}. An adapter that reports an error by throwing, such as the MCP one,
     * may quote the upstream in its message, which a dead letter shows: the failure then names
     * the operation and the outcome only, with the exception as its cause, as a step's does.
     */
    private static FlowResult runToSuccess(AggregateFlow flow, Map<String, Object> inputs)
            throws Exception {
        FlowResult result;
        try {
            result = flow.execute(new LinkedHashMap<>(inputs));
        } catch (Exception e) {
            // The exception itself, not its causes: a cause that reports an outcome is that of a
            // step of the flow this one calls, whose failure does not quote the upstream
            String outcome = flow.isSingleCall() && e instanceof StepOutcomes.Reported
                    ? StepOutcomes.reportedBy(e) : null;
            if (outcome == null || e instanceof InsufficientScopeException) {
                // Another failure, or one that says what to grant and nothing of the upstream's
                throw e;
            }
            throw new IllegalStateException("Call to '" + flow.getCall().getOperation()
                    + "' failed (outcome: " + outcome + ")", e);
        }
        if (result == null || result.lastResult == null) {
            return result;
        }
        if (flow.isSingleCall()) {
            // Releases the result it fails on
            OperationStepExecutor.failCallIfUnsuccessful(flow.getCall().getOperation(),
                    result.lastResult);
        }
        result.lastResult.release();
        return result;
    }

    /**
     * Stops starting executions and waits at most {@code timeout} for those running: each
     * finishes the step in flight, journals it and stops, to be resumed by the next process.
     * Under {@code none}, a flow has no journal to stop at: it is waited for until it ends or
     * the timeout passes, and is lost if still running then.
     *
     * @return the number still running when the timeout passed
     */
    int drain(Duration timeout) {
        draining.set(true);
        ScheduledExecutorService sweeping = takeovers;
        if (sweeping != null) {
            sweeping.shutdownNow();
        }
        long deadline = System.nanoTime() + timeout.toNanos();
        for (Future<?> task : new ArrayList<>(running.values())) {
            try {
                task.get(Math.max(deadline - System.nanoTime(), 0), TimeUnit.NANOSECONDS);
            } catch (TimeoutException e) {
                break;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (ExecutionException | java.util.concurrent.CancellationException e) {
                // Ended either way
            }
        }
        workers.shutdown();
        return (int) running.values().stream().filter(task -> !task.isDone()).count();
    }

    /** The number of executions running in this process, for the tests. */
    int runningCount() {
        return (int) running.values().stream().filter(task -> !task.isDone()).count();
    }

    static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)), 0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required of every Java platform", e);
        }
    }
}
