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

import java.util.List;
import java.util.Map;
import io.ikanos.spec.OutputParameterSpec;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.NullNode;

/**
 * Reads the {@code mapping} of an output: binds its input placeholders, evaluates it, and keeps
 * the match its {@code select} names (#1104).
 *
 * <ul>
 *   <li>{@code first}, {@code last}: the first or last element of an array result, a non-array
 *       result as it is, {@code null} when nothing matches;</li>
 *   <li>{@code single}: the one element of an array result, a non-array result as it is, and an
 *       {@link OutputSelectionException} when nothing or several elements match;</li>
 *   <li>{@code all}: the result as it is;</li>
 *   <li>none: the result as it is, except that a {@code string}, {@code number},
 *       {@code boolean} or {@code object} output whose filter, wildcard or deep scan matched one
 *       element takes that element.</li>
 * </ul>
 */
public final class OutputSelection {

    private OutputSelection() {
    }

    /**
     * The value of an output's mapping against a root.
     *
     * @param spec the output (its {@code mapping}, {@code select} and {@code type})
     * @param root the node the mapping reads
     * @param parameters the caller's inputs, for placeholders (may be {@code null})
     * @return the value, {@link NullNode} when it does not resolve
     * @throws OutputSelectionException with {@code select: single}, when not exactly one element
     *         matches
     */
    public static JsonNode extract(OutputParameterSpec spec, JsonNode root,
            Map<String, Object> parameters) {
        String authored = spec.getMapping();
        // A named 'value' read as a mapping reads no input: in an exposed output it may be a
        // static value ("${{amount}}"), which the load leaves unchecked
        List<String> names = spec.isMappingFromValue() ? List.of()
                : JsonPathInputs.names(authored);
        boolean bound = !names.isEmpty();
        for (String name : names) {
            // A caller claim is read with the checks of a template (#998): a claim the token
            // lacks fails the call, and a parameter named 'auth' never stands in for the token
            if (name.equals(Resolver.CALLER_ROOT)
                    || name.startsWith(Resolver.CALLER_ROOT + ".")) {
                Resolver.requireCallerValues("{{" + name + "}}", parameters);
            }
        }
        String mapping = bound ? JsonPathInputs.bind(authored, parameters) : authored;
        // A bound mapping is read as written: the retry in bracket notation would rewrite the
        // inserted inputs too, and the load requires bracket notation in such a mapping. Its
        // failure is logged as authored, without the caller's values
        return select(spec, mapping,
                Converter.jsonPathFind(root, mapping, !bound, bound ? authored : null));
    }

    /**
     * Keep the match {@code select} names in an evaluated mapping.
     *
     * @param spec the output
     * @param mapping the mapping as evaluated
     * @param found what it evaluated to ({@code MissingNode} when it did not resolve)
     */
    static JsonNode select(OutputParameterSpec spec, String mapping, JsonNode found) {
        boolean missing = found == null || found.isMissingNode();
        String select = spec.getSelect();
        if (select == null || "all".equals(select)) {
            if (missing) {
                return NullNode.instance;
            }
            if (select == null && found.isArray() && found.size() == 1 && takesOne(spec)
                    && !Converter.isDefinitePath(mapping)) {
                return found.get(0);
            }
            return found;
        }
        int matches = missing ? 0 : found.isArray() ? found.size() : 1;
        if ("single".equals(select) && matches != 1) {
            throw new OutputSelectionException(matches);
        }
        if (matches == 0) {
            return NullNode.instance;
        }
        if (!found.isArray()) {
            return found;
        }
        return "last".equals(select) ? found.get(matches - 1) : found.get(0);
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

    /**
     * Whether an output, or any output below it, selects by {@code select} or reads an input.
     * Such an output that resolves to nothing answers {@code null}, never the raw upstream
     * response: that would hand the caller every record and field the selection keeps out.
     */
    public static boolean isSelective(OutputParameterSpec spec) {
        if (spec == null) {
            return false;
        }
        if (spec.getSelect() != null || (!spec.isMappingFromValue()
                && JsonPathInputs.hasPlaceholders(spec.getMapping()))) {
            return true;
        }
        if (isSelective(spec.getItems()) || isSelective(spec.getValues())) {
            return true;
        }
        for (OutputParameterSpec property : spec.getProperties()) {
            if (isSelective(property)) {
                return true;
            }
        }
        return false;
    }

    /** Whether an output declares a type that one element, not a list, conforms to. */
    private static boolean takesOne(OutputParameterSpec spec) {
        String type = spec.getType();
        return "string".equalsIgnoreCase(type) || "number".equalsIgnoreCase(type)
                || "boolean".equalsIgnoreCase(type) || "object".equalsIgnoreCase(type);
    }
}
