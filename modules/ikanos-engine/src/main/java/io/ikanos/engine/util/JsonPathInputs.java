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
package io.ikanos.engine.util;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;

/**
 * Input placeholders in the JSONPath {@code mapping} of an output (#1104).
 *
 * <p>Inside a filter ({@code [?( ... )]}), {@code {{name}}} reads the caller's input
 * {@code name} as a value to compare. The value is inserted as a JSONPath literal, never as raw
 * text, so an input cannot change the expression: a string is quoted and escaped, a number or a
 * boolean is written as such, a list of them as a list, and an absent input or any other value
 * as {@code null}.</p>
 *
 * <p>The load refuses a placeholder outside a filter, or where a property name goes
 * ({@code @.{{x}}}, {@code @[{{x}}]}), with {@link #findErrors}. A {@code {{...}}} inside a quoted
 * string or a regular expression is literal text, never replaced: {@link #findWarnings} says so.
 * The author writes the placeholder without quotes:
 * {@code $.invoices[?(@.number == {{invoice_number}})]}.</p>
 */
public final class JsonPathInputs {

    /** A placeholder: an input name, dotted for a nested value ({@code auth.claims.sub}). */
    static final Pattern PLACEHOLDER =
            Pattern.compile("\\{\\{\\s*([A-Za-z_][A-Za-z0-9_\\-]*(?:\\.[A-Za-z0-9_\\-]+)*)\\s*\\}\\}");

    /** The opening of a filter, with the spaces Jayway accepts: {@code [?(}, {@code [ ? (}. */
    private static final Pattern FILTER_OPEN = Pattern.compile("\\[\\s*\\?\\s*\\(");

    private JsonPathInputs() {
    }

    /**
     * A placeholder found in a mapping, outside any quoted string or regular expression.
     *
     * @param start index of its first brace
     * @param end index after its last brace
     * @param name the input it reads
     * @param inFilter whether it sits in a filter expression
     * @param inProperty whether it sits where a property name goes
     * @param inList whether it sits in a list literal the author wrote ({@code in ['a', {{x}}]})
     */
    record Placeholder(int start, int end, String name, boolean inFilter, boolean inProperty,
            boolean inList) {
    }

    /**
     * What a scan of a mapping found.
     *
     * @param placeholders the placeholders, in order
     * @param quoted the names of the {@code {{name}}} inside a quoted string or a regular
     *        expression, which stay literal text
     * @param stray how many {@code {{} outside a literal open no placeholder
     */
    record Scan(List<Placeholder> placeholders, List<String> quoted, int stray) {
    }

    /**
     * Whether a mapping may contain a placeholder, a quick test before any scan.
     */
    public static boolean hasPlaceholders(String mapping) {
        return mapping != null && mapping.contains("{{");
    }

    /**
     * Scan a mapping for placeholders, tracking filters, quoted strings and regular expressions.
     */
    static Scan scan(String mapping) {
        List<Placeholder> found = new ArrayList<>();
        List<String> quoted = new ArrayList<>();
        int stray = 0;
        if (!hasPlaceholders(mapping)) {
            return new Scan(found, quoted, stray);
        }
        Matcher placeholder = PLACEHOLDER.matcher(mapping);
        Matcher filterOpen = FILTER_OPEN.matcher(mapping);
        // Paren depth of each open filter, innermost last
        List<Integer> filters = new ArrayList<>();
        // Brackets open in a filter, innermost last: true for a list literal, false for a path
        List<Boolean> brackets = new ArrayList<>();
        char quote = 0;
        int length = mapping.length();
        for (int i = 0; i < length; i++) {
            char c = mapping.charAt(i);
            if (quote != 0) {
                if (c == '\\') {
                    i++;
                } else if (c == quote) {
                    quote = 0;
                } else if (mapping.startsWith("{{", i)) {
                    placeholder.region(i, length);
                    if (placeholder.lookingAt()) {
                        quoted.add(placeholder.group(1));
                        i = placeholder.end() - 1;
                    }
                }
                continue;
            }
            if (mapping.startsWith("{{", i)) {
                placeholder.region(i, length);
                if (placeholder.lookingAt()) {
                    found.add(new Placeholder(i, placeholder.end(), placeholder.group(1),
                            !filters.isEmpty(), inPropertyPosition(mapping, i, placeholder.end()),
                            brackets.contains(Boolean.TRUE)));
                    i = placeholder.end() - 1;
                } else {
                    stray++;
                    i++;
                }
                continue;
            }
            if (c == '\'' || c == '"') {
                quote = c;
            } else if (c == '/' && !filters.isEmpty()) {
                // Jayway reads a slash at any value position of a filter as a regular
                // expression (it has no division), not only after =~
                quote = '/';
            } else if (c == '[' && filterOpen.region(i, length).lookingAt()) {
                filters.add(1);
                i = filterOpen.end() - 1;
            } else if (c == '[' && !filters.isEmpty()) {
                brackets.add(!bracketFollowsPath(mapping, i));
            } else if (c == ']' && !filters.isEmpty() && !brackets.isEmpty()) {
                brackets.remove(brackets.size() - 1);
            } else if (!filters.isEmpty() && c == '(') {
                filters.set(filters.size() - 1, filters.get(filters.size() - 1) + 1);
            } else if (!filters.isEmpty() && c == ')') {
                int depth = filters.get(filters.size() - 1) - 1;
                if (depth == 0) {
                    filters.remove(filters.size() - 1);
                } else {
                    filters.set(filters.size() - 1, depth);
                }
            }
        }
        return new Scan(found, quoted, stray);
    }

