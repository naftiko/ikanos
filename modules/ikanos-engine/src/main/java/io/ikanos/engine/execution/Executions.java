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
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.function.Supplier;
import io.ikanos.durable.ActionFailedException;
import io.ikanos.durable.ActionOutcome;
import io.ikanos.durable.Command;
import io.ikanos.durable.ExecutionId;
import io.ikanos.durable.ExecutionRequest;
import io.ikanos.durable.ExecutionResult;
import io.ikanos.durable.ExecutionView;
import io.ikanos.durable.NodePath;
import io.ikanos.durable.Publication;
import io.ikanos.durable.Runner;
import io.ikanos.durable.store.EventRecord;
import io.ikanos.durable.core.DirectRunner;
import io.ikanos.engine.consumes.ConsumedInvocation;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.engine.consumes.http.StandardRequestHeaders;
import io.ikanos.engine.util.OperationStepExecutor;
import io.ikanos.spec.util.OperationStepElicitSpec;
import io.ikanos.spec.util.OperationStepRootsSpec;
import io.ikanos.spec.util.OperationStepSampleSpec;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The one entry point through which steps and single calls run, whatever exposed them.
 *
 * <p>Today every execution runs in the {@code none} mode, through the {@link DirectRunner}: the
 * Interpreter's commands are carried out inline, in the request thread, and nothing is kept. The
 * exception that ended a failed run is rethrown unchanged, so the adapters keep their status and
 * error mapping.</p>
 */
public final class Executions {

    /** Path of the single action of an inline {@code call:}. */
    static final NodePath CALL = NodePath.of("call");

    private static final Runner DIRECT = new DirectRunner();
    private static final AtomicLong SEQUENCE = new AtomicLong();

    /**
     * Carries a nested flow's question out of the calling step without it being recorded as that
     * step's failure: an action that throws an {@link Error} has no outcome, so a later run with
     * the answer invokes it again. The run that called the step turns it back into the
     * {@link InputRequiredException}.
     */
    private static final class Asked extends Error {
        private static final long serialVersionUID = 1L;
        private final transient InputRequiredException question;

        Asked(InputRequiredException question) {
            super(question.getMessage(), null, false, false);
            this.question = question;
        }
    }

    private Executions() {
    }

