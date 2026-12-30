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
import java.util.HexFormat;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.function.BooleanSupplier;

import io.ikanos.durable.ExecutionId;
import io.ikanos.durable.NodePath;
import io.ikanos.durable.core.JournaledRunner;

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
 */
public final class DurableScope {

    private static final ThreadLocal<DurableScope> CURRENT = new ThreadLocal<>();

    /**
     * Whether the action running on this thread was started by an earlier run that recorded no
     * outcome for it ({@link io.ikanos.durable.ActionRequest#resumed()}).
     */
    private static final ThreadLocal<Boolean> RESUMED = new ThreadLocal<>();

    /** The longest execution ID a scope gives a run, before its {@code #n} suffix. */
    static final int MAX_ID_LENGTH = 200;

    /**
     * Thrown before an action starts once the scope is stopping: an {@link Error}, so no action
     * failure is journaled and the execution stays unfinished, to be resumed by the next process.
     */
    public static final class Stopped extends Error {
        private static final long serialVersionUID = 1L;

        Stopped() {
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

    private final JournaledRunner runner;
    private final ExecutionId root;
    private final ExecutionId next;
    private final BooleanSupplier stopping;
    private int uses;

    private DurableScope(JournaledRunner runner, ExecutionId root, ExecutionId next,
            BooleanSupplier stopping) {
        this.runner = Objects.requireNonNull(runner, "runner");
        this.root = Objects.requireNonNull(root, "root");
        this.next = Objects.requireNonNull(next, "next");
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
        return within(new DurableScope(runner, root, bounded(root, root.value() + "/steps"),
                stopping), work);
    }

    /** Throws {@link Stopped} when the scope is stopping, before an action starts. */
    void checkNotStopping() {
        if (stopping.getAsBoolean()) {
            throw new Stopped();
        }
    }

    /**
     * Throws {@link Stopped} when the action in progress belongs to a journaled run that is
     * cancelled or shutting down: for an action that waits, such as a consumed call between two
     * attempts. It is left without an outcome, to run again if the run resumes.
     */
    public static void stopIfStopping() {
        DurableScope scope = current();
        if (scope != null) {
            scope.checkNotStopping();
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
                io.ikanos.durable.ExecutionRequest.of(id, null), interpreter,
                // Journaled as scheduled, the action runs: stopping is checked before that
                // (runNested), so a restart never takes a call stopped unsent for one cut off
                request -> acting(request.resumed(), () -> executor.execute(request))));
    }

    /**
     * Runs a nested execution of this scope on its runner. One that another replica owns now,
     * as when it took the task over while this one stalled, ends with {@link Superseded}:
     * recorded as the calling action's failure, it would fail the task that replica carries on.
     */
    io.ikanos.durable.ExecutionResult runNested(io.ikanos.durable.ExecutionRequest request,
            io.ikanos.durable.Interpreter interpreter, io.ikanos.durable.ActionExecutor executor) {
        // The nested run's own actions say whether they were resumed; what runs between them,
        // such as its Interpreter, belongs to no resumed action.
        Boolean previous = RESUMED.get();
        RESUMED.set(Boolean.FALSE);
        try {
            // Stopping: stop before the runner journals the next actions as scheduled, so a
            // restart finds them never started rather than cut off during their call.
            return runner.run(request, view -> {
                java.util.List<io.ikanos.durable.Command> commands = interpreter.next(view);
                for (io.ikanos.durable.Command command : commands) {
                    if (command instanceof io.ikanos.durable.Command.ScheduleAction) {
                        checkNotStopping();
                        break;
                    }
                }
                return commands;
            }, executor);
        } catch (io.ikanos.durable.core.ExecutionBusyException e) {
            throw new Superseded(e);
        } finally {
            restoreResumed(previous);
        }
    }

    /**
     * Runs {@code work} as an action that {@code resumed} says an earlier run started without
     * recording its outcome: a consumed call it sends itself is then sent again only when it is
     * idempotent ({@link io.ikanos.engine.consumes.ConsumedInvocation#invoke()}).
     */
    public static <T> T acting(boolean resumed, Callable<T> work) throws Exception {
        Boolean previous = RESUMED.get();
        RESUMED.set(resumed);
        try {
            return work.call();
        } finally {
            restoreResumed(previous);
        }
    }

    private static void restoreResumed(Boolean previous) {
        if (previous == null) {
            RESUMED.remove();
        } else {
            RESUMED.set(previous);
        }
    }

    /**
     * Whether the action running on this thread was started by an earlier run that recorded no
     * outcome, as when the process stopped or another replica took the execution over during
     * its call: the call it sends may have reached its target already.
     */
    public static boolean isResumedAction() {
        return Boolean.TRUE.equals(RESUMED.get());
    }

    /** Whether the action in progress runs inside a journaled run. */
    public static boolean isJournaled() {
        return current() != null;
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
        return uses == 1 ? next : new ExecutionId(next.value() + "#" + uses);
    }

    /**
     * The scope of the steps of one track of a {@code parallel} step run by the action in
     * progress: named after the track rather than numbered, so tracks that start in any order
     * keep the same execution IDs across a restart.
     */
    DurableScope track(String name) {
        return new DurableScope(runner, root, bounded(root, next.value() + "/" + name),
                stopping);
    }

    /** The scope of the step runs started by the action at {@code path} of {@code execution}. */
    DurableScope child(ExecutionId execution, NodePath path) {
        return new DurableScope(runner, root,
                bounded(root, execution.value() + "/" + path.value()), stopping);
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
