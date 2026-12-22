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

import tools.jackson.databind.JsonNode;
import io.ikanos.engine.observability.TelemetryBootstrap;
import io.ikanos.validation.GuardNames;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import io.ikanos.durable.ActionOutcome;
import io.ikanos.durable.Command;
import io.ikanos.durable.ExecutionView;
import io.ikanos.durable.Failure;
import io.ikanos.durable.Interpreter;
import io.ikanos.durable.NodePath;
import io.ikanos.spec.util.OperationStepAwaitSpec;

import io.ikanos.validation.StepGuard;
/**
 * The Ikanos {@link Interpreter} for a sequence of steps.
 *
 * <p>It walks the tree in order: the first action without an outcome is scheduled; a failed
 * action fails the execution; the first step that asks the caller ({@code elicit},
 * {@code sample} or {@code roots}) without an answer awaits one, with every such step right
 * after it that reads none of the steps awaiting ({@link Elicitation#reads}, and the names its
 * {@code onlyIf} reads), so they are asked in one round, and any other node, an {@code end} step
 * included, ends the round before its guard is evaluated; a lookup is evaluated in place, since it only reads earlier
 * outputs; when every node is done, the execution completes. The step outputs themselves stay in
 * the {@link StepRun}, which the {@link NodeRunner} updates as each step runs. On a journaled
 * execution, an action whose outcome an earlier run recorded is not run again: its output is
 * restored into the {@link StepRun} from that outcome.</p>
 */
public final class StepInterpreter implements Interpreter {

    private final ExecutionTree tree;
    private final StepRun run;
    private final NodeRunner nodeRunner;

    public StepInterpreter(ExecutionTree tree, StepRun run, NodeRunner nodeRunner) {
        this.tree = tree;
        this.run = run;
        this.nodeRunner = nodeRunner;
    }

    @Override
    public List<Command> next(ExecutionView view) {
        // The questions of this round: the first step without an answer that asks the caller
        // (elicit, sample or roots), and each such step right after it that reads none of the
        // steps already asked, so a caller answers independent input requests in one round
        // (SEP-2322). Any other step ends the round.
        List<Command> asked = new ArrayList<>();
        Set<String> askedSteps = new HashSet<>();
        for (StepNode node : tree.nodes()) {
            if (run.isEnded()) {
                // A choice whose path reached an end: the flow ends there too
                return List.of(new Command.Complete(null));
            }
            if (run.isSkipped(node.path())) {
                continue;
            }
            // Once a step is asked, a node joins the round only if it asks the caller and reads none
            // of the steps asked, its guard included: an end step, a call or a step guarded on a
            // pending answer ends the round, before its guard is evaluated or the run ends there.
            if (!asked.isEmpty() && node.kind() != StepNode.Kind.SKIP
                    && !joinsRound(node, askedSteps)) {
                break;
            }
            // An action with an outcome already ran, so its guard held: evaluating it again would
            // see the step's own output.
            if (!run.isEvaluated(node.path()) && node.step() != null
                    && node.step().getOnlyIf() != null
                    && !(node.kind().isAction() && view.outcome(node.path()).isPresent())) {
                boolean runs;
                try {
                    runs = StepGuard.holds(node.step().getName(), node.step().getOnlyIf(),
                            Elicitation.parameters(run), nodeRunner.guardEvaluationLimit());
                } catch (RuntimeException e) {
                    run.fail(e);
                    return List.of(new Command.Fail(failureOf(e)));
                }
                if (!runs) {
                    // Skipped: no output, nothing journaled. The guard reads only what the run
                    // already holds, so a replay skips the step again.
                    TelemetryBootstrap.get().recordStepSkipped(node.index(),
                            node.step().getName());
                    run.markSkipped(node.path());
                    continue;
                }
            }
            if (node.kind() == StepNode.Kind.END) {
                // An early end: the run completes as a success, and the output is built from
                // what the steps before it gathered.
                run.markEvaluated(node.path());
                run.markEnded();
                return List.of(new Command.Complete(null));
            }
            if (node.kind().awaitsCaller()) {
                if (!run.isEvaluated(node.path())) {
                    if (!asked.isEmpty() && !Collections.disjoint(
                            Elicitation.reads(node.step()), askedSteps)) {
                        break;
                    }
                    String stepName = node.step().getName();
                    // A URL mode step is asked again, under its next visit, each time its check
                    // says the interaction is not done: the latest answer decides.
                    // Under none, the visits before the latest answered one are no longer carried.
                    int dropped = Elicitation.droppedVisits(node);
                    int visit = answeredVisits(view, node, dropped);
                    if (visit == dropped) {
                        asked.add(new Command.AwaitUpdate(node.path().visit(dropped + 1), node));
                        askedSteps.add(stepName);
                        continue;
                    }
                    run.setAnswer(node.path(), view.update(node.path().visit(visit)).get());
                    try {
                        nodeRunner.run(node, run);
                    } catch (InteractionPendingException e) {
                        asked.add(new Command.AwaitUpdate(node.path().visit(visit + 1), node));
                        askedSteps.add(stepName);
                        continue;
                    } catch (RuntimeException e) {
                        run.fail(e);
                        return List.of(new Command.Fail(failureOf(e)));
                    }
                    run.markEvaluated(node.path());
                }
            } else if (!asked.isEmpty()) {
                if (node.kind() != StepNode.Kind.SKIP) {
                    break;
                }
            } else if (node.kind() == StepNode.Kind.AWAIT) {
                if (!run.isEvaluated(node.path())) {
                    List<Command> waiting = awaitEvent(node, view);
                    if (waiting != null) {
                        return waiting;
                    }
                }
            } else if (node.kind() == StepNode.Kind.LOOKUP) {
                if (!run.isEvaluated(node.path())) {
                    try {
                        nodeRunner.run(node, run);
                    } catch (RuntimeException e) {
                        run.fail(e);
                        return List.of(new Command.Fail(failureOf(e)));
                    }
                    run.markEvaluated(node.path());
                }
            } else if (node.kind().isAction()) {
                Optional<ActionOutcome> outcome = view.outcome(node.path());
                if (outcome.isEmpty()) {
                    return List.of(new Command.ScheduleAction(node.path(), node, null));
                }
                if (outcome.get() instanceof ActionOutcome.Failed failed) {
                    return List.of(new Command.Fail(failed.failure()));
                }
                if (!run.isEvaluated(node.path())) {
                    // Recorded by an earlier run of this execution: restore the step's output
                    // instead of running the step again.
                    Object value = ((ActionOutcome.Succeeded) outcome.get()).value();
                    if (node.kind() == StepNode.Kind.CHOICE) {
                        ChoiceRunner.restore(node.step().getName(),
                                value instanceof JsonNode json ? json : null, run);
                    } else if (node.kind() == StepNode.Kind.PARALLEL) {
                        ParallelTracks.restore(node.step().getName(),
                                value instanceof JsonNode json ? json : null, run);
                    } else if (node.kind() == StepNode.Kind.FOREACH) {
                        ForEachRunner.restore(node.step().getName(), value, run);
                    } else {
                        run.restoreOutput(node.step() != null ? node.step().getName() : null,
                                value, node.kind() == StepNode.Kind.CALL);
                    }
                    run.markEvaluated(node.path());
                }
            }
        }
        return asked.isEmpty() ? List.of(new Command.Complete(null)) : asked;
    }

