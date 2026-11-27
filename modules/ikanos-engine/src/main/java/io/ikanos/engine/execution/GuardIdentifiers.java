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
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import dev.cel.common.CelAbstractSyntaxTree;
import dev.cel.common.ast.CelExpr;

/**
 * Collects the free identifiers of a parsed CEL expression: the top-level variables it reads.
 * The variables a comprehension binds ({@code x} in {@code items.all(x, x > 0)}) are not free
 * inside it.
 */
final class GuardIdentifiers {

    /** CEL's name for the binary minus operator. */
    private static final String SUBTRACT = "_-_";
    /** CEL's names for logical not, numeric negation and indexing. */
    private static final String NOT = "!_";
    private static final String NEGATE = "-_";
    private static final String INDEX = "_[_]";
    /**
     * Operators that bind at least as tightly as the minus, so that {@code 'p' + get-ship.name}
     * parses as {@code ('p' + get) - ship.name}: the name before the minus is their right operand.
     */
    private static final Set<String> TIGHTER = Set.of("_+_", "_*_", "_/_", "_%_");

    private GuardIdentifiers() {
    }

    static void collect(CelAbstractSyntaxTree ast, Set<String> names) {
        walk(ast.getExpr(), Set.of(), names);
    }

    /**
     * The subtractions of names that could be a dashed name written with its dash: {@code
     * get-ship.count} parses as {@code get - ship.count} and gives {@code [get, ship]}, {@code
     * a-b-c} gives {@code [a, b, c]} (and {@code [a, b]} for its inner subtraction). Each list is
     * the names in order, the right one cut at its first dot.
     */
    static List<List<String>> subtractions(CelAbstractSyntaxTree ast) {
        return located(ast).stream().map(Subtraction::parts).toList();
    }

    /** A subtraction of names, and the offset of its minus in the expression, or -1. */
    record Subtraction(List<String> parts, int offset) {
    }

    /** The subtractions of {@link #subtractions}, each with where its minus is. */
    static List<Subtraction> located(CelAbstractSyntaxTree ast) {
        List<Found> found = new ArrayList<>();
        subtractions(ast.getExpr(), found);
        Map<Long, Integer> positions = ast.getSource().getPositionsMap();
        return found.stream()
                .map(f -> new Subtraction(f.parts(), positions.getOrDefault(f.id(), -1)))
                .toList();
    }

    /** A subtraction of names and the id of its call, whose position the source records. */
    private record Found(List<String> parts, long id) {
    }

    private static void subtractions(CelExpr expr, List<Found> found) {
        switch (expr.getKind()) {
            case CALL -> {
                if (isSubtraction(expr)) {
                    List<String> left = dashedParts(expr.call().args().get(0));
                    String right = headName(expr.call().args().get(1));
                    if (left != null && right != null) {
                        List<String> parts = new ArrayList<>(left);
                        parts.add(right);
                        found.add(new Found(List.copyOf(parts), expr.id()));
                    }
                }
                expr.call().target().ifPresent(target -> subtractions(target, found));
                expr.call().args().forEach(arg -> subtractions(arg, found));
            }
            case SELECT -> subtractions(expr.select().operand(), found);
            case LIST -> expr.list().elements().forEach(e -> subtractions(e, found));
            case MAP -> expr.map().entries().forEach(entry -> {
                subtractions(entry.key(), found);
                subtractions(entry.value(), found);
            });
            case STRUCT -> expr.struct().entries().forEach(e -> subtractions(e.value(), found));
            case COMPREHENSION -> {
                CelExpr.CelComprehension loop = expr.comprehension();
                subtractions(loop.iterRange(), found);
                subtractions(loop.loopStep(), found);
                subtractions(loop.result(), found);
            }
            default -> {
                // constants and identifiers hold no subtraction
            }
        }
    }

    /** The functions that read a string whole, in either form: {@code s.contains(t)}. */
    private static final Set<String> STRING_READERS =
            Set.of("contains", "startsWith", "endsWith");
    private static final String MATCHES = "matches";

