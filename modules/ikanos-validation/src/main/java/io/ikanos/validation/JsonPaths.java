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

import com.jayway.jsonpath.JsonPath;

/**
 * JSONPath expressions of output mappings, compiled and read as the engine reads them.
 */
public final class JsonPaths {

    private JsonPaths() {
    }

    /**
     * Why a JSONPath mapping does not compile, the way {@code Converter.jsonPathFind} would read it
     * (including its retry in bracket notation for property names with spaces), or {@code null}
     * when it compiles.
     */
    public static String findCompileError(String mapping) {
        return findCompileError(mapping, true);
    }

    /**
     * Same as {@link #findCompileError(String)}, with or without the retry in bracket notation,
     * as {@code Converter.jsonPathFind} reads the mapping.
     */
    public static String findCompileError(String mapping, boolean retryWithBrackets) {
        if (mapping == null || mapping.isBlank()) {
            return null;
        }
        String m = mapping.trim();
        if (m.equals("$") || m.equals("$.")) {
            return null;
        }
        try {
            JsonPath.compile(m);
            return null;
        } catch (Exception e) {
            String fixed = retryWithBrackets ? fixJsonPathWithSpaces(m) : m;
            if (!fixed.equals(m)) {
                try {
                    JsonPath.compile(fixed);
                    return null;
                } catch (Exception e2) {
                    // Report the error of the expression as written
                }
            }
            return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
        }
    }

    /** Most deep scans ({@code ..}) one mapping of a submitted flow may use. */
    public static final int MAX_SUBMITTED_DEEP_SCANS = 1;

    /**
     * Why a JSONPath of a flow submitted through code mode is refused, or {@code null} when it is
     * accepted (#1462). On top of compiling as written (with no retry in bracket notation), it
     * may not use a regular expression filter ({@code =~}, which runs on a backtracking engine),
     * more than {@link #MAX_SUBMITTED_DEEP_SCANS} deep scan, or a {@code {{...}}} placeholder.
     * These are looked for in the whole text, quoted text included: Jayway does not read a quote
     * in a dot-notation name as one, so skipping quoted text would let them through. A literal
     * that holds one of them belongs in the flow's {@code inputs}.
     *
     * @param mapping the JSONPath, as submitted
     * @return the reason it is refused, or {@code null}
     */
    public static String findSubmittedError(String mapping) {
        if (mapping == null || mapping.isBlank()) {
            return "the JSONPath is empty";
        }
        if (mapping.contains("=~")) {
            return "regular expression filters (=~) are not accepted in a submitted flow";
        }
        if (mapping.contains("{{")) {
            return "placeholders ({{...}}) are not accepted in a submitted flow's JSONPath";
        }
        int scans = 0;
        for (int i = mapping.indexOf(".."); i >= 0; i = mapping.indexOf("..", i + 2)) {
            scans++;
        }
        if (scans > MAX_SUBMITTED_DEEP_SCANS) {
            return "at most " + MAX_SUBMITTED_DEEP_SCANS + " deep scan (..) is accepted in a"
                    + " submitted flow's JSONPath";
        }
        String foreign = findForeignText(mapping);
        if (foreign != null) {
            return foreign;
        }
        return findCompileError(mapping, false);
    }

    /** A field name as a submitted flow writes it after a dot. */
    private static final java.util.regex.Pattern FIELD_NAME =
            java.util.regex.Pattern.compile("[A-Za-z0-9_$-]+");

    /** A number of a slice, an index or a filter. */
    private static final java.util.regex.Pattern NUMBER =
            java.util.regex.Pattern.compile("-?\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?");

    /** A word of a filter: a keyword operator or a literal. */
    private static final java.util.regex.Pattern WORD =
            java.util.regex.Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    private static final java.util.Set<String> FILTER_WORDS = java.util.Set.of("in", "nin",
            "subsetof", "anyof", "noneof", "size", "empty", "contains", "true", "false", "null");

    /** The functions Jayway evaluates, called after a dot: {@code $.crew.length()}. */
    private static final java.util.Set<String> FUNCTIONS = java.util.Set.of("min", "max", "avg",
            "stddev", "sum", "length", "size", "concat", "append", "keys", "first", "last",
            "index");

    private static final java.util.List<String> OPERATORS =
            java.util.List.of("==", "!=", "<=", ">=", "&&", "||", "<", ">", "!");

