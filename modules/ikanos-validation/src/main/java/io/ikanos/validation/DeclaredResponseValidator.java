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
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.Locale;
import java.util.Map;
import java.util.function.BiConsumer;

import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.OutputParameterSpec;
import io.ikanos.spec.aggregates.AggregateFlowSpec;
import io.ikanos.spec.aggregates.AggregateSpec;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.http.HttpClientResourceSpec;
import io.ikanos.spec.consumes.http.HttpClientSpec;
import io.ikanos.spec.util.NestedSteps;
import io.ikanos.spec.util.OperationStepCallSpec;
import io.ikanos.spec.util.OperationStepSpec;
import io.ikanos.spec.exposes.ServerSpec;
import io.ikanos.spec.exposes.rest.RestResponseHeaderSpec;
import io.ikanos.spec.exposes.rest.RestResponseSpec;
import io.ikanos.spec.exposes.rest.RestServerOperationSpec;
import io.ikanos.spec.exposes.rest.RestServerResourceSpec;
import io.ikanos.spec.exposes.rest.RestServerSpec;

/**
 * Checks the declared responses of REST operations that select their answer from the
 * operation's result (#1546): {@code responses.<code>.when}, a response's own body
 * ({@code outputParameters}, {@code mappings}) and its {@code headers}.
 *
 * <ul>
 * <li>A {@code when} that is blank, does not parse as CEL, or compares an outcome with a word
 * that is not one is an error, as a step's {@code onlyIf} is.</li>
 * <li>A response that selects the answer has a concrete status from {@code 200} to
 * {@code 599}: not a range such as {@code 4XX}, not {@code 1xx}.</li>
 * <li>In an operation that selects its answer, at most one {@code 2xx} or {@code 3xx} response
 * has no {@code when}: the default. A {@code 4xx} or {@code 5xx} response without {@code when}
 * is never selected, so it can carry neither a body nor headers.</li>
 * <li>An operation that answers binary content, or declares {@code download} (which already
 * picks its own answer), cannot select its answer, nor one that can reach a consumed operation
 * declaring {@code outputRawFormat: binary}, directly, through its steps or through the flow it
 * references.</li>
 * <li>A response's body takes the operation's form: a list of mapped output parameters in
 * {@code call} and {@code ref} mode, {@code mappings} (shaped by a map of orchestrated output
 * parameters) in {@code steps} mode. A mock operation, a {@code 204} and a {@code 304} have
 * no body of their own.</li>
 * <li>{@code Location} only on {@code 201}, {@code 202} and {@code 3xx}; {@code Retry-After} only
 * on {@code 429}, {@code 503} and {@code 3xx}. Each has a {@code value} or a {@code mapping} that
 * compiles, not both. A literal {@code Location} is relative ({@link #locationError}), a literal
 * {@code Retry-After} a number of seconds or an HTTP date.</li>
 * </ul>
 *
 * <p>A response with none of these fields keeps its meaning before #1546: documentation and
 * OpenAPI export, and binary content. Such an operation is not checked.</p>
 */
public final class DeclaredResponseValidator {

    /** The headers a declared response can set. */
    public static final String LOCATION = "Location";
    public static final String RETRY_AFTER = "Retry-After";

    /** The longest {@code Location} a response sends. */
    static final int MAX_LOCATION_LENGTH = 2048;

    /** The most seconds a {@code Retry-After} asks for: one year. */
    static final long MAX_RETRY_AFTER_SECONDS = 365L * 24 * 3600;

    private DeclaredResponseValidator() {
    }

    /**
     * @throws IllegalArgumentException naming each declared response the engine cannot select
     */
    public static void validate(IkanosSpec spec) {
        List<String> errors = findErrors(spec);
        if (!errors.isEmpty()) {
            throw new IllegalArgumentException(String.join("; ", errors));
        }
    }

