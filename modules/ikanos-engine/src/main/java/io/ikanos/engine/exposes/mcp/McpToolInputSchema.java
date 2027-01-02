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
package io.ikanos.engine.exposes.mcp;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.ikanos.engine.exposes.mcp.files.McpFiles;
import io.ikanos.validation.BinarySize;
import io.ikanos.validation.InputDefaults;
import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.ObjectMapper;

/**
 * Builds the JSON Schema advertised as a tool's {@code inputSchema} in {@code tools/list} from its
 * declared input parameters.
 */
final class McpToolInputSchema {

    private static final ObjectMapper JSON = IkanosMappers.json();

    private McpToolInputSchema() {}

    static Map<String, Object> forParameters(List<InputParameterSpec> inputParams) {
        Map<String, Object> schemaProperties = new LinkedHashMap<>();
        List<String> required = new ArrayList<>();

        if (inputParams != null) {
            for (InputParameterSpec param : inputParams) {
                Map<String, Object> property = propertySchema(param);
                // A default applies to a whole argument only (#979), so it is advertised at
                // this level and never inside items or properties.
                if (param.getDefaultValue() != null) {
                    property.put("default", JSON.treeToValue(param.getDefaultValue(),
                            Object.class));
                }
                schemaProperties.put(param.getName(), property);
                if (param.isRequired()) {
                    required.add(param.getName());
                }
            }
        }

        // Keys are only emitted when present, so a tool without parameters stays {"type":"object"}.
        Map<String, Object> inputSchema = new LinkedHashMap<>();
        inputSchema.put("type", "object");
        if (!schemaProperties.isEmpty()) {
            inputSchema.put("properties", schemaProperties);
        }
        if (!required.isEmpty()) {
            inputSchema.put("required", required);
        }
        return inputSchema;
    }

    /**
     * Leaves out the optional inputs a caller passed as {@code null}: an advertised input has one
     * type, so the check against the schema would refuse a {@code null} that means "not given",
     * before the input's {@code default} applies (#1663). A {@code null} for a required input, or
     * for a property the schema does not declare, stays.
     *
     * @param inputSchema a tool's advertised {@code inputSchema}
     * @param arguments the caller's arguments, never {@code null}
     * @return {@code arguments} itself when nothing is left out, else a copy
     */
    static Map<String, Object> withoutOptionalNulls(Map<String, Object> inputSchema,
            Map<String, Object> arguments) {
        if (!(inputSchema.get("properties") instanceof Map<?, ?> properties)) {
            return arguments;
        }
        Collection<?> required = inputSchema.get("required") instanceof Collection<?> names
                ? names : List.of();
        Map<String, Object> kept = new LinkedHashMap<>(arguments);
        kept.entrySet().removeIf(argument -> argument.getValue() == null
                && properties.containsKey(argument.getKey())
                && !required.contains(argument.getKey()));
        return kept.size() == arguments.size() ? arguments : kept;
    }

    static Map<String, Object> propertySchema(InputParameterSpec param) {
        if (param.isFile()) {
            // Files extension (experimental): the draft's file object, marked x-mcp-file
            return McpFiles.fileInputSchema(param.getDescription(), param.getAccept(),
                    param.getMaxSize() != null ? BinarySize.parse(param.getMaxSize()) : null);
        }
        Map<String, Object> property = new LinkedHashMap<>();
        String type = param.getType() != null ? param.getType() : "string";
        property.put("type", type);
        if (param.getDescription() != null) {
            property.put("description", param.getDescription());
        }
        if (!param.getEnumeration().isEmpty()) {
            property.put("enum", param.typedEnumeration());
        }
        if (!param.getExamples().isEmpty()) {
            List<Object> values = new ArrayList<>();
            for (String value : param.getExamples()) {
                values.add(InputDefaults.typedExampleValue(type, value));
            }
            property.put("examples", values);
        }
        if (param.getFormat() != null) {
            property.put("format", param.getFormat());
        }
        if (param.getMinimum() != null) {
            property.put("minimum", param.getMinimum());
        }
        if (param.getMaximum() != null) {
            property.put("maximum", param.getMaximum());
        }
        if (param.getItems() != null) {
            property.put("items", propertySchema(param.getItems()));
        }
        if (!param.getProperties().isEmpty()) {
            Map<String, Object> properties = new LinkedHashMap<>();
            for (InputParameterSpec child : param.getProperties()) {
                properties.put(child.getName(), propertySchema(child));
            }
            property.put("properties", properties);
        }
        // Object-level list of required property names (`requiredProperties` on a tool parameter,
        // `required` inside a nested schema). The parameter-level boolean is handled by the caller.
        if (!param.getRequired().isEmpty()) {
            property.put("required", new ArrayList<>(param.getRequired()));
        }
        if (param.getAdditionalProperties() != null) {
            property.put("additionalProperties", param.getAdditionalProperties());
        }
        return property;
    }
}
