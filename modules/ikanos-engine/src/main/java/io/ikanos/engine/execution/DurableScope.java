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
package io.ikanos.engine.execution;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.function.BooleanSupplier;

import io.ikanos.durable.ExecutionId;
import io.ikanos.durable.NodePath;
import io.ikanos.durable.core.JournaledRunner;
import io.ikanos.durable.store.EventRecord;

/**
 * Where the step runs of the current work are journaled, step by step.
 *
 * <p>Outside a scope, steps run on the {@code DirectRunner} and keep nothing, which is what every
 * synchronous call does. Inside one, opened for an MCP task, each sequence of steps runs on the
 * {@link JournaledRunner} as an execution of its own, so a step that already has an outcome is
 * restored from the journal instead of running again.</p>
 *
 * <p>Execution IDs follow the call structure, never a counter: the task's steps run as
 * {@code <root>/steps}, and the steps of a flow called by step {@code s} run as
 * {@code <parent execution>/<path of s>}. A replay that restores step {@code s} without running
 * it therefore cannot shift the IDs of the flows called after it. The scope is carried by the
 * thread running each action, so it holds whichever thread the runner runs an action on.</p>
 *
 * <p>Nesting lengthens those IDs with every call. Once one would exceed {@link #MAX_ID_LENGTH},
 * it is replaced by {@code <root>/~<SHA-256 of the full ID>}: as stable as the full ID, so a
 * replay finds the same run, and short enough for a store column of 255 characters together
 * with the {@code #n} suffix of {@link #nextExecutionId()}.</p>
 *
 * <p>A flow run again as a whole, as an event's flow is after a failed attempt, runs its steps in
 * a scope of its own ({@code <root>/steps@<attempt>}), since the steps of the failed attempt keep
 * their outcomes. Each scope also carries the IDs of the first attempt, which
 * {@link #actionKey()} gives, so a step keeps its key across attempts, and an event it emits
 * keeps its ID.</p>
 */
public final class DurableScope {

    private static final ThreadLocal<DurableScope> CURRENT = new ThreadLocal<>();

    /** The longest execution ID a scope gives a run, before its {@code #n} suffix. */
    static final int MAX_ID_LENGTH = 200;

    /**
     * Thrown before an action starts once the scope is stopping: an {@link Error}, so no action
     * failure is journaled and the execution stays unfinished, to be resumed by the next process.
     */
    public static final class Stopped extends Error {
        private static final long serialVersionUID = 1L;

        public Stopped() {
            super("Stopped before the next action: the process is shutting down");
        }
    }

    /**
     * Thrown when a nested run finds that another replica owns its execution now, as when that
     * replica took the task over while this one stalled: an {@link Error}, like {@link Stopped},
     * so no action failure is journaled on the enclosing executions, which the other replica
     * carries on.
     */
    public static final class Superseded extends Error {
        private static final long serialVersionUID = 1L;

        public Superseded(RuntimeException cause) {
            super("Another replica runs this execution now", cause, false, false);
        }
    }

    /**
     * Thrown once the steps of a flow wait for an event (an {@code await} step): an
     * {@link Error}, like {@link Stopped}, so no outcome is journaled for the action that runs
     * the flow, and the execution is parked until the event, or the wait's timeout, wakes it.
     */
    public static final class Parked extends Error {
        private static final long serialVersionUID = 1L;
        private final transient ExecutionId steps;

        public Parked(ExecutionId steps) {
            super("Waiting for an event", null, false, false);
            this.steps = steps;
        }

        /** The execution of the steps that wait, where the event is delivered. */
        public ExecutionId steps() {
            return steps;
        }
    }

    /**
     * Where the action in progress runs: the execution the scope belongs to, and the execution
     * and path of the action.
     */
    public record Position(ExecutionId root, ExecutionId execution, NodePath path) {
    }

    private final JournaledRunner runner;
    private final ExecutionId root;
    private final ExecutionId next;
    /** What {@link #next} is in the first attempt of the work: the action key it gives. */
    private final String key;
    private final BooleanSupplier stopping;
    /** The execution and path of the action this scope runs the step runs of, if any. */
    private ExecutionId actionExecution;
    private NodePath actionPath;
    private int uses;
    /** The keys of the step runs this scope numbered, by their execution ID. */
    private final java.util.Map<String, String> keys = new java.util.HashMap<>();
    /** The events the action of this scope publishes, journaled with its outcome. */
    private final List<EventRecord> published = new ArrayList<>();

