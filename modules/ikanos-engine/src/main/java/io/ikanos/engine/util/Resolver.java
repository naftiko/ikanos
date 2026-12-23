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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import org.restlet.Request;
import org.restlet.data.Form;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.NullNode;
import tools.jackson.databind.node.ObjectNode;
import com.samskivert.mustache.Mustache;
import com.samskivert.mustache.MustacheException;
import com.samskivert.mustache.Template;
import io.ikanos.engine.consumes.http.StandardRequestHeaders;
import io.ikanos.validation.Templates;
import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.OutputParameterSpec;
import io.ikanos.spec.util.IkanosMappers;

import io.ikanos.validation.CallerRoot;
import io.ikanos.validation.CallerClaimMissingException;
import io.ikanos.validation.CallerRootExposedException;
/**
 * Utility class for resolving Mustache-style template strings with provided parameters.
 */
public class Resolver extends Templates {

    private static final Logger logger = LoggerFactory.getLogger(Resolver.class);

    /** Shared, as in {@link Templates} (#919). */
    private static final ObjectMapper MAPPER = IkanosMappers.json();

    private Resolver() {
        // Utility class, no instantiation
    }

    /**
     * Resolve a single InputParameterSpec from a request, extracting the value based on the
     * parameter location (path, query, header, environment, or body).
     * 
     * @param spec The input parameter specification
     * @param request The HTTP request
     * @param root The parsed JSON root from the request body (may be null)
     * @param mapper The ObjectMapper for JSON conversion
     * @return The resolved parameter value, or null if not found or cannot be resolved
     */
    public static Object resolveInputParameterFromRequest(InputParameterSpec spec, Request request,
            JsonNode root, ObjectMapper mapper) {
        Object value = resolveUncheckedInputParameterFromRequest(spec, request, root, mapper);
        if (value instanceof String text && isReadAsText(spec)) {
            value = typedScalar(spec, text, mapper);
        }
        return requireDeclaredInputType(spec, value);
    }

    /**
     * Whether a caller value of this input is read from the request as text: a path, query or
     * header input without a static {@code value}. A body input keeps its JSON type.
     */
    private static boolean isReadAsText(InputParameterSpec spec) {
        if (spec == null || spec.getIn() == null || spec.getValue() != null) {
            return false;
        }
        String in = spec.getIn().toLowerCase();
        return "path".equals(in) || "query".equals(in) || "header".equals(in);
    }

    /**
     * Read a text value as the declared {@code integer}, {@code number} or {@code boolean} of its
     * input, as a JSON number or boolean is read from an MCP tool's arguments, so a flow receives
     * {@code 5} for {@code ?limit=5}, as it does over MCP, never {@code "5"}. Other types keep the
     * text. MCP resource URI template variables passed to a flow are read the same way.
     *
     * @param spec the declared input
     * @param text the text read from the request
     * @param mapper the mapper that reads the value, as it reads a JSON body
     * @return the typed value, or {@code text} for another type
     * @throws IllegalArgumentException when the text is not a value of the declared type, such as
     *         {@code abc} for an {@code integer}; the message names the parameter but not the
     *         value, which is caller data
     */
    public static Object typedScalar(InputParameterSpec spec, String text, ObjectMapper mapper) {
        String type = spec.getType() == null ? "" : spec.getType().toLowerCase();
        if (!"integer".equals(type) && !"number".equals(type) && !"boolean".equals(type)) {
            return text;
        }
        JsonNode node = null;
        // JSON's grammar for numbers and booleans, without the whitespace JSON would allow
        if (!text.isEmpty() && text.equals(text.strip())) {
            try {
                node = mapper.readerFor(JsonNode.class)
                        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(text);
            } catch (JacksonException e) {
                node = null;
            }
        }
        boolean matches = node != null && switch (type) {
            case "boolean" -> node.isBoolean();
            case "integer" -> node.isNumber() && isIntegral(node);
            // A number too large for a double (1e400) is read as an infinity, not a JSON number
            default -> node.isNumber() && Double.isFinite(node.doubleValue());
        };
        if (!matches) {
            throw new IllegalArgumentException("Input parameter '" + spec.getName()
                    + "' must be " + ("integer".equals(type) ? "an integer"
                            : "number".equals(type) ? "a number" : "true or false"));
        }
        return mapper.convertValue(node, Object.class);
    }

    /**
     * Check a caller value against the declared {@code type} of an exposed input parameter. A
     * structured JSON body sends a placeholder's value with its JSON type, so without this check
     * a caller could send an object, an array or a boolean where the capability declares a string
     * (GHSA-6359-rp48-m9j6).
     *
     * <ul>
     * <li>A string is accepted for every type, and a string stays a JSON string. A path, query
     * or header value of a declared {@code integer}, {@code number} or {@code boolean} is read as
     * one before this check ({@link #typedScalar}); other path, query and header values are
     * strings.</li>
     * <li>{@code string}: a number or boolean is written as text; an object or array is
     * rejected.</li>
     * <li>{@code number}: a number is accepted; {@code integer}: a number without a fractional
     * part. {@code boolean}, {@code object}, {@code array}: a value of that type.</li>
     * <li>A null value, and a parameter with no declared or an unknown type, are left
     * unchanged.</li>
     * </ul>
     *
     * @param spec the declared parameter, may be null
     * @param value the caller value, may be null
     * @return the value to use: unchanged, or written as text for a declared {@code string}
     * @throws IllegalArgumentException when the value does not match the declared type; the
     *         message names the parameter but not the value, which is caller data
     */
    public static Object requireDeclaredInputType(InputParameterSpec spec, Object value) {
        if (spec == null || spec.getType() == null || value == null) {
            return value;
        }
        String kind = jsonKindOf(value);
        if ("string".equals(kind) || kind == null) {
            return value;
        }
        String type = spec.getType().toLowerCase();
        boolean matches = switch (type) {
            case "string" -> "number".equals(kind) || "boolean".equals(kind);
            case "number" -> "number".equals(kind);
            case "integer" -> "number".equals(kind) && isIntegral(value);
            case "boolean", "object", "array" -> type.equals(kind);
            default -> true;
        };
        if (!matches) {
            throw new IllegalArgumentException("Input parameter '" + spec.getName()
                    + "' does not match its declared type '" + spec.getType() + "'");
        }
        if ("string".equals(type)) {
            return value instanceof JsonNode node ? node.asString() : String.valueOf(value);
        }
        return value;
    }

    /**
     * @return the JSON type of a caller value ({@code string}, {@code number}, {@code boolean},
     *         {@code object} or {@code array}), or {@code null} when it has none
     */
    private static String jsonKindOf(Object value) {
        if (value instanceof JsonNode node) {
            if (node.isString()) {
                return "string";
            } else if (node.isNumber()) {
                return "number";
            } else if (node.isBoolean()) {
                return "boolean";
            } else if (node.isObject()) {
                return "object";
            } else if (node.isArray()) {
                return "array";
            }
            return null;
        }
        if (value instanceof CharSequence || value instanceof Character) {
            return "string";
        } else if (value instanceof Number) {
            return "number";
        } else if (value instanceof Boolean) {
            return "boolean";
        } else if (value instanceof Map<?, ?>) {
            return "object";
        } else if (value instanceof java.util.Collection<?> || value instanceof Object[]) {
            return "array";
        }
        return null;
    }