    /**
     * Runs a compiled sequence of steps and returns its run state.
     *
     * @throws RuntimeException the exception that ended the run, unchanged
     */
    public static StepRun runSteps(ExecutionTree tree, StepRun run, NodeRunner nodeRunner) {
        if (tree.isEmpty()) {
            return run;
        }
        DurableScope scope = DurableScope.current();
        // The caller asked for progress: report this run's steps, and none of the runs they
        // start. The caller asked to see what the call does: report each step, here and in the
        // flows the steps call (#73)
        StepProgress progress = StepProgress.start(Progress.take(), tree);
        NodeRunner runner = ExecutionLog.logging(
                progress != null ? progress.reporting(nodeRunner) : nodeRunner);
        StepInterpreter interpreter = new StepInterpreter(tree, run, runner);
        // Carried into each action, which may run on a thread of its own: the flows a step calls
        // see the answers addressed under that step's path.
        ExecutionInputs.Snapshot inputs = ExecutionInputs.capture();
        ExecutionResult result;
        ExecutionId steps = null;
        try {
            if (scope == null) {
                Map<NodePath, Object> updates = withoutUnaskedUrlAnswers(tree,
                        ExecutionInputs.current(tree, null), false);
                ExecutionInputs.recordAddressed(tree, updates);
                result = DIRECT.run(new ExecutionRequest(nextId(), null, updates, null),
                        interpreter, request -> ExecutionInputs.within(inputs, request.path(),
                                () -> runNode(request.action(), run, runner)));
            } else {
                // A task: each step is journaled, and one recorded by an earlier run is restored.
                ExecutionId id = scope.nextExecutionId();
                steps = id;
                // An answer under a requestKey goes to the step's first visit this execution's
                // journal has no answer for. The journal is read only for such an answer.
                result = scope.runNested(
                        new ExecutionRequest(id, null, withoutUnaskedUrlAnswers(tree,
                                ExecutionInputs.current(tree,
                                        answered(() -> scope.runner().view(id))), true), null),
                        interpreter, request -> {
                            // Shutting down: stop before this action, leaving it to the next
                            // process.
                            scope.checkNotStopping();
                            DurableScope child = scope.child(request.executionId(),
                                    request.path());
                            Object value = DurableScope.within(child,
                                    () -> ExecutionInputs.within(inputs, request.path(),
                                            () -> runJournaledNode(request.action(), run,
                                                    runner)));
                            // The events an emit step published commit with its outcome
                            List<EventRecord> published = child.drainPublished();
                            return published.isEmpty() ? value
                                    : new Publication(value, published);
                        });
                if (result instanceof ExecutionResult.Completed) {
                    // Recorded before this run started: walk the tree once against the journal,
                    // so the outputs mappings read are restored.
                    interpreter.next(scope.runner().view(id));
                }
            }
        } catch (Asked asked) {
            // A flow called by one of these steps asks: its keys already carry their prefix.
            // The URL steps this run finished travel with its questions.
            Map<String, JsonNode> done = finished(run);
            if (done.isEmpty()) {
                throw asked.question;
            }
            Map<String, JsonNode> carry = new LinkedHashMap<>(asked.question.carry());
            done.forEach(carry::putIfAbsent);
            throw new InputRequiredException(asked.question.questions(), carry);
        }
        if (result instanceof ExecutionResult.Completed) {
            if (progress != null) {
                progress.complete();
            }
            return run;
        }
        if (result instanceof ExecutionResult.Suspended suspended && scope != null
                && suspended.awaiting().stream().anyMatch(await -> await.request()
                        instanceof StepNode node && node.kind() == StepNode.Kind.AWAIT)) {
            // An await step waits for an event: the execution is parked, and the event, or the
            // wait's timeout, wakes it
            throw new DurableScope.Parked(steps);
        }
        if (result instanceof ExecutionResult.Suspended suspended) {
            // Only elicit, sample and roots steps await an update: the caller must answer them,
            // under the full
            // path of the steps that called this run, or the step's requestKey. Each message is
            // rendered now, from the inputs and the outputs of the steps that ran before it. A
            // URL mode step's URL is rendered too, with the id of its question, the same on every
            // visit. The URL steps already found done travel with the questions, so a later
            // round restores them instead of deciding again.
            Map<String, JsonNode> carry = finished(run);
            throw new InputRequiredException(suspended.awaiting().stream()
                    .map(await -> {
                        StepNode node = (StepNode) await.request();
                        String key = ExecutionInputs.keyOf(node, await.path()).value();
                        Map<String, Object> parameters = Elicitation.parameters(run);
                        // A sample or roots step asks with a request of its own, rendered now.
                        if (node.step() instanceof OperationStepSampleSpec sample) {
                            return new InputRequiredException.Question(key, null,
                                    ClientRequests.sampleRequest(sample, parameters));
                        }
                        if (node.step() instanceof OperationStepRootsSpec) {
                            return new InputRequiredException.Question(key, null,
                                    ClientRequests.rootsRequest());
                        }
                        OperationStepElicitSpec step = (OperationStepElicitSpec) node.step();
                        InputRequiredException.UrlRequest url = null;
                        if (step.isUrlMode()) {
                            String id = Elicitation.id(
                                    ExecutionInputs.qualify(node.path()).value(), carry);
                            parameters = Elicitation.urlParameters(run, id);
                            url = new InputRequiredException.UrlRequest(
                                    Elicitation.url(step, parameters));
                            Elicitation.dropEarlierVisits(node, visitOf(await.path(), node),
                                    carry);
                        }
                        return new InputRequiredException.Question(key, step, null,
                                Elicitation.message(step, parameters), url);
                    })
                    .toList(), carry);
        }
        throw rethrowable(run, result);
    }