    /**
     * The errors of the placeholders of a mapping: a {@code {{} that opens no placeholder, a
     * placeholder outside a filter, and one where a property name goes.
     *
     * @param mapping the mapping as authored
     * @param location where the mapping is, to start each message
     * @return the errors, empty when the placeholders are well placed
     */
    public static List<String> findErrors(String mapping, String location) {
        List<String> errors = new ArrayList<>();
        if (!hasPlaceholders(mapping)) {
            return errors;
        }
        Scan scan = scan(mapping);
        if (scan.stray() > 0) {
            errors.add(location + ": mapping '" + mapping + "' has a '{{' that opens no input"
                    + " placeholder. Write an input as {{name}}, inside a filter.");
        }
        for (Placeholder placeholder : scan.placeholders()) {
            if (!placeholder.inFilter()) {
                errors.add(location + ": placeholder {{" + placeholder.name() + "}} in mapping '"
                        + mapping + "' is outside a filter. An input can only be compared in a"
                        + " filter, such as [?(@.number == {{" + placeholder.name() + "}})].");
            } else if (placeholder.inList()) {
                errors.add(location + ": placeholder {{" + placeholder.name() + "}} in mapping '"
                        + mapping + "' is inside a list. Pass the whole list as one input, such"
                        + " as [?(@.status in {{" + placeholder.name() + "}})]: the engine"
                        + " writes each of its values as a literal.");
            } else if (placeholder.inProperty()) {
                errors.add(location + ": placeholder {{" + placeholder.name() + "}} in mapping '"
                        + mapping + "' is where a property name goes. An input can only be a"
                        + " value compared in a filter, such as [?(@.number == {{"
                        + placeholder.name() + "}})].");
            }
        }
        return errors;
    }

    /**
     * The warnings of a mapping: a {@code {{name}}} inside a quoted string or a regular
     * expression, which stays literal text.
     */
    public static List<String> findWarnings(String mapping, String location) {
        List<String> warnings = new ArrayList<>();
        if (!hasPlaceholders(mapping)) {
            return warnings;
        }
        for (String name : scan(mapping).quoted()) {
            warnings.add(location + ": {{" + name + "}} in mapping '" + mapping + "' is inside"
                    + " a quoted string or a regular expression, so it is literal text. To read"
                    + " the input, write it without quotes: the engine inserts it as a quoted"
                    + " literal.");
        }
        return warnings;
    }

    /**
     * The mapping with every placeholder written {@code null}: the form compiled at load time,
     * since a value literal of any type parses at the same places.
     */
    public static String withNullLiterals(String mapping) {
        return replace(mapping, name -> "null");
    }

    /**
     * The input names a mapping reads, in order.
     */
    public static List<String> names(String mapping) {
        List<String> names = new ArrayList<>();
        for (Placeholder placeholder : scan(mapping).placeholders()) {
            names.add(placeholder.name());
        }
        return names;
    }

    /**
     * The mapping with each placeholder replaced by the literal of its input.
     *
     * @param mapping the mapping as authored (may be {@code null})
     * @param parameters the caller's inputs (may be {@code null})
     * @return the mapping to evaluate
     */
    public static String bind(String mapping, Map<String, Object> parameters) {
        return replace(mapping, name -> literal(lookup(parameters, name)));
    }

    private static String replace(String mapping, Function<String, String> literalOf) {
        if (!hasPlaceholders(mapping)) {
            return mapping;
        }
        List<Placeholder> placeholders = scan(mapping).placeholders();
        if (placeholders.isEmpty()) {
            return mapping;
        }
        StringBuilder out = new StringBuilder(mapping.length() + 16);
        int from = 0;
        for (Placeholder placeholder : placeholders) {
            out.append(mapping, from, placeholder.start());
            out.append(literalOf.apply(placeholder.name()));
            from = placeholder.end();
        }
        out.append(mapping, from, mapping.length());
        return out.toString();
    }

