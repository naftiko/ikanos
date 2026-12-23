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

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import com.google.re2j.PatternSyntaxException;
import com.jayway.jsonpath.JsonPathException;
import com.jayway.jsonpath.Predicate.PredicateContext;
import com.jayway.jsonpath.internal.filter.Evaluator;
import com.jayway.jsonpath.internal.filter.EvaluatorFactory;
import com.jayway.jsonpath.internal.filter.RelationalOperator;
import com.jayway.jsonpath.internal.filter.ValueNode;
import com.jayway.jsonpath.internal.filter.ValueNodes;

/**
 * The regular expressions of JSONPath filters ({@code =~}), run on re2j, a linear-time engine,
 * in every capability (#1462).
 *
 * <p>Jayway evaluates {@code =~} with {@code java.util.regex}, which backtracks: a pattern such
 * as {@code (a+)+$} takes exponential time on a crafted string, which may come from an upstream
 * API or a caller as much as from the spec. Jayway has no hook for its evaluators, so
 * {@link #ensureInstalled()} replaces the entry of {@code =~} in the table of
 * {@code EvaluatorFactory} with {@link Re2jEvaluator}, which keeps Jayway's semantics (a full
 * match; an array matches when one of its elements does; a number or a boolean is matched as
 * its text, any other value as the empty string) on re2j. When the table is not where this
 * class expects it, in another Jayway version, the class fails to initialize, so the engine
 * fails at startup rather than run {@code =~} on a backtracking engine.</p>
 *
 * <p>A pattern is refused when re2j does not compile it (backreferences, lookarounds,
 * possessive quantifiers, atomic groups, Java-only escapes, the {@code x} and {@code U} flags),
 * when it compiles to more than {@link #MAX_INSTRUCTIONS} instructions (re2j's time is linear in
 * the value, but also grows with the program, which nested repeats such as
 * {@code (?:(?:a?){100}){50}} make large from a short text), and when Java, which Jayway parses
 * it with first, and RE2 read it differently ({@link #findDrift}). An output mapping with such a
 * pattern fails the load: {@link JsonPaths#findCompileError} reads the patterns of the compiled
 * path through {@link #findError(Object)}. At call time, each match is charged its pattern's
 * instructions times the characters of its value: past {@link #MAX_WORK} for one match, or
 * {@link #MAX_EVALUATION_WORK} for all the matches of one evaluation ({@link #budget()}), or the
 * budget of a whole run of a submitted flow ({@link #budget(long)}), the evaluation fails with a
 * {@link LimitException}.</p>
 *
 * <p>The table is Jayway's, so the swap holds for the whole JVM: an application that embeds the
 * engine runs its own {@code =~} on re2j too.</p>
 */
public final class LinearRegex {

    /** The Java flags of Jayway's letters that re2j does not have: {@code x} and {@code U}. */
    private static final int UNSUPPORTED_FLAGS = java.util.regex.Pattern.COMMENTS
            | java.util.regex.Pattern.UNICODE_CHARACTER_CLASS
            | java.util.regex.Pattern.CANON_EQ | java.util.regex.Pattern.LITERAL;

    /** The compiled patterns kept, past which the cache starts again empty. */
    static final int MAX_CACHED = 1024;

    /** Most objects of a compiled path {@link #findError(Object)} visits. */
    static final int MAX_VISITED = 100_000;

    /**
     * Most instructions a pattern compiles to on re2j. The time of a match grows with the value
     * and with the threads the program keeps alive, up to its size, so each match is charged
     * both ({@link #MAX_WORK}). Real patterns compile to tens.
     */
    static final int MAX_INSTRUCTIONS = 500;

    /**
     * Longest pattern compiled: re2j takes long to refuse a short pattern whose repeats nest
     * past its size limit, so the text is bounded and its repeats counted first
     * ({@link #findRepeatError}).
     */
    static final int MAX_PATTERN_LENGTH = 1000;