    private static boolean isIntegral(Object value) {
        Number number = value instanceof JsonNode node ? node.numberValue() : (Number) value;
        try {
            return new BigDecimal(number.toString()).stripTrailingZeros().scale() <= 0;
        } catch (NumberFormatException e) {
            // NaN or an infinity
            return false;
        }
    }

    private static Object resolveUncheckedInputParameterFromRequest(InputParameterSpec spec,
            Request request, JsonNode root, ObjectMapper mapper) {
        if (spec == null || spec.getName() == null) {
            return null;
        }

        // value provides a static override when not a JSONPath expression
        if (spec.getValue() != null && !spec.getValue().trim().startsWith("$")) {
            return spec.getValue();
        }

        String in = spec.getIn() == null ? "body" : spec.getIn();
        String name = spec.getName();

        if ("query".equalsIgnoreCase(in) && spec.isJsonInQuery()
                && request.getResourceRef() != null) {
            // Outside the catch-all below: a value that is not of the declared JSON type is the
            // caller's error, not an absent value
            return queryValue(spec, request.getResourceRef().getQueryAsForm(), mapper);
        }

        try {
            switch (in.toLowerCase()) {
                case "path": {
                    Object attr = request.getAttributes().get(name);
                    return attr == null ? null : attr;
                }

                case "query": {
                    if (request.getResourceRef() != null
                            && request.getResourceRef().getQueryAsForm() != null) {
                        return queryValue(spec, request.getResourceRef().getQueryAsForm(),
                                mapper);
                    }
                    return null;
                }

                case "header": {
                    String hv = request.getHeaders().getFirstValue(name, true);
                    return hv;
                }

                case "environment": {
                    String ev = System.getenv(name);
                    return ev;
                }

                case "body":
                default: {
                    if (root == null) {
                        return null;
                    }

                    // Prefer `value` for JSONPath extraction while keeping `template` backward
                    // compatible for existing specs.
                    String tmpl = spec.getValue() != null ? spec.getValue() : spec.getTemplate();

                    if (tmpl != null && tmpl.trim().startsWith("$")) {
                        JsonNode extracted = Converter.jsonPathExtract(root, tmpl.trim());

                        if (extracted == null || extracted.isNull()) {
                            return null;
                        }

                        if (extracted.isString()) {
                            return extracted.asString();
                        } else {
                            return mapper.convertValue(extracted, Object.class);
                        }
                    }

                    // When a field name is given with no explicit path, extract that field
                    // from the body by name so that named body parameters bind to individual
                    // request fields (e.g. name: shipImo → $.shipImo).
                    if (name != null && root.has(name)) {
                        JsonNode field = root.get(name);
                        if (field.isString()) {
                            return field.asString();
                        } else if (!field.isNull()) {
                            return mapper.convertValue(field, Object.class);
                        }
                        return null;
                    }

                    // Otherwise return the raw body node, when it can be the declared type: a
                    // missing string parameter is absent, not the whole body.
                    if (spec.getType() == null
                            || spec.getType().equalsIgnoreCase(jsonKindOf(root))) {
                        return root;
                    }
                    return null;
                }
            }
        } catch (RuntimeException e) {
            logger.debug("Input parameter resolution failed, returning null", e);
            return null;
        }
    }

    /**
     * Read a query input as its declared type, the way the OpenAPI export describes it
     * (#1078): an object, or an array of objects, is one JSON value
     * ({@link InputParameterSpec#isJsonInQuery}); another array takes every value of a repeated
     * parameter ({@code ?ids=A&ids=B}, OpenAPI's default form style); any other type takes the
     * first value.
     *
     * @return the value, or {@code null} when the parameter is absent
     * @throws IllegalArgumentException when a JSON input is not JSON, or is JSON of another type
     *         (a quoted string for an object, for example); the message names the parameter but
     *         not the value, which is caller data
     */
    static Object queryValue(InputParameterSpec spec, Form query, ObjectMapper mapper) {
        String name = spec.getName();
        if (spec.isJsonInQuery()) {
            String text = query.getFirstValue(name);
            if (text == null) {
                return null;
            }
            boolean object = "object".equalsIgnoreCase(spec.getType());
            JsonNode node;
            try {
                // One JSON document: trailing JSON or text fails, as for a consumed JSON body
                node = mapper.readerFor(JsonNode.class)
                        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(text);
            } catch (JacksonException e) {
                node = null;
            }
            if (node == null || (object ? !node.isObject() : !isArrayOfObjects(node))) {
                throw new IllegalArgumentException("Input parameter '" + name + "' must be "
                        + (object ? "a JSON object" : "a JSON array of objects"));
            }
            return mapper.convertValue(node, Object.class);
        }
        if ("array".equalsIgnoreCase(spec.getType())) {
            String[] values = query.getValuesArray(name);
            if (values.length == 0) {
                return null;
            }
            // A valueless occurrence (?ids=A&ids) is an empty value, as in an HTML form
            List<String> list = new ArrayList<>(values.length);
            for (String value : values) {
                list.add(value != null ? value : "");
            }
            return list;
        }
        return query.getFirstValue(name);
    }

    private static boolean isArrayOfObjects(JsonNode node) {
        if (!node.isArray()) {
            return false;
        }
        for (JsonNode element : node) {
            if (!element.isObject()) {
                return false;
            }
        }
        return true;
    }


    /**
     * Write the operator's {@code in: environment} parameters into {@code parameters}, before any
     * URI, body or authentication template is rendered (GHSA-23xc-9c84-r6qv). A parameter without
     * {@code value} or {@code template} takes the environment variable of its name; when the
     * variable is unset, a caller value with the same name is removed, so that no template uses it
     * instead.
     *
     * <p>Nothing is caught here: a map that cannot be updated fails the call rather than leave a
     * caller value in place.</p>
     */
    public static void applyEnvironmentParameters(List<InputParameterSpec> specs,
            Map<String, Object> parameters) {
        if (specs == null || parameters == null) {
            return;
        }
        for (InputParameterSpec spec : specs) {
            if (!"environment".equalsIgnoreCase(spec.getIn()) || spec.getValue() != null
                    || spec.getTemplate() != null) {
                continue;
            }
            String value = System.getenv(spec.getName());
            if (value != null) {
                parameters.put(spec.getName(), value);
            } else {
                parameters.remove(spec.getName());
            }
        }
    }

