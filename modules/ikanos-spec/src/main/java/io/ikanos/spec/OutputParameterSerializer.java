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

import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.node.ArrayNode;

/**
 * Custom serializer for OutputParameterSpec that converts nested structure definitions back to
 * YAML-compatible format.
 */
public class OutputParameterSerializer extends ValueSerializer<OutputParameterSpec> {

    @Override
    public void serialize(OutputParameterSpec spec, JsonGenerator gen, SerializationContext provider) {
        if (spec == null) {
            gen.writeNull();
            return;
        }

        ObjectNode node = JsonNodeFactory.instance.objectNode();
        serializeSpec(spec, node);
        gen.writeTree(node);
    }

    /**
     * Serialize a single OutputParameterSpec into an ObjectNode.
     */
    private void serializeSpec(OutputParameterSpec spec, ObjectNode node) {
        // Write scalar string fields
        if (spec.getName() != null) {
            node.put("name", spec.getName());
        }

        if (spec.getType() != null) {
            node.put("type", spec.getType());
        }

        // Beside `schema`, the siblings below hold `mapping` as declared: writing it as `value`
        // would add a key that the definitions expander rejects beside `schema` on the copy.
        if (spec.getMapping() != null && spec.getSchema() == null) {
            // Spec alignment:
            // - ConsumedOutputParameter (named) uses "value"
            // - Mapped output parameters use "mapping"
            if (spec.getName() != null && !spec.getName().isBlank()) {
                node.put("value", spec.getMapping());
            } else {
                node.put("mapping", spec.getMapping());
            }
        }

        // Static runtime value (MappedOutputParameter, or a named mock output). A named
        // parameter writes its mapping as "value" above: one key cannot hold both.
        if (spec.getValueNode() != null && !node.has("value")) {
            node.set("value", spec.getValueNode());
        }

        if (spec.getConstant() != null) {
            node.put("const", spec.getConstant());
        }

        if (spec.getSelector() != null) {
            node.put("selector", spec.getSelector());
        }

        if (spec.getDescription() != null) {
            node.put("description", spec.getDescription());
        }

        if (spec.getSchema() != null) {
            node.put("schema", spec.getSchema());
            // Kept so that a copy (imports deep-copy through the serializers) is still rejected.
            spec.getSchemaSiblings().forEach(node::set);
        }

        // Beside `schema`, the siblings above already hold them as declared
        if (spec.getSelect() != null && !node.has("select")) {
            node.put("select", spec.getSelect());
        }

        if (!spec.getMappings().isEmpty() && !node.has("mappings")) {
            ObjectNode mappings = node.putObject("mappings");
            spec.getMappings().forEach(mappings::put);
        }
        if (!spec.getMappingSets().isEmpty() && !node.has("mappingSets")) {
            ArrayNode sets = node.putArray("mappingSets");
            spec.getMappingSets().forEach(sets::add);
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
            node.put("maxLength", spec.getMaxLength());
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

        // Serialize required array
        if (!spec.getRequired().isEmpty()) {
            ArrayNode requiredArray = node.putArray("required");
            for (String val : spec.getRequired()) {
                requiredArray.add(val);
            }
        }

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
            for (OutputParameterSpec prop : spec.getProperties()) {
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
    private void serializeSpecWithoutName(OutputParameterSpec spec, ObjectNode node) {
        // Skip name since it's the key in the properties map

        if (spec.getType() != null) {
            node.put("type", spec.getType());
        }

        if (spec.getMapping() != null) {
            node.put("mapping", spec.getMapping());
        }

        if (spec.getValueNode() != null) {
            node.set("value", spec.getValueNode());
        }

        if (spec.getConstant() != null) {
            node.put("const", spec.getConstant());
        }

        if (spec.getSelector() != null) {
            node.put("selector", spec.getSelector());
        }

        if (spec.getDescription() != null) {
            node.put("description", spec.getDescription());
        }

        if (spec.getSchema() != null) {
            node.put("schema", spec.getSchema());
            // Kept so that a copy (imports deep-copy through the serializers) is still rejected.
            spec.getSchemaSiblings().forEach(node::set);
        }

        // Beside `schema`, the siblings above already hold them as declared
        if (spec.getSelect() != null && !node.has("select")) {
            node.put("select", spec.getSelect());
        }

        if (!spec.getMappings().isEmpty() && !node.has("mappings")) {
            ObjectNode mappings = node.putObject("mappings");
            spec.getMappings().forEach(mappings::put);
        }
        if (!spec.getMappingSets().isEmpty() && !node.has("mappingSets")) {
            ArrayNode sets = node.putArray("mappingSets");
            spec.getMappingSets().forEach(sets::add);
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
            node.put("maxLength", spec.getMaxLength());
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

        if (!spec.getRequired().isEmpty()) {
            ArrayNode requiredArray = node.putArray("required");
            for (String val : spec.getRequired()) {
                requiredArray.add(val);
            }
        }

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
            for (OutputParameterSpec prop : spec.getProperties()) {
                String propName = prop.getName();
                if (propName != null) {
                    ObjectNode propNode = propertiesNode.putObject(propName);
                    serializeSpecWithoutName(prop, propNode);
                }
            }
        }
    }

}