    /**
     * The comparisons, which walk their two operands together, up to the smaller: two lists or
     * maps, nested values included, for {@code ==} and {@code !=}, two strings or bytes for any
     * of them.
     */
    private static final Set<String> COMPARING =
            Set.of("_==_", "_!=_", "_<_", "_<=_", "_>_", "_>=_");
    /**
     * The operators that pass a value on, or test a boolean, without reading a string: their
     * operands are not charged.
     */
    private static final Set<String> PASSING = Set.of("_?_:_", "_&&_", "_||_", "!_",
            "@not_strictly_false", "not_strictly_false");

    /**
     * The expressions whose value an operator walks in one step, by id: each operand of
     * {@code +}, charged its length, the two operands of a comparison, charged the deep size of
     * the smaller ({@link Charge#COMPARED}), the needle and the list or map of an {@code in}
     * ({@link Charge#SEARCHED}), the string and the pattern of {@code matches}
     * ({@link Charge#MATCHED}), and every operand of any other function or operator, charged
     * its length when it is a string or bytes ({@code size}, {@code bytes}, {@code contains}, a
     * function nobody listed). Reading a field of a map, or iterating a list in a macro, walks
     * nothing more than what is counted already, and the logical operators and {@code ?:} read
     * no string.
     */
    static Map<Long, Walked> walkedOperands(CelExpr expr) {
        Map<Long, Walked> ids = new HashMap<>();
        walkedOperands(expr, ids);
        // A filter or map appends to its own result with +: building it is linear, and its
        // iterations already count.
        Set<Long> accumulators = new HashSet<>();
        accumulatorReads(expr, new HashSet<>(), accumulators);
        ids.keySet().removeAll(accumulators);
        return Map.copyOf(ids);
    }

    /** Collects the ids of the identifiers that read a macro's accumulator. */
    private static void accumulatorReads(CelExpr expr, Set<String> accuVars, Set<Long> ids) {
        switch (expr.getKind()) {
            case IDENT -> {
                if (accuVars.contains(expr.ident().name())) {
                    ids.add(expr.id());
                }
            }
            case CALL -> {
                expr.call().target().ifPresent(t -> accumulatorReads(t, accuVars, ids));
                expr.call().args().forEach(a -> accumulatorReads(a, accuVars, ids));
            }
            case SELECT -> accumulatorReads(expr.select().operand(), accuVars, ids);
            case LIST -> expr.list().elements().forEach(e -> accumulatorReads(e, accuVars, ids));
            case MAP -> expr.map().entries().forEach(entry -> {
                accumulatorReads(entry.key(), accuVars, ids);
                accumulatorReads(entry.value(), accuVars, ids);
            });
            case STRUCT -> expr.struct().entries()
                    .forEach(e -> accumulatorReads(e.value(), accuVars, ids));
            case COMPREHENSION -> {
                CelExpr.CelComprehension loop = expr.comprehension();
                Set<String> inner = new HashSet<>(accuVars);
                inner.add(loop.accuVar());
                accumulatorReads(loop.iterRange(), accuVars, ids);
                accumulatorReads(loop.accuInit(), accuVars, ids);
                accumulatorReads(loop.loopCondition(), inner, ids);
                accumulatorReads(loop.loopStep(), inner, ids);
                accumulatorReads(loop.result(), inner, ids);
            }
            default -> {
                // constants read no accumulator
            }
        }
    }

    /** How an operand is charged. */
    enum Charge {
        /** The length of its list, map, string or bytes, alone. */
        SIZE,
        /** The length of its string or bytes only: a list or map it does not walk. */
        TEXT,
        /** With the other operand of a comparison: the smaller deep size of the two. */
        COMPARED,
        /**
         * With the other operand of {@code in}: the deep size of the list, whose items are each
         * compared with the needle, or of the needle, hashed as the key of a map.
         */
        SEARCHED,
        /** With the other operand of {@code matches}: the string times the pattern's program. */
        MATCHED
    }

