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
package io.ikanos.spec.openapi;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;
import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.OutputParameterSpec;
import io.ikanos.spec.consumes.http.ApiKeyAuthenticationSpec;
import io.ikanos.spec.consumes.http.AuthenticationSpec;
import io.ikanos.spec.consumes.http.BasicAuthenticationSpec;
import io.ikanos.spec.consumes.http.BearerAuthenticationSpec;
import io.ikanos.spec.consumes.http.DigestAuthenticationSpec;
import io.ikanos.spec.consumes.http.HttpClientOperationSpec;
import io.ikanos.spec.consumes.http.HttpClientResourceSpec;
import io.ikanos.spec.consumes.http.HttpClientSpec;
import io.ikanos.spec.util.VersionHelper;

/**
 * Writes an imported {@link HttpClientSpec} as a standalone consumes document in the shape
 * required by {@code ikanos-schema.json}.
 *
 * <p>The spec model's default Jackson serialization keeps the legacy list layout (named
 * parameter lists, {@code name} on resources and operations, polymorphic type tags), which the
 * schema rejects. This writer builds the document explicitly instead:</p>
 * <ul>
 *   <li>resources, operations and parameters are maps keyed by name, without a {@code name}
 *       property;</li>
 *   <li>input parameters keep only {@code in}, {@code value}, the query serialization
 *       fields {@code wireName}, {@code style} and {@code explode}, and {@code required: false}
 *       on an optional precondition header, which is otherwise required (#1001)
 *       ({@code ConsumedInputParameter}); an {@code in: path} parameter without a {@code value}
 *       is left out, since the path variable takes the call parameter of the same name; on a
 *       resource or an operation, an {@code in: query} parameter with none of the other fields is
 *       written as a name in the {@code queryParameters} list instead (#987);</li>
 *   <li>named output parameters become {@code {type, value}} with the JsonPath as {@code value}
 *       ({@code ConsumedOutputParameter}); unnamed outputs (a whole-response array or scalar) are
 *       dropped, since the raw response is already returned when none are declared.</li>
 * </ul>
 */
public class OasImportWriter {

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    /**
     * Build the consumes document for an imported adapter.
     *
     * @param httpClient the adapter produced by {@link OasImportConverter}
     * @return a document with the schema version and a single {@code consumes} entry
     */
    public ObjectNode toDocument(HttpClientSpec httpClient) {
        ObjectNode document = NODES.objectNode();
        document.put("ikanos", VersionHelper.getSchemaVersion());
        document.putArray("consumes").add(adapterNode(httpClient));
        return document;
    }

    /**
     * Build the {@code consumes} entry of an adapter, also used by
     * {@link io.ikanos.spec.asyncapi.AsyncImportWriter} for a WebSocket adapter.
     *
     * @param httpClient the adapter
     * @return the entry, without its {@code events}
     */
    public ObjectNode adapterNode(HttpClientSpec httpClient) {
        ObjectNode adapter = NODES.objectNode();
        adapter.put("type", "http");
        putIfPresent(adapter, "namespace", httpClient.getNamespace());
        putIfPresent(adapter, "baseUri", httpClient.getBaseUri());
        Map<String, InputParameterSpec> adapterPath = broaderPathParameters(Map.of(),
                httpClient.getInputParameters());
        putInputParameters(adapter, httpClient.getInputParameters(), false, Map.of());
        if (httpClient.getAuthentication() != null) {
            adapter.set("authentication", authenticationNode(httpClient.getAuthentication()));
        }

        ObjectNode resources = NODES.objectNode();
        for (Map.Entry<String, HttpClientResourceSpec> entry
                : httpClient.getResources().entrySet()) {
            resources.set(entry.getKey(), resourceNode(entry.getValue(), adapterPath));
        }
        if (!resources.isEmpty()) {
            adapter.set("resources", resources);
        }
        return adapter;
    }

    ObjectNode resourceNode(HttpClientResourceSpec resource,
            Map<String, InputParameterSpec> broaderPath) {
        ObjectNode node = NODES.objectNode();
        putIfPresent(node, "path", resource.getPath());
        putIfPresent(node, "title", resource.getTitle());
        putIfPresent(node, "description", resource.getDescription());
        putTags(node, resource.getTags());
        putInputParameters(node, resource.getInputParameters(), true, broaderPath);
        Map<String, InputParameterSpec> resourcePath = broaderPathParameters(broaderPath,
                resource.getInputParameters());

        ObjectNode operations = node.putObject("operations");
        for (Map.Entry<String, HttpClientOperationSpec> entry
                : resource.getOperations().entrySet()) {
            operations.set(entry.getKey(), operationNode(entry.getValue(), resourcePath));
        }
        return node;
    }

    ObjectNode operationNode(HttpClientOperationSpec operation,
            Map<String, InputParameterSpec> broaderPath) {
        ObjectNode node = NODES.objectNode();
        putIfPresent(node, "method", operation.getMethod());
        putIfPresent(node, "title", operation.getTitle());
        putIfPresent(node, "description", operation.getDescription());
        putTags(node, operation.getTags());
        putInputParameters(node, operation.getInputParameters(), true, broaderPath);
        putIfPresent(node, "outputRawFormat", operation.getOutputRawFormat());
        putIfPresent(node, "outputSchema", operation.getOutputSchema());

        ObjectNode outputs = NODES.objectNode();
        for (OutputParameterSpec output : operation.getOutputParameters()) {
            if (output.getName() == null || output.getName().isBlank()) {
                continue;
            }
            ObjectNode outputNode = NODES.objectNode();
            putIfPresent(outputNode, "type", output.getType());
            putIfPresent(outputNode, "value", output.getMapping());
            outputs.set(output.getName(), outputNode);
        }
        if (!outputs.isEmpty()) {
            node.set("outputParameters", outputs);
        }
        return node;
    }

