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
package io.ikanos.validation;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import io.ikanos.validation.GuardNames;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.aggregates.AggregateFlowSpec;
import io.ikanos.spec.aggregates.AggregateSpec;
import io.ikanos.spec.exposes.ServerSpec;
import io.ikanos.spec.exposes.mcp.McpServerResourceSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.exposes.mcp.McpServerToolSpec;
import io.ikanos.spec.exposes.rest.RestServerOperationSpec;
import io.ikanos.spec.exposes.rest.RestServerResourceSpec;
import io.ikanos.spec.exposes.rest.RestServerSpec;
import io.ikanos.spec.util.OperationStepCallSpec;
import io.ikanos.spec.util.OperationStepChoiceSpec;
import io.ikanos.spec.util.OperationStepInputRequestSpec;
import io.ikanos.spec.util.OperationStepEndSpec;
import io.ikanos.spec.util.OperationStepForEachSpec;
import io.ikanos.spec.util.OperationStepParallelSpec;
import io.ikanos.spec.util.OperationStepSequenceSpec;
import io.ikanos.spec.util.OperationStepSpec;

import io.ikanos.validation.StepGuard;
/**
 * Checks the {@code onlyIf:} guards of every step when a capability loads and in
 * {@code ikanos validate}.
 *
 * <ul>
 * <li>A guard that is not a bare name and does not parse as CEL is an <b>error</b>: the step
 * could never run.</li>
 * <li>A guard that compares an outcome ({@code outcome.<step>}) with a word that is not one of
 * {@link StepOutcomeNames#VOCABULARY} is an <b>error</b>: it can never hold.</li>
 * <li>A guard that names a variable the step cannot see is a <b>warning</b>: the variable is
 * absent at run time, so the term that reads it is false and the step is skipped unless the
 * rest of the guard holds without it, which is usually a typo. A step sees the
 * inputs and {@code with} values of its unit, the outputs of the steps before it, and the
 * caller root ({@code auth}).</li>
 * <li>A CEL guard that subtracts names which, joined by {@code -}, name something the step can
 * see ({@code get-ship.count > 0} when a step is named {@code get-ship}) is a <b>warning</b>: CEL
 * reads the dash as minus, and the name is written {@code get_ship}.</li>
 * <li>A guard on the last step of a tool, a REST operation or a flow that has no
 * {@code mappings} is a <b>warning</b>: with no mappings, the answer is the result of the last
 * step that ran, so a skipped last step answers the result of the step before it. That is
 * intended when the guarded step only has a side effect, and {@code mappings} choose the answer
 * otherwise. An MCP resource has no {@code mappings}, so it is not checked. An {@code end} is
 * never reported itself: the last step that is not an {@code end} is checked, since a step
 * skipped before an {@code end} leaves the answer to the step before it too.</li>
 * </ul>
 */
public final class StepGuardValidator {

    private static final Pattern URI_VARIABLE = Pattern.compile("\\{([A-Za-z0-9_.-]+)\\}");

    private StepGuardValidator() {
    }

    /**
     * One step list and what its steps can read before the first step runs.
     *
     * @param unmapped whether the unit can declare {@code mappings} and declares none, so its
     *        answer is the result of its last step that ran
     */
    private record Container(String where, Map<String, OperationStepSpec> steps,
            Set<String> names, boolean declaresOutcome, boolean unmapped) {
    }

    /**
     * @throws IllegalArgumentException naming each guard that does not parse
     */
    public static void validate(IkanosSpec spec) {
        List<String> errors = findErrors(spec);
        if (!errors.isEmpty()) {
            throw new IllegalArgumentException(String.join("; ", errors));
        }
    }

    /** A guard of a step: its {@code onlyIf}, or one of its success criteria. */
    private record Guard(String label, String expression) {
    }

    private static List<Guard> guardsOf(OperationStepSpec step, String where) {
        List<Guard> guards = new ArrayList<>();
        if (step.getOnlyIf() != null) {
            guards.add(new Guard("The onlyIf of step '" + step.getName() + "' in " + where,
                    step.getOnlyIf()));
        }
        if (step instanceof OperationStepCallSpec call && call.getSuccessCriteria() != null) {
            for (String criterion : call.getSuccessCriteria()) {
                guards.add(new Guard("A success criterion of step '" + step.getName() + "' in "
                        + where, criterion));
            }
        }
        return guards;
    }

    /**
     * The deepest nesting of parallel steps before a warning: memo decision, 3 levels. Each
     * parallel step is one level; a sequence track is the body of its track, not a level.
     */
    static final int MAX_NESTING = 3;