    /**
     * Apply a list of input parameter specs to a client request (headers and query params).
     * 
     * Resolution priority for parameter values:
     * 1. 'value' field - resolved with Mustache template syntax ({{paramName}}) for dynamic resolution
     * 2. 'template' field - resolved with Mustache syntax
     * 3. Environment variables - for 'environment' location, never the parameters map
     * 4. Parameters map - direct lookup by parameter name
     */
    public static void resolveInputParametersToRequest(Request clientRequest,
            List<InputParameterSpec> specs, Map<String, Object> parameters) {
        resolveInputParametersToRequest(clientRequest, specs, parameters, Set.of());
    }

    /**
     * Same, but the parameters in {@code notSent} are only resolved: their value is added to
     * {@code parameters}, for the templates that use it, and they are not sent (#909). Such a
     * value never overwrites one the caller supplied, so that the narrower parameter that
     * replaces it still sends the caller's value.
     */
    public static void resolveInputParametersToRequest(Request clientRequest,
            List<InputParameterSpec> specs, Map<String, Object> parameters,
            Set<InputParameterSpec> notSent) {

        if (specs == null || specs.isEmpty() || clientRequest == null) {
            return;
        }
        applyInputParametersToRequest(clientRequest,
                resolveInputParameterValues(clientRequest, specs, parameters, notSent, null));
    }

    /** One input parameter to send, with its value resolved once. */
    public record ResolvedInputParameter(InputParameterSpec spec, Object value) {
    }

    /**
     * Resolves the input parameters in order, without sending any: each value is written into
     * {@code parameters}, so a later template, the URI and the body see it (#978). The parameters
     * in {@code notSent} are resolved the same way, but their value never overwrites one the
     * caller supplied (#909). Each template is resolved exactly once, so the URI and the request
     * that {@link #applyInputParametersToRequest} completes see the same value.
     *
     * <p>It also collects into {@code pathValues} the value of each {@code in: path} parameter
     * that has a {@code value} or {@code template}, for the URI (#978). A query or header
     * parameter of the same name then never changes the path. A path parameter that replaces the
     * caller's value must resolve: when its template uses a variable that is absent or resolves to
     * nothing, nested references such as {@code pet-{{selected.id}}} included, or it cannot be
     * rendered, the call fails rather than fall back to the caller's value or send a partial one.
     * A replaced (broader) one is only a default and is left out instead.</p>
     *
     * <p>A templated precondition header ({@code If-Match}, {@code If-None-Match},
     * {@code If-Unmodified-Since}, {@code If-Range}) of a request whose method is not safe must
     * resolve too: omitting it would make the write unconditional, so the call fails (#1001). A
     * template that cannot be rendered counts as unresolved. The call fails only once every input
     * is resolved, and only when no input with the same wire name, earlier or later, sets it. On a
     * safe request, such a precondition is left out rather than sent with an empty value.</p>
     *
     * @param clientRequest the request the values are for, whose method tells whether a
     *        precondition guards a write; {@code null} when there is none
     * @param pathValues receives the path values, or {@code null} when no URI is rendered
     * @return the parameters to send, with their values, in declaration order
     * @throws IllegalArgumentException when an effective path value cannot be resolved
     * @throws StandardRequestHeaders.InvalidPreconditionException when a precondition of a
     *         request that is not safe has no value
     */
    public static List<ResolvedInputParameter> resolveInputParameterValues(Request clientRequest,
            List<InputParameterSpec> specs, Map<String, Object> parameters,
            Set<InputParameterSpec> notSent, Map<String, Object> pathValues) {
        List<ResolvedInputParameter> resolved = new java.util.ArrayList<>();
        if (specs == null || specs.isEmpty()) {
            return resolved;
        }
        applyEnvironmentParameters(specs, parameters);
        Set<String> supplied = parameters == null ? Set.of()
                : new HashSet<>(parameters.keySet());
        // A precondition with no value is only refused once every input is resolved: a later
        // input with the same wire name can still set it (#1001)
        Set<String> refusedPreconditions = new java.util.LinkedHashSet<>();
        boolean ifRangeRefused = false;

        for (InputParameterSpec spec : specs) {
            // Before the try below, which skips a parameter it cannot resolve: a caller value
            // that is missing fails the call instead (#998), with or without other parameters.
            requireCallerValues(spec.getValue() != null ? spec.getValue() : spec.getTemplate(),
                    parameters);
            String pathTemplate = "path".equalsIgnoreCase(spec.getIn())
                    ? (spec.getValue() != null ? spec.getValue() : spec.getTemplate()) : null;
            boolean pathOverride = pathValues != null && pathTemplate != null
                    && !notSent.contains(spec);
            if (pathOverride) {
                List<String> missing = unresolvedVariables(pathTemplate, parameters);
                if (!missing.isEmpty()) {
                    throw new IllegalArgumentException("Unresolved template parameters in path"
                            + " parameter '" + spec.getName() + "': " + missing);
                }
            }
            String template = spec.getValue() != null ? spec.getValue() : spec.getTemplate();
            String wireName = spec.getWireName() != null && !spec.getWireName().isBlank()
                    ? spec.getWireName() : spec.getName();
            // A precondition of an unsafe request that has no value is refused, like one that
            // cannot be parsed: omitting it would make the write unconditional (#1001). Not when
            // the input says required: false, nor when the request already carries that
            // precondition, such as the caller's own trusted header in forward mode
            boolean precondition = clientRequest != null && !notSent.contains(spec)
                    && "header".equalsIgnoreCase(spec.getIn())
                    && StandardRequestHeaders.isConditional(wireName);
            boolean conditionalWrite = precondition
                    && clientRequest.getMethod() != null
                    && !clientRequest.getMethod().isSafe();
            // Whatever the method: an If-Range the request carries keeps its Range. An earlier
            // input with the same wire name counts too: it is only sent once all are resolved
            boolean carried = precondition
                    && (StandardRequestHeaders.carriesPrecondition(clientRequest, wireName)
                            || resolvesHeader(resolved, wireName));
            // A consumed input is required unless it says required: false; only MCP tool
            // inputs default to optional (#977)
            boolean guardsWrite = conditionalWrite && spec.isRequiredOrDefault(true) && !carried;
            // Only a precondition is checked: rendering the template again costs a pass
            boolean unresolved = template != null && precondition
                    && (!missingVariables(template, parameters).isEmpty()
                            || rendersEmptyVariable(template, parameters));
            if (guardsWrite && unresolved) {
                refusedPreconditions.add(wireName);
                continue;
            }
            if (unresolved && carried) {
                // The precondition already on the request is kept as is
                continue;
            }
            if (unresolved && "If-Range".equalsIgnoreCase(wireName)) {
                // Left out, the If-Range would let a Range return part of a changed
                // representation: the request asks for the whole one instead (#1001)
                ifRangeRefused = true;
                continue;
            }
            if (unresolved) {
                // A safe request, or required: false: left out. Rendered, it could send an empty
                // entity tag such as "" that the upstream would answer with 412
                continue;
            }
            Object val;
            try {
                val = resolveInputParameterValue(spec, parameters);
            } catch (CallerRootExposedException e) {
                // The caller root whole fails the call rather than leaving the parameter out
                // (#998)
                throw e;
            } catch (RuntimeException e) {
                if (pathOverride) {
                    // Never fall back to the caller's value. The message quotes no value: a
                    // rendering error could.
                    throw new IllegalArgumentException("Unresolved template parameters in path"
                            + " parameter '" + spec.getName() + "': rendering failed", e);
                }
                logger.debug("Skipping parameter '{}' due to resolution error", spec.getName(), e);
                // A precondition that cannot be rendered has no value, as one whose variable is
                // missing: skipping it must not make a write unconditional (#1001)
                if (guardsWrite) {
                    refusedPreconditions.add(wireName);
                } else if (precondition && !carried && "If-Range".equalsIgnoreCase(wireName)) {
                    ifRangeRefused = true;
                }
                continue;
            }
            if (carried && (val == null || val.toString().isBlank())) {
                // The precondition already on the request is kept as is
                continue;
            }
            // A required precondition the caller left out (or sent empty) of a request that is
            // not safe: sending the write without it would make it unconditional (#1001)
            if (conditionalWrite && (val == null || val.toString().isBlank())) {
                if (guardsWrite) {
                    refusedPreconditions.add(wireName);
                } else if (val != null && "If-Range".equalsIgnoreCase(wireName)) {
                    // required: false and sent blank: left out, but its Range must not go
                    // alone, as for a blank If-Range of a safe request (#1001)
                    ifRangeRefused = true;
                }
                continue;
            }
            if (val == null) {
                if (pathOverride) {
                    // Defensive: unresolvedVariables already rejects a whole-value reference
                    // that resolves to nothing
                    String variable = wholeValueVariable(pathTemplate);
                    throw new IllegalArgumentException("Unresolved template parameters in path"
                            + " parameter '" + spec.getName() + "': ["
                            + (variable != null ? variable : pathTemplate) + "]");
                }
                continue;
            }
            try {
                if (notSent.contains(spec)) {
                    if (parameters != null && !supplied.contains(spec.getName())) {
                        parameters.put(spec.getName(), val);
                        if (pathValues != null && pathTemplate != null) {
                            pathValues.put(spec.getName(), val);
                        }
                    }
                    continue;
                }
                if (parameters != null) {
                    parameters.put(spec.getName(), val);
                }
                if (pathValues != null && pathTemplate != null) {
                    pathValues.put(spec.getName(), val);
                }
                resolved.add(new ResolvedInputParameter(spec, val));
            } catch (RuntimeException e) {
                if (pathOverride) {
                    // An override that cannot be recorded (an immutable call parameter map) would
                    // leave the caller's value in the path: fail rather than call another resource
                    throw new IllegalArgumentException("Cannot apply path parameter '"
                            + spec.getName() + "'", e);
                }
                logger.debug("Skipping parameter '{}' due to resolution error", spec.getName(), e);
            }
        }
        for (String wireName : refusedPreconditions) {
            if (!resolvesHeader(resolved, wireName)) {
                throw unresolvedPrecondition(wireName);
            }
        }
        if (ifRangeRefused && !resolvesHeader(resolved, "If-Range")) {
            StandardRequestHeaders.refuseIfRange(clientRequest);
        }
        return resolved;
    }