    /**
     * Why {@code mapping} holds text a submitted flow's JSONPath does not need, or {@code null}:
     * the mapping is read as a sequence of allowed tokens (quoted strings, {@code $} and
     * {@code @}, a dot or two followed by a field name, a function of Jayway or {@code *},
     * numbers, brackets, parentheses, {@code ? : , *}, comparison and logical operators, filter
     * words, spaces), so that free text never reaches a log through the parameterized flow. A
     * control or line separator character is refused anywhere, quoted strings included.
     */
    static String findForeignText(String mapping) {
        int n = mapping.length();
        for (int k = 0; k < n; k++) {
            char c = mapping.charAt(k);
            if (Character.isISOControl(c) || c == '\u2028' || c == '\u2029') {
                return "control and line separator characters are not accepted in a submitted"
                        + " flow's JSONPath";
            }
        }
        int i = 0;
        while (i < n) {
            char c = mapping.charAt(i);
            if (c == '\'' || c == '"') {
                int end = closingQuote(mapping, i);
                if (end < 0) {
                    return "a quoted string is not closed";
                }
                i = end + 1;
            } else if (c == '(' && !opensAGroup(mapping, i)) {
                return "a ( follows a function name, a ?, an operator, a comma or another (: "
                        + unexpected(mapping, i);
            } else if (c == ' ' || c == '$' || c == '@' || "[]()?:,*".indexOf(c) >= 0) {
                i++;
            } else if (c == '.') {
                int j = i + 1 < n && mapping.charAt(i + 1) == '.' ? i + 2 : i + 1;
                if (j < n && (mapping.charAt(j) == '*' || mapping.charAt(j) == '[')) {
                    i = j;
                    continue;
                }
                java.util.regex.Matcher name = FIELD_NAME.matcher(mapping).region(j, n);
                if (!name.lookingAt()) {
                    return "a name after a dot is letters, digits, _, - or $: write any other"
                            + " name in brackets, quoted";
                }
                if (name.end() < n && mapping.charAt(name.end()) == '(') {
                    if (!FUNCTIONS.contains(name.group())) {
                        return "'" + name.group() + "' is not a JSONPath function: use one of "
                                + new java.util.TreeSet<>(FUNCTIONS);
                    }
                    // The call's own parenthesis
                    i = name.end() + 1;
                    continue;
                }
                i = name.end();
            } else if ((c >= '0' && c <= '9') || c == '-') {
                java.util.regex.Matcher number = NUMBER.matcher(mapping).region(i, n);
                if (!number.lookingAt()) {
                    return unexpected(mapping, i);
                }
                i = number.end();
            } else if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_') {
                java.util.regex.Matcher word = WORD.matcher(mapping).region(i, n);
                if (!word.lookingAt() || !FILTER_WORDS.contains(word.group())) {
                    return unexpected(mapping, i);
                }
                i = word.end();
            } else {
                String operator = null;
                for (String candidate : OPERATORS) {
                    if (mapping.startsWith(candidate, i)) {
                        operator = candidate;
                        break;
                    }
                }
                if (operator == null) {
                    return unexpected(mapping, i);
                }
                i += operator.length();
            }
        }
        return null;
    }

    private static String unexpected(String mapping, int at) {
        return "unexpected text at position " + at + ": a submitted flow's JSONPath holds"
                + " names after dots, quoted strings, numbers, operators and function calls";
    }

    /**
     * Whether the ( at {@code at}, which no function name comes right before, opens a group: it
     * follows a filter's {@code ?}, another (, a comma, or an operator.
     */
    private static boolean opensAGroup(String mapping, int at) {
        int k = at - 1;
        while (k >= 0 && mapping.charAt(k) == ' ') {
            k--;
        }
        return k >= 0 && "?(,!=<>&|".indexOf(mapping.charAt(k)) >= 0;
    }

    /**
     * {@code path} with each quoted string replaced by {@code replacement} quoted, read the way
     * {@link #findForeignText} and Jayway read quotes (JSONPath has no triple-quoted string).
     */
    static String withoutQuoted(String path, String replacement) {
        StringBuilder out = new StringBuilder(path.length());
        int i = 0;
        while (i < path.length()) {
            char c = path.charAt(i);
            if (c == '\'' || c == '"') {
                int end = closingQuote(path, i);
                out.append('\'').append(replacement).append('\'');
                if (end < 0) {
                    break;
                }
                i = end + 1;
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }

    /** The index of the quote closing the one at {@code start}, escapes skipped, or -1. */
    private static int closingQuote(String text, int start) {
        char quote = text.charAt(start);
        for (int i = start + 1; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\\') {
                i++;
            } else if (c == quote) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Convert JSONPath expressions with spaces in property names to bracket notation. For example:
     * $.foo bar.baz becomes $['foo bar'].baz
     * 
     * @param mapping The JSONPath expression to fix
     * @return The fixed JSONPath expression with bracket notation for properties with spaces
     */
    public static String fixJsonPathWithSpaces(String mapping) {
        if (mapping == null || !mapping.contains(" ")) {
            return mapping;
        }

        // Pattern to match dot-notation properties that contain spaces (not already in brackets)
        // Matches: . followed by characters that aren't special chars but contain a space
        String result = mapping;

        // Replace patterns like .foo bar with .['foo bar']
        // Using regex to find dot followed by a property name with spaces
        result = result.replaceAll("\\.([^.\\[\\]]+\\s+[^.\\[\\]]*)(?=[\\].\\[$]|$)", ".['$1']");

        return result;
    }

    /**
     * Whether the last segment of a mapping is a filter ({@code [?(...)]}) or a wildcard
     * ({@code [*]}, {@code .*}): its matches are the elements of a list, so keeping one of them
     * never gives a list. A mapping that reads further ({@code [?(...)].members}) can.
     *
     * @param mapping the mapping as written (may be {@code null})
     */
    public static boolean endsWithElementSelector(String mapping) {
        if (mapping == null) {
            return false;
        }
        String path = mapping.strip();
        if (path.endsWith(".*")) {
            return true;
        }
        if (!path.endsWith("]")) {
            return false;
        }
        // Find where the last top-level bracket opens, outside quoted strings
        int depth = 0;
        int open = -1;
        char quote = 0;
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (quote != 0) {
                if (c == '\\') {
                    i++;
                } else if (c == quote) {
                    quote = 0;
                }
            } else if (c == '\'' || c == '"') {
                quote = c;
            } else if (c == '[') {
                if (depth++ == 0) {
                    open = i;
                }
            } else if (c == ']' && depth > 0) {
                depth--;
            }
        }
        if (open < 0 || depth != 0) {
            return false;
        }
        String inside = path.substring(open + 1, path.length() - 1).strip();
        return inside.equals("*") || inside.startsWith("?");
    }
}