    ObjectNode authenticationNode(AuthenticationSpec authentication) {
        ObjectNode node = NODES.objectNode();
        putIfPresent(node, "type", authentication.getType());
        if (authentication instanceof BearerAuthenticationSpec bearer) {
            putIfPresent(node, "token", bearer.getToken());
        } else if (authentication instanceof ApiKeyAuthenticationSpec apiKey) {
            putIfPresent(node, "key", apiKey.getKey());
            putIfPresent(node, "value", apiKey.getValue());
            putIfPresent(node, "placement", apiKey.getPlacement());
        } else if (authentication instanceof BasicAuthenticationSpec basic) {
            putIfPresent(node, "username", basic.getUsername());
            putIfPresent(node, "password", toText(basic.getPassword()));
        } else if (authentication instanceof DigestAuthenticationSpec digest) {
            putIfPresent(node, "username", digest.getUsername());
            putIfPresent(node, "password", toText(digest.getPassword()));
        }
        return node;
    }

    /**
     * The {@code in: path} parameters in effect below a level: the broader ones, each replaced by
     * a declaration of the same name at this level, as the engine does (#909).
     */
    private static Map<String, InputParameterSpec> broaderPathParameters(
            Map<String, InputParameterSpec> broader, List<InputParameterSpec> params) {
        Map<String, InputParameterSpec> result = new HashMap<>(broader);
        if (params != null) {
            for (InputParameterSpec param : params) {
                if ("path".equalsIgnoreCase(param.getIn())) {
                    result.put(param.getName(), param);
                }
            }
        }
        return result;
    }

    /** The preconditions a consumed header input must send on a write unless optional. */
    private static final Set<String> PRECONDITION_HEADERS = Set.of("if-match", "if-none-match",
            "if-unmodified-since", "if-range");

    private static boolean isPreconditionHeader(InputParameterSpec param) {
        String name = param.getWireName() != null && !param.getWireName().isBlank()
                ? param.getWireName() : param.getName();
        return "header".equalsIgnoreCase(param.getIn()) && name != null
                && PRECONDITION_HEADERS.contains(name.toLowerCase(Locale.ROOT));
    }

    private static void putInputParameters(ObjectNode parent, List<InputParameterSpec> params,
            boolean queryParameterList, Map<String, InputParameterSpec> broaderPath) {
        if (params == null || params.isEmpty()) {
            return;
        }
        ObjectNode inputs = NODES.objectNode();
        ArrayNode queryNames = NODES.arrayNode();
        for (InputParameterSpec param : params) {
            if (isLocationOnlyPathParameter(param)
                    && !overridesBroaderPathValue(param, broaderPath)) {
                continue;
            }
            if (queryParameterList && isLocationOnlyQueryParameter(param)) {
                queryNames.add(param.getName());
                continue;
            }
            ObjectNode input = NODES.objectNode();
            putIfPresent(input, "in", param.getIn());
            putIfPresent(input, "value", param.getValue());
            putIfPresent(input, "wireName", param.getWireName());
            putIfPresent(input, "style", param.getStyle());
            if (param.getExplode() != null) {
                input.put("explode", param.getExplode());
            }
            // A precondition header input is required unless it says otherwise (#1001): an
            // optional one in the OpenAPI document must stay optional once imported
            if (isPreconditionHeader(param) && !param.isRequiredOrDefault(true)) {
                input.put("required", false);
            }
            inputs.set(param.getName(), input);
        }
        if (!inputs.isEmpty()) {
            parent.set("inputParameters", inputs);
        }
        if (!queryNames.isEmpty()) {
            parent.set("queryParameters", queryNames);
        }
    }

    /**
     * An {@code in: query} parameter that sets none of the fields this writer keeps
     * ({@code value}, {@code wireName}, {@code style}, {@code explode}) only says "send the call
     * parameter of this name in the query", which the {@code queryParameters} list says in one
     * word (#987).
     */
    static boolean isLocationOnlyQueryParameter(InputParameterSpec param) {
        return "query".equalsIgnoreCase(param.getIn()) && param.getValue() == null
                && param.getWireName() == null && param.getStyle() == null
                && param.getExplode() == null;
    }

    /**
     * A {@code {{name}}} variable of the resource path takes the call parameter of the same name
     * (#978), so an {@code in: path} parameter without a {@code value} says nothing the path does
     * not already say. {@code wireName}, {@code style} and {@code explode} only apply to a query
     * parameter.
     */
    static boolean isLocationOnlyPathParameter(InputParameterSpec param) {
        return "path".equalsIgnoreCase(param.getIn()) && param.getValue() == null;
    }

    /**
     * A location-only {@code in: path} parameter still says something when a broader level sets a
     * {@code value} for the same name: it replaces that value with the call parameter, so it must
     * be written.
     */
    private static boolean overridesBroaderPathValue(InputParameterSpec param,
            Map<String, InputParameterSpec> broaderPath) {
        InputParameterSpec broader = broaderPath.get(param.getName());
        return broader != null && broader.getValue() != null;
    }

    private static void putTags(ObjectNode parent, List<String> tags) {
        if (tags != null && !tags.isEmpty()) {
            tags.forEach(parent.putArray("tags")::add);
        }
    }

    private static void putIfPresent(ObjectNode node, String field, String value) {
        if (value != null) {
            node.put(field, value);
        }
    }

    private static String toText(char[] value) {
        return value != null ? new String(value) : null;
    }

}