    /** The declared responses that cannot be selected, each with where it is. */
    public static List<String> findErrors(IkanosSpec spec) {
        List<String> errors = new ArrayList<>();
        BinaryTargets binary = new BinaryTargets(spec);
        forEachOperation(spec, (where, operation) -> {
            check(where, operation, errors);
            checkBinaryTarget(where, operation, binary, errors);
        });
        return errors;
    }

    /**
     * Refuses an operation that selects its answer when a consumed operation it can reach
     * declares {@code outputRawFormat: binary}: the REST port streams such an answer as it comes,
     * so it has no output for a {@code when} to read, nor a body to replace. Conservative: any
     * call target reached, through its steps or the flow it references, counts, whether or not
     * it is the one that answers.
     */
    static void checkBinaryTarget(String where, RestServerOperationSpec operation,
            BinaryTargets binary, List<String> errors) {
        if (!selectsAnswer(operation) || operation.hasBinaryResponse()) {
            return;
        }
        Set<String> targets = new LinkedHashSet<>();
        if (operation.getCall() != null && operation.getCall().getOperation() != null) {
            targets.add(operation.getCall().getOperation());
        }
        if (operation.getRef() != null) {
            targets.add(operation.getRef());
        }
        binary.addCalls(operation.getSteps(), targets);
        String found = binary.firstBinary(targets);
        if (found != null) {
            errors.add(where + " can answer the binary output of consumed operation '" + found
                    + "', so it cannot select its answer: remove 'when', the response body and"
                    + " the headers from its responses.");
        }
    }

    /** The consumed operations that declare {@code outputRawFormat: binary}, and the flows. */
    static final class BinaryTargets {

        private final Set<String> binary = new HashSet<>();
        private final Map<String, AggregateFlowSpec> flows = new HashMap<>();

        BinaryTargets(IkanosSpec spec) {
            if (spec == null) {
                return;
            }
            List<ClientSpec> consumes = new ArrayList<>();
            List<AggregateSpec> aggregates = new ArrayList<>();
            if (spec.getCapability() != null) {
                if (spec.getCapability().getConsumes() != null) {
                    consumes.addAll(spec.getCapability().getConsumes());
                }
                if (spec.getCapability().getAggregates() != null) {
                    aggregates.addAll(spec.getCapability().getAggregates().values());
                }
            }
            if (spec.getConsumes() != null) {
                consumes.addAll(spec.getConsumes());
            }
            if (spec.getAggregates() != null) {
                aggregates.addAll(spec.getAggregates());
            }
            for (ClientSpec client : consumes) {
                if (client instanceof HttpClientSpec http && http.getResources() != null) {
                    for (HttpClientResourceSpec resource : http.getResources().values()) {
                        if (resource == null || resource.getOperations() == null) {
                            continue;
                        }
                        resource.getOperations().forEach((name, op) -> {
                            if (op != null && "binary".equalsIgnoreCase(op.getOutputRawFormat())) {
                                binary.add(http.getNamespace() + "." + (op.getName() != null
                                        ? op.getName() : name));
                            }
                        });
                    }
                }
            }
            for (AggregateSpec aggregate : aggregates) {
                if (aggregate == null || aggregate.getFlows() == null) {
                    continue;
                }
                aggregate.getFlows().forEach((name, flow) -> {
                    if (flow != null) {
                        flows.put(aggregate.getNamespace() + "." + (flow.getName() != null
                                ? flow.getName() : name), flow);
                    }
                });
            }
        }

        void addCalls(Map<String, OperationStepSpec> steps, Set<String> targets) {
            for (OperationStepSpec step : NestedSteps.all(steps)) {
                if (step instanceof OperationStepCallSpec call && call.getCall() != null) {
                    targets.add(call.getCall());
                }
            }
        }

        /** @return the first binary consumed operation the targets reach, through flows */
        String firstBinary(Set<String> targets) {
            Set<String> visited = new HashSet<>();
            List<String> pending = new ArrayList<>(targets);
            while (!pending.isEmpty()) {
                String target = pending.remove(0);
                if (!visited.add(target)) {
                    continue;
                }
                if (binary.contains(target)) {
                    return target;
                }
                AggregateFlowSpec flow = flows.get(target);
                if (flow != null) {
                    Set<String> reached = new LinkedHashSet<>();
                    if (flow.getCall() != null && flow.getCall().getOperation() != null) {
                        reached.add(flow.getCall().getOperation());
                    }
                    addCalls(flow.getSteps(), reached);
                    pending.addAll(reached);
                }
            }
            return null;
        }
    }

