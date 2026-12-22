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
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The markers of structured JSON body data (#1132). They are keys of the authored YAML, read
 * before any key is resolved, and never sent:
 *
 * <ul>
 * <li>{@code $onlyIf: x} on an object: the object is sent only when {@code x} is present and not
 * {@code false}. {@code x} is looked up like the {@code x} of a {@code "{{x}}"} placeholder, so
 * an empty string, {@code 0} or the string {@code "false"} hold. A dashed input is named in
 * snake_case ({@code $onlyIf: is_admin} for an input {@code is-admin}), as in a step guard
 * ({@link GuardNames}).</li>
 * <li>{@code $first: [variants]} as the only member of an object: the object is replaced by the
 * first variant whose {@code $onlyIf} holds, or that has none (the fallback), and is left out when
 * no variant applies, or when the chosen variant resolves to nothing (later variants are not
 * tried). Only a list makes {@code $first} a marker: with any other value, such as the MongoDB
 * accumulator {@code {$first: "$items"}}, it is a member sent as written.</li>
 * <li>{@code $keep: true} on an object: the object is sent as {@code {}} when all its members are
 * left out, instead of being left out itself (#985).</li>
 * <li>{@code $inputs: [names]} in an object: one member per input name, {@code name:
 * "{{name}}"}, where the marker is written (#1511). Expanded when the capability loads
 * ({@link #expandInputs}), so the request path only ever sees the members it stands for.</li>
 * </ul>
 *
 * <p>A key written {@code $$...} is sent with one {@code $} less, so a payload can still carry a
 * member named {@code $onlyIf}, or a {@code $first} whose value is a list. Any other key that starts with {@code $}, such as {@code $ref}, is
 * sent as written.</p>
 */
public final class JsonBodyMarkers {

    /** Sends the object only when the input it names is present and not {@code false}. */
    public static final String ONLY_IF = "$onlyIf";

    /** Takes the first applicable variant, when its value is a list. */
    public static final String FIRST = "$first";

    /** Sends the object as {@code {}} when all its members are left out. */
    public static final String KEEP = "$keep";

    /** Stands for one {@code name: "{{name}}"} member per input it lists (#1511). */
    public static final String INPUTS = "$inputs";

    /** The prefix of a key that is sent with one {@code $} less. */
    private static final String ESCAPE = "$$";

    /** An input that {@code $inputs} lists: a plain name, sent as the member's key. */
    private static final Pattern INPUT_NAME = Pattern.compile("^[A-Za-z0-9_\\-]+$");

    /**
     * The name an {@code $onlyIf} takes: what a {@code "{{name}}"} placeholder holds, a name or a
     * dotted path of non-empty segments.
     */
    private static final Pattern NAME =
            Pattern.compile("^[A-Za-z0-9_\\-]+(\\.[A-Za-z0-9_\\-]+)*$");

    /**
     * A caller claim, named as the token writes it, so a namespaced claim such as
     * {@code https://example.com/role} or {@code cognito:groups} can be read too (#998).
     */
    private static final Pattern CLAIM = Pattern.compile("^auth\\.claims\\.[^\\s{}]+$");

    private JsonBodyMarkers() {
    }

    /** @return whether {@code text} is what an {@code $onlyIf} may name: an input or a claim */
    static boolean isName(String text) {
        return NAME.matcher(text).matches() || isClaim(text);
    }

    /** @return whether {@code text} names a caller claim, which is named as the token writes it */
    static boolean isClaim(String text) {
        return CLAIM.matcher(text).matches();
    }

    /**
     * @return why {@code name} cannot be the value of an {@code $onlyIf}, or {@code null} when it
     *         can: it must be a name, and a dashed input must be named in snake_case
     */
    static String nameError(Object name) {
        if (!(name instanceof String text) || !isName(text)) {
            return "$onlyIf must name an input, without braces, such as '$onlyIf: silent'";
        }
        if (isClaim(text)) {
            return null;
        }
        String dashed = GuardNames.dashedNameError(text);
        return dashed == null ? null : "$onlyIf names a dashed input in snake_case, as a step"
                + " guard does: " + dashed;
    }

    /**
     * @param name the name an {@code $onlyIf} holds, valid
     * @param parameters the request parameters, may be null
     * @return the name to look up: a dashed input named in snake_case becomes its declared name
     * @throws IllegalArgumentException when the name matches more than one parameter
     */
    static String declaredName(String name, Map<String, Object> parameters) {
        if (isClaim(name)) {
            return name;
        }
        String head = GuardNames.head(name);
        String key = GuardNames.resolve(parameters, head);
        return key == null || key.equals(head) ? name : key + name.substring(head.length());
    }

    /** @return whether {@code key}, as authored, is one of the marker names */
    public static boolean isMarker(String key) {
        return ONLY_IF.equals(key) || FIRST.equals(key) || KEEP.equals(key)
                || INPUTS.equals(key);
    }

    /**
     * @return whether {@code key}, a member of {@code object} as authored, is a marker there:
     *         {@code $onlyIf} and {@code $keep} always are, {@code $first} only when its value is
     *         a list, so that a MongoDB {@code {$first: "$items"}} is sent as written
     */
    static boolean isMarkerIn(Map<?, ?> object, String key) {
        return ONLY_IF.equals(key) || KEEP.equals(key) || INPUTS.equals(key)
                || FIRST.equals(key) && isChoice(object);
    }

    /** @return {@code key} with the escape removed: {@code $$onlyIf} becomes {@code $onlyIf} */
    static String unescape(String key) {
        return key.startsWith(ESCAPE) ? key.substring(1) : key;
    }

    /**
     * @return the hint a load-time message about a misused {@code marker} ends with, so a payload
     *         that needs a member of that name knows how to send it
     */
    private static String sendAsData(String marker) {
        return "; write $" + marker + " to send a member named " + marker;
    }

    /** @return whether {@code object} is a {@code $first} choice: its {@code $first} is a list */
    static boolean isChoice(Map<?, ?> object) {
        return object.get(FIRST) instanceof Collection<?>;
    }

    /** @return whether {@code object} is sent as {@code {}} when all its members are left out */
    static boolean keeps(Map<?, ?> object) {
        return Boolean.TRUE.equals(object.get(KEEP));
    }

    /**
     * @param object an object of structured body data, as authored
     * @param parameters the request parameters, may be null
     * @return {@code true} when {@code object} has no {@code $onlyIf}, or when the input it names
     *         is present and not {@code false}; {@code false} when it names a caller claim the
     *         validated token does not carry
     * @throws IllegalArgumentException when {@code $onlyIf} does not name an input, names a
     *         dashed input with its dash, or matches more than one parameter; the load-time checks
     *         ({@link #findErrors}, and {@code BodyConditionValidator} where the caller's
     *         inputs are known) report these first
     */
    static boolean applies(Map<?, ?> object, Map<String, Object> parameters) {
        if (!object.containsKey(ONLY_IF)) {
            return true;
        }
        Object name = object.get(ONLY_IF);
        String error = nameError(name);
        if (error != null) {
            throw new IllegalArgumentException("In structured JSON body data, " + error);
        }
        String text = (String) name;
        if (!requireCallerValues(text, parameters)) {
            return false;
        }
        Object value = Templates.lookupReference(declaredName(text, parameters), parameters);
        return value != null && !Boolean.FALSE.equals(value);
    }

    /**
     * Checks the caller claim an {@code $onlyIf} may name, as a placeholder's claim is checked
     * (#998), except that a claim the validated token lacks does not fail the call: it leaves the object
     * out, as an absent value skips a step guard. A request with no validated token at all still
     * fails the call, as there. Run on every {@code $onlyIf}, whether its object is sent or not.
     *
     * @param name the {@code $onlyIf} name, as authored
     * @param parameters the request parameters, may be null
     * @return {@code false} when the name is a caller claim the validated token does not carry
     * @throws CallerClaimMissingException when the name is a caller claim and the request has no
     *         validated token
     */
    static boolean requireCallerValues(String name, Map<String, Object> parameters) {
        try {
            Templates.requireCallerValues("{{" + name + "}}", parameters);
            return true;
        } catch (CallerClaimMissingException e) {
            if (parameters != null && parameters.get(Templates.CALLER_ROOT) instanceof CallerRoot) {
                return false;
            }
            throw e;
        }
    }

    /**
     * Checks the markers of structured body data, so a misused one fails when the capability
     * loads and in {@code ikanos validate}, not on a call.
     *
     * @param data the structured body data, as authored
     * @return one message per misused marker, each starting with the path of its object
     *         ({@code /} for the root)
     */
    public static List<String> findErrors(Object data) {
        List<String> errors = new ArrayList<>();
        check(data, "", errors);
        return errors;
    }

    private static void check(Object data, String path, List<String> errors) {
        if (data instanceof Map<?, ?> object) {
            String where = path.isEmpty() ? "/" : path;
            if (path.isEmpty() && object.containsKey(ONLY_IF)) {
                errors.add("/: $onlyIf cannot be on the root object, since the body is always sent;"
                        + " put it on a member" + sendAsData(ONLY_IF));
            }
            checkObject(object, where, errors);
            for (Map.Entry<?, ?> entry : object.entrySet()) {
                String key = String.valueOf(entry.getKey());
                if (FIRST.equals(key) && entry.getValue() instanceof Collection<?> variants) {
                    int index = 0;
                    for (Object variant : variants) {
                        check(variant, path + "/" + FIRST + "/" + index++, errors);
                    }
                } else if (!isMarkerIn(object, key)) {
                    check(entry.getValue(), path + "/" + key, errors);
                }
            }
        } else if (data instanceof Collection<?> items) {
            int index = 0;
            for (Object item : items) {
                check(item, path + "/" + index++, errors);
            }
        }
    }

    private static void checkObject(Map<?, ?> object, String where, List<String> errors) {
        if (object.containsKey(ONLY_IF)) {
            String error = nameError(object.get(ONLY_IF));
            if (error != null) {
                errors.add(where + ": " + error + sendAsData(ONLY_IF));
            }
        }
        if (object.containsKey(KEEP) && !Boolean.TRUE.equals(object.get(KEEP))) {
            errors.add(where + ": $keep must be true; leave it out otherwise" + sendAsData(KEEP));
        }
        if (object.containsKey(INPUTS)) {
            String error = inputsError(object);
            if (error != null) {
                errors.add(where + ": " + error + sendAsData(INPUTS));
            }
        }
        if (!isChoice(object)) {
            // A $first that is not a list is data, such as a MongoDB accumulator
            return;
        }
        String sendAsData = sendAsData(FIRST);
        if (object.size() > 1) {
            errors.add(where + ": an object with $first has no other member; put $onlyIf, $keep"
                    + " and the members in its variants" + sendAsData);
        }
        Collection<?> variants = (Collection<?>) object.get(FIRST);
        if (variants.isEmpty()) {
            errors.add(where + ": $first must be a non-empty list of objects" + sendAsData);
            return;
        }
        int index = 0;
        boolean fallbackSeen = false;
        for (Object variant : variants) {
            String at = where + (where.endsWith("/") ? "" : "/") + FIRST + "/" + index++;
            if (!(variant instanceof Map<?, ?> map)) {
                errors.add(at + ": a $first variant must be an object" + sendAsData);
                continue;
            }
            if (fallbackSeen) {
                errors.add(at + ": never used, since a variant before it has no $onlyIf");
            }
            if (!map.containsKey(ONLY_IF)) {
                fallbackSeen = true;
            }
        }
    }

    /**
     * @param object an object of structured body data that has {@code $inputs}, as authored
     * @return why its {@code $inputs} is misused, or {@code null}: it must be a non-empty list of
     *         input names, each listed once and none the key of another member of the object
     */
    static String inputsError(Map<?, ?> object) {
        if (!(object.get(INPUTS) instanceof Collection<?> names) || names.isEmpty()) {
            return "$inputs must be a non-empty list of input names, such as"
                    + " '$inputs: [name, email]'";
        }
        Set<String> seen = new LinkedHashSet<>();
        for (Object name : names) {
            if (!(name instanceof String text) || !INPUT_NAME.matcher(text).matches()) {
                return "$inputs lists input names, without braces or dots, such as"
                        + " '$inputs: [name, email]'";
            }
            if (!seen.add(text)) {
                return "$inputs lists '" + text + "' twice";
            }
        }
        for (Object key : object.keySet()) {
            String member = unescape(String.valueOf(key));
            if (!isMarkerIn(object, String.valueOf(key)) && seen.contains(member)) {
                return "$inputs lists '" + member + "', which is also a member of the object";
            }
        }
        return null;
    }

    /**
     * Replaces each well-formed {@code $inputs} of structured body data by the members it stands
     * for, {@code name: "{{name}}"}, where the marker is written, so the request path, the
     * load-time checks and the analyses of what a body reads all see the written form (#1511). A
     * misused {@code $inputs} is kept, for {@link #findErrors} to report.
     *
     * @param data the structured body data, as authored
     * @return {@code data} itself when it has no {@code $inputs} to expand, a copy otherwise
     */
    public static Object expandInputs(Object data) {
        if (data instanceof Map<?, ?> object) {
            boolean expands = object.containsKey(INPUTS) && inputsError(object) == null;
            Map<Object, Object> copy = new java.util.LinkedHashMap<>();
            boolean changed = expands;
            for (Map.Entry<?, ?> entry : object.entrySet()) {
                if (expands && INPUTS.equals(String.valueOf(entry.getKey()))) {
                    for (Object name : (Collection<?>) entry.getValue()) {
                        copy.put(name, "{{" + name + "}}");
                    }
                    continue;
                }
                Object value = expandInputs(entry.getValue());
                changed |= value != entry.getValue();
                copy.put(entry.getKey(), value);
            }
            return changed ? copy : data;
        }
        if (data instanceof java.util.List<?> items) {
            List<Object> copy = new ArrayList<>(items.size());
            boolean changed = false;
            for (Object item : items) {
                Object value = expandInputs(item);
                changed |= value != item;
                copy.add(value);
            }
            return changed ? copy : data;
        }
        return data;
    }

    /**
     * @param data the structured body data, as authored
     * @return the names the {@code $onlyIf} markers of {@code data} hold, in order, once each
     */
    public static Set<String> conditions(Object data) {
        Set<String> names = new LinkedHashSet<>();
        collect(data, names);
        return names;
    }

    private static void collect(Object data, Set<String> names) {
        if (data instanceof Map<?, ?> object) {
            if (object.get(ONLY_IF) instanceof String name) {
                names.add(name);
            }
            for (Map.Entry<?, ?> entry : object.entrySet()) {
                if (!ONLY_IF.equals(String.valueOf(entry.getKey()))) {
                    collect(entry.getValue(), names);
                }
            }
        } else if (data instanceof Collection<?> items) {
            for (Object item : items) {
                collect(item, names);
            }
        }
    }
}