    /**
     * Most work one match may take, counted as the pattern's instructions times the characters
     * of the value: a value of 200,000 characters for a pattern of ten instructions, of 4,000
     * for one of 500. At this size, a match takes well under a second whatever the pattern.
     */
    static final long MAX_WORK = 2_000_000L;

    /**
     * Most work all the matches of one evaluation may take, counted as {@link #MAX_WORK} is:
     * a filter over a large answer matches each of its elements.
     */
    static final long MAX_EVALUATION_WORK = 20_000_000L;

    private record Key(String regex, int flags) {
    }

    /** The innermost budget open on this thread, when one is. */
    private static final ThreadLocal<Budget> CURRENT = new ThreadLocal<>();

    /**
     * Opens a budget of {@link #MAX_EVALUATION_WORK} for the evaluation about to run on this
     * thread, until the returned budget is closed: every match it runs is charged to it, and to
     * each budget open around it.
     */
    public static Budget budget() {
        return budget(MAX_EVALUATION_WORK);
    }

    /**
     * Opens a budget of {@code work} on this thread, inside the one open, until the returned
     * budget is closed: a flow submitted through code mode opens one for its whole run, which
     * {@link #within} carries to the threads of its parallel tracks.
     *
     * @param work the characters times instructions its matches may take
     */
    public static Budget budget(long work) {
        Budget outer = CURRENT.get();
        Budget opened = new Budget(new AtomicLong(work), work, outer, outer);
        CURRENT.set(opened);
        return opened;
    }

    /** The budget open on this thread, to carry to another one, or {@code null}. */
    public static Budget current() {
        return CURRENT.get();
    }

    /**
     * Makes {@code carried}, a budget open on another thread, the one of this thread until the
     * returned budget is closed: matches here are charged to the same work left.
     *
     * @param carried the budget {@link #current()} returned on the other thread, or
     *        {@code null}, which leaves this thread without one
     */
    public static Budget within(Budget carried) {
        Budget previous = CURRENT.get();
        Budget view = carried == null ? null
                : new Budget(carried.left, carried.size, carried.outer, previous);
        if (view == null) {
            CURRENT.remove();
            return new Budget(null, 0, null, previous);
        }
        CURRENT.set(view);
        return view;
    }

    /** Charges {@code work} to every budget open on this thread, innermost first. */
    static void charge(long work) {
        for (Budget budget = CURRENT.get(); budget != null; budget = budget.outer) {
            if (budget.left != null && budget.left.addAndGet(-work) < 0) {
                throw new LimitException("the regular expression (=~) matches take more than"
                        + " their budget of " + budget.size + " characters times"
                        + " instructions");
            }
        }
    }

    /**
     * Work its matches may still take; closing it makes the budget that was open before it the
     * current one again.
     */
    public static final class Budget implements AutoCloseable {

        private final AtomicLong left;
        private final long size;
        private final Budget outer;
        private final Budget previous;

        private Budget(AtomicLong left, long size, Budget outer, Budget previous) {
            this.left = left;
            this.size = size;
            this.outer = outer;
            this.previous = previous;
        }

        @Override
        public void close() {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        }
    }

    /** A pattern compiled on re2j, with the number of instructions of its program. */
    record Compiled(com.google.re2j.Pattern pattern, int size) {

        /**
         * Whether the whole {@code value} matches, charged to this thread's budget when one is
         * open.
         *
         * @throws LimitException when the value is too long for the pattern's size, or the
         *         evaluation's budget is spent
         */
        boolean matches(String value) {
            long work = (long) size * value.length();
            if (work > MAX_WORK) {
                throw new LimitException("a value of " + value.length() + " characters is too"
                        + " long for a regular expression (=~) of " + size + " instructions: at"
                        + " most " + MAX_WORK + " characters times instructions");
            }
            charge(work);
            return pattern.matches(value);
        }
    }

    /**
     * A match past {@link #MAX_WORK} or {@link #MAX_EVALUATION_WORK}. Not an
     * {@code InvalidPathException},
     * which Jayway reads in a filter as no match: the evaluation fails, and the engine fails
     * the call as it does for its other JSONPath limits.
     */
    public static final class LimitException extends JsonPathException {