    /**
     * Whether a journal holds an answer for a path. The journal is read on the first question
     * only, and once: a run with no answer under a {@code requestKey} never reads it.
     */
    static Predicate<NodePath> answered(Supplier<ExecutionView> journal) {
        return new Predicate<>() {
            private ExecutionView view;

            @Override
            public boolean test(NodePath path) {
                if (view == null) {
                    view = journal.get();
                }
                return view.update(path).isPresent();
            }
        };
    }

    /**
     * {@code answers} without those to a URL mode step never asked in this call, which only
     * responses a first call sent before any question can be (#1320): the step is asked, with
     * its URL, since the caller's consent is to a page it was shown. In a journaled run, such
     * answers are those of round 0, before any round asked; without a journal, those to a step
     * whose question id the state does not carry ({@link Elicitation#idCarried}), unless an
     * earlier round found it done.
     */
    static Map<NodePath, Object> withoutUnaskedUrlAnswers(ExecutionTree tree,
            Map<NodePath, Object> answers, boolean journaled) {
        Map<NodePath, Object> kept = answers;
        for (StepNode node : tree.nodes()) {
            if (answers.isEmpty() || node.kind() != StepNode.Kind.ELICIT
                    || !(node.step() instanceof OperationStepElicitSpec elicit)
                    || !elicit.isUrlMode()) {
                continue;
            }
            boolean asked = journaled ? ExecutionInputs.latestRound() > 0
                    : Elicitation.idCarried(node) || Elicitation.finishedOutput(node) != null;
            if (asked) {
                continue;
            }
            String path = node.path().value();
            if (kept == answers) {
                kept = new LinkedHashMap<>(answers);
            }
            kept.keySet().removeIf(key -> key.value().equals(path)
                    || key.value().startsWith(path + "@"));
        }
        return kept;
    }

    /** The visit of {@code node} that {@code awaited} names: 1 for the node's own path. */
    private static int visitOf(NodePath awaited, StepNode node) {
        String first = node.path().value();
        return awaited.value().equals(first) ? 1
                : Integer.parseInt(awaited.value().substring(first.length() + 1));
    }

    /**
     * The outputs of the URL mode steps found done, to carry with the questions that leave
     * {@code run}: its own, and those of every run of the request, such as a called flow's.
     */
    private static Map<String, JsonNode> finished(StepRun run) {
        Map<String, JsonNode> done = new LinkedHashMap<>(ExecutionInputs.finished());
        done.putAll(run.finished());
        return done;
    }

    /**
     * The key prefix of the step running on this thread: the path of each flow-call step on the
     * way, then the step's own path, each followed by {@code /}. A consumed call that passes an
     * upstream's questions through keys them under it.
     */
    public static String currentKeyPrefix() {
        return ExecutionInputs.callerPrefix();
    }

    /**
     * Runs a prepared inline {@code call:} as a one-action execution and returns its result. The
     * result is not checked for success: a single call passes the upstream status through.
     *
     * @throws Exception the exception the invocation raised, unchanged
     */
    public static ConsumedResult invoke(ConsumedInvocation invocation) throws Exception {
        StepRun run = new StepRun(null);
        ExecutionResult result = DIRECT.run(ExecutionRequest.of(nextId(), null), view -> {
            var outcome = view.outcome(CALL);
            if (outcome.isEmpty()) {
                return List.of(new Command.ScheduleAction(CALL, invocation, null));
            }
            if (outcome.get() instanceof ActionOutcome.Failed failed) {
                return List.of(new Command.Fail(failed.failure()));
            }
            return List.of(new Command.Complete(
                    ((ActionOutcome.Succeeded) outcome.get()).value()));
        }, request -> {
            try {
                return ((ConsumedInvocation) request.action()).invoke();
            } catch (Exception e) {
                run.fail(e);
                throw new ActionFailedException(StepInterpreter.failureOf(e), e);
            }
        });
        if (result instanceof ExecutionResult.Completed completed) {
            return (ConsumedResult) completed.result();
        }
        Exception failure = run.failure();
        throw failure != null ? failure : rethrowable(run, result);
    }