    /**
     * The value of one input parameter: its rendered {@code value} or {@code template}, the
     * operator's environment value, or the call parameter of the same name.
     *
     * @return the value, or {@code null} when the parameter is left out
     * @throws RuntimeException when the template cannot be rendered
     */
    static Object resolveInputParameterValue(InputParameterSpec spec,
            Map<String, Object> parameters) {
        String in = spec.getIn() == null ? "body" : spec.getIn();
        String template = spec.getValue() != null ? spec.getValue() : spec.getTemplate();

        if (template != null) {
            // The caller root alone is no input (#998)
            if (hasNoInputs(parameters) && !missingVariables(template, parameters).isEmpty()) {
                // Nothing can be substituted: omit the parameter, so an optional one is not sent
                // with its raw template text. The check is on the template, not on the rendered
                // value, so a caller value that itself contains "{{" is still sent (#858).
                return null;
            }
            // A whole-value placeholder keeps the parameter's type (#880)
            return Resolver.resolveValue(template, parameters);
        }
        if ("environment".equalsIgnoreCase(in)) {
            // The operator's value, never a call parameter (GHSA-23xc-9c84-r6qv)
            return System.getenv(spec.getName());
        }
        if (parameters != null && parameters.containsKey(spec.getName())) {
            Object value = parameters.get(spec.getName());
            // The caller root is no call parameter: taken by name, it would send every claim of
            // the token upstream (#998)
            return value instanceof CallerRoot ? null : value;
        }
        return null;
    }

    /**
     * Sends the resolved header and query parameters on {@code clientRequest}: a header under its
     * wire name, a query parameter appended to the request URI. Call it once the URI is set. Other
     * locations are not sent from here.
     */
    public static void applyInputParametersToRequest(Request clientRequest,
            List<ResolvedInputParameter> resolved) {
        for (ResolvedInputParameter parameter : resolved) {
            InputParameterSpec spec = parameter.spec();
            Object val = parameter.value();
            try {
                String in = spec.getIn() == null ? "body" : spec.getIn();
                String wireName = spec.getWireName() != null && !spec.getWireName().isBlank()
                        ? spec.getWireName() : spec.getName();
                if ("header".equalsIgnoreCase(in)) {
                    // A list is comma-separated, the OpenAPI "simple" style for headers
                    List<String> elements = listElements(val);
                    // A standard header (Accept, …) through its Restlet property (#1001). A
                    // value that cannot be parsed is not sent, except a precondition of an
                    // unsafe request, which fails the call as bad input. Either way, a copy with
                    // other letter case (a forwarded trusted header) is replaced rather than sent
                    // alongside (#998)
                    if (!StandardRequestHeaders.setOrDrop(clientRequest, wireName,
                            elements != null ? String.join(",", elements) : wireText(val))) {
                        logger.debug("Header parameter '{}' was not sent: its value cannot be "
                                + "parsed", spec.getName());
                    }
                } else if ("query".equalsIgnoreCase(in)) {
                    String ref = clientRequest.getResourceRef().toString();
                    for (String value : queryValues(spec, val)) {
                        ref = appendQueryParameter(ref, wireName, value);
                    }
                    clientRequest.setResourceRef(ref);
                }
            } catch (CallerClaimMissingException | CallerRootExposedException
                    | StandardRequestHeaders.InvalidPreconditionException e) {
                // A missing caller value, or the caller root whole, fails the call (#998),
                // rather than leaving the parameter out; sending the write without its
                // precondition would make it unconditional (#1001)
                throw e;
            } catch (RuntimeException e) {
                logger.debug("Skipping parameter '{}' due to resolution error", spec.getName(), e);
            }
        }
    }

