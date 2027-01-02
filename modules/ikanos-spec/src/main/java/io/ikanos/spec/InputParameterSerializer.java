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
package io.ikanos.spec;

import java.math.BigDecimal;
import java.math.BigInteger;
import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.node.ArrayNode;

/**
 * Custom serializer for InputParameterSpec that converts nested structure definitions back to
 * YAML-compatible format.
 */
public class InputParameterSerializer extends ValueSerializer<InputParameterSpec> {

    @Override
    public void serialize(InputParameterSpec spec, JsonGenerator gen, SerializationContext provider) {
        if (spec == null) {
            gen.writeNull();
            return;
        }

        ObjectNode node = JsonNodeFactory.instance.objectNode();
        serializeSpec(spec, node);
        gen.writeTree(node);
    }

    /**
     * Serialize a single InputParameterSpec into an ObjectNode.
     */
    private void serializeSpec(InputParameterSpec spec, ObjectNode node) {
        // Write scalar string fields
        if (spec.getName() != null) {
            node.put("name", spec.getName());
        }

        if (spec.getType() != null) {
            node.put("type", spec.getType());
        }

        if (spec.getIn() != null) {
            node.put("in", spec.getIn());
        }

        if (spec.getTemplate() != null) {
            node.put("template", spec.getTemplate());
        }

        if (spec.getConstant() != null) {
            node.put("const", spec.getConstant());
        }

        if (spec.getValue() != null) {
            node.put("value", spec.getValue());
        }

        if (spec.getWireName() != null) {
            node.put("wireName", spec.getWireName());
        }

        if (spec.getSqlType() != null) {
            node.put("sqlType", spec.getSqlType());
        }

        if (spec.getPosition() != null) {
            node.put("position", spec.getPosition());
        }

        if (spec.getStyle() != null) {
            node.put("style", spec.getStyle());
        }

        if (spec.getExplode() != null) {
            node.put("explode", spec.getExplode());
        }

        if (spec.getSelector() != null) {
            node.put("selector", spec.getSelector());
        }

        if (spec.getDescription() != null) {
            node.put("description", spec.getDescription());
        }

        if (spec.getSchema() != null) {
            node.put("schema", spec.getSchema());
        }

        // Kept so that a copy (imports deep-copy through the serializers) is still rejected.
        if (spec.getJsonSchemaRef() != null) {
            node.put("$ref", spec.getJsonSchemaRef());
        }

        // Write numeric fields
        if (spec.getPrecision() != null) {
            node.put("precision", spec.getPrecision());
        }

        if (spec.getScale() != null) {
            node.put("scale", spec.getScale());
        }

        if (spec.getMaxLength() != null) {
            writeMaxLength(spec, node);
        }

        // Write content fields
        if (spec.getContentEncoding() != null) {
            node.put("contentEncoding", spec.getContentEncoding());
        }

        if (spec.getContentCompression() != null) {
            node.put("contentCompression", spec.getContentCompression());
        }

        if (spec.getContentMediaType() != null) {
            node.put("contentMediaType", spec.getContentMediaType());
        }

        // Serialize enumeration array
        if (!spec.getEnumeration().isEmpty()) {
            ArrayNode enumArray = node.putArray("enum");
            for (String val : spec.getEnumeration()) {
                enumArray.add(val);
            }
        }

        writeSchemaHints(spec, node);

        writeRequired(spec, node);

        // Serialize examples array
        if (!spec.getExamples().isEmpty()) {
            ArrayNode examplesArray = node.putArray("examples");
            for (String val : spec.getExamples()) {
                examplesArray.add(val);
            }
        }

        // Serialize tuple array
        if (!spec.getTuple().isEmpty()) {
            ArrayNode tupleArray = node.putArray("tuple");
            for (String val : spec.getTuple()) {
                tupleArray.add(val);
            }
        }

        // Serialize nested items
        if (spec.getItems() != null) {
            ObjectNode itemsArray = node.putArray("items").addObject();
            serializeSpec(spec.getItems(), itemsArray);
        }

        // Serialize nested values
        if (spec.getValues() != null) {
            ObjectNode valuesNode = node.putObject("values");
            serializeSpec(spec.getValues(), valuesNode);
        }

        // Serialize properties as map (reverse of deserialization)
        if (!spec.getProperties().isEmpty()) {
            ObjectNode propertiesNode = node.putObject("properties");
            for (InputParameterSpec prop : spec.getProperties()) {
                String propName = prop.getName();
                if (propName != null) {
                    ObjectNode propNode = propertiesNode.putObject(propName);
                    // Don't write the name again in the property (it's the key)
                    serializeSpecWithoutName(prop, propNode);
                }
            }
        }
    }