    /** What a walk of the steps finds. */
    private record Findings(List<String> errors, List<String> warnings, Set<String> declared) {
    }

    /**
     * The guards that do not parse, those that compare an outcome with a word that is not one,
     * the reserved name {@code outcome}, and the misuses of tracks and sequences, each with where
     * it is.
     */
    public static List<String> findErrors(IkanosSpec spec) {
        return walk(spec).errors();
    }

    /**
     * What a guard reading a name that is never there does: the term that reads it is false, so
     * the guard holds only when the rest of it decides without that name ({@code a || b} with
     * {@code a} true).
     */
    static String whenAbsent(boolean criterion) {
        return criterion
                ? "the criterion holds only if the rest of it does without that name."
                : "the step is skipped unless the rest of its guard holds without that name.";
    }

    /**
     * The guards that name a variable their step cannot see, the steps an unguarded
     * {@code end} makes unreachable, steps nested deeper than {@link #MAX_NESTING} levels,
     * and the guarded last steps of units with no {@code mappings}.
     */
    public static List<String> findWarnings(IkanosSpec spec) {
        return walk(spec).warnings();
    }

    private static Findings walk(IkanosSpec spec) {
        Findings findings = new Findings(new ArrayList<>(), new ArrayList<>(), new HashSet<>());
        for (Container container : containers(spec)) {
            // An end answers what the steps before it gathered, run or skipped: the step that
            // decides the answer is the last one that is not an end
            OperationStepSpec last = null;
            for (OperationStepSpec step : container.steps().values()) {
                if (!(step instanceof OperationStepEndSpec)) {
                    last = step;
                }
            }
            if (container.unmapped() && last != null && last.getOnlyIf() != null) {
                findings.warnings().add("The last step '" + last.getName() + "' of "
                        + container.where() + " has an onlyIf and the "
                        + kind(container.where()) + " has no mappings: when the step is"
                        + " skipped, the answer is the result of the last step that ran."
                        + " Declare mappings to choose the answer.");
            }
            // The names no step produces: inputs, 'with' values, the roots, the items of loops
            findings.declared().clear();
            findings.declared().addAll(container.names());
            if (container.declaresOutcome()) {
                findings.errors().add(reserved("An input or a 'with' key", container.where()));
            }
            visit(container.steps(), new HashSet<>(container.names()), new HashSet<>(),
                    container.where(), 0, Set.of(), null, findings);
        }
        return findings;
    }