        private static final long serialVersionUID = 1L;

        LimitException(String message) {
            super(message);
        }
    }

    /** Each pattern compiled, or the reason it was refused, so a refusal is not paid twice. */
    private static final Map<Key, Object> CACHE = new ConcurrentHashMap<>();

    /** The Java pattern Jayway compiles for a pattern node, at parse time. */
    private static final Field COMPILED_PATTERN;

    /** re2j's program of a pattern: {@code Pattern.re2}, {@code RE2.prog}, its size. */
    private static final Field RE2;
    private static final Field PROG;
    private static final Field INST_SIZE;

    static {
        try {
            RE2 = com.google.re2j.Pattern.class.getDeclaredField("re2");
            RE2.setAccessible(true);
            PROG = RE2.getType().getDeclaredField("prog");
            PROG.setAccessible(true);
            INST_SIZE = PROG.getType().getDeclaredField("instSize");
            INST_SIZE.setAccessible(true);
            COMPILED_PATTERN = ValueNodes.PatternNode.class.getDeclaredField("compiledPattern");
            COMPILED_PATTERN.setAccessible(true);
            Field table = EvaluatorFactory.class.getDeclaredField("evaluators");
            table.setAccessible(true);
            @SuppressWarnings("unchecked")
            Map<RelationalOperator, Evaluator> evaluators =
                    (Map<RelationalOperator, Evaluator>) table.get(null);
            evaluators.put(RelationalOperator.REGEX, new Re2jEvaluator());
        } catch (ReflectiveOperationException | RuntimeException e) {
            throw new IllegalStateException("Cannot run JSONPath regular expressions (=~) on"
                    + " re2j: this version of json-path or re2j keeps its internals elsewhere"
                    + " (#1462)", e);
        }
        if (!(EvaluatorFactory.createEvaluator(RelationalOperator.REGEX)
                instanceof Re2jEvaluator)) {
            throw new IllegalStateException("Cannot run JSONPath regular expressions (=~) on"
                    + " re2j: json-path does not read the evaluator installed (#1462)");
        }
    }

    private LinearRegex() {
    }

    /**
     * Makes sure {@code =~} runs on re2j: the first call installs the evaluator, and throws when
     * it cannot. Call it before any JSONPath is evaluated.
     */
    public static void ensureInstalled() {
        // The static initializer does the work
    }

    /**
     * Why re2j does not compile {@code regex} with Jayway's {@code flags}, or {@code null}.
     *
     * @param regex the pattern, as between the slashes
     * @param flags the {@code java.util.regex.Pattern} flags of its letters
     */
    public static String findError(String regex, int flags) {
        try {
            compile(regex, flags);
            return null;
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        } catch (StackOverflowError e) {
            return "a regular expression (=~) nests too deeply";
        }
    }

    /**
     * Why one of the regular expressions of a compiled JSONPath does not compile on re2j, or
     * {@code null}: the Java patterns Jayway compiled are found by walking the objects of the
     * compiled path, so that a pattern is found wherever Jayway keeps it (a filter, a nested
     * filter, a function argument).
     *
     * @param compiled a {@code JsonPath} or one of its parts
     */
    static String findError(Object compiled) {
        List<java.util.regex.Pattern> patterns = patternsOf(compiled);
        if (patterns == null) {
            return "the JSONPath is too large to check its regular expressions (=~)";
        }
        for (java.util.regex.Pattern pattern : patterns) {
            String error = findError(pattern.pattern(), pattern.flags());
            if (error != null) {
                return error;
            }
        }
        return null;
    }