    /**
     * Serialize a spec without writing its name field (used for properties).
     */
    private void serializeSpecWithoutName(InputParameterSpec spec, ObjectNode node) {
        // Skip name since it's the key in the properties map

        if (spec.getType() != null) {
            node.put("type", spec.getType());
        }

        if (spec.getIn() != null) {
            node.put("in", spec.getIn());
        }

        if (spec.getTemplate() != null) {
            node.put("template", spec.getTemplate());
        }

        if (spec.getConstant() != null) {
            node.put("const", spec.getConstant());
        }

        if (spec.getValue() != null) {
            node.put("value", spec.getValue());
        }

        if (spec.getSelector() != null) {
            node.put("selector", spec.getSelector());
        }

        if (spec.getDescription() != null) {
            node.put("description", spec.getDescription());
        }

        if (spec.getSchema() != null) {
            node.put("schema", spec.getSchema());
        }

        // Kept so that a copy (imports deep-copy through the serializers) is still rejected.
        if (spec.getJsonSchemaRef() != null) {
            node.put("$ref", spec.getJsonSchemaRef());
        }

        if (spec.getPrecision() != null) {
            node.put("precision", spec.getPrecision());
        }

        if (spec.getScale() != null) {
            node.put("scale", spec.getScale());
        }

        if (spec.getMaxLength() != null) {
            writeMaxLength(spec, node);
        }

        if (spec.getContentEncoding() != null) {
            node.put("contentEncoding", spec.getContentEncoding());
        }

        if (spec.getContentCompression() != null) {
            node.put("contentCompression", spec.getContentCompression());
        }

        if (spec.getContentMediaType() != null) {
            node.put("contentMediaType", spec.getContentMediaType());
        }

        if (!spec.getEnumeration().isEmpty()) {
            ArrayNode enumArray = node.putArray("enum");
            for (String val : spec.getEnumeration()) {
                enumArray.add(val);
            }
        }

        writeSchemaHints(spec, node);

        writeRequired(spec, node);

        if (!spec.getExamples().isEmpty()) {
            ArrayNode examplesArray = node.putArray("examples");
            for (String val : spec.getExamples()) {
                examplesArray.add(val);
            }
        }

        if (!spec.getTuple().isEmpty()) {
            ArrayNode tupleArray = node.putArray("tuple");
            for (String val : spec.getTuple()) {
                tupleArray.add(val);
            }
        }

        if (spec.getItems() != null) {
            ObjectNode itemsArray = node.putArray("items").addObject();
            serializeSpec(spec.getItems(), itemsArray);
        }

        if (spec.getValues() != null) {
            ObjectNode valuesNode = node.putObject("values");
            serializeSpec(spec.getValues(), valuesNode);
        }

        if (!spec.getProperties().isEmpty()) {
            ObjectNode propertiesNode = node.putObject("properties");
            for (InputParameterSpec prop : spec.getProperties()) {
                String propName = prop.getName();
                if (propName != null) {
                    ObjectNode propNode = propertiesNode.putObject(propName);
                    serializeSpecWithoutName(prop, propNode);
                }
            }
        }
    }

    /**
     * Write the {@code required} flag whenever the parameter declares it, so that a parameter read
     * back from this output keeps it (an import deep-copies its entry through YAML, and an
     * undeclared flag reads back as the MCP default, {@code false}). Write the required-property
     * list as {@code required} when no flag is declared (a nested schema), or as
     * {@code requiredProperties} next to the flag, since one key cannot hold both.
     */
    private void writeRequired(InputParameterSpec spec, ObjectNode node) {
        boolean declaredTrue = spec.isRequiredOrDefault(false);
        boolean declaredFalse = !spec.isRequiredOrDefault(true);
        boolean declared = declaredTrue || declaredFalse;
        if (declared) {
            node.put("required", declaredTrue);
        }
        if (spec.getRequired().isEmpty()) {
            return;
        }
        ArrayNode requiredArray = node.putArray(declared ? "requiredProperties" : "required");
        for (String val : spec.getRequired()) {
            requiredArray.add(val);
        }
    }

    /** Write {@code maxLength} as the whole number the schema asks for, or as its text. */
    private void writeMaxLength(InputParameterSpec spec, ObjectNode node) {
        Integer maxLength = spec.maxLengthAsInteger();
        if (maxLength != null) {
            node.put("maxLength", maxLength);
        } else {
            node.put("maxLength", spec.getMaxLength());
        }
    }

    /**
     * Write the MCP tool input schema hints ({@code format}, {@code minimum}, {@code maximum},
     * {@code minLength}, {@code pattern}, {@code additionalProperties}) and the input
     * {@code default}, with its JSON type.
     */
    private void writeSchemaHints(InputParameterSpec spec, ObjectNode node) {
        if (spec.getFormat() != null) {
            node.put("format", spec.getFormat());
        }
        if (spec.getMinimum() != null) {
            node.set("minimum", numberNode(spec.getMinimum()));
        }
        if (spec.getMaximum() != null) {
            node.set("maximum", numberNode(spec.getMaximum()));
        }
        if (spec.getMinLength() != null) {
            node.put("minLength", spec.getMinLength());
        }
        if (spec.getPattern() != null) {
            node.put("pattern", spec.getPattern());
        }
        if (spec.getAdditionalProperties() != null) {
            node.put("additionalProperties", spec.getAdditionalProperties());
        }
        if (!spec.getAccept().isEmpty()) {
            ArrayNode acceptArray = node.putArray("accept");
            spec.getAccept().forEach(acceptArray::add);
        }
        if (spec.getMaxSize() != null) {
            node.put("maxSize", spec.getMaxSize());
        }
        if (spec.getDefaultValue() != null) {
            node.set("default", spec.getDefaultValue().deepCopy());
        }
    }

    private static JsonNode numberNode(Number value) {
        if (value instanceof BigDecimal decimal) {
            return JsonNodeFactory.instance.numberNode(decimal);
        }
        if (value instanceof BigInteger integer) {
            return JsonNodeFactory.instance.numberNode(integer);
        }
        if (value instanceof Double || value instanceof Float) {
            return JsonNodeFactory.instance.numberNode(value.doubleValue());
        }
        return JsonNodeFactory.instance.numberNode(value.longValue());
    }

}