    /**
     * Calls {@code visitor} with every REST operation of the capability that declares
     * {@code responses}, and the label that names it ({@code REST operation 'POST /orders'}).
     */
    public static void forEachOperation(IkanosSpec spec,
            BiConsumer<String, RestServerOperationSpec> visitor) {
        if (spec == null || spec.getCapability() == null
                || spec.getCapability().getExposes() == null) {
            return;
        }
        for (ServerSpec server : spec.getCapability().getExposes()) {
            if (!(server instanceof RestServerSpec rest) || rest.getResources() == null) {
                continue;
            }
            for (RestServerResourceSpec resource : rest.getResources().values()) {
                if (resource == null || resource.getOperations() == null) {
                    continue;
                }
                for (RestServerOperationSpec operation : resource.getOperations().values()) {
                    if (operation != null && operation.getResponses() != null
                            && !operation.getResponses().isEmpty()) {
                        visitor.accept("REST operation '" + operation.getMethod() + " "
                                + resource.getPath() + "'", operation);
                    }
                }
            }
        }
    }

    /** @return {@code true} when one of the operation's responses selects the answer */
    public static boolean selectsAnswer(RestServerOperationSpec operation) {
        Map<String, RestResponseSpec> responses = operation.getResponses();
        if (responses == null) {
            return false;
        }
        for (RestResponseSpec response : responses.values()) {
            if (response != null && response.selectsAnswer()) {
                return true;
            }
        }
        return false;
    }

    static void check(String where, RestServerOperationSpec operation, List<String> errors) {
        if (!selectsAnswer(operation)) {
            return;
        }
        if (operation.hasBinaryResponse()) {
            errors.add(where + " answers binary content, so it cannot select its answer: remove"
                    + " 'when', the response body and the headers from its responses.");
            return;
        }
        if (operation.getDownload() != null) {
            errors.add(where + " declares download, which already picks its answer (a 303 to"
                    + " the file URL, or the output as it is), so it cannot select its answer:"
                    + " remove 'when', the response body and the headers from its responses.");
            return;
        }
        List<String> defaults = new ArrayList<>();
        for (Map.Entry<String, RestResponseSpec> entry : operation.getResponses().entrySet()) {
            RestResponseSpec response = entry.getValue();
            if (response == null) {
                continue;
            }
            String code = entry.getKey();
            String label = "Response '" + code + "' of " + where;
            boolean success = code.startsWith("2") || code.startsWith("3");
            // A range key (2XX) only documents: it can never be the answer, so not a default
            if (response.getWhen() == null && success && isConcrete(code)) {
                defaults.add(code);
            }
            if (!response.selectsAnswer()) {
                continue;
            }
            if (!isConcrete(code)) {
                errors.add(label + " selects the answer, so its status must be a concrete code"
                        + " from 200 to 599, not '" + code + "'.");
                continue;
            }
            if (response.getWhen() == null && !success) {
                errors.add(label + " has no 'when', so it is never selected: only a 2xx or 3xx"
                        + " response without 'when' is the default. Add a 'when', or remove its"
                        + " body and headers.");
            }
            checkWhen(label, response.getWhen(), errors);
            checkBody(label, code, operation, response, errors);
            checkHeaders(label, code, response, errors);
        }
        if (defaults.size() > 1) {
            errors.add(where + " has more than one 2xx or 3xx response without 'when' ("
                    + String.join(", ", defaults) + "): at most one can be the default. Add a"
                    + " 'when' to the others.");
        }
    }

    /** A status the engine can answer: three digits from 200 to 599. */
    static boolean isConcrete(String code) {
        return code != null && code.matches("[2-5][0-9]{2}");
    }

