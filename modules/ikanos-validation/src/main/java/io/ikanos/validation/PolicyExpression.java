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

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.JsonNode;

/**
 * The {@code allow} rule of an {@code authorization.policy} (#1068): a test on the JSON answer of
 * the decision call, such as {@code $.allowed == true}.
 *
 * <p>A rule is one or more comparisons, joined with {@code &&} and {@code ||} ({@code &&} binds
 * tighter) and grouped with parentheses. A comparison is a path on the answer, an operator and a
 * literal:</p>
 *
 * <ul>
 *   <li>the path starts at {@code $} and reads fields ({@code .allowed}, {@code ['can-read']})
 *       and array elements ({@code [0]});</li>
 *   <li>the operator is {@code ==}, {@code !=}, {@code <}, {@code <=}, {@code >} or
 *       {@code >=};</li>
 *   <li>the literal is {@code true}, {@code false}, {@code null}, a number or a quoted string
 *       ({@code 'permit'} or {@code "permit"}).</li>
 * </ul>
 *
 * <p>It fails closed: a comparison whose path the answer does not hold is false, whatever its
 * operator, so {@code $.denied != true} does not let an answer without {@code denied} through.
 * {@code ==} and {@code !=} compare values of the same JSON type ({@code 1} is not {@code '1'}),
 * and both are false on a value of another type, {@code null} included, so
 * {@code $.denied != true} does not hold on {@code "true"} or {@code null} either; against the
 * {@code null} literal, {@code == null} holds on {@code null} and {@code != null} on any other
 * value. {@code <}, {@code <=}, {@code >} and {@code >=} compare numbers, or strings by their
 * characters, and are false on any other value. A bare path, with no operator, does not parse: it would read
 * as "exists" in some JSONPath engines and as "is true" in others.</p>
 *
 * <p>Instances are immutable and safe to share between threads. The Polychro ruleset
 * ({@code ikanos-authorization-policy}) parses the same grammar.</p>
 */
public final class PolicyExpression {

    private final Node root;
    private final String text;

    private PolicyExpression(Node root, String text) {
        this.root = root;
        this.text = text;
    }