    /**
     * Checks a step list.
     *
     * @param visible what its first step can read: inputs, {@code with} values, earlier steps
     * @param outcomes the earlier steps and tracks whose outcome it can read: a call step, a
     *     choice whose path can record one, or a track holding either (see {@link #recordsOutcome})
     * @param depth how many parallel, forEach and choice steps hold this list
     * @param siblings in a track, the names of the other tracks of its group; empty otherwise
     * @param noEnd why an {@code end} may not be here: {@code "track"} inside a parallel track,
     *        {@code "do"} inside a forEach do, where it would end only the track or the item;
     *        {@code null} where an end ends the flow (a choice path passes its own on)
     */
    private static void visit(Map<String, OperationStepSpec> steps, Set<String> visible,
            Set<String> outcomes, String where, int depth, Set<String> siblings, String noEnd,
            Findings findings) {
        List<String> errors = findings.errors();
        List<String> warnings = findings.warnings();
        String endedBy = null;
        // The tracks of the parallel steps of this list, by name: each must be unique, as the
        // steps after the groups read every track under its name
        Map<String, String> trackOwners = new java.util.HashMap<>();
        for (OperationStepSpec step : List.copyOf(steps.values())) {
            if (endedBy != null) {
                warnings.add("Step '" + step.getName() + "' in " + where + " never runs: step '"
                        + endedBy + "' before it always ends the flow. Guard that step with"
                        + " onlyIf.");
                break;
            }
            if (StepOutcomeNames.ROOT.equals(step.getName())) {
                errors.add(reserved("A step", where));
            }
            if (readsSibling(step.getName(), siblings)) {
                errors.add(sameNameAsSibling("Step", step.getName(), where));
            }
            // A track or a do that is a sequence is walked through its steps, never as a step
            // of a list: a sequence met here is misplaced, and would never run.
            if (step instanceof OperationStepSequenceSpec) {
                errors.add("Step '" + step.getName() + "' in " + where + " is a sequence, which"
                        + " is only allowed as a track of a parallel step, the do of a forEach"
                        + " step or a path of a choice.");
            }
            if (step instanceof OperationStepEndSpec && "track".equals(noEnd)) {
                errors.add("Step '" + step.getName() + "' in " + where + " ends the flow from"
                        + " inside a parallel track, where it would end only its track. End the"
                        + " flow after the parallel step.");
            } else if (step instanceof OperationStepEndSpec && "do".equals(noEnd)) {
                errors.add("Step '" + step.getName() + "' in " + where + " ends the flow from"
                        + " inside a do, where it would end only the current item. End the flow"
                        + " after the forEach step.");
            }
            if (step instanceof OperationStepInputRequestSpec && depth > 0) {
                errors.add("Step '" + step.getName() + "' in " + where + " asks the caller from"
                        + " inside a parallel track, a forEach step or a choice, where questions"
                        + " are not supported. Ask before that step.");
            }
            checkGuards(step, visible, outcomes, where, siblings, findings);
            checkSiblingReads(step, where, siblings, findings);
            if (step instanceof OperationStepParallelSpec parallel) {
                for (String track : parallel.getTracks().keySet()) {
                    String owner = trackOwners.putIfAbsent(track, parallel.getName());
                    if (owner != null) {
                        errors.add("Track '" + track + "' of " + where + ", parallel step '"
                                + parallel.getName() + "' has the name of a track of parallel"
                                + " step '" + owner + "': the steps after them read each track"
                                + " under its name. Rename one.");
                    }
                }
                visitTracks(parallel, steps.keySet(), visible, outcomes, where, depth, siblings,
                        findings);
            }
            if (step instanceof OperationStepForEachSpec forEach) {
                visitForEach(forEach, visible, outcomes, where, depth, siblings, noEnd, findings);
            }
            if (step instanceof OperationStepChoiceSpec choice) {
                visitChoice(choice, visible, outcomes, where, depth, siblings, noEnd, findings);
            }
            if (step instanceof OperationStepEndSpec && step.getOnlyIf() == null) {
                endedBy = step.getName();
            }
            addName(visible, step.getName());
            if (recordsOutcome(step)) {
                addName(outcomes, step.getName());
            }
        }
    }

    /**
     * Checks a {@code forEach} step: its {@code items} and {@code limit} are read like guards,
     * and its {@code do} sees the steps before it and the current item.
     */
    private static void visitForEach(OperationStepForEachSpec forEach, Set<String> visible,
            Set<String> outcomes, String where, int depth, Set<String> siblings, String noEnd,
            Findings findings) {
        String label = "The items of step '" + forEach.getName() + "' in " + where;
        String error = StepGuard.parseError(forEach.getItems());
        if (error != null) {
            findings.errors().add(label + " is not a valid CEL expression: " + error);
        } else {
            Set<String> explained = warnDashedNames(label, forEach.getItems(), visible,
                    findings.warnings());
            for (String name : StepGuard.referencedNames(forEach.getItems())) {
                if (explained.contains(name)) {
                    continue;
                }
                if (readsSibling(name, siblings)) {
                    findings.errors().add(label + " reads track '" + name + "', which runs at"
                            + " the same time: a track sees only the steps before its parallel"
                            + " step.");
                } else if (!visible.contains(name)) {
                    findings.warnings().add(label + " reads '" + name + "', which no input,"
                            + " 'with' value or earlier step provides: the step runs over no"
                            + " item.");
                }
            }
            // A step's output, at any level: an earlier step, a track, a step of an enclosing
            // list; not an input, a 'with' value or a loop's item.
            boolean overAStep = StepGuard.referencedNames(forEach.getItems()).stream()
                    .anyMatch(name -> visible.contains(name)
                            && !findings.declared().contains(name));
            if (overAStep && forEach.getLimit() == null) {
                findings.warnings().add("Step '" + forEach.getName() + "' in " + where
                        + " runs over the result of a step with no limit: a long list makes the"
                        + " call slow. Set 'limit', or bind it to an input.");
            }
        }
        if (forEach.getLimit() instanceof String limit && !limit.isBlank()) {
            String limitLabel = "The limit of step '" + forEach.getName() + "' in " + where;
            String limitError = StepGuard.parseError(limit);
            if (limitError != null) {
                findings.errors().add(limitLabel + " is not a valid CEL expression: " + limitError);
            }
            Set<String> explained = limitError != null ? Set.of()
                    : warnDashedNames(limitLabel, limit, visible, findings.warnings());
            for (String name : StepGuard.referencedNames(limit)) {
                if (explained.contains(name)) {
                    continue;
                }
                if (readsSibling(name, siblings)) {
                    findings.errors().add(limitLabel + " reads track '" + name + "', which runs"
                            + " at the same time: a track sees only the steps before its parallel"
                            + " step.");
                } else if (!visible.contains(name)) {
                    findings.warnings().add("The limit of step '" + forEach.getName() + "' in "
                            + where + " reads '" + name + "', which no input, 'with' value or"
                            + " earlier step provides: every item runs.");
                }
            }
        }
        OperationStepSpec body = forEach.getDo();
        if (body == null) {
            return;
        }
        String inner = where + ", forEach step '" + forEach.getName() + "'";
        // One level per forEach step: a sequence do is the body, not a level
        int bodyDepth = depth + 1;
        if (bodyDepth > MAX_NESTING) {
            findings.warnings().add("The do of step '" + forEach.getName() + "' in " + where
                    + " is nested more than " + MAX_NESTING + " levels deep (parallel"
                    + " steps, forEach steps and choices), which makes the flow hard to read and to"
                    + " trace.");
        }
        String item = forEach.itemName();
        if (StepOutcomeNames.ROOT.equals(item) || Templates.CALLER_ROOT.equals(item)) {
            findings.errors().add("Step '" + forEach.getName() + "' in " + where + " names its"
                    + " item '" + item + "', which is reserved (" + StepOutcomeNames.ROOT
                    + ".<step> for the outcomes, " + Templates.CALLER_ROOT + " for the caller's"
                    + " claims). Choose another 'as'.");
        }
        Set<String> bodyVisible = new HashSet<>(visible);
        Set<String> bodyOutcomes = new HashSet<>(outcomes);
        addName(bodyVisible, item);
        addName(findings.declared(), item);
        if (body instanceof OperationStepSequenceSpec) {
            // The sequence's own guard, evaluated for each item before its steps run
            checkGuards(body, bodyVisible, bodyOutcomes, inner, siblings, findings);
        }
        visit(stepsOf(body.getName(), body), bodyVisible, bodyOutcomes, inner,
                bodyDepth,
                // An iteration has no early exit: an end would end only the current item's run
                siblings, "do", findings);
    }