    /**
     * The JSONPath literal of a value: a quoted and escaped string, a number or boolean as such,
     * a list of them as a list, and {@code null} for an absent value or any other value.
     */
    static String literal(Object value) {
        Object v = value;
        if (v instanceof JsonNode node) {
            v = node.isNull() || node.isMissingNode() ? null
                    : IkanosMappers.json().convertValue(node, Object.class);
        }
        if (v instanceof Collection<?> collection) {
            // Jayway decodes a string of a list twice: as a JSON string, then, since it starts
            // with a quote, as a JSONPath literal. So each string is its quoted literal, written
            // as a JSON string: the two decodes give the input back exactly.
            StringJoiner list = new StringJoiner(",", "[", "]");
            for (Object element : collection) {
                list.add(element instanceof CharSequence || element instanceof Character
                        ? IkanosMappers.json().writeValueAsString(quote(element.toString()))
                        : scalarLiteral(element));
            }
            return list.toString();
        }
        return scalarLiteral(v);
    }

    private static String scalarLiteral(Object v) {
        if (v instanceof Boolean b) {
            return b.toString();
        }
        if (v instanceof Number n) {
            return numberLiteral(n);
        }
        if (v instanceof CharSequence || v instanceof Character) {
            return quote(v.toString());
        }
        return "null";
    }

    private static String numberLiteral(Number n) {
        if (n instanceof Integer || n instanceof Long || n instanceof Short
                || n instanceof Byte || n instanceof BigInteger) {
            return n.toString();
        }
        if (n instanceof BigDecimal decimal) {
            return decimal.toPlainString();
        }
        double d = n.doubleValue();
        if (Double.isNaN(d) || Double.isInfinite(d)) {
            return "null";
        }
        return BigDecimal.valueOf(d).toPlainString();
    }

    /**
     * A JSONPath string literal: single quotes, with backslashes and single quotes escaped.
     */
    static String quote(String text) {
        return "'" + text.replace("\\", "\\\\").replace("'", "\\'") + "'";
    }

    /**
     * The value of an input: by its full name, or through nested maps for a dotted name.
     */
    static Object lookup(Map<String, Object> parameters, String name) {
        if (parameters == null) {
            return null;
        }
        if (parameters.containsKey(name)) {
            return parameters.get(name);
        }
        Object current = parameters;
        for (String part : name.split("\\.")) {
            if (current instanceof Map<?, ?> map) {
                current = map.get(part);
            } else if (current instanceof JsonNode node) {
                current = node.get(part);
            } else {
                return null;
            }
        }
        return current;
    }

    /**
     * Whether the placeholder from {@code index} to {@code end} sits where a property name goes:
     * after {@code .}, {@code @} or {@code $}, in brackets that follow a path ({@code @[...]},
     * {@code $.a[...]}) as opposed to a list literal ({@code in [...]}), or glued to a name
     * ({@code @.price_{{c}}}, {@code @['a']{{c}}}, {@code {{c}}_id}), where a number input would
     * pick the property.
     */
    static boolean inPropertyPosition(String mapping, int index, int end) {
        if (index > 0 && (isNameChar(mapping.charAt(index - 1))
                || mapping.charAt(index - 1) == ']')) {
            return true;
        }
        if (end < mapping.length() && isNameChar(mapping.charAt(end))) {
            return true;
        }
        int i = previousNonSpace(mapping, index - 1);
        if (i < 0) {
            return false;
        }
        char c = mapping.charAt(i);
        if (c == '.' || c == '@' || c == '$') {
            return true;
        }
        return c == '[' && bracketFollowsPath(mapping, i);
    }

    /**
     * Whether the {@code [} at {@code index} follows a path ({@code @[...]}, {@code $.a[...]}),
     * as opposed to opening a list literal ({@code in [...]}, {@code == [...]}).
     */
    static boolean bracketFollowsPath(String mapping, int index) {
        if (index == 0) {
            return false;
        }
        char b = mapping.charAt(index - 1);
        if (Character.isWhitespace(b)) {
            // After an operator word (`in [`, `anyof [`), a list; after a root, a property
            int before = previousNonSpace(mapping, index - 1);
            return before >= 0 && (mapping.charAt(before) == '@' || mapping.charAt(before) == '$');
        }
        return b == '@' || b == '$' || b == ']' || b == '.' || b == '*'
                || Character.isLetterOrDigit(b) || b == '_' || b == '-';
    }

    private static boolean isNameChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '-';
    }

    private static int previousNonSpace(String mapping, int from) {
        int i = from;
        while (i >= 0 && Character.isWhitespace(mapping.charAt(i))) {
            i--;
        }
        return i;
    }

}