    /**
     * The Java patterns reachable from {@code root} through Jayway's own objects, or
     * {@code null} past {@link #MAX_VISITED} objects.
     */
    static List<java.util.regex.Pattern> patternsOf(Object root) {
        List<java.util.regex.Pattern> found = new ArrayList<>();
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<Object> todo = new ArrayDeque<>();
        todo.push(root);
        while (!todo.isEmpty()) {
            if (seen.size() >= MAX_VISITED) {
                return null;
            }
            Object next = todo.pop();
            if (next == null || !seen.add(next)) {
                continue;
            }
            if (next instanceof java.util.regex.Pattern pattern) {
                found.add(pattern);
            } else if (next instanceof Collection<?> collection) {
                collection.forEach(element -> push(todo, element));
            } else if (next instanceof Map<?, ?> map) {
                map.forEach((key, value) -> {
                    push(todo, key);
                    push(todo, value);
                });
            } else if (next instanceof Object[] array) {
                for (Object element : array) {
                    push(todo, element);
                }
            } else {
                for (Field field : FIELDS.get(next.getClass())) {
                    try {
                        push(todo, field.get(next));
                    } catch (IllegalAccessException e) {
                        throw new IllegalStateException(e);
                    }
                }
            }
        }
        return found;
    }

    private static void push(Deque<Object> todo, Object value) {
        if (value != null) {
            todo.push(value);
        }
    }

    /** The instance fields of Jayway's classes, made readable; none for any other class. */
    private static final ClassValue<List<Field>> FIELDS = new ClassValue<>() {
        @Override
        protected List<Field> computeValue(Class<?> type) {
            List<Field> fields = new ArrayList<>();
            for (Class<?> c = type; c != null && isJayway(c); c = c.getSuperclass()) {
                for (Field field : c.getDeclaredFields()) {
                    if (!Modifier.isStatic(field.getModifiers())
                            && !field.getType().isPrimitive()) {
                        field.setAccessible(true);
                        fields.add(field);
                    }
                }
            }
            return fields;
        }
    };

    private static boolean isJayway(Class<?> type) {
        return type.getName().startsWith("com.jayway.jsonpath.");
    }

    /**
     * {@code regex} compiled on re2j with the flags of Jayway's letters: {@code i}, {@code m}
     * and {@code s} as such; {@code d} and {@code u} change nothing (re2j ends a line at
     * {@code \n} only and folds case over Unicode); {@code x} and {@code U} are refused.
     *
     * @throws IllegalArgumentException with the reason, when it is refused
     */
    static Compiled compile(String regex, int flags) {
        Key key = new Key(regex, flags);
        Object cached = CACHE.get(key);
        if (cached instanceof Compiled compiled) {
            return compiled;
        }
        if (cached instanceof String refusal) {
            throw new IllegalArgumentException(refusal);
        }
        Compiled compiled;
        try {
            compiled = compileUncached(regex, flags);
        } catch (IllegalArgumentException e) {
            remember(key, e.getMessage());
            throw e;
        }
        remember(key, compiled);
        return compiled;
    }

    private static void remember(Key key, Object outcome) {
        if (CACHE.size() >= MAX_CACHED) {
            CACHE.clear();
        }
        CACHE.put(key, outcome);
    }

    private static Compiled compileUncached(String regex, int flags) {
        if (regex.length() > MAX_PATTERN_LENGTH) {
            throw new IllegalArgumentException("a regular expression (=~) is at most "
                    + MAX_PATTERN_LENGTH + " characters long");
        }
        String repeats = findRepeatError(regex);
        if (repeats != null) {
            throw new IllegalArgumentException(repeats);
        }
        if ((flags & UNSUPPORTED_FLAGS) != 0) {
            throw new IllegalArgumentException("a regular expression (=~) takes the flags i, m"
                    + " and s (d and u are accepted and change nothing): x and U have no"
                    + " linear-time equivalent");
        }
        int re2jFlags = 0;
        if ((flags & java.util.regex.Pattern.CASE_INSENSITIVE) != 0) {
            re2jFlags |= com.google.re2j.Pattern.CASE_INSENSITIVE;
        }
        if ((flags & java.util.regex.Pattern.MULTILINE) != 0) {
            re2jFlags |= com.google.re2j.Pattern.MULTILINE;
        }
        if ((flags & java.util.regex.Pattern.DOTALL) != 0) {
            re2jFlags |= com.google.re2j.Pattern.DOTALL;
        }
        com.google.re2j.Pattern pattern;
        try {
            pattern = com.google.re2j.Pattern.compile(regex, re2jFlags);
        } catch (PatternSyntaxException e) {
            throw new IllegalArgumentException("a regular expression (=~) runs on RE2, in linear"
                    + " time, which has no backreferences, lookarounds, possessive quantifiers,"
                    + " atomic groups or Java-only escapes: "
                    + e.getMessage().replaceFirst("^error parsing regexp: ", ""), e);
        }
        String drift = findDrift(regex);
        if (drift != null) {
            throw new IllegalArgumentException("a regular expression (=~) must read the same in"
                    + " Java, which parses it first, and in RE2, which runs it: " + drift);
        }
        int size = sizeOf(pattern);
        if (size > MAX_INSTRUCTIONS) {
            throw new IllegalArgumentException("a regular expression (=~) compiles to at most "
                    + MAX_INSTRUCTIONS + " instructions of RE2, and this one to " + size
                    + ": write shorter bounded repeats, such as {1,50} rather than {1,1000},"
                    + " and do not nest them");
        }
        return new Compiled(pattern, size);
    }