    /**
     * Checks a {@code choice} step: its {@code if} is read like a guard, and each path sees the
     * steps before it.
     */
    private static void visitChoice(OperationStepChoiceSpec choice, Set<String> visible,
            Set<String> outcomes, String where, int depth, Set<String> siblings, String noEnd,
            Findings findings) {
        String label = "The if of step '" + choice.getName() + "' in " + where;
        if (choice.getIf() == null || choice.getIf().isBlank()) {
            // An empty condition holds, as an absent onlyIf does: then would always run.
            findings.errors().add("Step '" + choice.getName() + "' in " + where + " is a choice"
                    + " without an 'if'.");
        }
        if (choice.getThen() == null) {
            findings.errors().add("Step '" + choice.getName() + "' in " + where + " is a choice"
                    + " without a 'then' path.");
        }
        String error = StepGuard.parseError(choice.getIf());
        if (error != null) {
            findings.errors().add(label + " is not a valid CEL expression: " + error);
        } else {
            for (String unknown : StepGuard.unknownOutcomes(choice.getIf())) {
                findings.errors().add(label + " compares an outcome with '" + unknown
                        + "', which is not one: use "
                        + String.join(", ", StepOutcomeNames.VOCABULARY) + ".");
            }
            for (String outcomeOf : StepGuard.outcomeSteps(choice.getIf())) {
                if (readsSibling(outcomeOf, siblings)) {
                    findings.errors().add(label + " reads the outcome of track '" + outcomeOf
                            + "', which runs at the same time: a track sees only the steps"
                            + " before its parallel step.");
                } else if (!outcomes.contains(outcomeOf)) {
                    findings.warnings().add(label + " reads the outcome of '" + outcomeOf
                            + "', which no earlier step has: "
                            + (choice.getElse() != null ? "the else path runs unless the rest"
                                    + " of the if holds without that name."
                                    : "the then path runs only if the rest of the if holds"
                                            + " without that name."));
                }
            }
            Set<String> explained = warnDashedNames(label, choice.getIf(), visible,
                    findings.warnings());
            for (String name : StepGuard.referencedNames(choice.getIf())) {
                if (explained.contains(name)) {
                    continue;
                }
                if (readsSibling(name, siblings)) {
                    findings.errors().add(label + " reads track '" + name + "', which runs at"
                            + " the same time: a track sees only the steps before its parallel"
                            + " step.");
                } else if (!visible.contains(name)) {
                    findings.warnings().add(label + " reads '" + name + "', which no input,"
                            + " 'with' value or earlier step provides: "
                            + (choice.getElse() != null ? "the else path runs unless the rest"
                                    + " of the if holds without that name."
                                    : "the then path runs only if the rest of the if holds"
                                            + " without that name."));
                }
            }
        }
        String inner = where + ", choice step '" + choice.getName() + "'";
        for (OperationStepSpec path : java.util.Arrays.asList(choice.getThen(),
                choice.getElse())) {
            if (path == null) {
                continue;
            }
            // One level per choice: a sequence path is the path's body, not a level
            int pathDepth = depth + 1;
            if (pathDepth > MAX_NESTING) {
                findings.warnings().add("Path '" + path.getName() + "' of " + inner
                        + " is nested more than " + MAX_NESTING + " levels deep (parallel"
                        + " steps, forEach steps and choices), which makes the flow hard to"
                        + " read and to trace.");
            }
            Set<String> pathVisible = new HashSet<>(visible);
            Set<String> pathOutcomes = new HashSet<>(outcomes);
            if (path instanceof OperationStepSequenceSpec) {
                checkGuards(path, pathVisible, pathOutcomes, inner, siblings, findings);
            }
            // An end in a path ends the flow, unless the choice itself is where an end may not be
            visit(stepsOf(path.getName(), path), pathVisible, pathOutcomes, inner,
                    pathDepth, siblings, noEnd, findings);
        }
    }

