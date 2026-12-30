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
package io.ikanos.engine.exposes.mcp;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.function.BooleanSupplier;
import io.ikanos.durable.ActionExecutor;
import io.ikanos.durable.ActionFailedException;
import io.ikanos.durable.ActionOutcome;
import io.ikanos.durable.Command;
import io.ikanos.durable.ExecutionId;
import io.ikanos.durable.ExecutionView;
import io.ikanos.durable.Failure;
import io.ikanos.durable.Interpreter;
import io.ikanos.durable.NodePath;
import io.ikanos.durable.core.JournaledRunner;
import io.ikanos.durable.store.ExecutionStatus;
import io.ikanos.engine.consumes.mcp.InsufficientScopeException;
import io.ikanos.engine.consumes.oauth2.TokenUnavailableException;
import io.ikanos.engine.execution.ClientRequests;
import io.ikanos.engine.execution.DurableScope;
import io.ikanos.engine.execution.ExecutionInputs;
import io.ikanos.engine.execution.InputRequiredException;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * A journaled MCP call that may ask its caller for input, in rounds: a task, or an inline
 * {@code tools/call} or {@code resources/read} answered by multi round-trip requests.
 *
 * <p>Round 1 calls the tool. A round whose flow stops at {@code elicit} steps ends with the
 * questions as its outcome, and the execution waits for an update holding the answers
 * ({@code answers@n}). The next round calls the tool again with every answer so far: the steps
 * journaled in earlier rounds are restored, the answered {@code elicit} steps pass, and the flow
 * goes on. A round that returns a result completes the execution.</p>
 */
public final class InputRounds {

    /** Path of the call; round {@code n} visits it {@code n} times. */
    public static final NodePath CALL = NodePath.of("tool-call");

    /** Path of the update that answers the questions of a round. */
    public static final NodePath ANSWERS = NodePath.of("answers");

    /** Field of a call outcome that stopped at questions instead of returning a result. */
    static final String ASKED = "ikanos:inputRequests";

    /** Field of such an outcome: the state the next rounds carry, such as a finished step. */
    static final String CARRIED = "ikanos:carried";

    /** Field of such an outcome: when the round asked, in epoch milliseconds. */
    static final String ASKED_AT = "ikanos:askedAt";

    /**
     * Field of an update that answers a round, or of a decision under {@link #RAISED}: the scopes
     * the call is bound to from then on ({@link io.ikanos.engine.exposes.CallerBinding}, #1631).
     */
    static final String SCOPES = "ikanos:scopes";

    /** Path of the decisions that raise the binding of a call. */
    static final NodePath RAISED = NodePath.of("binding");

    /** Failure class of a call rejected for invalid parameters: a JSON-RPC error. */
    public static final String INVALID_PARAMS = "invalid-params";

    private static final ObjectMapper MAPPER = IkanosMappers.json();

    private InputRounds() {
    }

    /**
     * What round {@code n} runs with: every answer so far, and those of round {@code n - 1},
     * the latest, with that round's number (0 for the first round).
     */
    record RoundInput(Map<NodePath, Object> answers, Map<NodePath, Object> latest,
            int latestRound, Map<NodePath, Object> carried) {
    }

    /** The Interpreter of a call in rounds. */
    public static Interpreter interpreter() {
        return view -> {
            Map<NodePath, Object> answers = new LinkedHashMap<>();
            Map<NodePath, Object> carried = new LinkedHashMap<>();
            Map<NodePath, Object> latest = Map.of();
            for (int round = 1;; round++) {
                NodePath call = CALL.visit(round);
                var outcome = view.outcome(call);
                if (outcome.isEmpty()) {
                    return List.of(new Command.ScheduleAction(call,
                            new RoundInput(Map.copyOf(answers), latest, round - 1,
                                    Map.copyOf(carried)), null));
                }
                if (outcome.get() instanceof ActionOutcome.Failed failed) {
                    return List.of(new Command.Fail(failed.failure()));
                }
                Object value = ((ActionOutcome.Succeeded) outcome.get()).value();
                if (!(value instanceof JsonNode node && node.has(ASKED))) {
                    return List.of(new Command.Complete(value));
                }
                node.path(CARRIED).properties()
                        .forEach(e -> carried.put(new NodePath(e.getKey()), e.getValue()));
                NodePath answered = ANSWERS.visit(round);
                var update = view.update(answered);
                if (update.isEmpty()) {
                    return List.of(new Command.AwaitUpdate(answered, node.get(ASKED)));
                }
                Map<NodePath, Object> received = new LinkedHashMap<>();
                ((JsonNode) update.get()).properties().forEach(e -> {
                    if (!SCOPES.equals(e.getKey())) {
                        received.put(new NodePath(e.getKey()), e.getValue());
                    }
                });
                answers.putAll(received);
                latest = Map.copyOf(received);
            }
        };
    }

