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
package io.ikanos.spec.exposes.mcp;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.io.InputStream;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.dataformat.yaml.YAMLMapper;
import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SpecificationVersion;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.IkanosMetaSchemaFactory;
import io.ikanos.spec.util.VersionHelper;

/**
 * An MCP resource that exposes an aggregate flow with {@code ref:} (#1342), in the Ikanos schema.
 */
class McpResourceRefSchemaValidationTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();
    private static final YAMLMapper YAML_MAPPER = IkanosMappers.yaml();
    private static Schema schema;

    @BeforeAll
    static void loadSchema() throws Exception {
        InputStream schemaStream = McpResourceRefSchemaValidationTest.class.getClassLoader()
                .getResourceAsStream("schemas/ikanos-schema.json");
        JsonNode schemaNode = IkanosMappers.json().readTree(schemaStream);
        schema = IkanosMetaSchemaFactory.getInstance(SpecificationVersion.DRAFT_2020_12)
                .getSchema(schemaNode);
    }

    @Test
    void schemaShouldAcceptARefResourceWithoutADescription() throws Exception {
        assertValid(resource(""));
    }

    @Test
    void schemaShouldAcceptARefResourceWithMappedOutputs() throws Exception {
        assertValid(resource("""
                outputParameters:
                  - type: string
                    mapping: "$.name"
                with:
                  region: "eu"
                description: "Order, by number"
                """));
    }

    @ParameterizedTest
    @ValueSource(strings = {"call: \"shop-api.get-order\"", "location: \"file:///tmp/orders\"",
            "steps: [{name: get, type: call, what: \"shop-api.get-order\"}]",
            "mappings: [{target: name, value: \"$.name\"}]"})
    void schemaShouldRejectRefNextToAnotherSource(String line) throws Exception {
        assertInvalid(resource(line));
    }

    @Test
    void schemaShouldStillRequireADescriptionWithoutRef() throws Exception {
        assertInvalid("""
                ikanos: "%s"
                capability:
                  exposes:
                  - type: mcp
                    port: 8080
                    namespace: shop
                    tools:
                      hello:
                        description: "Say hello"
                        outputParameters:
                          msg:
                            type: string
                            value: "hi"
                    resources:
                      order:
                        title: "Order"
                        uri: "orders://{id}"
                        call: "shop-api.get-order"
                """.formatted(IKANOS));
    }

    private static String resource(String extra) {
        return """
                ikanos: "%s"
                capability:
                  exposes:
                  - type: mcp
                    port: 8080
                    namespace: shop
                    tools:
                      hello:
                        description: "Say hello"
                        outputParameters:
                          msg:
                            type: string
                            value: "hi"
                    resources:
                      order:
                        title: "Order"
                        uri: "orders://{id}"
                        ref: "orders.get-order"
                %s
                """.formatted(IKANOS, extra.indent(8).stripTrailing());
    }

    private static void assertValid(String yaml) throws Exception {
        List<Error> errors = schema.validate(YAML_MAPPER.readTree(yaml));
        assertTrue(errors.isEmpty(), "Expected valid capability, got:\n" + errors + "\n" + yaml);
    }

    private static void assertInvalid(String yaml) throws Exception {
        List<Error> errors = schema.validate(YAML_MAPPER.readTree(yaml));
        assertFalse(errors.isEmpty(), "Expected schema errors for:\n" + yaml);
    }
}
