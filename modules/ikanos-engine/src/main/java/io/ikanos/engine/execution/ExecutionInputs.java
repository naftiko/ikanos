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

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import tools.jackson.databind.JsonNode;
import io.ikanos.durable.NodePath;
import io.ikanos.spec.util.OperationStepElicitSpec;

/**
 * The caller's answers to {@code elicit} steps, available to every run started by the current
 * request. A stateless multi round-trip request replays the flow from the start with them: an
 * {@code elicit} step whose path has an answer passes through with that answer as its output.
 *
 * <p>Answers are addressed by the full path of the calling steps: an {@code elicit} step
 * {@code steps/confirm} of a flow called by step {@code steps/crew} is asked, and answered, as
 * {@code steps/crew/steps/confirm}. Two called flows whose elicit steps share a name are
 * therefore asked apart, and an answer to one never answers the other. Each run sees its own
 * answers under its local paths ({@link #current()}) and reports its questions under the full
 * path ({@link #qualify(NodePath)}).</p>
 *
 * <p>An {@code elicit} step that declares a {@code requestKey} is asked, and answered, under that
 * key as written, at any depth ({@link #keyOf}, {@link #current(ExecutionTree)}): the load
 * refuses two such steps one exposed entry could reach with the same key.</p>
 */
public final class ExecutionInputs {

    /**
     * The answers of the request, those of the latest round of a journaled call with that
     * round's number (0 before any), the state a replay carries apart from the answers, such as
     * an upstream's {@code requestState}, and the path of the calling steps of the current run
     * ({@code null} at the top level), and the outputs of the URL mode steps found done so far
     * by any run of the request, shared by all of them. Captured when a run starts and set again
     * in each of its actions, which may run on a thread of their own.
     */
    record Snapshot(Map<NodePath, Object> answers, Map<NodePath, Object> latest, int round,
            Map<NodePath, Object> carried, NodePath caller, Map<String, JsonNode> finished) {
    }

    private static final Snapshot EMPTY =
            new Snapshot(Map.of(), Map.of(), 0, Map.of(), null, Map.of());
    private static final ThreadLocal<Snapshot> CURRENT = new ThreadLocal<>();

    private ExecutionInputs() {
    }

    /** Runs {@code work} with {@code answers} available to the runs it starts. */
    public static <T> T with(Map<NodePath, Object> answers, Callable<T> work) throws Exception {
        return with(answers, Map.of(), 0, Map.of(), work);
    }

    /**
     * Runs {@code work} with {@code answers} available to the runs it starts, and the state a
     * replay carries ({@link InputRequiredException#carry}), kept apart from the answers so that
     * no answer key can overwrite it.
     */
    public static <T> T replaying(Map<NodePath, Object> answers, Map<NodePath, Object> carried,
            Callable<T> work) throws Exception {
        return with(answers, Map.of(), 0, carried, work);
    }

    /**
     * Runs {@code work} with {@code answers} available to the runs it starts, of which
     * {@code latest} arrived in round {@code round} of a journaled call.
     */
    public static <T> T with(Map<NodePath, Object> answers, Map<NodePath, Object> latest,
            int round, Callable<T> work) throws Exception {
        return with(answers, latest, round, Map.of(), work);
    }

    /**
     * Runs {@code work} with {@code answers} available to the runs it starts, of which
     * {@code latest} arrived in round {@code round} of a journaled call, and the state earlier
     * rounds carried ({@link InputRequiredException#carry}).
     */
    public static <T> T with(Map<NodePath, Object> answers, Map<NodePath, Object> latest,
            int round, Map<NodePath, Object> carried, Callable<T> work) throws Exception {
        return run(new Snapshot(Map.copyOf(answers), Map.copyOf(latest), round,
                Map.copyOf(carried), null, new ConcurrentHashMap<>()), work);
    }

    /** The answers and calling path of the current thread, to carry into the actions of a run. */
    static Snapshot capture() {
        Snapshot snapshot = CURRENT.get();
        return snapshot != null ? snapshot : EMPTY;
    }

    /**
     * Runs {@code work}, the action at {@code step} of a run started under {@code snapshot}: the
     * runs it starts are called by that step.
     */
    static <T> T within(Snapshot snapshot, NodePath step, Callable<T> work) throws Exception {
        NodePath caller = snapshot.caller() == null ? step
                : new NodePath(snapshot.caller().value() + "/" + step.value());
        return run(new Snapshot(snapshot.answers(), snapshot.latest(), snapshot.round(),
                snapshot.carried(), caller, snapshot.finished()), work);
    }

