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
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import io.ikanos.durable.ExecutionId;
import io.ikanos.durable.ExecutionRequest;
import io.ikanos.durable.ExecutionResult;
import io.ikanos.durable.ExecutionView;
import io.ikanos.durable.Failure;
import io.ikanos.durable.NodePath;
import io.ikanos.durable.core.JournaledRunner;
import io.ikanos.durable.store.ExecutionRecord;
import io.ikanos.durable.store.ExecutionStatus;
import io.ikanos.engine.consumes.mcp.InsufficientScopeException;
import io.ikanos.engine.consumes.oauth2.LiveCaller;
import io.ikanos.engine.consumes.oauth2.TokenUnavailableException;
import io.ikanos.engine.execution.ExecutionInputs;
import io.ikanos.engine.execution.InputRequiredException;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Inline calls answered in rounds, journal-backed: an MCP {@code tools/call} or
 * {@code resources/read}, or a REST operation, whose steps may ask its caller for input, in a
 * durable mode. The first round starts a hidden execution, labelled {@code kind: mrtr}; the
 * caller's sealed state names it, and each later round receives the responses to the questions
 * it waits on and resumes, so steps journaled in earlier rounds are restored, not run again.
 */
public final class InlineRounds {

    /** Label naming what an execution is. */
    public static final String KIND = "kind";

    /** Value of {@link #KIND} for an inline call answered in rounds. */
    public static final String MRTR = "mrtr";

    /** Label holding the SHA-256 of the principal the call is bound to. */
    public static final String PRINCIPAL = "principal";

    /** Failure class of a call whose questions went unanswered past its state's expiry. */
    public static final String EXPIRED = "expired";

    /** Least time between two sweeps of unanswered calls. */
    static final Duration SWEEP_INTERVAL = Duration.ofMinutes(1);

    /**
     * Most unanswered calls one sweep examines, counted among the inline calls old enough to have
     * expired only: other suspended executions, such as tasks, never take a place.
     */
    static final int SWEEP_LIMIT = 10_000;

    private static final ObjectMapper MAPPER = IkanosMappers.json();

    private final JournaledRunner runner;
    private final Clock clock;
    private final BooleanSupplier stopping;
    private volatile Instant lastSweep = Instant.EPOCH;
    private volatile Consumer<ExecutionId> onCancel = id -> {
    };

    /**
     * @param stopping whether the process is shutting down: a round then stops before its next
     *        action
     */
    public InlineRounds(JournaledRunner runner, Clock clock, BooleanSupplier stopping) {
        this.runner = runner;
        this.clock = clock;
        this.stopping = stopping;
    }

    /**
     * Runs {@code hook} after a call is cancelled, or failed as {@link #EXPIRED}, with its
     * execution: to cancel what it waits on outside this process, such as an upstream task.
     *
     * @return this
     */
    public InlineRounds whenCancelled(Consumer<ExecutionId> hook) {
        this.onCancel = hook;
        return this;
    }

    /**
     * The outcome of one round of an inline call: its result, or the questions it stopped at and
     * the round that asked them, and the execution that keeps its progress.
     *
     * @param round the round that asked {@code questions}, sealed into the caller's state so
     *        that state answers this round only; 0 with a result
     * @param expiresAt when the caller's state for {@code questions} expires: {@link
     *        McpRequestState#TTL} after the round asked, however often it is issued again, so
     *        the state never outlives the call, which {@link #sweepUnanswered} fails then;
     *        {@code null} with a result
     */
    public record Round(ObjectNode result, ObjectNode questions, ExecutionId executionId,
            int round, Instant expiresAt) {
    }