    /**
     * The executor of a call in rounds: {@code work} runs with the answers so far, its steps
     * journaled under {@code executionId}. Questions end the round, recorded with when it asked
     * ({@link #askedAt}); an {@link IllegalArgumentException} fails it with
     * {@link #INVALID_PARAMS}.
     */
    public static ActionExecutor executor(JournaledRunner runner, ExecutionId executionId,
            BooleanSupplier stopping, Clock clock, Callable<JsonNode> work) {
        return action -> {
            RoundInput input = (RoundInput) action.action();
            // A cancelled call stops at its next step, as a shutdown does: cancel is cooperative,
            // and a step in flight is not interrupted reliably.
            BooleanSupplier stop = () -> stopping.getAsBoolean()
                    || runner.status(executionId).orElse(ExecutionStatus.RUNNING)
                            == ExecutionStatus.CANCELLED;
            try {
                return ExecutionInputs.with(input.answers(), input.latest(), input.latestRound(),
                        input.carried(), () -> DurableScope.acting(action.resumed(),
                                () -> DurableScope.with(runner, executionId, stop, work)));
            } catch (IllegalArgumentException e) {
                // A missing consumed oauth2 token (#260) is not invalid params
                TokenUnavailableException unavailable = TokenUnavailableException.find(e);
                if (unavailable != null) {
                    throw new ActionFailedException(new Failure(
                            TokenUnavailableException.FAILURE_CLASS, unavailable.toRecord()), e);
                }
                throw new ActionFailedException(new Failure(INVALID_PARAMS, e.getMessage()), e);
            } catch (InputRequiredException e) {
                ObjectNode asked = MAPPER.createObjectNode();
                asked.set(ASKED, InputRequests.of(e));
                if (!e.carry().isEmpty()) {
                    ObjectNode carry = asked.putObject(CARRIED);
                    e.carry().forEach(carry::set);
                }
                asked.put(ASKED_AT, clock.millis());
                return asked;
            } catch (RuntimeException e) {
                // A step may wrap it, such as a consumed MCP call's IllegalStateException
                TokenUnavailableException unavailable = TokenUnavailableException.find(e);
                if (unavailable != null) {
                    throw new ActionFailedException(new Failure(
                            TokenUnavailableException.FAILURE_CLASS, unavailable.toRecord()), e);
                }
                InsufficientScopeException insufficient = InsufficientScopeException.find(e);
                if (insufficient != null) {
                    throw new ActionFailedException(new Failure(
                            InsufficientScopeException.FAILURE_CLASS, insufficient.toRecord()), e);
                }
                throw e;
            }
        };
    }

    /** The last round with a recorded call outcome; 1 before the first one ends. */
    public static int lastRound(ExecutionView view) {
        int round = 1;
        while (view.outcome(CALL.visit(round + 1)).isPresent()) {
            round++;
        }
        return round;
    }

    /**
     * When the last round of the call asked, or empty when it did not stop at questions or was
     * recorded without the time.
     */
    public static java.util.Optional<Instant> askedAt(ExecutionView view) {
        return view.outcome(CALL.visit(lastRound(view)))
                .filter(ActionOutcome.Succeeded.class::isInstance)
                .map(outcome -> ((ActionOutcome.Succeeded) outcome).value())
                .filter(value -> value instanceof JsonNode node && node.has(ASKED_AT))
                .map(value -> Instant.ofEpochMilli(((JsonNode) value).get(ASKED_AT).asLong()));
    }

    /** The questions a round stopped at, or {@code null} when it did not stop at questions. */
    public static ObjectNode questions(ExecutionView view, int round) {
        return view.outcome(CALL.visit(round))
                .filter(ActionOutcome.Succeeded.class::isInstance)
                .map(outcome -> ((ActionOutcome.Succeeded) outcome).value())
                .filter(value -> value instanceof JsonNode node && node.has(ASKED))
                .map(value -> (ObjectNode) ((JsonNode) value).get(ASKED))
                .orElse(null);
    }

    /**
     * The questions a round stopped at, keyed as a task shows them: a key an earlier round got
     * an answer under, as an upstream asking again after rejecting an answer does, is qualified
     * with this round ({@code <key>@<round>}). A {@code tasks/update} carries no round, so a
     * retried update of an earlier round, keyed as that round asked, never answers the later
     * question. Keys asked for the first time, and keys an earlier round asked but got no answer
     * to, such as the rest of a batch answered in part, are shown unchanged. {@code null} when
     * the round did not stop at questions.
     */
    public static ObjectNode taskQuestions(ExecutionView view, int round) {
        ObjectNode questions = questions(view, round);
        if (questions == null) {
            return null;
        }
        ObjectNode shown = MAPPER.createObjectNode();
        taskKeys(view, round).forEach((key, asked) -> shown.set(key, questions.get(asked)));
        return shown;
    }