    /**
     * @return {@code true} when an input already in {@code resolved} sends the header
     *         {@code wireName} with a non-blank value
     */
    private static boolean resolvesHeader(List<ResolvedInputParameter> resolved,
            String wireName) {
        for (ResolvedInputParameter parameter : resolved) {
            InputParameterSpec spec = parameter.spec();
            String name = spec.getWireName() != null && !spec.getWireName().isBlank()
                    ? spec.getWireName() : spec.getName();
            if ("header".equalsIgnoreCase(spec.getIn()) && wireName.equalsIgnoreCase(name)
                    && parameter.value() != null && !parameter.value().toString().isBlank()) {
                return true;
            }
        }
        return false;
    }

    private static StandardRequestHeaders.InvalidPreconditionException unresolvedPrecondition(
            String header) {
        // Names the header, never a value
        return new StandardRequestHeaders.InvalidPreconditionException(
                "No value for the " + header + " header of a request that is not safe");
    }

    /**
     * Appends one query parameter to a URL, with its name and value percent-encoded as RFC 3986
     * does ({@link #encodeQueryComponent}), after {@code ?} or {@code &} as the URL needs. Every
     * consumed query parameter goes through here, an API key placed in the query included (#841),
     * so a value with {@code +}, {@code &}, {@code =} or {@code #} reaches the API unchanged.
     *
     * @param ref the URL, which may already have a query
     * @param name the parameter name, not encoded
     * @param value the parameter value, not encoded
     * @return the URL with the parameter appended
     */
    public static String appendQueryParameter(String ref, String name, String value) {
        return ref + (ref.contains("?") ? '&' : '?')
                + encodeQueryComponent(name) + '=' + encodeQueryComponent(value);
    }

    /**
     * Percent-encodes a query parameter name or value as RFC 3986 does: a space is sent as
     * {@code %20}, never {@code +}, and a literal {@code +} as {@code %2B}. A {@code +} for a space
     * is a form-encoding convention that servers read differently: an AWS SigV4 signer reads it as
     * a literal plus sign while MinIO and S3 read it as a space, so the signature would not match
     * (#954).
     */
    static String encodeQueryComponent(String value) {
        return java.net.URLEncoder.encode(value, java.nio.charset.StandardCharsets.UTF_8)
                .replace("+", "%20");
    }

    /**
     * The values of one query parameter, serialized as in OpenAPI (#851). A scalar gives one
     * value. A list, array or JSON array is serialized by {@code style}: {@code form} with
     * {@code explode} (the default) gives one value per element, so the parameter is repeated;
     * {@code form} without {@code explode} joins the elements with commas; {@code spaceDelimited}
     * and {@code pipeDelimited} join them with a space or {@code |}. An empty list gives no value,
     * so the parameter is left out.
     */
    static List<String> queryValues(InputParameterSpec spec, Object value) {
        List<String> elements = listElements(value);
        if (elements == null) {
            return List.of(wireText(value));
        }
        if (elements.isEmpty()) {
            return List.of();
        }
        String style = spec.getStyle() == null ? "form" : spec.getStyle();
        switch (style) {
            case "spaceDelimited":
                return List.of(String.join(" ", elements));
            case "pipeDelimited":
                return List.of(String.join("|", elements));
            default:
                return Boolean.FALSE.equals(spec.getExplode())
                        ? List.of(String.join(",", elements))
                        : elements;
        }
    }

    /** The elements of a list-like value as text, or {@code null} for a scalar. */
    private static List<String> listElements(Object value) {
        Iterable<?> items;
        if (value instanceof java.util.Collection<?> collection) {
            items = collection;
        } else if (value instanceof Object[] array) {
            items = java.util.Arrays.asList(array);
        } else if (value instanceof ArrayNode array) {
            items = array;
        } else {
            return null;
        }
        List<String> elements = new java.util.ArrayList<>();
        for (Object item : items) {
            if (item != null) {
                elements.add(wireText(item));
            }
        }
        return elements;
    }

    /**
     * Build a mapped JSON node from the output parameter specification and the client response
     * root.
     */
    public static JsonNode resolveOutputMappings(OutputParameterSpec spec, JsonNode clientRoot,
            ObjectMapper mapper) {
        return resolveOutputMappings(spec, clientRoot, mapper, null);
    }

    /**
     * Build a mapped JSON node from the output parameter specification and the client response
     * root, optionally resolving Mustache templates in {@code value} fields.
     *
     * <p>Extracted values are passed through with their upstream JSON type. Use
     * {@link #resolveExposedOutputMappings} for an exposed output contract, where values must be
     * coerced to their declared type.</p>
     *
     * @param parameters input parameters for Mustache resolution (may be null)
     */
    public static JsonNode resolveOutputMappings(OutputParameterSpec spec, JsonNode clientRoot,
            ObjectMapper mapper, Map<String, Object> parameters) {
        return resolveOutputMappings(spec, clientRoot, mapper, parameters, false,
                MappedOutputSize.budget("The mapped output", clientRoot));
    }

    /**
     * Build a mapped JSON node as {@link #resolveOutputMappings(OutputParameterSpec, JsonNode,
     * ObjectMapper)} does, charging every placed value to {@code budget}, so one result built
     * from several specifications (a consumed output projection) is bounded as a whole.
     *
     * @throws MappedOutputSize.TooLargeException once the result passes the budget
     */
    public static JsonNode resolveChargedOutputMappings(OutputParameterSpec spec,
            JsonNode clientRoot, ObjectMapper mapper, MappedOutputSize.Budget budget) {
        return resolveOutputMappings(spec, clientRoot, mapper, null, false, budget);
    }

    /**
     * Build a mapped JSON node for an <em>exposed</em> output contract (MCP tool result, REST
     * response, aggregate flow output): same shaping as {@link #resolveOutputMappings}, but every
     * extracted value is coerced to its declared type with {@link #coerceToDeclaredType}, so the
     * result conforms to the types the contract advertises.
     *
     * <p>Every placed value is charged to a {@link MappedOutputSize.Budget} as it is resolved:
     * properties that each map a large value fail the call once the result passes the bound,
     * before the next value is extracted.</p>
     *
     * @throws MappedOutputSize.TooLargeException once the result passes the bound
     */
    public static JsonNode resolveExposedOutputMappings(OutputParameterSpec spec,
            JsonNode clientRoot, ObjectMapper mapper) {
        return resolveOutputMappings(spec, clientRoot, mapper, null, true,
                MappedOutputSize.budget("The mapped output", clientRoot));
    }

    /**
     * Same as {@link #resolveExposedOutputMappings(OutputParameterSpec, JsonNode, ObjectMapper)},
     * with the caller's inputs, which the {@code {{name}}} placeholders of a mapping's filters
     * read (#1104).
     *
     * @param parameters the caller's inputs (may be {@code null})
     * @throws OutputSelectionException when a {@code select: single} mapping matches no element,
     *         or several
     */
    public static JsonNode resolveExposedOutputMappings(OutputParameterSpec spec,
            JsonNode clientRoot, ObjectMapper mapper, Map<String, Object> parameters) {
        return resolveOutputMappings(spec, clientRoot, mapper, parameters, true);
    }