    private DurableScope(JournaledRunner runner, ExecutionId root, ExecutionId next, String key,
            BooleanSupplier stopping) {
        this.runner = Objects.requireNonNull(runner, "runner");
        this.root = Objects.requireNonNull(root, "root");
        this.next = Objects.requireNonNull(next, "next");
        this.key = Objects.requireNonNull(key, "key");
        this.stopping = Objects.requireNonNull(stopping, "stopping");
    }

    /**
     * Runs {@code work} with its step runs journaled by {@code runner}, under execution IDs
     * derived from {@code root}.
     */
    public static <T> T with(JournaledRunner runner, ExecutionId root, Callable<T> work)
            throws Exception {
        return with(runner, root, () -> false, work);
    }

    /**
     * Runs {@code work} as {@link #with(JournaledRunner, ExecutionId, Callable)} does, stopping
     * before the next action once {@code stopping} holds: the action in flight finishes and its
     * outcome is journaled, then {@link Stopped} ends the work.
     */
    public static <T> T with(JournaledRunner runner, ExecutionId root, BooleanSupplier stopping,
            Callable<T> work) throws Exception {
        return with(runner, root, 1, stopping, work);
    }

    /**
     * Runs {@code work} as {@link #with(JournaledRunner, ExecutionId, BooleanSupplier, Callable)}
     * does, as attempt {@code attempt} of it: from the second attempt on, its step runs get IDs
     * of their own, so the steps run again, while their {@link #actionKey()} stays that of the
     * first attempt.
     *
     * @param attempt the attempt, 1 for the first
     */
    public static <T> T with(JournaledRunner runner, ExecutionId root, int attempt,
            BooleanSupplier stopping, Callable<T> work) throws Exception {
        if (attempt < 1) {
            throw new IllegalArgumentException("An attempt starts at 1: " + attempt);
        }
        String steps = root.value() + "/steps";
        return within(new DurableScope(runner, root, steps(root, attempt), steps, stopping),
                work);
    }

    /**
     * The execution the steps of attempt {@code attempt} of {@code root} run as, which exists
     * once the attempt started a step. A flow that is a single {@code call} runs no step, so it
     * has none, unless the call uses it: for the steps of the flow it calls, or for the run a
     * consumed MCP tool journals ({@link #runJournaled}).
     *
     * @param attempt the attempt, 1 for the first
     */
    public static ExecutionId steps(ExecutionId root, int attempt) {
        String steps = root.value() + "/steps";
        return bounded(root, attempt == 1 ? steps : steps + "@" + attempt);
    }

    /** Throws {@link Stopped} when the scope is stopping, before an action starts. */
    void checkNotStopping() {
        if (stopping.getAsBoolean()) {
            throw new Stopped();
        }
    }

    /** The scope of the current thread, or {@code null} when its steps run directly. */
    static DurableScope current() {
        return CURRENT.get();
    }

    /** Runs {@code work} inside {@code scope}, then restores the scope it replaced. */
    static <T> T within(DurableScope scope, Callable<T> work) throws Exception {
        DurableScope previous = CURRENT.get();
        CURRENT.set(scope);
        try {
            return work.call();
        } finally {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        }
    }

    /**
     * Runs a small journaled run of its own for the action in progress, such as a consumed call
     * waiting on an upstream task, under the action's path, so a restart restores what it
     * recorded. Empty when no journal is kept: the caller then works directly.
     */
    public static java.util.Optional<io.ikanos.durable.ExecutionResult> runJournaled(
            io.ikanos.durable.Interpreter interpreter, io.ikanos.durable.ActionExecutor executor) {
        DurableScope scope = current();
        if (scope == null) {
            return java.util.Optional.empty();
        }
        ExecutionId id = scope.nextExecutionId();
        return java.util.Optional.of(scope.runNested(
                io.ikanos.durable.ExecutionRequest.of(id, null), interpreter, request -> {
                    scope.checkNotStopping();
                    return executor.execute(request);
                }));
    }