    /**
     * Runs one round. The first round starts a hidden execution; a later one, named by the
     * caller's sealed state, receives the responses to the questions it waits on and resumes. A
     * round after the end returns the recorded result.
     *
     * <p>A state answers the round it was issued for only. Retried after the call asked again,
     * an earlier round's state delivers nothing, so an answer is never taken for a later question
     * that reuses its key, an upstream's asked again after rejecting it included: the round
     * returns the questions the call waits on now, with a state for them.</p>
     *
     * @param entry what the call is, such as the adapter, method and tool: a state naming an
     *        execution started for another entry is rejected
     * @param executionId the execution the state names, or {@code null} for the first round
     * @param round the round the state was issued for; ignored for the first round
     * @param arguments the call's arguments, recorded by the first round
     * @throws IllegalArgumentException for invalid parameters, or a state naming an execution
     *         this store does not hold for this principal and entry
     */
    public Round run(String entry, String principal, JsonNode arguments,
            ExecutionId executionId, int round, JsonNode responses, Callable<JsonNode> work) {
        sweepUnanswered();
        ExecutionId id = executionId;
        // A first round takes the responses sent before any question (#1320): the steps it
        // reaches are answered by them, and their answers are journaled by the nested runs, so a
        // later round restores them. Only the first round of a new execution runs here.
        Map<NodePath, Object> early = id == null ? byPath(earlyAnswers(responses)) : Map.of();
        if (id == null) {
            id = ExecutionId.random();
            runner.start(ExecutionRequest.of(id, arguments), entry,
                    Map.of(KIND, MRTR, PRINCIPAL, McpTaskService.digest(principal)));
        } else {
            // Adapters of a capability share its sealing key: a state issued by another adapter,
            // for the same name and arguments, names an execution of other work.
            ExecutionRecord record = find(id, principal)
                    .filter(found -> entry.equals(found.entry())).orElse(null);
            if (record == null) {
                // Lost with a memory store's process, or removed by retention: start again.
                throw new IllegalArgumentException("The state names an unknown call");
            }
            if (record.status() == ExecutionStatus.SUSPENDED) {
                ExecutionView view = runner.view(id);
                int last = InputRounds.lastRound(view);
                ObjectNode questions = InputRounds.questions(view, last);
                ObjectNode answers = round == last
                        ? InputRounds.answersTo(questions, responses)
                        : MAPPER.createObjectNode();
                // Refused before delivery, the round stays open for a corrected answer.
                InputRounds.checkAnswers(questions, answers);
                if (!answers.isEmpty()) {
                    runner.deliver(id, InputRounds.ANSWERS.visit(last), answers);
                }
            }
        }
        // A failure raised in this process reaches the caller as thrown, so the adapter maps it
        // as it maps a synchronous call's; the journal keeps it as the call's failure.
        AtomicReference<RuntimeException> raised = new AtomicReference<>();
        Callable<JsonNode> watched = () -> {
            try {
                return early.isEmpty() ? work.call()
                        : ExecutionInputs.with(early, early, 0, ExecutionInputs.carried(), work);
            } catch (IllegalArgumentException e) {
                // A missing consumed oauth2 token (#260) is not invalid params: keep it as thrown
                if (TokenUnavailableException.find(e) != null) {
                    raised.set(e);
                }
                throw e;
            } catch (InputRequiredException e) {
                throw e;
            } catch (RuntimeException e) {
                raised.set(e);
                throw e;
            }
        };
        ExecutionResult result;
        try {
            result = runner.run(ExecutionRequest.of(id, null), InputRounds.interpreter(),
                    InputRounds.executor(runner, id, stopping, clock, watched));
        } finally {
            // Cancelled while this round ran, it may have stopped between two actions of a
            // consumed call, after an upstream task was created: cancel what it left waiting.
            if (runner.status(id).orElse(null) == ExecutionStatus.CANCELLED) {
                try {
                    onCancel.accept(id);
                } catch (RuntimeException e) {
                    // Best effort, as for a cancel.
                }
            }
        }
        if (result instanceof ExecutionResult.Completed completed) {
            return new Round((ObjectNode) completed.result(), null, id, 0, null);
        }
        if (result instanceof ExecutionResult.Suspended suspended) {
            ExecutionView view = runner.view(id);
            return new Round(null, (ObjectNode) suspended.awaiting().get(0).request(), id,
                    InputRounds.lastRound(view), askedAt(id, view).plus(McpRequestState.TTL));
        }
        if (raised.get() != null) {
            throw raised.get();
        }
        Failure failure = ((ExecutionResult.Failed) result).failure();
        if (TokenUnavailableException.FAILURE_CLASS.equals(failure.errorClass())) {
            // Read back from the journal, such as when a later round is retried (#260)
            throw TokenUnavailableException.fromRecord(failure.message());
        }
        if (InsufficientScopeException.FAILURE_CLASS.equals(failure.errorClass())) {
            throw InsufficientScopeException.fromRecord(failure.message());
        }
        if (InputRounds.INVALID_PARAMS.equals(failure.errorClass())) {
            throw new IllegalArgumentException(failure.message());
        }
        throw new IllegalStateException(failure.message());
    }

    /**
     * The responses a first call sends before any question that it may take (SEP-2322, #1320):
     * those that accept a form, an object with {@code action: "accept"} and an object
     * {@code content}. Any other entry is ignored, as an entry under a key no step asks under
     * is, so the step it would answer is asked: a number or {@code null} instead of a response,
     * a {@code decline} or {@code cancel} of a question never asked, and an {@code accept}
     * without content, the consent a URL mode step takes only once its URL was shown.
     */
    public static ObjectNode earlyAnswers(JsonNode responses) {
        ObjectNode answers = MAPPER.createObjectNode();
        if (responses != null && responses.isObject()) {
            responses.properties().forEach(e -> {
                JsonNode response = e.getValue();
                if (response.isObject()
                        && "accept".equals(response.path("action").asString(null))
                        && response.path("content").isObject()) {
                    answers.set(e.getKey(), response);
                }
            });
        }
        return answers;
    }

