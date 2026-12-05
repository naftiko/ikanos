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
package io.ikanos.engine.consumes.mcp;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;

/**
 * The {@code x-mcp-header} annotations of an upstream tool's {@code inputSchema} (SEP-2243), and
 * the {@code Mcp-Param-<Name>} headers they make a {@code tools/call} carry.
 *
 * <p>{@link #of(JsonNode)} reads and checks the annotations: each must be a non-empty HTTP token
 * ({@code 1*tchar}, RFC 9110 §5.6.2, so no space, colon, control or non-ASCII character), unique
 * among the tool's annotations regardless of case, on a property of type {@code string},
 * {@code integer} or {@code boolean} ({@code number} is not allowed), reached from the schema root
 * through {@code properties} keys only. An annotation anywhere else (under {@code items}, a
 * composition, a condition, {@code $defs}, the root itself) makes the tool invalid, as any other
 * broken rule does: the client must then exclude the tool.</p>
 *
 * <p>{@link #headers(JsonNode)} reads each annotated property at its exact path in the call
 * arguments. A value that is absent or {@code null} sends no header. A string is sent as is, an
 * integer in decimal and a boolean as {@code true} or {@code false}; a value that is not safe in a
 * header (a character outside visible ASCII and space, a leading or trailing space, or the
 * sentinel form itself) is sent as {@code =?base64?<Base64 of its UTF-8 bytes>?=}
 * ({@link #encode(String)}).</p>
 */
final class McpParamHeaders {

    /** Prefix of the header an annotation names. */
    static final String PREFIX = "Mcp-Param-";

    /** The annotation keyword. */
    static final String KEYWORD = "x-mcp-header";

    /** A tool without annotations: no header. */
    static final McpParamHeaders NONE = new McpParamHeaders(Map.of());

    /** Largest integer a header may carry: JavaScript's safe range, as SEP-2243 requires. */
    static final long MAX_SAFE_INTEGER = (1L << 53) - 1;

    private static final String SENTINEL_START = "=?base64?";
    private static final String SENTINEL_END = "?=";

    /** RFC 9110 {@code tchar}, besides ASCII letters and digits. */
    private static final String TCHAR_SYMBOLS = "!#$%&'*+-.^_`|~";

    /** Types an annotated property may have. */
    private static final Set<String> PRIMITIVES = Set.of("string", "integer", "boolean");

    /**
     * Keywords whose value maps names to subschemas: their keys are names, never keywords, and
     * their values are schemas. An annotation under any of them is not statically reachable,
     * except under the {@code properties} of a reachable schema.
     */
    private static final Set<String> SCHEMA_MAPS = Set.of("properties", "patternProperties",
            "$defs", "definitions", "dependentSchemas");

    /** Keywords whose value is data, not a schema: an {@code x-mcp-header} key there is data. */
    private static final Set<String> DATA = Set.of("enum", "const", "default", "examples");

    /** Header name (as the annotation writes it) to the property path it mirrors. */
    private final Map<String, List<String>> paths;

    private McpParamHeaders(Map<String, List<String>> paths) {
        this.paths = paths;
    }

    /**
     * Reads the annotations of a tool's {@code inputSchema}.
     *
     * @param inputSchema the upstream tool's {@code inputSchema}, or {@code null}
     * @return the annotations, {@link #NONE} when there are none
     * @throws IllegalArgumentException naming the first annotation that breaks a rule
     */
    static McpParamHeaders of(JsonNode inputSchema) {
        if (inputSchema == null || !inputSchema.isObject()) {
            return NONE;
        }
        Map<String, List<String>> paths = new LinkedHashMap<>();
        Set<String> lowerCase = new HashSet<>();
        Map<JsonNode, Boolean> reachable = new IdentityHashMap<>();
        collect(inputSchema, new ArrayList<>(), paths, lowerCase, reachable);
        String stray = stray(inputSchema, reachable, "");
        if (stray != null) {
            throw new IllegalArgumentException(KEYWORD + " at " + printable(stray)
                    + " is not on a property reached through properties only");
        }
        return paths.isEmpty() ? NONE : new McpParamHeaders(Collections.unmodifiableMap(paths));
    }

