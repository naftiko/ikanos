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
