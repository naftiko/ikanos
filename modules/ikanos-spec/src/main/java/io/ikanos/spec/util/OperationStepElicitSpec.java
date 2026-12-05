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
package io.ikanos.spec.util;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonSetter;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.util.StdConverter;

/**
 * An {@code elicit} step: asks the caller of the current invocation for input, through its
 * protocol, and continues with the answer as the step's output.
 *
 * <p>Over MCP, the question becomes an {@code elicitation/create} input request. Under the
 * {@code none} durability mode it uses a stateless multi round-trip request, which replays the
 * flow from the start with the answers collected so far; that is only safe when every step
 * before it is read-only.</p>
 *
 * <p>In {@link #URL} mode the caller is sent to a page to complete a step out of band instead
 * of answering {@code fields}. The caller's {@code accept} only means consent: on each retry,
 * {@link #getCheck() check} decides whether the step is done, and the caller is asked again until
 * it is.</p>
 */
@JsonDeserialize(converter = OperationStepElicitSpec.ShapeCheck.class)
public class OperationStepElicitSpec extends OperationStepSpec
        implements OperationStepInputRequestSpec {

    /** The mode of a step that asks for {@code fields}, the default. */
    public static final String FORM = "form";

    /** The mode of a step that sends the caller to a page. */
    public static final String URL = "url";

    private volatile String message;
    private volatile String requestKey;
    private volatile Map<String, Object> fields;
    private volatile String mode;
    private volatile String url;
    private volatile OperationStepCallSpec check;
    private volatile Map<String, Object> outputParameters;

    public OperationStepElicitSpec() {
        this(null, null, null);
    }

    public OperationStepElicitSpec(String name, String message, Map<String, Object> fields) {
        super("elicit", name);
        this.message = message;
        this.fields = fields != null ? new LinkedHashMap<>(fields) : null;
    }

    /**
     * The question shown to the caller; the step name when absent. A Mustache template, rendered
     * when the question is asked against the inputs and the outputs of the steps that ran before
     * it; a variable that nothing provides fails the step.
     */
    public String getMessage() {
        return message;
    }

    public void setMessage(String message) {
        this.message = message;
    }

    /**
     * The key of the step's input request, as the caller sees it in {@code inputRequests} and
     * answers under it in {@code inputResponses}; {@code null} for the default, the step's path
     * ({@code steps/<name>}, under the path of the steps calling its flow). Unique among the
     * input requests one exposed entry can make, at any depth.
     */
    @Override
    public String getRequestKey() {
        return requestKey;
    }

    public void setRequestKey(String requestKey) {
        this.requestKey = requestKey;
    }

    /**
     * The fields asked for, by name: each value is a JSON Schema property (a primitive
     * {@code type}, optionally a {@code description}; a string field may also declare an
     * {@code enum} of strings or a {@code format} among email, uri, date, date-time). Every
     * field is required.
     */
    public Map<String, Object> getFields() {
        return fields;
    }

    public void setFields(Map<String, Object> fields) {
        this.fields = fields != null ? new LinkedHashMap<>(fields) : null;
    }

    /** {@link #FORM} or {@link #URL}; {@code null} when not declared, which means form. */
    public String getMode() {
        return mode;
    }

    public void setMode(String mode) {
        this.mode = mode;
    }

    /** Whether the step sends the caller to a page ({@link #URL} mode). */
    @JsonIgnore
    public boolean isUrlMode() {
        return URL.equals(mode);
    }

    /**
     * URL mode: the page the caller opens, a Mustache template rendered like the message, which
     * may also read {@code {{elicitation.id}}}.
     */
    public String getUrl() {
        return url;
    }

    public void setUrl(String url) {
        this.url = url;
    }

    /**
     * Reads the {@code url} of a loaded capability, refusing at load a template whose scheme or
     * host holds a value, which {@code Elicitation.url} would otherwise refuse on every call.
     */
    @JsonSetter("url")
    void readUrl(String url) {
        requireLiteralOrigin(url);
        this.url = url;
    }

    /**
     * Refuses a URL template whose scheme or authority (host and port) holds a {@code {{value}}}:
     * the text before the first value must hold {@code ://} and, after it, the {@code /},
     * {@code ?} or {@code #} that ends the authority.
     *
     * @throws IllegalArgumentException when a value is read in the scheme or the authority
     */
    public static void requireLiteralOrigin(String template) {
        int value = template == null ? -1 : template.indexOf("{{");
        if (value < 0) {
            return;
        }
        String literal = template.substring(0, value);
        int authority = literal.indexOf("://");
        if (authority >= 0) {
            for (int i = authority + 3; i < literal.length(); i++) {
                char c = literal.charAt(i);
                if (c == '/' || c == '?' || c == '#') {
                    return;
                }
            }
        }
        throw new IllegalArgumentException("The url of an elicit step must write its scheme and "
                + "host in the template, not read them from a value: " + template);
    }

    /**
     * URL mode: the call that decides on each retry whether the out-of-band step is done. Its
     * {@code with} may read {@code {{elicitation.id}}}, and should carry the caller's subject
     * ({@code {{auth.claims.sub}}}) so the upstream returns nothing when another user completed
     * the interaction under that id: anyone who has the URL can complete it.
     */
    public OperationStepCallSpec getCheck() {
        return check;
    }

    public void setCheck(OperationStepCallSpec check) {
        this.check = check;
    }

    /**
     * URL mode: the values the step outputs, by name, each a JSON Schema property, read from the
     * top level of the check's output. The step is done once every one of them has a value.
     */
    public Map<String, Object> getOutputParameters() {
        return outputParameters;
    }

    public void setOutputParameters(Map<String, Object> outputParameters) {
        this.outputParameters = outputParameters != null
                ? new LinkedHashMap<>(outputParameters) : null;
    }

    /**
     * The shape a mode requires, as the {@code ikanos-elicit-mode-shape} rule states it: {@code url}
     * mode requires {@code url}, {@code check} and {@code outputParameters} and takes no
     * {@code fields}; {@code form} mode (the default) requires {@code fields} and takes none of the
     * three.
     *
     * @return what is wrong, empty when the step has the shape its mode requires
     */
    static List<String> shapeErrors(boolean urlMode, boolean hasFields, boolean hasUrl,
            boolean hasCheck, boolean hasOutputParameters) {
        List<String> errors = new ArrayList<>();
        if (urlMode) {
            if (!hasUrl) {
                errors.add("mode url requires url");
            }
            if (!hasCheck) {
                errors.add("mode url requires check");
            }
            if (!hasOutputParameters) {
                errors.add("mode url requires outputParameters");
            }
            if (hasFields) {
                errors.add("mode url takes no fields");
            }
        } else {
            if (!hasFields) {
                errors.add("mode form requires fields");
            }
            if (hasUrl) {
                errors.add("mode form takes no url");
            }
            if (hasCheck) {
                errors.add("mode form takes no check");
            }
            if (hasOutputParameters) {
                errors.add("mode form takes no outputParameters");
            }
        }
        return errors;
    }

    /**
     * Finds the {@code elicit} steps of a capability document that a loaded capability would
     * refuse: a mode without the shape it requires, or a {@code url} that reads its scheme or
     * host from a value. Reported as validation errors by {@code ikanos validate}, where reading
     * the document into the spec would otherwise fail on the first of them.
     *
     * @param root the document
     * @return one message per problem, each naming the step's path
     */
    public static List<String> findErrors(JsonNode root) {
        List<String> errors = new ArrayList<>();
        collect(root, "$", errors);
        return errors;
    }

    private static void collect(JsonNode node, String path, List<String> errors) {
        if (node == null) {
            return;
        }
        if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) {
                collect(node.get(i), path + "[" + i + "]", errors);
            }
            return;
        }
        if (!node.isObject()) {
            return;
        }
        for (String key : node.propertyNames()) {
            JsonNode value = node.get(key);
            if ("steps".equals(key) && value != null && (value.isObject() || value.isArray())) {
                for (String locator : value.isObject() ? List.copyOf(value.propertyNames())
                        : java.util.stream.IntStream.range(0, value.size()).mapToObj(String::valueOf)
                                .toList()) {
                    JsonNode step = value.isObject() ? value.get(locator)
                            : value.get(Integer.parseInt(locator));
                    if (step != null && step.isObject() && "elicit".equals(
                            step.path("type").asString(null))) {
                        String where = path + ".steps" + (value.isObject() ? "." + locator
                                : "[" + locator + "]");
                        checkStep(step, where, errors);
                    }
                }
            }
            collect(value, path + "." + key, errors);
        }
    }

    private static void checkStep(JsonNode step, String where, List<String> errors) {
        boolean urlMode = URL.equals(step.path("mode").asString(null));
        // A key set to null reads as absent, as it does when the step is loaded.
        for (String error : shapeErrors(urlMode, present(step, "fields"), present(step, "url"),
                present(step, "check"), present(step, "outputParameters"))) {
            errors.add("Invalid elicit step at " + where + ": " + error);
        }
        if (step.path("url").isString()) {
            try {
                requireLiteralOrigin(step.path("url").asString());
            } catch (IllegalArgumentException e) {
                errors.add("Invalid elicit step at " + where + ": " + e.getMessage());
            }
        }
    }

    private static boolean present(JsonNode step, String key) {
        JsonNode value = step.get(key);
        return value != null && !value.isNull();
    }

    /** Refuses at load a step without the shape its mode requires. */
    static final class ShapeCheck
            extends StdConverter<OperationStepElicitSpec, OperationStepElicitSpec> {
        @Override
        public OperationStepElicitSpec convert(OperationStepElicitSpec step) {
            List<String> errors = shapeErrors(step.isUrlMode(), step.fields != null,
                    step.url != null, step.check != null, step.outputParameters != null);
            if (!errors.isEmpty()) {
                throw new IllegalArgumentException("The elicit step '" + step.getName() + "' is "
                        + "invalid: " + String.join(", ", errors));
            }
            return step;
        }
    }
}