    /**
     * An {@code await} step: registers its wait (an action, recorded once), then waits for what
     * arrives at {@link #arrival} of its path, the event or the timeout, whichever came first.
     *
     * @return the commands that end the round, or {@code null} once the step's output is set
     */
    private List<Command> awaitEvent(StepNode node, ExecutionView view) {
        Optional<ActionOutcome> registered = view.outcome(node.path());
        if (registered.isEmpty()) {
            return List.of(new Command.ScheduleAction(node.path(), node, null));
        }
        if (registered.get() instanceof ActionOutcome.Failed failed) {
            return List.of(new Command.Fail(failed.failure()));
        }
        NodePath arrival = arrival(node.path());
        Optional<Object> arrived = view.update(arrival);
        if (arrived.isEmpty()) {
            return List.of(new Command.AwaitUpdate(arrival, node));
        }
        JsonNode output = AWAIT_MAPPER.valueToTree(arrived.get());
        OperationStepAwaitSpec step = (OperationStepAwaitSpec) node.step();
        if (output.path(TIMED_OUT).asBoolean(false) && !step.continuesOnTimeout()) {
            IllegalStateException e = new IllegalStateException("Step '" + step.getName()
                    + "' waited " + step.getTimeoutMs() + " ms for " + String.join(" or ",
                            step.getEventNames()) + " and timed out: declare onTimeout:"
                    + " continue to go on with " + step.getName() + ".timedOut");
            run.fail(e);
            return List.of(new Command.Fail(new Failure(AWAIT_TIMEOUT, e.getMessage())));
        }
        run.restoreOutput(step.getName(), output, false);
        run.markEvaluated(node.path());
        return null;
    }

    /** The failure class of an {@code await} step that timed out under {@code onTimeout: fail}. */
    public static final String AWAIT_TIMEOUT = "AwaitTimeout";
    /** The output field of an {@code await} step that tells whether it timed out. */
    public static final String TIMED_OUT = "timedOut";
    private static final tools.jackson.databind.ObjectMapper AWAIT_MAPPER =
            io.ikanos.spec.util.IkanosMappers.json();

    /** Where what an {@code await} step waits for is delivered: the event or its timeout. */
    public static NodePath arrival(NodePath step) {
        return step.child("arrival");
    }

    /**
     * Whether {@code node} is asked in a round that already asks {@code askedSteps}: it asks the
     * caller and reads none of them, in its request or in its {@code onlyIf}, which counts as a
     * read since the guard cannot be decided before the step it names is answered. A guard
     * names a step as it reads it ({@link GuardNames#matches}): {@code pick_ship} reads an asked
     * step {@code pick-ship}.
     */
    private static boolean joinsRound(StepNode node, Set<String> askedSteps) {
        if (!node.kind().awaitsCaller() || node.step() == null) {
            return false;
        }
        for (String name : StepGuard.referencedNames(node.step().getOnlyIf())) {
            if (!GuardNames.matches(askedSteps, name).isEmpty()) {
                return false;
            }
        }
        return Collections.disjoint(Elicitation.reads(node.step()), askedSteps);
    }

    /**
     * How many visits of an {@code elicit} step have an answer, counting from {@code dropped}
     * visits whose answers are no longer carried: {@code dropped} when the caller has not
     * answered the next one yet. A form step has at most one visit; a URL mode step one more
     * each time its check found the interaction not done.
     */
    static int answeredVisits(ExecutionView view, StepNode node, int dropped) {
        int visits = dropped;
        while (view.update(node.path().visit(visits + 1)).isPresent()) {
            visits++;
        }
        return visits;
    }

    static Failure failureOf(Exception e) {
        String simpleName = e.getClass().getSimpleName();
        return new Failure(simpleName.isEmpty() ? e.getClass().getName() : simpleName,
                e.getMessage());
    }
}
