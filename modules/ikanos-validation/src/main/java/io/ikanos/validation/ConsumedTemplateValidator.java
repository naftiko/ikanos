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
import java.util.List;
import java.util.Map;
import io.ikanos.validation.JsonBodyMarkers;
import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.http.AuthenticationSpec;
import io.ikanos.spec.consumes.http.ConsumedMtlsAuthenticationSpec;
import io.ikanos.spec.consumes.http.ConsumedOAuth2AuthenticationSpec;
import io.ikanos.spec.consumes.http.HttpClientOperationSpec;
import io.ikanos.spec.consumes.http.HttpClientResourceSpec;
import io.ikanos.spec.consumes.http.HttpClientSpec;
import io.ikanos.spec.consumes.kafka.KafkaClientSpec;
import io.ikanos.spec.consumes.kafka.KafkaOperationSpec;
import io.ikanos.spec.consumes.mcp.McpClientSpec;

/**
 * Compiles every template of the consumed adapters when a capability is loaded or validated, so
 * that a template the engine cannot parse fails at startup and in {@code ikanos validate},
 * instead of on the first call as an opaque error (#849).
 *
 * <p>Checked templates: {@code baseUri} + resource {@code path}, the {@code value} and
 * {@code template} of adapter-, resource- and operation-level input parameters, every string
 * of a request body (a plain string body, string {@code data}, and each string inside structured
 * {@code data}, including form fields and multipart parts), and the authentication values that
 * {@code ConsumedAuthentication} renders for HTTP and MCP adapters (basic and digest username and
 * password, bearer token, API key name and value), and the {@code $onlyIf}, {@code $first} and
 * {@code $keep} markers of structured body data (#1132), and the topic, key, headers and value of
 * a Kafka operation (#1607). Templates are compiled the way the engine
 * renders them ({@link Templates#templateError}). Messages name the adapter namespace, the
 * operation and the location, plus the kind and line of the parse error, and never echo the
 * template text, which may hold static credentials.</p>
 */
public final class ConsumedTemplateValidator {

    /** The body marker of #1511, which a Kafka value does not support. */
    private static final String INPUTS_MARKER = "$inputs";

    private ConsumedTemplateValidator() {
    }

    /**
     * @param spec the capability spec; {@code null} is a no-op
     * @throws IllegalArgumentException listing every template that cannot be parsed
     */
    public static void validate(IkanosSpec spec) {
        List<String> errors = findErrors(spec);
        if (!errors.isEmpty()) {
            throw new IllegalArgumentException("Invalid consumed template"
                    + (errors.size() > 1 ? "s" : "") + ": " + String.join("; ", errors));
        }
    }

    /**
     * @param spec the capability spec, may be null
     * @return one message per template that cannot be parsed, in declaration order
     */
    public static List<String> findErrors(IkanosSpec spec) {
        List<String> errors = new ArrayList<>();
        if (spec == null) {
            return errors;
        }
        for (ClientSpec client : clients(spec)) {
            if (client instanceof HttpClientSpec http) {
                checkAdapter(http, errors);
                checkAuthentication(http.getAuthentication(), http.getNamespace(), errors);
            } else if (client instanceof McpClientSpec mcp) {
                checkAuthentication(mcp.getAuthentication(), mcp.getNamespace(), errors);
            } else if (client instanceof KafkaClientSpec kafka) {
                checkKafka(kafka, errors);
            }
        }
        return errors;
    }

    private static List<ClientSpec> clients(IkanosSpec spec) {
        List<ClientSpec> clients = new ArrayList<>();
        if (spec == null) {
            return clients;
        }
        if (spec.getConsumes() != null) {
            clients.addAll(spec.getConsumes());
        }
        if (spec.getCapability() != null && spec.getCapability().getConsumes() != null) {
            clients.addAll(spec.getCapability().getConsumes());
        }
        return clients;
    }