    static void checkWhen(String label, String when, List<String> errors) {
        if (when == null) {
            return;
        }
        if (when.isBlank()) {
            errors.add("The 'when' of " + lower(label) + " is blank: write a guard, such as"
                    + " 'output.ok == false'.");
            return;
        }
        String error = StepGuard.parseError(when);
        if (error != null) {
            errors.add("The 'when' of " + lower(label) + " is not a valid CEL expression: "
                    + error);
            return;
        }
        for (String unknown : StepGuard.unknownOutcomes(when)) {
            errors.add("The 'when' of " + lower(label) + " compares an outcome with '" + unknown
                    + "', which is not one: use "
                    + String.join(", ", StepOutcomeNames.VOCABULARY) + ".");
        }
    }

    static void checkBody(String label, String code, RestServerOperationSpec operation,
            RestResponseSpec response, List<String> errors) {
        if (!response.declaresBody()) {
            return;
        }
        if ("204".equals(code) || "304".equals(code)) {
            errors.add(label + " cannot have a body: a " + code + " answer has none.");
            return;
        }
        boolean steps = operation.getSteps() != null && !operation.getSteps().isEmpty();
        boolean named = hasNamed(response.getOutputParameters());
        boolean unnamed = hasUnnamed(response.getOutputParameters());
        if (steps) {
            if (unnamed) {
                errors.add(label + " is in an operation with steps, so its outputParameters are"
                        + " a map of orchestrated output parameters, as the operation's are.");
            }
            if (response.getMappings().isEmpty()) {
                errors.add(label + " declares outputParameters but no mappings: in an operation"
                        + " with steps, its body comes from its own mappings.");
            }
        } else if (operation.getCall() == null && operation.getRef() == null) {
            errors.add(label + " is in a mock operation, which answers its static outputs: a"
                    + " response cannot have a body of its own there.");
        } else {
            if (!response.getMappings().isEmpty()) {
                errors.add(label + " declares mappings, which are only for an operation with"
                        + " steps: in 'call' and 'ref' mode, declare its body as a list of"
                        + " outputParameters with a mapping each.");
            }
            if (named) {
                errors.add(label + " declares its outputParameters as a map: in 'call' and"
                        + " 'ref' mode, they are a list of mapped output parameters, as the"
                        + " operation's are.");
            }
        }
    }

    static void checkHeaders(String label, String code, RestResponseSpec response,
            List<String> errors) {
        if (!response.declaresHeaders()) {
            return;
        }
        boolean redirect = code.startsWith("3");
        for (Map.Entry<String, RestResponseHeaderSpec> entry : response.getHeaders().entrySet()) {
            String name = entry.getKey();
            RestResponseHeaderSpec header = entry.getValue();
            if (LOCATION.equals(name)) {
                if (!redirect && !"201".equals(code) && !"202".equals(code)) {
                    errors.add(label + " sets Location, which is only for a 201, a 202 or a"
                            + " 3xx answer.");
                }
            } else if (RETRY_AFTER.equals(name)) {
                if (!redirect && !"429".equals(code) && !"503".equals(code)) {
                    errors.add(label + " sets Retry-After, which is only for a 429, a 503 or a"
                            + " 3xx answer.");
                }
            } else {
                errors.add(label + " sets header '" + name + "': a response can only set "
                        + RETRY_AFTER + " and " + LOCATION + ".");
                continue;
            }
            checkHeaderValue(label, name, header, errors);
        }
    }

    static void checkHeaderValue(String label, String name, RestResponseHeaderSpec header,
            List<String> errors) {
        boolean value = header != null && header.getValue() != null;
        boolean mapping = header != null && header.getMapping() != null;
        if (value == mapping) {
            errors.add("Header " + name + " of " + lower(label) + " needs either a 'value' or a"
                    + " 'mapping', not " + (value ? "both." : "neither."));
            return;
        }
        if (value) {
            String error = LOCATION.equals(name) ? locationError(header.getValue())
                    : retryAfterError(header.getValue());
            if (error != null) {
                errors.add("The value of header " + name + " of " + lower(label) + " " + error);
            }
        }
        if (mapping) {
            String path = header.getMapping().trim();
            String error = path.startsWith("$") ? JsonPaths.findCompileError(path)
                    : "it does not start with '$'";
            if (error != null) {
                errors.add("The mapping of header " + name + " of " + lower(label)
                        + " is not a valid JSONPath: " + error);
            }
        }
    }