    /**
     * Runs a nested execution of this scope on its runner. One that another replica owns now,
     * as when it took the task over while this one stalled, ends with {@link Superseded}:
     * recorded as the calling action's failure, it would fail the task that replica carries on.
     */
    io.ikanos.durable.ExecutionResult runNested(io.ikanos.durable.ExecutionRequest request,
            io.ikanos.durable.Interpreter interpreter, io.ikanos.durable.ActionExecutor executor) {
        try {
            return runner.run(request, interpreter, executor);
        } catch (io.ikanos.durable.core.ExecutionBusyException e) {
            throw new Superseded(e);
        }
    }

    /** Whether the action in progress runs inside a journaled run. */
    public static boolean isJournaled() {
        return current() != null;
    }

    /**
     * Publishes {@code event} with the outcome of the action in progress: it is appended to the
     * event log in the transaction that journals the outcome (the outbox), and not at all when
     * the action fails.
     *
     * @return {@code false}, publishing nothing, when no journal is kept: the caller appends
     *         the event itself
     */
    public static boolean publish(EventRecord event) {
        DurableScope scope = current();
        if (scope == null) {
            return false;
        }
        synchronized (scope.published) {
            scope.published.add(event);
        }
        return true;
    }

    /** The events published by the action of this scope, emptied. */
    List<EventRecord> drainPublished() {
        synchronized (published) {
            List<EventRecord> events = List.copyOf(published);
            published.clear();
            return events;
        }
    }

    /**
     * The key of the action in progress, stable across every run of its execution: the
     * execution and the action's path, the same after a restart, and distinct for each item of
     * a {@code forEach} and each track of a {@code parallel} step. Empty when no journal is kept.
     */
    public static java.util.Optional<String> actionKey() {
        DurableScope scope = current();
        return scope == null ? java.util.Optional.empty()
                : java.util.Optional.of(bounded(scope.root, scope.key).value());
    }

    /** The execution the steps of the current thread belong to, or empty without a journal. */
    public static java.util.Optional<ExecutionId> rootExecution() {
        DurableScope scope = current();
        return scope == null ? java.util.Optional.empty() : java.util.Optional.of(scope.root);
    }

    JournaledRunner runner() {
        return runner;
    }

    /** The execution the scope's step runs belong to, the same on every round of a call. */
    ExecutionId root() {
        return root;
    }

    /**
     * The execution ID of the next step run in this scope. A second run started by the same
     * action, which a replay re-runs as a whole, gets a numbered ID, in the same order.
     */
    synchronized ExecutionId nextExecutionId() {
        uses++;
        ExecutionId id = uses == 1 ? next : new ExecutionId(next.value() + "#" + uses);
        keys.put(id.value(), uses == 1 ? key : key + "#" + uses);
        return id;
    }

    /** The key of a step run this scope numbered, or its ID for one it did not. */
    private synchronized String keyOf(ExecutionId execution) {
        return keys.getOrDefault(execution.value(), execution.value());
    }

    /**
     * The scope of the steps of one track of a {@code parallel} step run by the action in
     * progress: named after the track rather than numbered, so tracks that start in any order
     * keep the same execution IDs across a restart.
     */
    DurableScope track(String name) {
        return new DurableScope(runner, root, bounded(root, next.value() + "/" + name),
                key + "/" + name, stopping);
    }

    /** The scope of the step runs started by the action at {@code path} of {@code execution}. */
    DurableScope child(ExecutionId execution, NodePath path) {
        DurableScope child = new DurableScope(runner, root,
                bounded(root, execution.value() + "/" + path.value()),
                keyOf(execution) + "/" + path.value(), stopping);
        child.actionExecution = execution;
        child.actionPath = path;
        return child;
    }

    /** Where the action in progress runs, or empty when no journal is kept. */
    public static java.util.Optional<Position> action() {
        DurableScope scope = current();
        return scope == null || scope.actionExecution == null ? java.util.Optional.empty()
                : java.util.Optional.of(new Position(scope.root, scope.actionExecution,
                        scope.actionPath));
    }

    /**
     * {@code id} as an execution ID, or, when longer than {@link #MAX_ID_LENGTH}, a stable ID of
     * bounded length derived from it under {@code root}.
     */
    static ExecutionId bounded(ExecutionId root, String id) {
        if (id.length() <= MAX_ID_LENGTH) {
            return new ExecutionId(id);
        }
        String digest = sha256(id);
        String prefix = root.value() + "/~";
        return new ExecutionId(prefix.length() + digest.length() <= MAX_ID_LENGTH
                ? prefix + digest : "~" + digest);
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required of every Java platform", e);
        }
    }
}