    /** Walks the {@code properties} chain from {@code schema}, checking each annotation. */
    private static void collect(JsonNode schema, List<String> path,
            Map<String, List<String>> paths, Set<String> lowerCase,
            Map<JsonNode, Boolean> reachable) {
        JsonNode properties = schema.get("properties");
        if (properties == null || !properties.isObject()) {
            return;
        }
        for (Map.Entry<String, JsonNode> property : properties.properties()) {
            JsonNode child = property.getValue();
            if (!child.isObject()) {
                continue;
            }
            List<String> childPath = new ArrayList<>(path);
            childPath.add(property.getKey());
            reachable.put(child, Boolean.TRUE);
            JsonNode annotation = child.get(KEYWORD);
            if (annotation != null) {
                String where = printable(String.join(".", childPath));
                String name = check(annotation, child, where);
                if (!lowerCase.add(name.toLowerCase(Locale.ROOT))) {
                    throw new IllegalArgumentException(KEYWORD + " '" + name + "' on property '"
                            + where + "' repeats another annotation (case-insensitively)");
                }
                paths.put(name, List.copyOf(childPath));
            }
            collect(child, childPath, paths, lowerCase, reachable);
        }
    }

    /** Checks one annotation and returns its header name. */
    private static String check(JsonNode annotation, JsonNode property, String path) {
        if (!annotation.isString()) {
            throw new IllegalArgumentException(KEYWORD + " on property '" + path
                    + "' is not a string");
        }
        String name = annotation.asString();
        if (name.isEmpty()) {
            throw new IllegalArgumentException(KEYWORD + " on property '" + path + "' is empty");
        }
        if (!isToken(name)) {
            throw new IllegalArgumentException(KEYWORD + " on property '" + path
                    + "' is not an HTTP token (letters, digits and " + TCHAR_SYMBOLS + " only)");
        }
        String type = primitiveType(property.get("type"));
        if (type == null) {
            throw new IllegalArgumentException(KEYWORD + " '" + name + "' on property '" + path
                    + "' is not on a string, integer or boolean property");
        }
        return name;
    }

    /**
     * The primitive type a property declares: {@code "string"}, {@code "integer"} or
     * {@code "boolean"}, alone or with {@code "null"} in a type array; otherwise {@code null}.
     */
    private static String primitiveType(JsonNode type) {
        if (type == null) {
            return null;
        }
        if (type.isString()) {
            return PRIMITIVES.contains(type.asString()) ? type.asString() : null;
        }
        if (!type.isArray()) {
            return null;
        }
        String found = null;
        for (JsonNode member : type) {
            String value = member.isString() ? member.asString() : "";
            if ("null".equals(value)) {
                continue;
            }
            if (found != null || !PRIMITIVES.contains(value)) {
                return null;
            }
            found = value;
        }
        return found;
    }

    /** Longest property path or schema location a reason quotes. */
    private static final int MAX_QUOTED = 200;