    /**
     * Parses a rule.
     *
     * @throws IllegalArgumentException with the reason when {@code text} is not a rule
     */
    public static PolicyExpression parse(String text) {
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("the rule is empty");
        }
        Parser parser = new Parser(text);
        Node root = parser.or();
        parser.skipSpaces();
        if (!parser.atEnd()) {
            throw parser.error("unexpected '" + parser.rest() + "'");
        }
        return new PolicyExpression(root, text);
    }

    /** @return why {@code text} is not a rule, or {@code null} when it parses */
    public static String findError(String text) {
        try {
            parse(text);
            return null;
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        }
    }

    /**
     * @param answer the decision's answer, or {@code null} when it has none
     * @return whether the answer meets the rule; never for a {@code null} answer
     */
    public boolean test(JsonNode answer) {
        return answer != null && root.test(answer);
    }

    @Override
    public String toString() {
        return text;
    }

    // ─── Tree ─────────────────────────────────────────────────────────────────────

    private interface Node {
        boolean test(JsonNode answer);
    }

    private record Or(List<Node> terms) implements Node {
        @Override
        public boolean test(JsonNode answer) {
            return terms.stream().anyMatch(term -> term.test(answer));
        }
    }

    private record And(List<Node> terms) implements Node {
        @Override
        public boolean test(JsonNode answer) {
            return terms.stream().allMatch(term -> term.test(answer));
        }
    }

    /** One step of a path: a field name, or an array index when {@code name} is null. */
    private record Segment(String name, int index) {
        JsonNode read(JsonNode node) {
            if (name != null) {
                return node.isObject() ? node.get(name) : null;
            }
            return node.isArray() ? node.get(index) : null;
        }
    }

    private enum Operator {
        EQ("=="), NE("!="), LE("<="), GE(">="), LT("<"), GT(">");

        final String symbol;

        Operator(String symbol) {
            this.symbol = symbol;
        }

        boolean orders() {
            return this != EQ && this != NE;
        }
    }

    private record Comparison(List<Segment> path, Operator operator, Object literal)
            implements Node {

        @Override
        public boolean test(JsonNode answer) {
            JsonNode value = answer;
            for (Segment segment : path) {
                value = segment.read(value);
                if (value == null || value.isMissingNode()) {
                    return false;
                }
            }
            return switch (operator) {
                case EQ -> same(value);
                // Fails closed too: a value of another type, null included, is not "different"
                case NE -> literal == null ? !value.isNull() : sameType(value) && !same(value);
                default -> {
                    Integer order = order(value);
                    yield order != null && switch (operator) {
                        case LT -> order < 0;
                        case LE -> order <= 0;
                        case GT -> order > 0;
                        default -> order >= 0;
                    };
                }
            };
        }

        private boolean same(JsonNode value) {
            if (literal == null) {
                return value.isNull();
            }
            if (literal instanceof Boolean flag) {
                return value.isBoolean() && value.booleanValue() == flag;
            }
            if (literal instanceof BigDecimal number) {
                return value.isNumber() && value.decimalValue().compareTo(number) == 0;
            }
            return value.isString() && value.asString().equals(literal);
        }

        /** Whether the value has the JSON type of the (non-null) literal. */
        private boolean sameType(JsonNode value) {
            if (literal instanceof Boolean) {
                return value.isBoolean();
            }
            if (literal instanceof BigDecimal) {
                return value.isNumber();
            }
            return value.isString();
        }

        /** The order of the value against the literal, or {@code null} when they don't compare. */
        private Integer order(JsonNode value) {
            if (literal instanceof BigDecimal number && value.isNumber()) {
                return value.decimalValue().compareTo(number);
            }
            if (literal instanceof String string && value.isString()) {
                return value.asString().compareTo(string);
            }
            return null;
        }
    }

    // ─── Parser ───────────────────────────────────────────────────────────────────

    private static final class Parser {

        private final String text;
        private int position;

        Parser(String text) {
            this.text = text;
        }

        Node or() {
            List<Node> terms = new ArrayList<>();
            terms.add(and());
            while (consume("||")) {
                terms.add(and());
            }
            return terms.size() == 1 ? terms.get(0) : new Or(List.copyOf(terms));
        }

        Node and() {
            List<Node> terms = new ArrayList<>();
            terms.add(unary());
            while (consume("&&")) {
                terms.add(unary());
            }
            return terms.size() == 1 ? terms.get(0) : new And(List.copyOf(terms));
        }

        Node unary() {
            if (consume("(")) {
                Node inner = or();
                if (!consume(")")) {
                    throw error("missing ')'");
                }
                return inner;
            }
            return comparison();
        }

        Node comparison() {
            skipSpaces();
            if (atEnd() || text.charAt(position) != '$') {
                throw error("a comparison starts with a path such as '$.allowed'");
            }
            position++;
            List<Segment> path = new ArrayList<>();
            while (!atEnd()) {
                char c = text.charAt(position);
                if (c == '.') {
                    position++;
                    path.add(new Segment(name(), 0));
                } else if (c == '[') {
                    position++;
                    path.add(bracket());
                } else {
                    break;
                }
            }
            Operator operator = operator();
            if (operator == null) {
                throw error("the path must be compared with ==, !=, <, <=, > or >=, such as"
                        + " '$.allowed == true'");
            }
            Object literal = literal();
            if (operator.orders() && !(literal instanceof BigDecimal)
                    && !(literal instanceof String)) {
                throw error("'" + operator.symbol + "' compares a number or a string");
            }
            return new Comparison(List.copyOf(path), operator, literal);
        }

        private String name() {
            int start = position;
            while (!atEnd() && isNameChar(text.charAt(position), position == start)) {
                position++;
            }
            if (position == start) {
                throw error("a field name must follow '.'");
            }
            return text.substring(start, position);
        }

        private static boolean isNameChar(char c, boolean first) {
            return isAsciiLetter(c) || c == '_' || c == '$'
                    || !first && (isAsciiDigit(c) || c == '-');
        }

        // ASCII only, as the ruleset's twin of this parser reads the rule: a character Java and
        // JavaScript classify differently would lint clean and fail the load, or the reverse
        private static boolean isAsciiLetter(char c) {
            return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z';
        }

        private static boolean isAsciiDigit(char c) {
            return c >= '0' && c <= '9';
        }

        private static boolean isSpace(char c) {
            return c == ' ' || c == '\t' || c == '\r' || c == '\n';
        }

        private Segment bracket() {
            skipSpaces();
            Segment segment;
            if (!atEnd() && (text.charAt(position) == '\'' || text.charAt(position) == '"')) {
                segment = new Segment(string(), 0);
            } else {
                int start = position;
                while (!atEnd() && isAsciiDigit(text.charAt(position))) {
                    position++;
                }
                if (position == start) {
                    throw error("'[' takes a quoted field name or an array index");
                }
                try {
                    segment = new Segment(null, Integer.parseInt(text.substring(start, position)));
                } catch (NumberFormatException e) {
                    throw error("array index too large");
                }
            }
            if (!consume("]")) {
                throw error("missing ']'");
            }
            return segment;
        }

        private Operator operator() {
            skipSpaces();
            for (Operator operator : Operator.values()) {
                if (text.startsWith(operator.symbol, position)) {
                    position += operator.symbol.length();
                    return operator;
                }
            }
            return null;
        }

        private Object literal() {
            skipSpaces();
            if (atEnd()) {
                throw error("a value must follow the operator");
            }
            char c = text.charAt(position);
            if (c == '\'' || c == '"') {
                return string();
            }
            for (String word : new String[] {"true", "false", "null"}) {
                if (text.startsWith(word, position) && !continuesWord(position + word.length())) {
                    position += word.length();
                    return "null".equals(word) ? null : Boolean.valueOf(word);
                }
            }
            int start = position;
            if (c == '-') {
                position++;
            }
            while (!atEnd() && (isAsciiDigit(text.charAt(position))
                    || "+-.eE".indexOf(text.charAt(position)) >= 0)) {
                position++;
            }
            String number = text.substring(start, position);
            if (number.isEmpty() || continuesWord(position)) {
                throw error("the value must be true, false, null, a number or a quoted string");
            }
            // At most 9 exponent digits, as the ruleset's twin reads it: a longer exponent can
            // overflow BigDecimal's scale, which the lint would not see
            if (number.matches(".*[eE][+-]?[0-9]{10,}")) {
                throw error("'" + number + "' is not a number");
            }
            try {
                return new BigDecimal(number);
            } catch (NumberFormatException e) {
                throw error("'" + number + "' is not a number");
            }
        }

        private boolean continuesWord(int at) {
            return at < text.length() && (isAsciiLetter(text.charAt(at))
                    || isAsciiDigit(text.charAt(at))
                    || text.charAt(at) == '_');
        }

        private String string() {
            char quote = text.charAt(position++);
            StringBuilder value = new StringBuilder();
            while (!atEnd()) {
                char c = text.charAt(position++);
                if (c == quote) {
                    return value.toString();
                }
                if (c == '\\') {
                    if (atEnd()) {
                        break;
                    }
                    c = text.charAt(position++);
                }
                value.append(c);
            }
            throw error("unterminated string");
        }

        boolean consume(String token) {
            skipSpaces();
            if (text.startsWith(token, position)) {
                position += token.length();
                return true;
            }
            return false;
        }

        void skipSpaces() {
            while (!atEnd() && isSpace(text.charAt(position))) {
                position++;
            }
        }

        boolean atEnd() {
            return position >= text.length();
        }

        String rest() {
            return text.substring(position);
        }

        IllegalArgumentException error(String reason) {
            return new IllegalArgumentException(reason + " (at character " + (position + 1)
                    + " of '" + text + "')");
        }
    }
}