    private static void visitTracks(OperationStepParallelSpec parallel, Set<String> stepNames,
            Set<String> visible, Set<String> outcomes, String where, int depth,
            Set<String> siblings, Findings findings) {
        Map<String, OperationStepSpec> tracks = parallel.getTracks();
        String inner = where + ", parallel step '" + parallel.getName() + "'";
        for (Map.Entry<String, OperationStepSpec> track : tracks.entrySet()) {
            String name = track.getKey();
            if (stepNames.contains(name)) {
                findings.errors().add("Track '" + name + "' of " + inner + " has the name of a"
                        + " step of the same list: the steps after it read the track's output"
                        + " under its name. Rename one.");
            }
            Set<String> others = new HashSet<>(tracks.keySet());
            // A group nested in a track runs while the tracks of the enclosing group do
            others.addAll(siblings);
            others.remove(name);
            if (readsSibling(name, siblings)) {
                findings.errors().add(sameNameAsSibling("Track", name, inner));
            }
            Set<String> trackVisible = new HashSet<>(visible);
            Set<String> trackOutcomes = new HashSet<>(outcomes);
            // One level per parallel step: a sequence track is the track's body, not a level
            int trackDepth = depth + 1;
            if (trackDepth > MAX_NESTING) {
                findings.warnings().add("Track '" + name + "' of " + inner + " is nested more"
                        + " than " + MAX_NESTING + " levels deep (parallel steps, forEach steps"
                        + " and choices), which makes the flow hard to read and to trace.");
            }
            if (track.getValue() instanceof OperationStepSequenceSpec sequence) {
                // A one-step track is checked as its step; a sequence's own name only here. The
                // group puts each track's output under its name, which would replace the outcomes.
                if (StepOutcomeNames.ROOT.equals(name)) {
                    findings.errors().add(reserved("A track", inner));
                }
                // The sequence's own guard, evaluated before its steps run
                checkGuards(sequence, trackVisible, trackOutcomes, inner, others, findings);
                visit(sequence.getSteps(), trackVisible, trackOutcomes,
                        inner + ", track '" + name + "'", trackDepth, others, "track", findings);
            } else {
                Map<String, OperationStepSpec> one = new java.util.LinkedHashMap<>();
                one.put(name, track.getValue());
                visit(one, trackVisible, trackOutcomes, inner, trackDepth, others, "track",
                        findings);
            }
        }
        // The steps after the group read each track under its name.
        tracks.forEach((name, track) -> {
            addName(visible, name);
            // A track's outcome is that of its last step that recorded one: none without one
            if (stepsOf(name, track).values().stream()
                    .anyMatch(StepGuardValidator::recordsOutcome)) {
                addName(outcomes, name);
            }
        });
    }

