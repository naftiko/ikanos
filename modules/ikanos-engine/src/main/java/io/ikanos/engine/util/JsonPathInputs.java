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
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;

/**
 * Input placeholders in the JSONPath {@code mapping} of an output (#1104).
 *
 * <p>Inside a filter ({@code [?( ... )]}), {@code {{name}}} reads the caller's input
 * {@code name}. The value is inserted as a JSONPath literal, never as raw text, so an input cannot
 * change the expression: a string is quoted and escaped, a number or a boolean is written as
 * such, a list of them as a list, and an absent input or any other value as {@code null}.</p>
 *
 * <p>The load refuses a placeholder outside a filter, or inside a quoted string or a regular
 * expression of a filter, with {@link #findErrors}. The author writes the placeholder without
 * quotes: {@code $.invoices[?(@.number == {{invoice_number}})]}.</p>
 */
public final class JsonPathInputs {

    /** A placeholder: an input name, dotted for a nested value ({@code auth.claims.sub}). */
    static final Pattern PLACEHOLDER =
            Pattern.compile("\\{\\{\\s*([A-Za-z_][A-Za-z0-9_\\-]*(?:\\.[A-Za-z0-9_\\-]+)*)\\s*\\}\\}");

    private JsonPathInputs() {
    }

    /**
     * A placeholder found in a mapping.
     *
     * @param start index of its first brace
     * @param end index after its last brace
     * @param name the input it reads
     * @param inFilter whether it sits in a filter expression
     * @param inLiteral whether it sits in a quoted string or a regular expression
     */
    record Placeholder(int start, int end, String name, boolean inFilter, boolean inLiteral) {
    }

    /**
     * Whether a mapping may contain a placeholder, a quick test before any scan.
     */
    public static boolean hasPlaceholders(String mapping) {
        return mapping != null && mapping.contains("{{");
    }

    /**
     * The placeholders of a mapping, in order. A {@code {{} that does not open a placeholder is
     * not listed: {@link #findErrors} reports it.
     */
    static List<Placeholder> scan(String mapping) {
        List<Placeholder> found = new ArrayList<>();
        if (!hasPlaceholders(mapping)) {
            return found;
        }
        Matcher matcher = PLACEHOLDER.matcher(mapping);
        // Paren depth of each open filter, innermost last
        List<Integer> filters = new ArrayList<>();
        char quote = 0;
        int length = mapping.length();
        for (int i = 0; i < length; i++) {
            char c = mapping.charAt(i);
            if (quote != 0) {
                if (c == '\\') {
                    i++;
                } else if (c == quote) {
                    quote = 0;
                }
                continue;
            }
            if (mapping.startsWith("{{", i)) {
                matcher.region(i, length);
                if (matcher.lookingAt()) {
                    found.add(new Placeholder(i, matcher.end(), matcher.group(1),
                            !filters.isEmpty(), false));
                    i = matcher.end() - 1;
                }
                continue;
            }
            if (c == '\'' || c == '"') {
                quote = c;
            } else if (c == '/' && !filters.isEmpty() && afterRegexOperator(mapping, i)) {
                quote = '/';
            } else if (mapping.startsWith("[?(", i)) {
                filters.add(1);
                i += 2;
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
        // Placeholders inside a literal are found by a second pass, which reads them where the
        // scan above skipped them
        if (found.size() < countPlaceholders(mapping)) {
            return withLiteralPlaceholders(mapping, found);
        }
        return found;
    }

    /**
     * The errors of the placeholders of a mapping: a {@code {{} that opens no placeholder, a
     * placeholder outside a filter, and one inside a quoted string or a regular expression.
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
        List<Placeholder> placeholders = scan(mapping);
        if (placeholders.size() != count(mapping, "{{")) {
            errors.add(location + ": mapping '" + mapping + "' has a '{{' that opens no input"
                    + " placeholder. Write an input as {{name}}, inside a filter.");
        }
        for (Placeholder placeholder : placeholders) {
            if (placeholder.inLiteral()) {
                errors.add(location + ": placeholder {{" + placeholder.name() + "}} in mapping '"
                        + mapping + "' is inside a quoted string or a regular expression. Write it"
                        + " without quotes: the engine inserts the input as a quoted literal.");
            } else if (!placeholder.inFilter()) {
                errors.add(location + ": placeholder {{" + placeholder.name() + "}} in mapping '"
                        + mapping + "' is outside a filter. An input can only be compared in a"
                        + " filter, such as [?(@.number == {{" + placeholder.name() + "}})].");
            }
        }
        return errors;
    }

    /**
     * The mapping with every placeholder written {@code null}: the form compiled at load time,
     * since a literal of any type parses at the same places.
     */
    public static String withNullLiterals(String mapping) {
        if (!hasPlaceholders(mapping)) {
            return mapping;
        }
        return PLACEHOLDER.matcher(mapping).replaceAll("null");
    }

    /**
     * The input names a mapping reads, in order.
     */
    public static List<String> names(String mapping) {
        List<String> names = new ArrayList<>();
        for (Placeholder placeholder : scan(mapping)) {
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
        if (!hasPlaceholders(mapping)) {
            return mapping;
        }
        Matcher matcher = PLACEHOLDER.matcher(mapping);
        StringBuilder out = new StringBuilder(mapping.length() + 16);
        while (matcher.find()) {
            String literal = literal(lookup(parameters, matcher.group(1)));
            matcher.appendReplacement(out, Matcher.quoteReplacement(literal));
        }
        matcher.appendTail(out);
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
            StringJoiner list = new StringJoiner(",", "[", "]");
            for (Object element : collection) {
                list.add(scalarLiteral(element));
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

    /** Whether the {@code /} at {@code index} opens a regular expression, after {@code =~}. */
    private static boolean afterRegexOperator(String mapping, int index) {
        int i = index - 1;
        while (i >= 0 && Character.isWhitespace(mapping.charAt(i))) {
            i--;
        }
        return i >= 1 && mapping.charAt(i) == '~' && mapping.charAt(i - 1) == '=';
    }

    private static int countPlaceholders(String mapping) {
        Matcher matcher = PLACEHOLDER.matcher(mapping);
        int n = 0;
        while (matcher.find()) {
            n++;
        }
        return n;
    }

    private static int count(String text, String part) {
        int n = 0;
        for (int i = text.indexOf(part); i >= 0; i = text.indexOf(part, i + part.length())) {
            n++;
        }
        return n;
    }

    /**
     * The placeholders of a mapping, the ones the scan read plus those it skipped inside a
     * literal, in order.
     */
    private static List<Placeholder> withLiteralPlaceholders(String mapping,
            List<Placeholder> outside) {
        List<Placeholder> all = new ArrayList<>();
        Matcher matcher = PLACEHOLDER.matcher(mapping);
        int next = 0;
        while (matcher.find()) {
            Placeholder scanned = next < outside.size() ? outside.get(next) : null;
            if (scanned != null && scanned.start() == matcher.start()) {
                all.add(scanned);
                next++;
            } else {
                all.add(new Placeholder(matcher.start(), matcher.end(), matcher.group(1), true,
                        true));
            }
        }
        return all;
    }
}