    /**
     * A property path or schema location as a reason quotes it: its keys come from the
     * upstream's schema, so anything outside visible ASCII and space is escaped as
     * a Java escape of its UTF-16 code unit (no line break or control character reaches a log),
     * and one longer than {@value #MAX_QUOTED} characters is cut.
     */
    static String printable(String text) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < text.length() && out.length() <= MAX_QUOTED; i++) {
            char c = text.charAt(i);
            if (c < 0x20 || c > 0x7E) {
                out.append(String.format("\\u%04x", (int) c));
            } else {
                out.append(c);
            }
        }
        return out.length() > MAX_QUOTED ? out.substring(0, MAX_QUOTED) + "..." : out.toString();
    }

    /** Whether {@code name} is an RFC 9110 token: {@code 1*tchar}. */
    static boolean isToken(String name) {
        if (name.isEmpty()) {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            boolean alphanumeric = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9');
            if (!alphanumeric && TCHAR_SYMBOLS.indexOf(c) < 0) {
                return false;
            }
        }
        return true;
    }

    /**
     * The location of an {@code x-mcp-header} key on a schema that is not a reachable property,
     * or {@code null}. Data keywords are skipped, and the keys of schema maps are names.
     */
    private static String stray(JsonNode schema, Map<JsonNode, Boolean> reachable,
            String location) {
        if (schema.isArray()) {
            int index = 0;
            for (JsonNode item : schema) {
                String found = stray(item, reachable, location + "/" + index++);
                if (found != null) {
                    return found;
                }
            }
            return null;
        }
        if (!schema.isObject()) {
            return null;
        }
        if (schema.has(KEYWORD) && !reachable.containsKey(schema)) {
            return location.isEmpty() ? "the schema root" : location;
        }
        for (Map.Entry<String, JsonNode> field : schema.properties()) {
            String keyword = field.getKey();
            JsonNode value = field.getValue();
            if (DATA.contains(keyword) || KEYWORD.equals(keyword)) {
                continue;
            }
            if (SCHEMA_MAPS.contains(keyword) && value.isObject()) {
                for (Map.Entry<String, JsonNode> named : value.properties()) {
                    String found = stray(named.getValue(), reachable,
                            location + "/" + keyword + "/" + named.getKey());
                    if (found != null) {
                        return found;
                    }
                }
                continue;
            }
            String found = stray(value, reachable, location + "/" + keyword);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    /** Whether the tool has no annotation. */
    boolean isEmpty() {
        return paths.isEmpty();
    }

    /** The annotated header names, as the upstream wrote them, and their property paths. */
    Map<String, List<String>> paths() {
        return paths;
    }

    /**
     * The headers a {@code tools/call} with these arguments carries, by full name
     * ({@code Mcp-Param-<Name>}), in annotation order.
     *
     * @param arguments the call's {@code arguments}
     * @return the headers, empty when no annotated value is present
     * @throws McpClientException when an integer value is outside the safe range: nothing is sent
     */
    Map<String, String> headers(JsonNode arguments) {
        if (paths.isEmpty() || arguments == null) {
            return Map.of();
        }
        Map<String, String> headers = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> entry : paths.entrySet()) {
            JsonNode value = arguments;
            for (String key : entry.getValue()) {
                value = value != null && value.isObject() ? value.get(key) : null;
            }
            String text = format(value);
            if (text != null) {
                headers.put(PREFIX + entry.getKey(), encode(text));
            }
        }
        return headers;
    }

    /**
     * The string form of a value: a string as is, an integer in decimal, a boolean in lowercase;
     * {@code null} for an absent or {@code null} value, or one a header cannot carry (an object,
     * an array), which the upstream's own validation then answers.
     *
     * @throws McpClientException when an integer is outside JavaScript's safe range
     */
    static String format(JsonNode value) {
        if (value == null || value.isNull() || value.isMissingNode()) {
            return null;
        }
        if (value.isString()) {
            return value.asString();
        }
        if (value.isBoolean()) {
            return value.asBoolean() ? "true" : "false";
        }
        if (value.isNumber()) {
            if (value.isIntegralNumber() || isWhole(value)) {
                // Compared on both sides: Math.abs(Long.MIN_VALUE) is still negative
                if (!value.canConvertToLong() || value.asLong() > MAX_SAFE_INTEGER
                        || value.asLong() < -MAX_SAFE_INTEGER) {
                    throw new McpClientException("Integer " + value
                            + " is outside the range an Mcp-Param header carries (+/-2^53-1)");
                }
                return Long.toString(value.asLong());
            }
            return value.asString();
        }
        return null;
    }

    private static boolean isWhole(JsonNode number) {
        double value = number.asDouble();
        return !Double.isInfinite(value) && value == Math.rint(value);
    }

    /**
     * A value as a header carries it: as is when it is safe, otherwise as
     * {@code =?base64?<Base64 of its UTF-8 bytes>?=}. Safe means visible ASCII and space only,
     * no leading or trailing space, and not the sentinel form itself. {@code Mcp-Name} uses the
     * same rule.
     */
    static String encode(String value) {
        if (isSafe(value)) {
            return value;
        }
        return SENTINEL_START
                + Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8))
                + SENTINEL_END;
    }

    /** Whether a value can be sent in a header as is. */
    static boolean isSafe(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c > 0x7E) {
                return false;
            }
        }
        if (!value.isEmpty() && (value.charAt(0) == ' '
                || value.charAt(value.length() - 1) == ' ')) {
            return false;
        }
        return !(value.startsWith(SENTINEL_START) && value.endsWith(SENTINEL_END));
    }
}