    private static void checkGuards(OperationStepSpec step, Set<String> visible,
            Set<String> outcomes, String where, Set<String> siblings, Findings findings) {
        // A step's success criteria see its own outcome and output.
        Set<String> own = new HashSet<>(visible);
        addName(own, step.getName());
        Set<String> ownOutcomes = new HashSet<>(outcomes);
        addName(ownOutcomes, step.getName());
        for (Guard guard : guardsOf(step, where)) {
            String error = StepGuard.parseError(guard.expression());
            if (error != null) {
                findings.errors().add(guard.label() + " is not a valid CEL expression: " + error);
                continue;
            }
            for (String unknown : StepGuard.unknownOutcomes(guard.expression())) {
                findings.errors().add(guard.label() + " compares an outcome with '" + unknown
                        + "', which is not one: use "
                        + String.join(", ", StepOutcomeNames.VOCABULARY) + ".");
            }
            boolean criterion = !guard.label().startsWith("The onlyIf");
            for (String outcomeOf : StepGuard.outcomeSteps(guard.expression())) {
                if (readsSibling(outcomeOf, siblings)) {
                    findings.errors().add(guard.label() + " reads the outcome of track '"
                            + outcomeOf + "', which runs at the same time: a track sees only the"
                            + " steps before its parallel step.");
                } else if (!(criterion ? ownOutcomes : outcomes).contains(outcomeOf)) {
                    findings.warnings().add(guard.label() + " reads the outcome of '" + outcomeOf
                            + "', which no earlier step has: "
                            + whenAbsent(criterion));
                }
            }
            Set<String> explained = warnDashedNames(guard.label(), guard.expression(),
                    criterion ? own : visible, findings.warnings());
            for (String name : StepGuard.referencedNames(guard.expression())) {
                if (readsSibling(name, siblings)) {
                    findings.errors().add(guard.label() + " reads track '" + name
                            + "', which runs at the same time: a track sees only the steps"
                            + " before its parallel step.");
                } else if (!(criterion ? own : visible).contains(name)
                        && !explained.contains(name)) {
                    findings.warnings().add(guard.label() + " reads '" + name + "', which no"
                            + " input, 'with' value or earlier step provides: "
                            + whenAbsent(criterion));
                }
            }
        }
    }

    /**
     * Refuses a step of a track that reads another track of its group: in its {@code with}
     * (a call's or a script's, nested values included), or a lookup's {@code index} or
     * {@code lookupValue}, by template ({@code {{profile.id}}}), by qualified name
     * ({@code orders.profile}) or by JSONPath ({@code $.profile.id}).
     */
    private static void checkSiblingReads(OperationStepSpec step, String where,
            Set<String> siblings, Findings findings) {
        if (siblings.isEmpty()) {
            return;
        }
        List<String> values = new ArrayList<>();
        if (step instanceof OperationStepCallSpec call) {
            collectStrings(call.getWith(), values);
        } else if (step instanceof io.ikanos.spec.scripting.OperationStepScriptSpec script) {
            collectStrings(script.getWith(), values);
        }
        // A lookup's index names a step output as its whole value; a bare 'with' value is a
        // literal
        String index = step instanceof io.ikanos.spec.util.OperationStepLookupSpec lookup
                ? lookup.getIndex() : null;
        if (step instanceof io.ikanos.spec.util.OperationStepLookupSpec lookup) {
            collectStrings(lookup.getLookupValue(), values);
        }
        for (String sibling : siblings) {
            if ((index != null && (index.strip().equals(sibling) || readsValue(index, sibling)))
                    || values.stream().anyMatch(value -> readsValue(value, sibling))) {
                findings.errors().add("Step '" + step.getName() + "' in " + where
                        + " reads track '" + sibling + "', which runs at the same time: a track"
                        + " sees only the steps before its parallel step.");
            }
        }
    }

    private static void collectStrings(Object value, List<String> strings) {
        if (value instanceof String text) {
            strings.add(text);
        } else if (value instanceof Map<?, ?> map) {
            map.values().forEach(item -> collectStrings(item, strings));
        } else if (value instanceof Collection<?> items) {
            items.forEach(item -> collectStrings(item, strings));
        }
    }

    /**
     * Whether a value reads {@code name}: as a template, as a qualified name
     * ({@code namespace.name}, {@code namespace.name.field}) or as a JSONPath ({@code $.name}).
     */
    static boolean readsValue(String value, String name) {
        String quoted = Pattern.quote(name);
        return readsName(value, name)
                || Pattern.compile("^\\s*[A-Za-z0-9_-]+\\." + quoted + "(\\.|\\[|\\s*$)")
                        .matcher(value).find()
                || Pattern.compile("^\\s*\\$\\." + quoted + "(\\.|\\[|\\s*$)").matcher(value)
                        .find();
    }

