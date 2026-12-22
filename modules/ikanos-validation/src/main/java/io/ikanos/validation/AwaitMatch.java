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
import java.util.List;
import java.util.Set;

/**
 * The equality through which an {@code await} step's {@code match} is indexed: a top-level
 * {@code ==}, alone or as a conjunct of top-level {@code &&}s, between an expression that reads
 * the arriving event only ({@code event.data.imo}) and one that reads no event, whose value is
 * known when the step starts ({@code imo}). An arriving event's value of the one finds the waits
 * whose value of the other is the same, without a scan; {@code match} as a whole is checked
 * after.
 *
 * @param eventSide the expression over {@code event}
 * @param fixedSide the expression over the flow's inputs and earlier steps
 */
public record AwaitMatch(String eventSide, String fixedSide) {

    /**
     * The first indexable equality of {@code match}, or {@code null} when it has none, such as
     * an equality under a {@code ||} or a {@code !}, or one whose sides both read the event.
     */
    public static AwaitMatch of(String match) {
        if (match == null || match.isBlank() || StepGuard.parseError(match) != null) {
            return null;
        }
        for (String conjunct : split(unwrap(match), "&&")) {
            List<String> sides = split(unwrap(conjunct), "==");
            if (sides.size() != 2) {
                continue;
            }
            String left = sides.get(0).strip();
            String right = sides.get(1).strip();
            if (readsEventOnly(left) && readsNoEvent(right)) {
                return new AwaitMatch(left, right);
            }
            if (readsEventOnly(right) && readsNoEvent(left)) {
                return new AwaitMatch(right, left);
            }
        }
        return null;
    }

    private static boolean readsEventOnly(String side) {
        Set<String> names = StepGuard.referencedNames(side);
        return !side.isEmpty() && names.equals(Set.of(EventExpressions.EVENT));
    }

    private static boolean readsNoEvent(String side) {
        return !side.isEmpty() && StepGuard.parseError(side) == null
                && !StepGuard.referencedNames(side).contains(EventExpressions.EVENT);
    }

    /** {@code text} without the parentheses that enclose all of it. */
    private static String unwrap(String text) {
        String stripped = text.strip();
        while (stripped.startsWith("(") && stripped.endsWith(")")
                && closing(stripped, 0) == stripped.length() - 1) {
            stripped = stripped.substring(1, stripped.length() - 1).strip();
        }
        return stripped;
    }

    /** The index of the parenthesis that closes the one at {@code open}, or -1. */
    private static int closing(String text, int open) {
        int depth = 0;
        char quote = 0;
        for (int i = open; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quote != 0) {
                if (c == '\\') {
                    i++;
                } else if (c == quote) {
                    quote = 0;
                }
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (c == '(') {
                depth++;
            } else if (c == ')' && --depth == 0) {
                return i;
            }
        }
        return -1;
    }

    /**
     * {@code text} split at each top-level {@code operator}: outside quotes and brackets, and,
     * for {@code ==}, not part of {@code ===}, {@code !=}, {@code <=} or {@code >=}. A text with
     * a top-level {@code ||} or {@code ?} is not split, since neither side would have to hold.
     */
    static List<String> split(String text, String operator) {
        List<String> parts = new ArrayList<>();
        int depth = 0;
        char quote = 0;
        int from = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quote != 0) {
                if (c == '\\') {
                    i++;
                } else if (c == quote) {
                    quote = 0;
                }
                continue;
            }
            if (c == '"' || c == '\'') {
                quote = c;
            } else if (c == '(' || c == '[' || c == '{') {
                depth++;
            } else if (c == ')' || c == ']' || c == '}') {
                depth--;
            } else if (depth == 0 && (text.startsWith("||", i) || c == '?')) {
                return List.of(text);
            } else if (depth == 0 && text.startsWith(operator, i) && standsAlone(text, i,
                    operator)) {
                parts.add(text.substring(from, i));
                i += operator.length() - 1;
                from = i + 1;
            }
        }
        parts.add(text.substring(from));
        return parts;
    }

    private static boolean standsAlone(String text, int at, String operator) {
        if (!"==".equals(operator)) {
            return true;
        }
        char before = at > 0 ? text.charAt(at - 1) : ' ';
        char after = at + 2 < text.length() ? text.charAt(at + 2) : ' ';
        return before != '=' && before != '!' && before != '<' && before != '>' && after != '=';
    }
}