    /**
     * The responses to the questions of a round, keyed as {@link #taskQuestions} shows them, by
     * the keys the round asked; others are left out.
     */
    public static ObjectNode taskAnswers(ExecutionView view, int round, JsonNode responses) {
        ObjectNode answers = MAPPER.createObjectNode();
        if (responses != null && responses.isObject()) {
            taskKeys(view, round).forEach((key, asked) -> {
                if (responses.has(key)) {
                    answers.set(asked, responses.get(key));
                }
            });
        }
        return answers;
    }

    /**
     * The keys of a round's questions as a task shows them, to the keys the round asked. Every
     * shown key is unique across the rounds: a key keeps its form only when no earlier round
     * got an answer under it or showed it qualified, and is otherwise qualified
     * ({@code key@n}, then {@code key@n.2}, {@code key@n.3}...) until the form is used by no
     * earlier round and no question of this one. A key the previous round asked and got no
     * answer to keeps the form that round showed, qualified or not: it is the same question.
     * So two questions never share a shown key, and an earlier round's key never answers a
     * later question. The allocation is computed from round 1 on, so it is the same on every
     * read, on any replica.
     */
    private static Map<String, String> taskKeys(ExecutionView view, int round) {
        java.util.Set<String> used = new java.util.HashSet<>();
        Map<String, String> keys = Map.of();
        // The qualified forms the previous round showed and got no answer under, by asked key.
        Map<String, String> unanswered = Map.of();
        for (int r = 1; r <= round; r++) {
            ObjectNode questions = questions(view, r);
            keys = new LinkedHashMap<>();
            if (questions == null) {
                continue;
            }
            java.util.Set<String> asked = new java.util.LinkedHashSet<>();
            questions.propertyNames().forEach(asked::add);
            java.util.Set<String> taken = new java.util.HashSet<>(used);
            taken.addAll(asked);
            Map<String, String> shownFor = new java.util.HashMap<>();
            for (String key : asked) {
                String kept = unanswered.get(key);
                if (kept != null) {
                    shownFor.put(key, kept);
                } else if (used.contains(key)) {
                    String shown = key + "@" + r;
                    for (int n = 2; taken.contains(shown); n++) {
                        shown = key + "@" + r + "." + n;
                    }
                    taken.add(shown);
                    shownFor.put(key, shown);
                }
            }
            for (String key : asked) {
                keys.put(shownFor.getOrDefault(key, key), key);
            }
            // A key the round asked but got no answer to is still the same question when the
            // next round asks it again, as for the other half of a batch answered in part: it
            // keeps its form. Only an answered key, and every qualified form, is used up.
            JsonNode answered = view.update(ANSWERS.visit(r))
                    .filter(JsonNode.class::isInstance).map(JsonNode.class::cast).orElse(null);
            Map<String, String> next = new java.util.HashMap<>();
            for (String key : asked) {
                if (answered != null && answered.has(key)) {
                    used.add(key);
                } else if (shownFor.containsKey(key)) {
                    next.put(key, shownFor.get(key));
                }
            }
            used.addAll(shownFor.values());
            unanswered = next;
        }
        return keys;
    }

    /**
     * Checks each answer against the question it answers before it is delivered
     * ({@link ClientRequests#checkAnswer}): a malformed sampling or roots answer is refused
     * while the round is still open, instead of failing the run once delivered, after the writes
     * the run made before asking. A corrected answer can still come in.
     *
     * @param questions the round's questions, by the keys it asked
     * @param answers the answers to deliver, by the same keys
     * @throws IllegalArgumentException naming the key and what is wrong with its answer
     */
    public static void checkAnswers(ObjectNode questions, ObjectNode answers) {
        if (questions == null) {
            return;
        }
        answers.properties().forEach(answer -> ClientRequests.checkAnswer(answer.getKey(),
                questions.get(answer.getKey()), answer.getValue()));
    }

    /** The responses to the given questions, by key; others are left out. */
    public static ObjectNode answersTo(ObjectNode questions, JsonNode responses) {
        ObjectNode answers = MAPPER.createObjectNode();
        if (questions != null && responses != null && responses.isObject()) {
            for (String key : questions.propertyNames()) {
                if (responses.has(key)) {
                    answers.set(key, responses.get(key));
                }
            }
        }
        return answers;
    }
}