    /** The answers addressed to the current run, keyed by its local paths; empty outside one. */
    static Map<NodePath, Object> current() {
        Snapshot snapshot = capture();
        if (snapshot.caller() == null) {
            return snapshot.answers();
        }
        String prefix = snapshot.caller().value() + "/";
        Map<NodePath, Object> local = new LinkedHashMap<>();
        snapshot.answers().forEach((path, answer) -> {
            if (path.value().startsWith(prefix)) {
                local.put(new NodePath(path.value().substring(prefix.length())), answer);
            }
        });
        return local;
    }

    /**
     * The answers addressed to the run of {@code tree}, keyed by its local paths: those of
     * {@link #current()}, except that an {@code elicit} step declaring a {@code requestKey} is
     * answered under that key, wherever the run is, and never under its path.
     */
    static Map<NodePath, Object> current(ExecutionTree tree) {
        Map<NodePath, Object> local = current();
        Map<NodePath, Object> answers = capture().answers();
        Map<NodePath, Object> addressed = null;
        for (StepNode node : tree.nodes()) {
            String requestKey = requestKeyOf(node);
            if (requestKey == null) {
                continue;
            }
            if (addressed == null) {
                addressed = new LinkedHashMap<>(local);
            }
            addressed.remove(node.path());
            Object answer = answers.get(new NodePath(requestKey));
            if (answer != null) {
                addressed.put(node.path(), answer);
            }
        }
        return addressed != null ? addressed : local;
    }

    /** The key under which the caller is asked for the {@code elicit} step at {@code path}. */
    static NodePath qualify(NodePath path) {
        NodePath caller = capture().caller();
        return caller == null ? path : new NodePath(caller.value() + "/" + path.value());
    }

    /**
     * The key under which the caller is asked for the {@code elicit} step {@code node}, awaited
     * at {@code awaited}: its {@code requestKey} as written when it declares one, else its path
     * under the path of the calling steps ({@link #qualify}).
     */
    static NodePath keyOf(StepNode node, NodePath awaited) {
        String requestKey = requestKeyOf(node);
        return requestKey != null ? new NodePath(requestKey) : qualify(awaited);
    }

    private static String requestKeyOf(StepNode node) {
        return node.kind() == StepNode.Kind.ELICIT
                && node.step() instanceof OperationStepElicitSpec elicit
                        ? elicit.getRequestKey() : null;
    }

    private static <T> T run(Snapshot snapshot, Callable<T> work) throws Exception {
        Snapshot previous = CURRENT.get();
        CURRENT.set(snapshot);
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
     * The caller's answers available on this thread, by their full key: those a multi round-trip
     * request or a round of a journaled call carried, whatever run they are addressed to. Empty
     * when there are none.
     */
    public static Map<NodePath, Object> answers() {
        return capture().answers();
    }

    /**
     * The answers that arrived in the latest round of a journaled call ({@link #latestRound}),
     * by key: an upstream asking again forwards only these, never an answer it already had.
     */
    public static Map<NodePath, Object> latestAnswers() {
        return capture().latest();
    }

    /** The round of a journaled call whose answers {@link #latestAnswers} holds; 0 before any. */
    public static int latestRound() {
        return capture().round();
    }

    /**
     * The state a replay carries, by key, such as an upstream's {@code requestState}: never an
     * answer. Empty when there is none.
     */
    public static Map<NodePath, Object> carried() {
        return capture().carried();
    }

    /**
     * Records the output of a URL mode step found done, under its key in the state a replay
     * carries, for the whole request: a step of a called flow, whose run ends before the caller
     * asks again, is kept too. Nothing is recorded outside a request that carries answers, where
     * no later round could restore it.
     */
    static void recordFinished(String carryKey, JsonNode output) {
        Snapshot snapshot = CURRENT.get();
        if (snapshot != null) {
            snapshot.finished().put(carryKey, output);
        }
    }

    /** The outputs of the URL mode steps found done so far in the request, by carry key. */
    static Map<String, JsonNode> finished() {
        return capture().finished();
    }

    /**
     * The key prefix of the action running on this thread: the path of each flow-call step on
     * the way, then the step's own path, each followed by {@code /}; empty outside a run.
     */
    static String callerPrefix() {
        NodePath caller = capture().caller();
        return caller == null ? "" : caller.value() + "/";
    }
}