    /**
     * A step or track named like a track of an enclosing parallel step, which runs at the same
     * time: a read of that name inside this track would be taken for the sibling's.
     */
    private static String sameNameAsSibling(String kind, String name, String where) {
        return kind + " '" + name + "' in " + where + " has the name of a track of an enclosing"
                + " parallel step, which runs at the same time: rename one, so that reading it is"
                + " not taken for reading that track.";
    }

    /**
     * Warns about each subtraction of names in a CEL expression that, joined by {@code -}, name
     * something visible ({@code get-ship.count} when a step is named {@code get-ship}): CEL reads
     * the dash as minus, and the name is written {@code get_ship}.
     *
     * @return the names those subtractions explain, not to be reported again as unknown
     */
    static Set<String> warnDashedNames(String label, String expression, Set<String> visible,
            List<String> warnings) {
        Set<String> explained = new HashSet<>();
        for (List<String> parts : StepGuard.subtractedNames(expression)) {
            String dashed = String.join("-", parts);
            if (visible.contains(dashed)) {
                warnings.add(label + " reads '" + String.join(" - ", parts) + "', a subtraction:"
                        + " CEL reads '-' as minus. To read '" + dashed + "', write '"
                        + String.join("_", parts) + "'.");
                explained.addAll(parts);
            }
        }
        return explained;
    }