    /**
     * Why a {@code Location} value cannot be sent as written, or {@code null} when it can: it
     * must be a relative reference (a path such as {@code /orders/42}, or a relative path), in
     * printable ASCII without spaces or a backslash, with neither a scheme nor an authority, so
     * it always points to the server that answers. The engine applies the same rule to a mapped
     * value, after turning an absolute URL on the request's own origin into its path.
     *
     * @param value the value, a string
     * @return the reason, phrased to follow "the value ... ", or {@code null}
     */
    public static String locationError(Object value) {
        if (!(value instanceof String text) || text.isEmpty()) {
            return "must be a non-empty string.";
        }
        if (text.length() > MAX_LOCATION_LENGTH) {
            return "is longer than " + MAX_LOCATION_LENGTH + " characters.";
        }
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c <= 0x20 || c >= 0x7F || c == '\\') {
                return "must be printable ASCII without spaces or a backslash.";
            }
        }
        java.net.URI uri;
        try {
            uri = new java.net.URI(text);
        } catch (java.net.URISyntaxException e) {
            return "is not a valid URI reference.";
        }
        if (uri.getScheme() != null || uri.getRawAuthority() != null || text.startsWith("//")) {
            return "must be relative, such as /orders/42: a URL with a scheme or a host could"
                    + " send the caller to another server.";
        }
        return null;
    }

    /**
     * Why a literal {@code Retry-After} value is not one, or {@code null} when it is: a number
     * of seconds (an integer from 0, or a string of digits) or an HTTP date.
     *
     * @param value the value, a string or an integer
     * @return the reason, phrased to follow "the value ... ", or {@code null}
     */
    public static String retryAfterError(Object value) {
        return retryAfterSeconds(value) != null || retryAfterDate(value) != null ? null
                : "must be a number of seconds from 0 or an HTTP date, such as 120 or"
                        + " 'Wed, 21 Oct 2026 07:28:00 GMT'.";
    }

    /**
     * @return the seconds a {@code Retry-After} value gives (an integral number from 0, or a
     *         string of digits), capped at a year; {@code null} when it gives none
     */
    public static Long retryAfterSeconds(Object value) {
        if (value instanceof Number number) {
            double d = number.doubleValue();
            if (d < 0 || d != Math.floor(d) || Double.isInfinite(d)) {
                return null;
            }
            return Math.min((long) d, MAX_RETRY_AFTER_SECONDS);
        }
        if (value instanceof String text && !text.isEmpty() && text.length() <= 18
                && text.chars().allMatch(c -> c >= '0' && c <= '9')) {
            return Math.min(Long.parseLong(text), MAX_RETRY_AFTER_SECONDS);
        }
        return null;
    }

    /** @return the instant an HTTP date {@code Retry-After} value names, or {@code null} */
    public static java.time.Instant retryAfterDate(Object value) {
        if (!(value instanceof String text) || text.isBlank()) {
            return null;
        }
        try {
            return java.time.ZonedDateTime.parse(text.trim(),
                    java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
        } catch (java.time.format.DateTimeParseException e) {
            return null;
        }
    }

    private static boolean hasNamed(List<OutputParameterSpec> parameters) {
        return parameters.stream().anyMatch(p -> p != null && p.getName() != null);
    }

    private static boolean hasUnnamed(List<OutputParameterSpec> parameters) {
        return parameters.stream().anyMatch(p -> p != null && p.getName() == null);
    }

    private static String lower(String label) {
        return label.substring(0, 1).toLowerCase(Locale.ROOT) + label.substring(1);
    }
}