    /**
     * How an operand is charged: alone, or as the first or second operand of the call whose id
     * is {@code call}, charged once both are known.
     */
    record Walked(long call, Charge charge, boolean first) {
        static final Walked SIZE = new Walked(-1, Charge.SIZE, false);
        static final Walked TEXT = new Walked(-1, Charge.TEXT, false);

        boolean alone() {
            return call < 0;
        }
    }

    /** Marks the two operands of a call charged together, in the order CEL evaluates them. */
    private static void pair(Map<Long, Walked> ids, CelExpr call, Charge charge, CelExpr first,
            CelExpr second) {
        ids.put(first.id(), new Walked(call.id(), charge, true));
        ids.put(second.id(), new Walked(call.id(), charge, false));
    }

    private static void walkedOperands(CelExpr expr, Map<Long, Walked> ids) {
        switch (expr.getKind()) {
            case CALL -> {
                CelExpr.CelCall call = expr.call();
                // Any function or operator reads a string or bytes operand whole: size, bytes,
                // a conversion, one nobody thought of. The cases below refine it.
                if (!PASSING.contains(call.function())) {
                    call.target().ifPresent(target -> ids.put(target.id(), Walked.TEXT));
                    call.args().forEach(arg -> ids.put(arg.id(), Walked.TEXT));
                }
                if (call.target().isEmpty() && call.args().size() == 2) {
                    CelExpr left = call.args().get(0);
                    CelExpr right = call.args().get(1);
                    if ("@in".equals(call.function())) {
                        pair(ids, expr, Charge.SEARCHED, left, right);
                    } else if ("_+_".equals(call.function())
                            || STRING_READERS.contains(call.function())) {
                        call.args().forEach(arg -> ids.put(arg.id(), Walked.SIZE));
                    } else if (MATCHES.equals(call.function())) {
                        pair(ids, expr, Charge.MATCHED, left, right);
                    } else if (COMPARING.contains(call.function())) {
                        pair(ids, expr, Charge.COMPARED, left, right);
                    }
                }
                if (call.target().isPresent() && call.args().size() == 1) {
                    // the member form: subject.contains(argument)
                    if (MATCHES.equals(call.function())) {
                        pair(ids, expr, Charge.MATCHED, call.target().get(), call.args().get(0));
                    } else if (STRING_READERS.contains(call.function())) {
                        ids.put(call.target().get().id(), Walked.SIZE);
                        ids.put(call.args().get(0).id(), Walked.SIZE);
                    }
                }
                call.target().ifPresent(target -> walkedOperands(target, ids));
                call.args().forEach(arg -> walkedOperands(arg, ids));
            }
            case SELECT -> walkedOperands(expr.select().operand(), ids);
            case LIST -> expr.list().elements().forEach(e -> walkedOperands(e, ids));
            case MAP -> expr.map().entries().forEach(entry -> {
                walkedOperands(entry.key(), ids);
                walkedOperands(entry.value(), ids);
            });
            case STRUCT -> expr.struct().entries().forEach(e -> walkedOperands(e.value(), ids));
            case COMPREHENSION -> {
                CelExpr.CelComprehension loop = expr.comprehension();
                walkedOperands(loop.iterRange(), ids);
                walkedOperands(loop.accuInit(), ids);
                walkedOperands(loop.loopCondition(), ids);
                walkedOperands(loop.loopStep(), ids);
                walkedOperands(loop.result(), ids);
            }
            default -> {
                // constants and identifiers contain no operator
            }
        }
    }

    private static boolean isSubtraction(CelExpr expr) {
        return SUBTRACT.equals(expr.call().function()) && expr.call().target().isEmpty()
                && expr.call().args().size() == 2;
    }