    /**
     * Whether a step records an outcome under its name when it runs: a call step does, and a
     * choice does when the path it takes ends on a step that does (its outcome is that step's).
     * A parallel step records one per track, under the track's name, and a forEach none.
     */
    static boolean recordsOutcome(OperationStepSpec step) {
        if (step instanceof OperationStepCallSpec) {
            return true;
        }
        if (step instanceof OperationStepChoiceSpec choice) {
            for (OperationStepSpec path : java.util.Arrays.asList(choice.getThen(),
                    choice.getElse())) {
                if (path != null && stepsOf(path.getName(), path).values()
                        .stream().anyMatch(StepGuardValidator::recordsOutcome)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean readsSibling(String name, Set<String> siblings) {
        for (String sibling : siblings) {
            if (sibling.equals(name) || sibling.replace('-', '_').equals(name)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a {@code with} value reads {@code name} through a template ({@code {{name}}},
     * {@code {{name.field}}}, a section or an unescaped tag). A plain literal such as
     * {@code billing.eu} reads nothing: only templates read the run's values.
     */
    static boolean readsName(String value, String name) {
        java.util.regex.Pattern reference = java.util.regex.Pattern.compile(
                "\\{\\{[#^&{]?\\s*" + java.util.regex.Pattern.quote(name) + "(\\.|\\s*\\})");
        return reference.matcher(value).find();
    }

    private static void addName(Set<String> names, String name) {
        if (name != null) {
            names.add(name);
            names.add(name.replace('-', '_'));
        }
    }

    private static List<Container> containers(IkanosSpec spec) {
        List<Container> containers = new ArrayList<>();
        if (spec == null || spec.getCapability() == null) {
            return containers;
        }
        List<ServerSpec> exposes = spec.getCapability().getExposes();
        if (exposes != null) {
            for (ServerSpec server : exposes) {
                if (server instanceof McpServerSpec mcp) {
                    addMcp(mcp, containers);
                } else if (server instanceof RestServerSpec rest) {
                    addRest(rest, containers);
                }
            }
        }
        Map<String, AggregateSpec> aggregates = spec.getCapability().getAggregates();
        if (aggregates != null) {
            for (AggregateSpec aggregate : aggregates.values()) {
                if (aggregate.getFlows() == null) {
                    continue;
                }
                for (Map.Entry<String, AggregateFlowSpec> flow : aggregate.getFlows().entrySet()) {
                    Set<String> names = names(flow.getValue().getInputParameters() == null ? null
                            : flow.getValue().getInputParameters().values(),
                            flow.getValue().getWith());
                    add(containers, "flow '" + aggregate.getNamespace() + "." + flow.getKey()
                            + "'", flow.getValue().getSteps(), names, declaresOutcome(
                                    flow.getValue().getInputParameters() == null ? null
                                            : flow.getValue().getInputParameters().values(),
                                    flow.getValue().getWith()),
                        isEmpty(flow.getValue().getMappings()));
                }
            }
        }
        return containers;
    }

    private static void addMcp(McpServerSpec mcp, List<Container> containers) {
        if (mcp.getTools() != null) {
            for (Map.Entry<String, McpServerToolSpec> tool : mcp.getTools().entrySet()) {
                add(containers, "MCP tool '" + tool.getKey() + "'", tool.getValue().getSteps(),
                        names(tool.getValue().getInputParameters(), tool.getValue().getWith()),
                        declaresOutcome(tool.getValue().getInputParameters(),
                                tool.getValue().getWith()),
                        isEmpty(tool.getValue().getMappings()));
            }
        }
        if (mcp.getResources() != null) {
            for (Map.Entry<String, McpServerResourceSpec> resource
                    : mcp.getResources().entrySet()) {
                Set<String> names = names(null, resource.getValue().getWith());
                String uri = resource.getValue().getUri();
                if (uri != null) {
                    Matcher variable = URI_VARIABLE.matcher(uri);
                    while (variable.find()) {
                        names.add(variable.group(1));
                    }
                }
                add(containers, "MCP resource '" + resource.getKey() + "'",
                        resource.getValue().getSteps(), names,
                        declaresOutcome(null, resource.getValue().getWith()),
                        false);
            }
        }
    }

    private static void addRest(RestServerSpec rest, List<Container> containers) {
        if (rest.getResources() == null) {
            return;
        }
        for (RestServerResourceSpec resource : rest.getResources().values()) {
            if (resource.getOperations() == null) {
                continue;
            }
            for (RestServerOperationSpec operation : resource.getOperations().values()) {
                Set<String> names = names(operation.getInputParameters(), operation.getWith());
                names.addAll(names(resource.getInputParameters(), null));
                add(containers, "REST operation '" + operation.getMethod() + " "
                        + resource.getPath() + "'", operation.getSteps(), names,
                        declaresOutcome(operation.getInputParameters(), operation.getWith())
                                || declaresOutcome(resource.getInputParameters(), null),
                        isEmpty(operation.getMappings()));
            }
        }
    }

    private static void add(List<Container> containers, String where,
            Map<String, OperationStepSpec> steps, Set<String> names, boolean declaresOutcome,
            boolean unmapped) {
        if (steps != null && !steps.isEmpty()) {
            containers.add(new Container(where, steps, names, declaresOutcome, unmapped));
        }
    }

    private static boolean isEmpty(Collection<?> mappings) {
        return mappings == null || mappings.isEmpty();
    }

    /** The kind of unit {@code where} names: tool, operation or flow. */
    private static String kind(String where) {
        return where.startsWith("MCP tool") ? "tool"
                : where.startsWith("REST operation") ? "operation" : "flow";
    }

    /**
     * The error for the reserved name {@code outcome}: a value under it would hide the step
     * outcomes, and could make a guard read the caller's data as an outcome.
     */
    private static String reserved(String what, String where) {
        return what + " in " + where + " is named '" + StepOutcomeNames.ROOT + "', which is reserved"
                + " for the outcomes of the steps (" + StepOutcomeNames.ROOT + ".<step>). Rename it.";
    }

    /** Whether the inputs or the {@code with} keys use the reserved name {@code outcome}. */
    private static boolean declaresOutcome(Collection<InputParameterSpec> inputs,
            Map<String, Object> with) {
        if (with != null && with.containsKey(StepOutcomeNames.ROOT)) {
            return true;
        }
        if (inputs != null) {
            for (InputParameterSpec input : inputs) {
                if (StepOutcomeNames.ROOT.equals(input.getName())) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Input and {@code with} names, with the alias of each dashed name, and the caller root. */
    private static Set<String> names(Collection<InputParameterSpec> inputs,
            Map<String, Object> with) {
        Set<String> names = new HashSet<>();
        names.add(Templates.CALLER_ROOT);
        names.add(StepOutcomeNames.ROOT);
        if (inputs != null) {
            for (InputParameterSpec input : inputs) {
                if (input.getName() != null) {
                    names.add(input.getName());
                }
            }
        }
        if (with != null) {
            names.addAll(with.keySet());
        }
        for (String name : List.copyOf(names)) {
            names.add(GuardNames.snake(name));
        }
        return names;
    }

    /** The steps of a track: its own step, or the steps of its {@code sequence}. */
    public static Map<String, OperationStepSpec> stepsOf(String name, OperationStepSpec track) {
        if (track instanceof OperationStepSequenceSpec sequence) {
            return sequence.getSteps();
        }
        Map<String, OperationStepSpec> one = new java.util.LinkedHashMap<>();
        one.put(name, track);
        return one;
    }
}
