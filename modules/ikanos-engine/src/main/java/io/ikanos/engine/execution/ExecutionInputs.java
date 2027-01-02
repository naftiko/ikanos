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
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import tools.jackson.databind.JsonNode;
import io.ikanos.durable.NodePath;
import io.ikanos.spec.util.OperationStepElicitSpec;
import io.ikanos.spec.util.OperationStepInputRequestSpec;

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
 * key as written, at any depth ({@link #keyOf}, {@link #current(ExecutionTree, Predicate)}): the load
 * refuses two such steps one exposed entry could reach with the same key.</p>
 */
public final class ExecutionInputs {

    /**
     * The answers of the request, those of the latest round of a journaled call with that
     * round's number (0 before any), the state a replay carries apart from the answers, such as
     * an upstream's {@code requestState}, and the path of the calling steps of the current run
     * ({@code null} at the top level), and the outputs of the URL mode steps found done so far
     * by any run of the request, shared by all of them, and the keys of the answers addressed to
     * an {@code elicit} step of a run of the request that started ({@link #recordAddressed}),
     * shared too. Captured when a run starts and set again in each of its actions, which may run
     * on a thread of their own.
     */
    record Snapshot(Map<NodePath, Object> answers, Map<NodePath, Object> latest, int round,
            Map<NodePath, Object> carried, NodePath caller, Map<String, JsonNode> finished,
            Set<String> addressed) {
    }

    private static final Snapshot EMPTY =
            new Snapshot(Map.of(), Map.of(), 0, Map.of(), null, Map.of(), Set.of());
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
     * Runs {@code work} as {@link #replaying(Map, Map, Callable)} does, and adds to
     * {@code addressed} the keys of the answers addressed to an {@code elicit} step of a run it
     * started, whether or not the step was reached: those a journaled call would keep in its
     * journal ({@link #recordAddressed}).
     *
     * @param addressed a thread-safe set, since a run's actions may run on threads of their own
     */
    public static <T> T replaying(Map<NodePath, Object> answers, Map<NodePath, Object> carried,
            Set<String> addressed, Callable<T> work) throws Exception {
        return run(new Snapshot(Map.copyOf(answers), Map.of(), 0, Map.copyOf(carried), null,
                new ConcurrentHashMap<>(), addressed), work);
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
                Map.copyOf(carried), null, new ConcurrentHashMap<>(),
                ConcurrentHashMap.newKeySet()), work);
    }

    /**
     * Runs {@code work} with no answers, no carried state and no calling path, then restores the
     * current ones: what it runs sees none of the round it was called from, as an authorization
     * policy's decision must not (#1068).
     */
    public static <T> T outside(Callable<T> work) throws Exception {
        return run(new Snapshot(Map.of(), Map.of(), 0, Map.of(), null, new ConcurrentHashMap<>(),
                ConcurrentHashMap.newKeySet()), work);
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
                snapshot.carried(), caller, snapshot.finished(), snapshot.addressed()), work);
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
     * answered under that key, wherever the run is, and never under its path or a visit of it.
     *
     * <p>Every visit of a URL mode step asked again is asked under the same key, so the answer
     * under it goes to the visit the step awaits: without a journal ({@code journaled} is
     * {@code null}), the first one the replay still counts ({@link Elicitation#droppedVisits});
     * in a journaled run, the first one {@code journaled} says has no answer recorded yet, and
     * only when the answer arrived in the latest round ({@link #latestAnswers}), since an older
     * one is already recorded for the visit it answered.</p>
     *
     * <p>An accepted answer to a form mode step that lacks a field, or holds one of another type
     * or outside its {@code enum}, is left out ({@link Elicitation#answers}): the step is asked
     * again under the same key, and the adapter drops the answer from the caller's state.</p>
     *
     * @param journaled whether the run's journal already holds an answer for a node path, or
     *        {@code null} for a run without a journal
     */
    static Map<NodePath, Object> current(ExecutionTree tree, Predicate<NodePath> journaled) {
        Map<NodePath, Object> local = current();
        Snapshot snapshot = capture();
        Map<NodePath, Object> addressed = null;
        for (StepNode node : tree.nodes()) {
            if (!node.kind().awaitsCaller()) {
                continue;
            }
            String requestKey = requestKeyOf(node);
            if (requestKey == null) {
                // An answer that does not answer the step is left out: the step is asked again.
                Object answer = local.get(node.path());
                if (answer != null && !answers(node, answer)) {
                    if (addressed == null) {
                        addressed = new LinkedHashMap<>(local);
                    }
                    addressed.remove(node.path());
                }
                continue;
            }
            if (addressed == null) {
                addressed = new LinkedHashMap<>(local);
            }
            String path = node.path().value();
            addressed.keySet().removeIf(key -> key.value().equals(path)
                    || key.value().startsWith(path + "@"));
            NodePath key = new NodePath(requestKey);
            Object answer = snapshot.answers().get(key);
            if (answer == null || !answers(node, answer)
                    || (journaled != null && !snapshot.latest().containsKey(key))) {
                continue;
            }
            int visit = Elicitation.droppedVisits(node) + 1;
            while (journaled != null && journaled.test(node.path().visit(visit))) {
                visit++;
            }
            addressed.put(node.path().visit(visit), answer);
        }
        return addressed != null ? addressed : local;
    }

    /**
     * Whether {@code answer} answers the step of {@code node}: a form mode {@code elicit} step
     * checks it ({@link Elicitation#answers}); a {@code sample} or {@code roots} step takes it
     * as it is, since the adapter checks its answer before it delivers it.
     */
    private static boolean answers(StepNode node, Object answer) {
        return !(node.step() instanceof OperationStepElicitSpec elicit)
                || Elicitation.answers(elicit, answer);
    }

    /**
     * Records the keys of the answers in {@code updates}, those a run of {@code tree} starts
     * with ({@link #current(ExecutionTree, Predicate)}), that an {@code elicit} step of the run
     * could take, under its path, a visit of it, or its {@code requestKey}: the answers a journal
     * keeps for the run. A call that replays seals no other early answer (#1320).
     */
    static void recordAddressed(ExecutionTree tree, Map<NodePath, Object> updates) {
        Snapshot snapshot = CURRENT.get();
        if (snapshot == null || updates.isEmpty()) {
            return;
        }
        String prefix = callerPrefix();
        for (StepNode node : tree.nodes()) {
            if (node.kind() != StepNode.Kind.ELICIT) {
                continue;
            }
            String path = node.path().value();
            String requestKey = requestKeyOf(node);
            for (NodePath key : updates.keySet()) {
                if (key.value().equals(path) || key.value().startsWith(path + "@")) {
                    snapshot.addressed().add(requestKey != null ? requestKey
                            : prefix + key.value());
                }
            }
        }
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

    static String requestKeyOf(StepNode node) {
        return node.kind().awaitsCaller()
                && node.step() instanceof OperationStepInputRequestSpec asking
                        ? asking.getRequestKey() : null;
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
