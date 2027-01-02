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

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import com.networknt.schema.Error;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import io.ikanos.engine.util.Resolver;
import io.ikanos.spec.OutputParameterSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.StepOutputMappingSpec;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * Whatever an upstream answers, the structured content of a tool must match the
 * {@code outputSchema} the tool advertises (#1662). {@code call-tool} relies on it: unlike a direct
 * {@code tools/call}, its results are not checked by the MCP SDK.
 *
 * <p>Random declarations are applied to random documents, from a fixed seed.</p>
 */
class McpToolOutputSchemaConformanceTest {

    private static final int PAIRS = 1500;
    private static final int MAX_DEPTH = 3;
    private static final String[] NAMES = {"a", "b", "c", "d"};
    private static final String[] TYPES =
            {"string", "number", "boolean", "object", "array", "integer", "Number", null};
    private static final ObjectMapper JSON = IkanosMappers.json();
    /** Reads the mapped output as {@code ToolHandler.structuredContentFor} does. */
    private static final ObjectMapper EXACT_JSON = IkanosMappers.jsonBuilder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();

    /**
     * Not the SDK's validator: it caches schemas by {@code hashCode} (java-sdk #1328), so among
     * this many it would check some values against the schema of another pair.
     */
    private static final SchemaRegistry SCHEMAS =
            SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12);

    private final Random random = new Random(1662);
    private final Map<String, String> mismatches = new TreeMap<>();

    @Test
    void callOutputShouldMatchItsSchemaWhateverTheUpstreamAnswers() throws Exception {
        for (int i = 0; i < PAIRS; i++) {
            OutputParameterSpec root = new OutputParameterSpec(null, "object", null, null);
            root.getProperties().addAll(parameters(1, true));
            JsonNode upstream = document(0);

            check(McpToolOutputSchema.forCall(List.of(root)),
                    Resolver.resolveExposedOutputMappings(root, upstream, JSON, Map.of()), upstream);
        }
        assertTrue(mismatches.isEmpty(), mismatches.size() + " mismatches: " + mismatches);
    }

    @Test
    void stepsOutputShouldMatchItsSchemaWhateverTheStepsAnswer() throws Exception {
        List<StepOutputMappingSpec> mappings = List.of(new StepOutputMappingSpec());
        for (int i = 0; i < PAIRS; i++) {
            List<OutputParameterSpec> parameters = parameters(1, false);
            ObjectNode assembled = object(0);

            check(McpToolOutputSchema.forSteps(parameters, mappings),
                    Resolver.shapeStepOutput(parameters, assembled, JSON), assembled);
        }
        assertTrue(mismatches.isEmpty(), mismatches.size() + " mismatches: " + mismatches);
    }

    private void check(Map<String, Object> schema, JsonNode mapped, JsonNode source) {
        Map<String, Object> structured = EXACT_JSON.convertValue(
                EXACT_JSON.readTree(JSON.writeValueAsString(mapped)),
                new TypeReference<Map<String, Object>>() {});
        List<Error> errors = SCHEMAS.getSchema(JSON.<JsonNode>valueToTree(schema))
                .validate(EXACT_JSON.<JsonNode>valueToTree(structured));
        if (!errors.isEmpty() && mismatches.size() < 5) {
            mismatches.put(errors.toString(), schema + " <- " + source);
        }
    }

    private List<OutputParameterSpec> parameters(int depth, boolean mapped) {
        List<OutputParameterSpec> parameters = new ArrayList<>();
        for (String name : NAMES) {
            if (parameters.isEmpty() || random.nextBoolean()) {
                parameters.add(parameter(name, depth, mapped));
            }
        }
        return parameters;
    }

    private OutputParameterSpec parameter(String name, int depth, boolean mapped) {
        String type = TYPES[random.nextInt(TYPES.length)];
        OutputParameterSpec parameter =
                new OutputParameterSpec(name, type, null, mapped ? mapping() : null);
        if (mapped && random.nextInt(12) == 0) {
            parameter.setValue("fixed");
        }
        if (depth < MAX_DEPTH && "array".equals(type) && random.nextInt(4) != 0) {
            parameter.setItems(parameter(null, depth + 1, mapped));
        }
        if (depth < MAX_DEPTH && "object".equals(type)) {
            if (mapped && random.nextInt(3) == 0) {
                parameter.setValues(parameter(null, depth + 1, mapped));
            } else if (random.nextInt(4) != 0) {
                parameter.getProperties().addAll(parameters(depth + 1, mapped));
            }
        }
        return parameter;
    }

    private String mapping() {
        return switch (random.nextInt(8)) {
            case 0 -> null;
            case 1 -> "$";
            case 2 -> "$.a.b";
            case 3 -> "$.missing";
            default -> "$." + NAMES[random.nextInt(NAMES.length)];
        };
    }

    private JsonNode document(int depth) {
        int kind = random.nextInt(depth == 0 ? 20 : 12);
        if (depth >= MAX_DEPTH || kind < 7) {
            return leaf();
        }
        if (kind < 9) {
            ArrayNode array = JSON.createArrayNode();
            for (int i = random.nextInt(4); i > 0; i--) {
                array.add(document(depth + 1));
            }
            return array;
        }
        return object(depth);
    }

    private ObjectNode object(int depth) {
        ObjectNode object = JSON.createObjectNode();
        for (String name : NAMES) {
            if (random.nextInt(4) != 0) {
                object.set(name, document(depth + 1));
            }
        }
        return object;
    }

    /** Values a JSON document holds, and those a script or a binary format can add. */
    private JsonNode leaf() {
        JsonNodeFactory nodes = JsonNodeFactory.instance;
        return switch (random.nextInt(16)) {
            case 0 -> nodes.nullNode();
            case 1 -> nodes.booleanNode(random.nextBoolean());
            case 2 -> nodes.numberNode(random.nextInt());
            case 3 -> nodes.numberNode(random.nextDouble() * 1e6);
            case 4 -> JSON.readTree("123456789012345678901234567890");
            case 5 -> JSON.readTree("1e400");
            case 6 -> nodes.numberNode(Double.NaN);
            case 7 -> nodes.stringNode("-1e400");
            case 8 -> nodes.stringNode("NaN");
            case 9 -> nodes.stringNode(" 42.50 ");
            case 10 -> nodes.stringNode("0x1F");
            case 11 -> nodes.stringNode("TRUE");
            case 12 -> nodes.stringNode("");
            case 13 -> nodes.stringNode("{\"a\":1}");
            case 14 -> nodes.binaryNode(new byte[] {1, 2, 3});
            default -> nodes.stringNode("text");
        };
    }
}