    private static void checkAdapter(HttpClientSpec http, List<String> errors) {
        String ns = http.getNamespace();
        checkParameters(http.getInputParameters(), ns + " adapter", errors);
        if (http.getResources() == null) {
            return;
        }
        for (HttpClientResourceSpec resource : http.getResources().values()) {
            String resourceLabel = ns + " resource '" + resource.getName() + "'";
            String baseUri = http.getBaseUri() == null ? "" : http.getBaseUri();
            check(baseUri + (resource.getPath() == null ? "" : resource.getPath()),
                    resourceLabel + " path", errors);
            checkParameters(resource.getInputParameters(), resourceLabel, errors);
            if (resource.getOperations() == null) {
                continue;
            }
            for (HttpClientOperationSpec operation : resource.getOperations().values()) {
                String where = ns + "." + operation.getName();
                checkParameters(operation.getInputParameters(), where, errors);
                checkBody(operation.getBody(), where + " body", errors);
                checkBodyMarkers(operation.getBody(), where + " body", errors);
            }
        }
    }

    /** Checks the templates and the value's markers of a Kafka adapter's operations. */
    private static void checkKafka(KafkaClientSpec kafka, List<String> errors) {
        for (KafkaOperationSpec operation : kafka.getOperations().values()) {
            String where = kafka.getNamespace() + "." + operation.getName();
            check(operation.getTopic(), where + " topic", errors);
            check(operation.getKey(), where + " key", errors);
            operation.getHeaders().forEach((name, template) -> check(template,
                    where + " header '" + name + "'", errors));
            Object value = operation.getValue();
            checkBody(value, where + " value", errors);
            if (value instanceof Map<?, ?> || value instanceof Collection<?>) {
                for (String error : JsonBodyMarkers.findErrors(value)) {
                    errors.add(where + " value " + error);
                }
                checkNoInputsMarker(value, "", where + " value ", errors);
            }
        }
    }

    /**
     * Refuses {@code $inputs} in a Kafka value (#1607). It is expanded in the body of a consumed
     * HTTP operation only, so here the members it lists would be missing from the record.
     */
    private static void checkNoInputsMarker(Object value, String path, String where,
            List<String> errors) {
        if (value instanceof Map<?, ?> object) {
            object.forEach((name, member) -> {
                if (INPUTS_MARKER.equals(name)) {
                    errors.add(where + (path.isEmpty() ? "/" : path) + ": $inputs is not supported"
                            + " in a Kafka value; write one member per input, or $$inputs to send"
                            + " a member named $inputs");
                } else {
                    checkNoInputsMarker(member, path + "/" + name, where, errors);
                }
            });
        } else if (value instanceof Collection<?> items) {
            int index = 0;
            for (Object item : items) {
                checkNoInputsMarker(item, path + "/" + index++, where, errors);
            }
        }
    }

    private static void checkParameters(List<InputParameterSpec> parameters, String where,
            List<String> errors) {
        if (parameters == null) {
            return;
        }
        for (InputParameterSpec parameter : parameters) {
            String label = where + " input parameter '" + parameter.getName() + "'";
            check(parameter.getValue(), label, errors);
            check(parameter.getTemplate(), label, errors);
        }
    }

    /** Checks the values {@code ConsumedAuthentication} renders as templates on every request. */
    private static void checkAuthentication(AuthenticationSpec authentication, String ns,
            List<String> errors) {
        ConsumedCredentials.of(authentication, ns + " authentication")
                .forEach((where, template) -> check(template, where, errors));
    }

