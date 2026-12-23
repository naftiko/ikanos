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
 * <p>A pattern re2j does not compile (backreferences, lookarounds, possessive quantifiers,
 * atomic groups, Java-only escapes, the {@code x} and {@code U} flags) fails the load:
 * {@link JsonPaths#findCompileError} reads the patterns of the compiled path through
 * {@link #findError(Object)}.</p>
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

    private record Key(String regex, int flags) {
    }

    private static final Map<Key, com.google.re2j.Pattern> CACHE = new ConcurrentHashMap<>();

    /** The Java pattern Jayway compiles for a pattern node, at parse time. */
    private static final Field COMPILED_PATTERN;

    static {
        try {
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
                    + " re2j: this version of json-path keeps its evaluators elsewhere (#1462)",
                    e);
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
        for (java.util.regex.Pattern pattern : patternsOf(compiled)) {
            String error = findError(pattern.pattern(), pattern.flags());
            if (error != null) {
                return error;
            }
        }
        return null;
    }

    /** The Java patterns reachable from {@code root} through Jayway's own objects. */
    static List<java.util.regex.Pattern> patternsOf(Object root) {
        List<java.util.regex.Pattern> found = new ArrayList<>();
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<Object> todo = new ArrayDeque<>();
        todo.push(root);
        while (!todo.isEmpty() && seen.size() < MAX_VISITED) {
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
     * @throws IllegalArgumentException with the reason, when re2j refuses it
     */
    static com.google.re2j.Pattern compile(String regex, int flags) {
        Key key = new Key(regex, flags);
        com.google.re2j.Pattern cached = CACHE.get(key);
        if (cached != null) {
            return cached;
        }
        if ((flags & UNSUPPORTED_FLAGS) != 0) {
            throw new IllegalArgumentException("a regular expression (=~) takes the flags i, m,"
                    + " s, d and u only: x and U have no linear-time equivalent");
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
        com.google.re2j.Pattern compiled;
        try {
            compiled = com.google.re2j.Pattern.compile(regex, re2jFlags);
        } catch (PatternSyntaxException e) {
            throw new IllegalArgumentException("a regular expression (=~) runs on RE2, in linear"
                    + " time, which has no backreferences, lookarounds, possessive quantifiers,"
                    + " atomic groups or Java-only escapes: "
                    + e.getMessage().replaceFirst("^error parsing regexp: ", ""), e);
        }
        if (CACHE.size() >= MAX_CACHED) {
            CACHE.clear();
        }
        CACHE.put(key, compiled);
        return compiled;
    }

    /** The pattern of a pattern node, compiled on re2j. */
    static com.google.re2j.Pattern compile(ValueNodes.PatternNode node) {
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
            com.google.re2j.Pattern pattern = compile(node);
            if (input.isValueListNode()) {
                return matchesAny(pattern, input);
            }
            if (input.isJsonNode() && input.asJsonNode().isArray(ctx)) {
                return matchesAny(pattern, input.asJsonNode().asValueListNode(ctx));
            }
            return pattern.matches(textOf(input));
        }

        private static boolean matchesAny(com.google.re2j.Pattern pattern, ValueNode list) {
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