    /**
     * {@code a} gives {@code [a]}, {@code a - b} gives {@code [a, b]}, and a negation reads
     * through: {@code !get-ship.active} parses as {@code (!get) - ship.active}, so {@code !a}
     * and {@code -a} give {@code [a]}; so does the right operand of an operator that binds as
     * tightly as the minus: {@code 'p' + a} gives {@code [a]}. Anything else gives null.
     */
    private static List<String> dashedParts(CelExpr expr) {
        if (expr.getKind() == CelExpr.ExprKind.Kind.IDENT) {
            return List.of(expr.ident().name());
        }
        if (expr.getKind() == CelExpr.ExprKind.Kind.CALL && expr.call().target().isEmpty()
                && expr.call().args().size() == 1
                && (NOT.equals(expr.call().function())
                        || NEGATE.equals(expr.call().function()))) {
            return dashedParts(expr.call().args().get(0));
        }
        if (expr.getKind() == CelExpr.ExprKind.Kind.CALL && expr.call().target().isEmpty()
                && expr.call().args().size() == 2 && TIGHTER.contains(expr.call().function())) {
            return dashedParts(expr.call().args().get(1));
        }
        if (expr.getKind() == CelExpr.ExprKind.Kind.CALL && isSubtraction(expr)
                && expr.call().args().get(1).getKind() == CelExpr.ExprKind.Kind.IDENT) {
            List<String> left = dashedParts(expr.call().args().get(0));
            if (left != null) {
                List<String> parts = new ArrayList<>(left);
                parts.add(expr.call().args().get(1).ident().name());
                return parts;
            }
        }
        return null;
    }

    /**
     * The name a path starts with: {@code ship} for {@code ship.count}, {@code ship.crew.size()},
     * {@code ship.crew.filter(c, c.active)}, {@code ship['count']} or {@code ship.crew[0]}; null
     * if none.
     */
    private static String headName(CelExpr expr) {
        CelExpr current = expr;
        while (true) {
            switch (current.getKind()) {
                case IDENT -> {
                    return current.ident().name();
                }
                case SELECT -> current = current.select().operand();
                case CALL -> {
                    if (current.call().target().isPresent()) {
                        current = current.call().target().get();
                    } else if (INDEX.equals(current.call().function())
                            && !current.call().args().isEmpty()) {
                        current = current.call().args().get(0);
                    } else {
                        return null;
                    }
                }
                // a macro such as filter or all, expanded over the list it reads
                case COMPREHENSION -> current = current.comprehension().iterRange();
                default -> {
                    return null;
                }
            }
        }
    }

    /**
     * Collects the strings an expression compares an outcome with, as in
     * {@code outcome.sync == 'not-found'} or {@code outcome['sync'] != 'failure'}.
     */
    static void collectOutcomeLiterals(CelAbstractSyntaxTree ast, Set<String> literals) {
        walkOutcomes(ast.getExpr(), literals);
    }

    private static void walkOutcomes(CelExpr expr, Set<String> literals) {
        switch (expr.getKind()) {
            case CALL -> {
                CelExpr.CelCall call = expr.call();
                if (("_==_".equals(call.function()) || "_!=_".equals(call.function()))
                        && call.args().size() == 2) {
                    CelExpr left = call.args().get(0);
                    CelExpr right = call.args().get(1);
                    if (isOutcome(left) && isString(right)) {
                        literals.add(right.constant().stringValue());
                    } else if (isOutcome(right) && isString(left)) {
                        literals.add(left.constant().stringValue());
                    }
                }
                call.target().ifPresent(target -> walkOutcomes(target, literals));
                call.args().forEach(arg -> walkOutcomes(arg, literals));
            }
            case SELECT -> walkOutcomes(expr.select().operand(), literals);
            case LIST -> expr.list().elements().forEach(e -> walkOutcomes(e, literals));
            case COMPREHENSION -> {
                walkOutcomes(expr.comprehension().iterRange(), literals);
                walkOutcomes(expr.comprehension().loopStep(), literals);
                walkOutcomes(expr.comprehension().result(), literals);
            }
            default -> {
                // nothing compares an outcome here
            }
        }
    }

    /**
     * Collects the steps whose outcome an expression reads: {@code sync} for
     * {@code outcome.sync == 'not-found'} or {@code outcome['sync'] != 'failure'}.
     */
    static void collectOutcomeSteps(CelAbstractSyntaxTree ast, Set<String> steps) {
        walkOutcomeSteps(ast.getExpr(), steps);
    }