    static JsonNode resolveOutputMappings(OutputParameterSpec spec, JsonNode clientRoot,
            ObjectMapper mapper, Map<String, Object> parameters, boolean coerce) {
        return resolveOutputMappings(spec, clientRoot, mapper, parameters, coerce,
                MappedOutputSize.budget("The mapped output", clientRoot));
    }

    /**
     * Build a mapped JSON node, charging each value to {@code budget} as it is placed: an
     * extracted value is a copy of what it selects (or the node itself for {@code $}), so it is
     * charged before the next one is extracted.
     */
    static JsonNode resolveOutputMappings(OutputParameterSpec spec, JsonNode clientRoot,
            ObjectMapper mapper, Map<String, Object> parameters, boolean coerce,
            MappedOutputSize.Budget budget) {
        if (spec == null) {
            return NullNode.instance;
        }

        String type = spec.getType();

        // value takes precedence — used for static/mock values, typed (#1541)
        if (spec.getValueNode() != null) {
            JsonNode answer = staticValue(spec, mapper, parameters);
            budget.charge(answer);
            return answer;
        }

        if ("array".equalsIgnoreCase(type)) {
            JsonNode arrayRoot = OutputSelection.extract(spec, clientRoot, parameters);

            if (arrayRoot == null || !arrayRoot.isArray()) {
                return NullNode.instance;
            }

            ArrayNode outArray = mapper.createArrayNode();
            OutputParameterSpec items = spec.getItems();

            for (JsonNode element : arrayRoot) {
                if (items != null) {
                    // If item is an object with properties, build object
                    if ("object".equalsIgnoreCase(items.getType()) && items.getProperties() != null
                            && !items.getProperties().isEmpty()) {
                        ObjectNode outObj = mapper.createObjectNode();

                        for (OutputParameterSpec prop : items.getProperties()) {
                            String propName = prop.getName();
                            budget.charge(keySize(propName));
                            JsonNode val = resolveNestedProperty(prop, element, mapper, parameters,
                                    coerce, budget);

                            if (val == null || val instanceof NullNode) {
                                outObj.putNull(propName);
                            } else {
                                outObj.set(propName, val);
                            }
                        }

                        outArray.add(outObj);
                    } else {
                        // primitive or item-level mapping
                        if (items.getMapping() != null) {
                            JsonNode val = OutputSelection.extract(items, element, parameters);
                            val = Converter.applyMaxLengthIfNeeded(items, val);
                            if (coerce) {
                                val = coerceToDeclaredType(items, val, mapper);
                            }
                            outArray.add(charged(budget,
                                    val == null ? NullNode.instance : val));
                        } else {
                            outArray.add(charged(budget,
                                    coerce ? coerceToDeclaredType(items, element, mapper)
                                            : element));
                        }
                    }
                } else {
                    outArray.add(charged(budget, element));
                }
            }

            return outArray;
        } else if ("object".equalsIgnoreCase(type)) {
            // If this object represents a map of values, support spec.values
            if (spec.getValues() != null && spec.getMapping() != null) {
                JsonNode mapRoot = OutputSelection.extract(spec, clientRoot, parameters);

                if (mapRoot == null || !mapRoot.isObject()) {
                    return NullNode.instance;
                }

                ObjectNode outObj = mapper.createObjectNode();
                OutputParameterSpec valuesSpec = spec.getValues();

                mapRoot.properties().forEach(entry -> {
                    JsonNode mappedVal = null;
                    if (valuesSpec.getMapping() != null) {
                        mappedVal = OutputSelection.extract(valuesSpec, entry.getValue(),
                                parameters);
                    } else {
                        mappedVal = entry.getValue();
                    }
                    mappedVal = Converter.applyMaxLengthIfNeeded(valuesSpec, mappedVal);
                    if (coerce) {
                        mappedVal = coerceToDeclaredType(valuesSpec, mappedVal, mapper);
                    }
                    budget.charge(keySize(entry.getKey()));
                    outObj.set(entry.getKey(), charged(budget,
                            mappedVal == null ? NullNode.instance : mappedVal));
                });

                return outObj;
            }

            // An object without properties returns what its mapping selects (#1104)
            if (spec.getProperties().isEmpty() && spec.getMapping() != null) {
                JsonNode v = OutputSelection.extract(spec, clientRoot, parameters);
                return charged(budget, coerce ? coerceToDeclaredType(spec, v, mapper)
                        : v == null ? NullNode.instance : v);
            }

            ObjectNode outObj = mapper.createObjectNode();
            for (OutputParameterSpec prop : spec.getProperties()) {
                String propName = prop.getName();
                budget.charge(keySize(propName));
                JsonNode val = resolveNestedProperty(prop, clientRoot, mapper, parameters, coerce,
                        budget);
                if (val == null || val instanceof NullNode) {
                    outObj.putNull(propName);
                } else {
                    outObj.set(propName, val);
                }
            }
            return outObj;
        } else {
            // primitive/value mapping
            JsonNode v = OutputSelection.extract(spec, clientRoot, parameters);
            v = Converter.applyMaxLengthIfNeeded(spec, v);
            if (coerce) {
                v = coerceToDeclaredType(spec, v, mapper);
            }
            return charged(budget, v == null ? NullNode.instance : v);
        }
    }

    /** Charges {@code placed} to {@code budget} and returns it. */
    private static JsonNode charged(MappedOutputSize.Budget budget, JsonNode placed) {
        budget.charge(placed);
        return placed;
    }

    /** The characters a member key adds to a serialized object: quotes, colon and comma. */
    private static long keySize(String key) {
        return (key == null ? 4 : key.length()) + 4L;
    }