    /** Runs one action node, marking it evaluated so the Interpreter never restores it again. */
    private static Object runNode(Object action, StepRun run, NodeRunner nodeRunner)
            throws ActionFailedException {
        StepNode node = (StepNode) action;
        try {
            Object output = nodeRunner.run(node, run);
            if (node.kind() != StepNode.Kind.AWAIT) {
                // An await's action only registers its wait: the step is done once it arrives
                run.markEvaluated(node.path());
            }
            return output;
        } catch (InputRequiredException e) {
            throw new Asked(e);
        } catch (RuntimeException e) {
            run.fail(e);
            throw new ActionFailedException(StepInterpreter.failureOf(e), e);
        }
    }

    /**
     * Runs one action node of a journaled execution. A call step journals its output and the
     * response it read ({@link RestoredResult#journal}), so a restart restores both. A call step
     * whose response has a body but no JSON output, such as a binary body, fails: its outcome
     * could not be journaled, and a restart would restore it as a response without a body. The
     * failure is journaled, so a replay fails the same way.
     */
    private static Object runJournaledNode(Object action, StepRun run, NodeRunner nodeRunner)
            throws ActionFailedException {
        Object output = runNode(action, run, nodeRunner);
        StepNode node = (StepNode) action;
        if (node.kind() == StepNode.Kind.CALL && output == null && run.lastResult() != null
                && run.lastResult().hasBody()) {
            IllegalStateException e = new IllegalStateException("Step '"
                    + node.step().getName() + "' returned a response that is not JSON, which a "
                    + "durable task cannot journal; call it outside the task, or map it to JSON");
            run.fail(e);
            throw new ActionFailedException(StepInterpreter.failureOf(e), e);
        }
        if (node.kind() == StepNode.Kind.CALL) {
            JsonNode journaled = RestoredResult.journal(
                    output instanceof JsonNode json ? json : null, run.lastResult());
            // The outcome, which the status of an accepted step no longer tells
            String outcome = node.step() == null ? null
                    : StepOutcomes.get(run.runtimeParameters(), node.step().getName());
            if (outcome != null && journaled instanceof ObjectNode object) {
                object.put(RestoredResult.OUTCOME, outcome);
            }
            return journaled;
        }
        return output;
    }

    static RuntimeException rethrowable(StepRun run, ExecutionResult result) {
        if (run.failure() instanceof RuntimeException runtime) {
            return runtime;
        }
        if (run.failure() != null) {
            return new IllegalStateException(run.failure().getMessage(), run.failure());
        }
        if (result instanceof ExecutionResult.Failed failed) {
            // A failure recorded by an earlier run of a journaled execution: no exception here.
            // A decline is raised as one again, so a retry after a restart still answers 409.
            if (InputDeclinedException.class.getSimpleName()
                    .equals(failed.failure().errorClass())) {
                return new InputDeclinedException(failed.failure().message());
            }
            // An upstream failure too, so a retry after a restart still answers 502, not 500.
            if (OperationStepExecutor.StepFailedException.class.getSimpleName()
                    .equals(failed.failure().errorClass())) {
                return OperationStepExecutor.StepFailedException.restored(
                        failed.failure().message());
            }
            // A refused precondition too, so a retry after a restart is still bad input (#1001)
            if (StandardRequestHeaders.InvalidPreconditionException.class.getSimpleName()
                    .equals(failed.failure().errorClass())) {
                return new StandardRequestHeaders.InvalidPreconditionException(
                        failed.failure().message());
            }
            return new IllegalStateException(failed.failure().message());
        }
        return new IllegalStateException("The execution did not complete: " + result);
    }

    static ExecutionId nextId() {
        return new ExecutionId("direct-" + SEQUENCE.incrementAndGet());
    }
}