    /**
     * Why {@code regex} surely compiles to more than {@link #MAX_INSTRUCTIONS} instructions, or
     * {@code null}, known without compiling it: re2j takes long to refuse a short pattern whose
     * repeats add up past its own limit. Each atom (a character, an escape, a class, a group)
     * compiles to an instruction at least, a group to the sum of its atoms, alternatives
     * included, and to one at least when empty, plus two for its capture when it captures, and
     * a counted repeat ({@code {n}}, {@code {n,}}, {@code {n,m}}) to its largest number of
     * copies of its atom, and to one at least ({@code {0}} compiles to an empty match, and
     * {@code {0,}} to a star over the atom); an empty {@code \Q\E} counts as nothing. So the
     * sum is a lower bound.
     */
    static String findRepeatError(String regex) {
        int n = regex.length();
        // The lower bound of each open group and whether it captures, innermost last
        Deque<long[]> groups = new ArrayDeque<>();
        groups.push(new long[] {0, 0});
        // The lower bound of the last atom of the innermost group, for a repeat that follows
        long last = 0;
        for (int i = 0; i < n; i++) {
            char c = regex.charAt(i);
            long atom = 1;
            if (c == '\\') {
                char next = i + 1 < n ? regex.charAt(i + 1) : 0;
                if (next == 'Q') {
                    int close = regex.indexOf("\\E", i + 2);
                    int stop = close < 0 ? n : close;
                    if (stop == i + 2) {
                        // An empty \Q\E is nothing: a repeat after it applies to the atom before
                        i = close < 0 ? n : close + 1;
                        continue;
                    }
                    // Each quoted character is a literal; the last one takes a repeat
                    atom = Math.max(1, stop - (i + 2));
                    groups.peek()[0] += atom - 1;
                    atom = 1;
                    i = close < 0 ? n : close + 1;
                } else if ((next == 'x' || next == 'p' || next == 'P') && i + 2 < n
                        && regex.charAt(i + 2) == '{') {
                    int close = regex.indexOf('}', i + 3);
                    i = close < 0 ? n : close;
                } else {
                    i++;
                }
            } else if (c == '[') {
                int j = i + 1;
                if (j < n && regex.charAt(j) == '^') {
                    j++;
                }
                if (j < n && regex.charAt(j) == ']') {
                    j++;
                }
                while (j < n && regex.charAt(j) != ']') {
                    j += regex.charAt(j) == '\\' ? 2 : 1;
                }
                i = Math.min(j, n);
            } else if (c == '(') {
                boolean capturing = !regex.startsWith("(?", i);
                if (!capturing) {
                    int j = i + 2;
                    while (j < n && (Character.isLetter(regex.charAt(j))
                            || regex.charAt(j) == '-')) {
                        j++;
                    }
                    if (j < n && regex.charAt(j) == ')') {
                        // Flags only: no atom
                        i = j;
                        continue;
                    }
                    if (j < n && regex.charAt(j) == '<') {
                        // A named group captures
                        capturing = true;
                        int close = regex.indexOf('>', j);
                        j = close < 0 ? n : close;
                    }
                    i = Math.min(j, n);
                }
                groups.push(new long[] {0, capturing ? 1 : 0});
                last = 0;
                continue;
            } else if (c == ')' && groups.size() > 1) {
                long[] group = groups.pop();
                // An empty group compiles to a no-op, a capture to two instructions more
                atom = Math.max(1, group[0]) + 2 * group[1];
            } else if (c == '|') {
                last = 0;
                continue;
            } else if (c == '*' || c == '+' || c == '?') {
                // Neither adds copies of the atom: the lower bound stays
                continue;
            } else if (c == '{') {
                java.util.regex.Matcher repeat = REPEAT.matcher(regex).region(i, n);
                if (repeat.lookingAt()) {
                    String top = repeat.group(2) != null && !repeat.group(2).isEmpty()
                            ? repeat.group(2) : repeat.group(1);
                    long count = top.length() > 6 ? MAX_INSTRUCTIONS + 1L : Long.parseLong(top);
                    if (repeat.group(2) != null && repeat.group(2).isEmpty()) {
                        // {n,} is n copies then a star, and {0,} a star: one copy at least
                        count = Math.max(1, count);
                    }
                    // {0} compiles to an empty match: one instruction still
                    long copies = Math.max(1, Math.min(MAX_INSTRUCTIONS + 1L, count * last));
                    long[] group = groups.peek();
                    group[0] += copies - last;
                    last = copies;
                    i = repeat.end() - 1;
                    continue;
                }
            }
            groups.peek()[0] += atom;
            last = atom;
        }
        // Checked at the end: a later {0} takes back what its atom added
        return tooLarge(groups);
    }