    /**
     * Coerce an extracted value to the parameter's declared type, so an exposed output conforms to
     * the type it advertises. Values that cannot be represented in the declared type become
     * {@code null} (every advertised value type is nullable):
     *
     * <ul>
     *   <li>{@code string} — text is kept; numbers and booleans become their text; objects and
     *       arrays become their JSON text;</li>
     *   <li>{@code number} — numbers are kept; numeric text is parsed; anything else is
     *       {@code null};</li>
     *   <li>{@code boolean} — booleans are kept; the text {@code true}/{@code false} (any case) is
     *       parsed; anything else is {@code null};</li>
     *   <li>{@code object} / {@code array} — kept only when the value has that JSON type;</li>
     *   <li>missing or unknown declared type — the value is returned unchanged.</li>
     * </ul>
     *
     * @param spec   the declared parameter (may be {@code null})
     * @param node   the extracted value (may be {@code null})
     * @param mapper Jackson mapper used to serialize containers declared as {@code string}
     * @return the coerced value, {@link NullNode} when not representable, or {@code node} as-is
     *         when it is {@code null}/JSON null or no known type is declared
     */
    public static JsonNode coerceToDeclaredType(OutputParameterSpec spec, JsonNode node,
            ObjectMapper mapper) {
        if (node == null || node.isNull() || node.isMissingNode() || spec == null
                || spec.getType() == null) {
            return node == null || node.isMissingNode() ? NullNode.instance : node;
        }

        JsonNodeFactory factory = JsonNodeFactory.instance;
        switch (spec.getType().toLowerCase()) {
            case "string":
                if (node.isString()) {
                    return node;
                }
                if (node.isValueNode()) {
                    return factory.stringNode(node.asString());
                }
                try {
                    return factory.stringNode(mapper.writeValueAsString(node));
                } catch (JacksonException e) {
                    return NullNode.instance;
                }
            case "number":
                if (node.isNumber()) {
                    return node;
                }
                if (node.isString()) {
                    try {
                        // Validate as a decimal, then parse its canonical form as JSON so the
                        // coerced node has the same type (int, long, double...) as a number that
                        // arrived as a JSON number.
                        String canonical = new BigDecimal(node.asString().trim()).toString();
                        return mapper.readTree(canonical);
                    } catch (NumberFormatException | JacksonException e) {
                        return NullNode.instance;
                    }
                }
                return NullNode.instance;
            case "boolean":
                if (node.isBoolean()) {
                    return node;
                }
                if (node.isString()) {
                    String text = node.asString().trim();
                    if ("true".equalsIgnoreCase(text)) {
                        return factory.booleanNode(true);
                    }
                    if ("false".equalsIgnoreCase(text)) {
                        return factory.booleanNode(false);
                    }
                }
                return NullNode.instance;
            case "object":
                return node.isObject() ? node : NullNode.instance;
            case "array":
                return node.isArray() ? node : NullNode.instance;
            default:
                return node;
        }
    }

    /**
     * Shape the object assembled by orchestrated step {@code mappings} against the declared
     * (orchestrated) {@code outputParameters}, so it conforms to the output contract they
     * advertise:
     *
     * <ul>
     *   <li>every declared parameter is present — {@code null} when its mapping did not
     *       resolve;</li>
     *   <li>a declared {@code object} with {@code properties} keeps every declared property
     *       (null-filled) and is {@code null} when the mapped value is not an object;</li>
     *   <li>a declared {@code array} with {@code items} has each element shaped by its
     *       {@code items} declaration and is {@code null} when the mapped value is not an
     *       array;</li>
     *   <li>leaf values are coerced with {@link #coerceToDeclaredType}.</li>
     * </ul>
     *
     * <p>Keys that are mapped but not declared are kept unchanged, so the shaping never removes
     * data a caller already receives.</p>
     *
     * @param outputParameters the declared orchestrated output parameters (may be {@code null})
     * @param assembled        the object assembled from step mappings
     * @param mapper           Jackson mapper
     * @return the shaped object, or {@code assembled} unchanged when nothing is declared
     */
    public static ObjectNode shapeStepOutput(List<OutputParameterSpec> outputParameters,
            ObjectNode assembled, ObjectMapper mapper) {
        if (outputParameters == null || outputParameters.isEmpty() || assembled == null) {
            return assembled;
        }
        ObjectNode shaped = assembled.deepCopy();
        for (OutputParameterSpec param : outputParameters) {
            if (param != null && param.getName() != null) {
                shaped.set(param.getName(),
                        shapeStepValue(param, assembled.get(param.getName()), mapper));
            }
        }
        return shaped;
    }

    /**
     * Shape one orchestrated output value against its declaration.
     *
     * @see #shapeStepOutput(List, ObjectNode, ObjectMapper)
     */
    static JsonNode shapeStepValue(OutputParameterSpec param, JsonNode value,
            ObjectMapper mapper) {
        if (value == null || value.isNull() || value.isMissingNode()) {
            return NullNode.instance;
        }
        String type = param.getType() != null ? param.getType().toLowerCase() : null;

        if ("object".equals(type)) {
            if (!value.isObject()) {
                return NullNode.instance;
            }
            if (param.getProperties() == null || param.getProperties().isEmpty()) {
                return value;
            }
            ObjectNode out = ((ObjectNode) value).deepCopy();
            for (OutputParameterSpec prop : param.getProperties()) {
                if (prop != null && prop.getName() != null) {
                    out.set(prop.getName(), shapeStepValue(prop, value.get(prop.getName()), mapper));
                }
            }
            return out;
        }

        if ("array".equals(type)) {
            if (!value.isArray()) {
                return NullNode.instance;
            }
            if (param.getItems() == null) {
                return value;
            }
            ArrayNode out = mapper.createArrayNode();
            for (JsonNode element : value) {
                out.add(shapeStepValue(param.getItems(), element, mapper));
            }
            return out;
        }

        return coerceToDeclaredType(param, value, mapper);
    }

    /**
     * Build a mock JSON object from output parameter {@code value} fields.
     * Mustache templates in values are resolved against the given parameters.
     *
     * @param outputParameters the output parameter specs
     * @param mapper           Jackson mapper
     * @param parameters       input parameters for Mustache resolution (may be null)
     * @return a JSON object, or {@code null} if no values could be built
     */
    public static JsonNode buildMockData(List<OutputParameterSpec> outputParameters,
            ObjectMapper mapper, Map<String, Object> parameters) {
        if (outputParameters == null || outputParameters.isEmpty()) {
            return null;
        }

        ObjectNode result = mapper.createObjectNode();

        for (OutputParameterSpec param : outputParameters) {
            JsonNode paramValue = buildMockValue(param, mapper, parameters);
            if (keepsMockKey(param, paramValue)) {
                String fieldName = param.getName() != null ? param.getName() : "value";
                result.set(fieldName, paramValue == null ? NullNode.instance : paramValue);
            }
        }

        return result.size() > 0 ? result : null;
    }

    /**
     * The answer of an output's static {@code value} (#1541): the value as declared, any JSON,
     * with Mustache resolved in every string leaf against {@code parameters}, then read as the
     * output's declared type.
     *
     * <ul>
     *   <li>A string that is exactly one tag ({@code "{{imo}}"}) takes the input's value and
     *       type; a tag in a longer string is text. An input the tag names that is absent renders
     *       as a tag in a longer string does, as before typed values.</li>
     *   <li>A string on a {@code number} or {@code boolean} output is read as one
     *       ({@code "42"} answers {@code 42}), and a number or a boolean on a {@code string}
     *       output as its text, as {@link #coerceToDeclaredType} reads a mapped value: one that
     *       does not convert answers {@code null}.</li>
     *   <li>Object members and array items are resolved too, but not coerced: an object or an
     *       array output takes its whole answer from its {@code value}.</li>
     * </ul>
     *
     * @param param      the output, with a static value
     * @param mapper     Jackson mapper
     * @param parameters inputs for Mustache resolution (may be null)
     * @return the typed answer, {@link NullNode} when the output declares no static value
     */
    public static JsonNode staticValue(OutputParameterSpec param, ObjectMapper mapper,
            Map<String, Object> parameters) {
        if (param == null || param.getValueNode() == null) {
            return NullNode.instance;
        }
        JsonNode resolved = resolveStaticNode(param.getValueNode(), mapper, parameters);
        return coerceToDeclaredType(param, resolved, mapper);
    }