    private static void walkOutcomeSteps(CelExpr expr, Set<String> steps) {
        switch (expr.getKind()) {
            case SELECT -> {
                if (isOutcomeRoot(expr.select().operand())) {
                    steps.add(expr.select().field());
                }
                walkOutcomeSteps(expr.select().operand(), steps);
            }
            case CALL -> {
                CelExpr.CelCall call = expr.call();
                if ("_[_]".equals(call.function()) && call.args().size() == 2
                        && isOutcomeRoot(call.args().get(0)) && isString(call.args().get(1))) {
                    steps.add(call.args().get(1).constant().stringValue());
                }
                call.target().ifPresent(target -> walkOutcomeSteps(target, steps));
                call.args().forEach(arg -> walkOutcomeSteps(arg, steps));
            }
            case LIST -> expr.list().elements().forEach(e -> walkOutcomeSteps(e, steps));
            case MAP -> expr.map().entries().forEach(entry -> {
                walkOutcomeSteps(entry.key(), steps);
                walkOutcomeSteps(entry.value(), steps);
            });
            case COMPREHENSION -> {
                walkOutcomeSteps(expr.comprehension().iterRange(), steps);
                walkOutcomeSteps(expr.comprehension().loopStep(), steps);
                walkOutcomeSteps(expr.comprehension().result(), steps);
            }
            default -> {
                // nothing reads an outcome here
            }
        }
    }

    /** {@code outcome.<step>} or {@code outcome['<step>']}. */
    private static boolean isOutcome(CelExpr expr) {
        if (expr.getKind() == CelExpr.ExprKind.Kind.SELECT) {
            return isOutcomeRoot(expr.select().operand());
        }
        if (expr.getKind() == CelExpr.ExprKind.Kind.CALL && "_[_]".equals(expr.call().function())
                && !expr.call().args().isEmpty()) {
            return isOutcomeRoot(expr.call().args().get(0));
        }
        return false;
    }

    private static boolean isOutcomeRoot(CelExpr expr) {
        return expr.getKind() == CelExpr.ExprKind.Kind.IDENT
                && StepOutcomes.ROOT.equals(expr.ident().name());
    }

    private static boolean isString(CelExpr expr) {
        return expr.getKind() == CelExpr.ExprKind.Kind.CONSTANT
                && expr.constant().getKind() == dev.cel.common.ast.CelConstant.Kind.STRING_VALUE;
    }

    private static void walk(CelExpr expr, Set<String> bound, Set<String> names) {
        switch (expr.getKind()) {
            case IDENT -> {
                String name = expr.ident().name();
                if (!bound.contains(name)) {
                    names.add(name);
                }
            }
            case SELECT -> walk(expr.select().operand(), bound, names);
            case CALL -> {
                expr.call().target().ifPresent(target -> walk(target, bound, names));
                expr.call().args().forEach(arg -> walk(arg, bound, names));
            }
            case LIST -> expr.list().elements().forEach(e -> walk(e, bound, names));
            case MAP -> expr.map().entries().forEach(entry -> {
                walk(entry.key(), bound, names);
                walk(entry.value(), bound, names);
            });
            case STRUCT -> expr.struct().entries().forEach(e -> walk(e.value(), bound, names));
            case COMPREHENSION -> {
                CelExpr.CelComprehension loop = expr.comprehension();
                walk(loop.iterRange(), bound, names);
                walk(loop.accuInit(), bound, names);
                Set<String> inner = new HashSet<>(bound);
                inner.add(loop.iterVar());
                if (!loop.iterVar2().isEmpty()) {
                    inner.add(loop.iterVar2());
                }
                inner.add(loop.accuVar());
                walk(loop.loopCondition(), inner, names);
                walk(loop.loopStep(), inner, names);
                walk(loop.result(), inner, names);
            }
            default -> {
                // constants and unset nodes read nothing
            }
        }
    }
}