    private static Map<NodePath, Object> byPath(ObjectNode values) {
        Map<NodePath, Object> byPath = new LinkedHashMap<>();
        values.properties().forEach(e -> byPath.put(new NodePath(e.getKey()), e.getValue()));
        return byPath;
    }

    /** When the call's last round asked, or, recorded without the time, when the call started. */
    private Instant askedAt(ExecutionId id, ExecutionView view) {
        return InputRounds.askedAt(view).orElseGet(() -> runner.record(id)
                .map(ExecutionRecord::createdAt).orElseGet(clock::instant));
    }

    /** The hidden execution of an inline call, if this store holds it for this principal. */
    public Optional<ExecutionRecord> find(ExecutionId executionId, String principal) {
        return runner.record(executionId)
                .filter(record -> MRTR.equals(record.labels().get(KIND)))
                .filter(record -> McpTaskService.digest(principal)
                        .equals(record.labels().get(PRINCIPAL)));
    }

    /**
     * The round the call waits on now: its questions, which are {@code null} when it does not
     * wait, the round that asked them, and the expiry of that round, so a state issued again for
     * them answers that round and expires with it.
     */
    public Round waiting(ExecutionId executionId) {
        ExecutionView view = runner.view(executionId);
        int last = InputRounds.lastRound(view);
        return new Round(null, InputRounds.questions(view, last), executionId, last,
                askedAt(executionId, view).plus(McpRequestState.TTL));
    }

    /** The recorded result of a completed call, if any. */
    public Optional<ObjectNode> result(ExecutionId executionId) {
        return runner.result(executionId)
                .filter(ExecutionResult.Completed.class::isInstance)
                .map(result -> (ObjectNode) ((ExecutionResult.Completed) result).result());
    }

    /** Cancels a call, unless it already ended, and what it waits on ({@link #whenCancelled}). */
    public void cancel(ExecutionId executionId) {
        runner.cancel(executionId);
        onCancel.accept(executionId);
    }

    /** The arguments the first round recorded. */
    public Optional<JsonNode> arguments(ExecutionId executionId) {
        return runner.input(executionId).map(JsonNode.class::cast);
    }

    /**
     * Fails the calls still waiting for answers past the expiry of their sealed state, at most
     * once per {@link #SWEEP_INTERVAL}: no retry can resume them any more. Each round issues a
     * new state, so a call expires from when its last round asked, not from when it started; a
     * state issued again for the same round keeps that round's expiry ({@link Round#expiresAt}).
     * What an expired call waits on is cancelled ({@link #whenCancelled}), such as an upstream
     * task left waiting for input, since no retry can answer it any more.
     */
    void sweepUnanswered() {
        Instant now = clock.instant();
        if (now.isBefore(lastSweep.plus(SWEEP_INTERVAL))) {
            return;
        }
        lastSweep = now;
        Instant cutoff = now.minus(McpRequestState.TTL);
        // Filtered by the store before the limit: older suspended tasks or sub-runs, however
        // many, cannot hide an expired call. A round asks after the call starts, so a call
        // started after the cutoff cannot be expired.
        for (ExecutionRecord record : runner.listLabelled(ExecutionStatus.SUSPENDED, KIND, MRTR,
                cutoff, SWEEP_LIMIT)) {
            // Read first without the call's lock, then again under it, where the call is failed:
            // an answer may resume it in between, and the round it asks then is not expired.
            // What it waits on is cancelled only if this sweep failed it.
            if (expired(runner.view(record.executionId()), record, cutoff)
                    && runner.failIf(record.executionId(), ExecutionStatus.SUSPENDED,
                            view -> expired(view, record, cutoff), new Failure(EXPIRED,
                                    "The call's questions went unanswered past its state's "
                                            + "expiry"))) {
                try {
                    // Another caller's call: never cancelled with the token of this one (#1631)
                    LiveCaller.runAs(null, () -> onCancel.accept(record.executionId()));
                } catch (RuntimeException e) {
                    // Best effort, as for a cancel: the next calls are still swept.
                }
            }
        }
    }

    /** Whether a call's last round asked before {@code cutoff}. */
    private static boolean expired(ExecutionView view, ExecutionRecord record, Instant cutoff) {
        return InputRounds.askedAt(view).orElse(record.createdAt()).isBefore(cutoff);
    }
}