    /**
     * Resolve Mustache in every string leaf of a static value, keeping its structure: object
     * keys are kept as written.
     */
    static JsonNode resolveStaticNode(JsonNode node, ObjectMapper mapper,
            Map<String, Object> parameters) {
        if (node == null) {
            return NullNode.instance;
        }
        if (node.isString()) {
            String text = node.asString();
            if (!text.contains("{{")) {
                return node;
            }
            Object value = resolveValue(text, parameters);
            if (value == null) {
                // A whole tag whose input is absent renders as text, as it always has
                return mapper.getNodeFactory().stringNode(
                        resolveMustacheTemplate(text, parameters));
            }
            if (value instanceof String string) {
                return mapper.getNodeFactory().stringNode(string);
            }
            if ((value instanceof Double d && !Double.isFinite(d))
                    || (value instanceof Float f && !Float.isFinite(f))) {
                return NullNode.instance;
            }
            if (value instanceof Character c) {
                return mapper.getNodeFactory().stringNode(c.toString());
            }
            return mapper.valueToTree(value);
        }
        if (node.isObject()) {
            ObjectNode out = mapper.createObjectNode();
            for (var member : node.properties()) {
                out.set(member.getKey(), resolveStaticNode(member.getValue(), mapper,
                        parameters));
            }
            return out;
        }
        if (node.isArray()) {
            ArrayNode out = mapper.createArrayNode();
            for (JsonNode item : node) {
                out.add(resolveStaticNode(item, mapper, parameters));
            }
            return out;
        }
        return node;
    }

    /**
     * Whether a mock keeps {@code param}'s key (or, for array {@code items}, its one item):
     * when it has an answer, or when it declares a static {@code value} that answers
     * {@code null} (one that does not convert to the declared type), so the key is there with
     * {@code null} as in call mode and in a live projection.
     */
    private static boolean keepsMockKey(OutputParameterSpec param, JsonNode value) {
        if (value != null && !(value instanceof NullNode)) {
            return true;
        }
        return param != null && param.getValueNode() != null;
    }

    /**
     * Build a mock JSON node for a single output parameter. Resolves Mustache templates
     * in {@code value} fields and recurses into nested objects and arrays.
     *
     * @param param      the output parameter spec
     * @param mapper     Jackson mapper
     * @param parameters input parameters for Mustache resolution (may be null)
     * @return the mock JSON node, or {@link NullNode} if no value could be built
     */
    public static JsonNode buildMockValue(OutputParameterSpec param, ObjectMapper mapper,
            Map<String, Object> parameters) {
        if (param == null) {
            return NullNode.instance;
        }

        if (param.getValueNode() != null) {
            return staticValue(param, mapper, parameters);
        }

        String type = param.getType();

        if ("array".equalsIgnoreCase(type)) {
            ArrayNode arrayNode = mapper.createArrayNode();
            OutputParameterSpec items = param.getItems();
            if (items != null) {
                JsonNode itemValue = buildMockValue(items, mapper, parameters);
                if (keepsMockKey(items, itemValue)) {
                    arrayNode.add(itemValue == null ? NullNode.instance : itemValue);
                }
            }
            return arrayNode;
        }

        if ("object".equalsIgnoreCase(type)) {
            ObjectNode objectNode = mapper.createObjectNode();
            if (param.getProperties() != null) {
                for (OutputParameterSpec prop : param.getProperties()) {
                    JsonNode propValue = buildMockValue(prop, mapper, parameters);
                    if (keepsMockKey(prop, propValue)) {
                        String propName = prop.getName() != null ? prop.getName() : "property";
                        objectNode.set(propName, propValue == null ? NullNode.instance : propValue);
                    }
                }
            }
            return objectNode.size() > 0 ? objectNode : NullNode.instance;
        }

        return NullNode.instance;
    }

    /**
     * Resolve a nested output property (an object property or an array item property) against
     * {@code root}, honouring its declared shape the same way a root-level parameter is honoured:
     *
     * <ul>
     *   <li>a static {@code value} is emitted as-is (Mustache-resolved);</li>
     *   <li>an {@code array} with a {@code mapping} and {@code items} is shaped element by element;
     *   </li>
     *   <li>an {@code object} with {@code values} and a {@code mapping} is shaped as a map;</li>
     *   <li>an {@code object} with {@code properties} is assembled from them — against
     *       {@code root} when it has no {@code mapping}, or against the extracted node when it
     *       has one (the same relative rule that applies to array {@code items});</li>
     *   <li>anything else is extracted by its {@code mapping} and passed through.</li>
     * </ul>
     */
    static JsonNode resolveNestedProperty(OutputParameterSpec prop, JsonNode root,
            ObjectMapper mapper, Map<String, Object> parameters) {
        return resolveNestedProperty(prop, root, mapper, parameters, false);
    }

    static JsonNode resolveNestedProperty(OutputParameterSpec prop, JsonNode root,
            ObjectMapper mapper, Map<String, Object> parameters, boolean coerce) {
        return resolveNestedProperty(prop, root, mapper, parameters, coerce,
                MappedOutputSize.budget("The mapped output", root));
    }

    static JsonNode resolveNestedProperty(OutputParameterSpec prop, JsonNode root,
            ObjectMapper mapper, Map<String, Object> parameters, boolean coerce,
            MappedOutputSize.Budget budget) {
        if (prop.getValue() != null) {
            return resolveOutputMappings(prop, root, mapper, parameters, coerce, budget);
        }

        String type = prop.getType();
        String mapping = prop.getMapping();

        if ("array".equalsIgnoreCase(type) && mapping != null && prop.getItems() != null) {
            return resolveOutputMappings(prop, root, mapper, parameters, coerce, budget);
        }

        if ("object".equalsIgnoreCase(type)) {
            if (prop.getValues() != null && mapping != null) {
                return resolveOutputMappings(prop, root, mapper, parameters, coerce, budget);
            }
            if (prop.getProperties() != null && !prop.getProperties().isEmpty()) {
                if (mapping == null) {
                    return resolveOutputMappings(prop, root, mapper, parameters, coerce, budget);
                }
                JsonNode subRoot = OutputSelection.extract(prop, root, parameters);
                if (subRoot == null || !subRoot.isObject()) {
                    return NullNode.instance;
                }
                return resolveOutputMappings(prop, subRoot, mapper, parameters, coerce, budget);
            }
        }

        JsonNode val = OutputSelection.extract(prop, root, parameters);
        val = Converter.applyMaxLengthIfNeeded(prop, val);
        return charged(budget, coerce ? coerceToDeclaredType(prop, val, mapper) : val);
    }
}