    /**
     * Finds the consumed credentials that use a variable the bindings leave unbound or empty,
     * such as a misspelled {@code {{TOKN}}}. {@code ConsumedAuthentication} refuses to send such a
     * credential, so the capability warns when it loads rather than on the first call. It is a
     * warning, not an error, because a call parameter can still provide the variable (#843).
     *
     * @param spec the capability spec, may be null
     * @param bindings the capability's bindings, may be null
     * @return one message per credential, naming its variables and never a value
     */
    public static List<String> findUnboundCredentials(IkanosSpec spec,
            Map<String, Object> bindings) {
        List<String> warnings = new ArrayList<>();
        for (ClientSpec client : clients(spec)) {
            AuthenticationSpec authentication = client instanceof HttpClientSpec http
                    ? http.getAuthentication()
                    : client instanceof McpClientSpec mcp ? mcp.getAuthentication() : null;
            if (authentication instanceof ConsumedOAuth2AuthenticationSpec
                    || authentication instanceof ConsumedMtlsAuthenticationSpec) {
                // Rendered from bindings only: ConsumedOAuth2Checks (#260) and MtlsMaterial (#379)
                // make it an error
                continue;
            }
            ConsumedCredentials.of(authentication,
                    client.getNamespace() + " authentication").forEach((where, template) -> {
                List<String> unbound =
                        Templates.emptyVariables(template, bindings);
                if (!unbound.isEmpty()) {
                    warnings.add(where + " uses " + String.join(", ", unbound)
                            + ", which no binding gives a value: unless the call provides it,"
                            + " the credential is not sent");
                }
            });
        }
        return warnings;
    }

    /**
     * Finds the consumed credentials that name a whole bind namespace, such as {@code {{tenant}}}
     * for the {@code tenant} namespace. Bindings come before call parameters, so such a
     * credential would render every value of the namespace, also when an input parameter has the
     * same name. The capability refuses to load with one (#1064).
     *
     * @param spec the capability spec, may be null
     * @param bindings the capability's bindings, may be null
     * @return one message per credential, naming its variables and never a value
     */
    public static List<String> findNamespaceCredentials(IkanosSpec spec,
            Map<String, Object> bindings) {
        List<String> errors = new ArrayList<>();
        for (ClientSpec client : clients(spec)) {
            AuthenticationSpec authentication = client instanceof HttpClientSpec http
                    ? http.getAuthentication()
                    : client instanceof McpClientSpec mcp ? mcp.getAuthentication() : null;
            ConsumedCredentials.of(authentication,
                    client.getNamespace() + " authentication").forEach((where, template) -> {
                List<String> namespaces = Templates.namespaceVariables(template, bindings);
                if (!namespaces.isEmpty()) {
                    errors.add(where + " " + Templates.describeNamespaceVariables(namespaces));
                }
            });
        }
        return errors;
    }

    /**
     * Walks a body spec, checking every string it contains. Every value is checked, including a
     * {@code type} key: at the top level it is the body type, which holds no template, and deeper
     * it is an ordinary field of the payload.
     */
    private static void checkBody(Object body, String where, List<String> errors) {
        if (body instanceof String text) {
            check(text, where, errors);
        } else if (body instanceof Map<?, ?> map) {
            for (Object value : map.values()) {
                checkBody(value, where, errors);
            }
        } else if (body instanceof Collection<?> items) {
            for (Object item : items) {
                checkBody(item, where, errors);
            }
        }
    }

    /**
     * Checks the {@code $onlyIf}, {@code $first} and {@code $keep} markers of a body (#1132). They
     * apply to structured data that is built as a JSON tree; in the field map of a
     * {@code formUrlEncoded} body they would be sent as form fields, so they are refused there.
     * Multipart parts and string data hold no markers.
     */
    private static void checkBodyMarkers(Object body, String where, List<String> errors) {
        if (!(body instanceof Map<?, ?> spec)) {
            return;
        }
        Object data = spec.get("data");
        String type = String.valueOf(spec.containsKey("type") ? spec.get("type") : "json");
        if ("formUrlEncoded".equalsIgnoreCase(type)) {
            if (data instanceof Map<?, ?> fields) {
                for (Object key : fields.keySet()) {
                    if (JsonBodyMarkers.isMarker(String.valueOf(key))) {
                        errors.add(where + ": " + key + " applies to structured json data only:"
                                + " a form field cannot be named " + key);
                    }
                }
            }
            return;
        }
        if ("multipartForm".equalsIgnoreCase(type)) {
            return;
        }
        if (data instanceof Map<?, ?> || data instanceof Collection<?>) {
            for (String error : JsonBodyMarkers.findErrors(data)) {
                errors.add(where + " " + error);
            }
        }
    }

    private static void check(String template, String where, List<String> errors) {
        String error = Templates.templateError(template);
        if (error != null) {
            errors.add(where + ": " + error);
        }
    }
}