    /** The refusal when the groups add up past {@link #MAX_INSTRUCTIONS}, or {@code null}. */
    private static String tooLarge(Deque<long[]> groups) {
        long total = 0;
        for (long[] group : groups) {
            total += group[0];
        }
        if (total <= MAX_INSTRUCTIONS) {
            return null;
        }
        return "a regular expression (=~) compiles to at most " + MAX_INSTRUCTIONS
                + " instructions of RE2, and this one to more: write shorter bounded repeats,"
                + " such as {1,50} rather than {1,1000}, and do not nest them";
    }

    /** A counted repeat: {@code {n}}, {@code {n,}} or {@code {n,m}}. */
    private static final java.util.regex.Pattern REPEAT =
            java.util.regex.Pattern.compile("\\{(\\d+)(?:,(\\d*))?\\}");

    /** The number of instructions of the program re2j compiled {@code pattern} to. */
    static int sizeOf(com.google.re2j.Pattern pattern) {
        try {
            return INST_SIZE.getInt(PROG.get(RE2.get(pattern)));
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Why Java and RE2 read {@code regex} differently, or {@code null}: both compile it, but
     * a filter would match other values than the author meant. Refused: {@code \0} (Java reads
     * up to three octal digits after it, RE2 two), a backslash followed by a digit from 1 to 9
     * (a backreference in Java, an octal escape in RE2), {@code \v} (vertical whitespace in
     * Java, the vertical tab in RE2), {@code &&} or an unescaped {@code [} in a character class
     * (an intersection or a union in Java, literal text or a POSIX class such as
     * {@code [:alpha:]} in RE2), the inline flag {@code U} (Unicode classes in Java,
     * ungreedy in RE2), and a counted repeat right after an inline flag group, such as
     * {@code a(?i){2}} (it repeats nothing in Java, the atom before in RE2).
     */
    static String findDrift(String regex) {
        boolean inClass = false;
        int n = regex.length();
        for (int i = 0; i < n; i++) {
            char c = regex.charAt(i);
            if (c == '\\') {
                char next = i + 1 < n ? regex.charAt(i + 1) : 0;
                if (next == 'Q') {
                    int end = regex.indexOf("\\E", i + 2);
                    if (end < 0) {
                        return null;
                    }
                    i = end + 1;
                } else if (next >= '0' && next <= '9') {
                    return "\\" + next + " is an octal escape or a backreference: write a"
                            + " character as \\x{41}";
                } else if (next == 'v') {
                    return "\\v is vertical whitespace in Java and the vertical tab in RE2:"
                            + " write \\x0B or [\\n\\x0B\\f\\r]";
                } else {
                    i++;
                }
            } else if (inClass) {
                if (c == ']') {
                    inClass = false;
                } else if (c == '[') {
                    return "[ in a character class is a union in Java and a POSIX class or"
                            + " text in RE2: escape it as \\[";
                } else if (c == '&' && i + 1 < n && regex.charAt(i + 1) == '&') {
                    return "&& in a character class is an intersection in Java and text in"
                            + " RE2";
                }
            } else if (c == '[') {
                inClass = true;
                // A ] right after [ or [^ is a literal
                if (i + 1 < n && regex.charAt(i + 1) == '^') {
                    i++;
                }
                if (i + 1 < n && regex.charAt(i + 1) == ']') {
                    i++;
                }
            } else if (c == '(' && regex.startsWith("(?", i)) {
                int j = i + 2;
                while (j < n && (Character.isLetter(regex.charAt(j))
                        || regex.charAt(j) == '-')) {
                    if (regex.charAt(j) == 'U') {
                        return "the inline flag U means Unicode classes in Java and ungreedy"
                                + " in RE2";
                    }
                    j++;
                }
                if (j < n && regex.charAt(j) == ')'
                        && REPEAT.matcher(regex).region(j + 1, n).lookingAt()) {
                    return "a counted repeat right after an inline flag group repeats nothing"
                            + " in Java and the atom before it in RE2: put the flags before the"
                            + " atom, or the repeat right after it";
                }
            }
        }
        return null;
    }

    /** The pattern of a pattern node, compiled on re2j. */
    static Compiled compile(ValueNodes.PatternNode node) {
        java.util.regex.Pattern java;
        try {
            java = (java.util.regex.Pattern) COMPILED_PATTERN.get(node);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
        try {
            return compile(java.pattern(), java.flags());
        } catch (IllegalArgumentException e) {
            // Not an InvalidPathException, which Jayway reads in a filter as no match: the
            // evaluation fails, and the engine logs the mapping once
            throw new JsonPathException(e.getMessage(), e);
        }
    }

    /**
     * Jayway's {@code RegexpEvaluator} (json-path 3.0.0), on re2j: one side is a pattern, the
     * other is matched in full; an array matches when one of its elements does; a string or a
     * number is matched as its text, a boolean as {@code true} or {@code false}, any other
     * value as the empty string.
     */
    static final class Re2jEvaluator implements Evaluator {

        @Override
        public boolean evaluate(ValueNode left, ValueNode right, PredicateContext ctx) {
            if (left.isPatternNode() == right.isPatternNode()) {
                return false;
            }
            return left.isPatternNode() ? test(left.asPatternNode(), right, ctx)
                    : test(right.asPatternNode(), left, ctx);
        }

        private static boolean test(ValueNodes.PatternNode node, ValueNode input,
                PredicateContext ctx) {
            Compiled pattern = compile(node);
            if (input.isValueListNode()) {
                return matchesAny(pattern, input);
            }
            if (input.isJsonNode() && input.asJsonNode().isArray(ctx)) {
                return matchesAny(pattern, input.asJsonNode().asValueListNode(ctx));
            }
            return pattern.matches(textOf(input));
        }

        private static boolean matchesAny(Compiled pattern, ValueNode list) {
            if (!list.isValueListNode()) {
                return false;
            }
            for (ValueNode element : list.asValueListNode()) {
                if (pattern.matches(textOf(element))) {
                    return true;
                }
            }
            return false;
        }

        private static String textOf(ValueNode node) {
            if (node.isStringNode() || node.isNumberNode()) {
                return node.asStringNode().getString();
            }
            if (node.isBooleanNode()) {
                return node.asBooleanNode().toString();
            }
            return "";
        }
    }
}
