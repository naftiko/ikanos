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
import io.ikanos.spec.util.OperationStepElicitSpec;

/**
 * The Ikanos {@link Interpreter} for a sequence of steps.
 *
 * <p>It walks the tree in order: the first action without an outcome is scheduled; a failed
 * action fails the execution; the first {@code elicit} step without an answer awaits one, with
 * every {@code elicit} step right after it that reads none of the steps awaiting, so they are
 * asked in one round; a lookup is evaluated in place, since it only reads earlier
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
        // The questions of this round: the first elicit step without an answer, and each elicit
        // step right after it that reads none of the steps already asked, so a caller answers
        // independent questions in one round (SEP-2322). Any other step ends the round.
        List<Command> asked = new ArrayList<>();
        Set<String> askedSteps = new HashSet<>();
        boolean askedOther = false;
        for (StepNode node : tree.nodes()) {
            if (node.kind().awaitsCaller()) {
                if (!run.isEvaluated(node.path())) {
                    // Only elicit steps are asked together: a sample or roots step asks alone.
                    if (!asked.isEmpty() && (node.kind() != StepNode.Kind.ELICIT
                            || askedOther || !Collections.disjoint(
                                    Elicitation.reads((OperationStepElicitSpec) node.step()),
                                    askedSteps))) {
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
                        askedOther |= node.kind() != StepNode.Kind.ELICIT;
                        continue;
                    }
                    run.setAnswer(node.path(), view.update(node.path().visit(visit)).get());
                    try {
                        nodeRunner.run(node, run);
                    } catch (InteractionPendingException e) {
                        asked.add(new Command.AwaitUpdate(node.path().visit(visit + 1), node));
                        askedSteps.add(stepName);
                        askedOther |= node.kind() != StepNode.Kind.ELICIT;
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
                    run.restoreOutput(node.step() != null ? node.step().getName() : null,
                            ((ActionOutcome.Succeeded) outcome.get()).value(),
                            node.kind() == StepNode.Kind.CALL);
                    run.markEvaluated(node.path());
                }
            }
        }
        return asked.isEmpty() ? List.of(new Command.Complete(null)) : asked;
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
