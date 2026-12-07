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
package io.ikanos.spec.aggregates;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.util.List;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;

import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.dataformat.yaml.YAMLMapper;

/**
 * Validates the {@code requestKey} of an {@code elicit} step (#1306): a key a client may expect,
 * such as {@code user_name}, but never one with {@code /} or {@code @}, so it never collides with
 * a path key or a task's round-qualified key.
 */
class ElicitRequestKeySchemaValidationTest {

    private static final YAMLMapper YAML = IkanosMappers.yaml();
    private static final ObjectMapper JSON = IkanosMappers.json();
    private static Schema schema;

    @BeforeAll
    static void loadSchema() throws Exception {
        try (InputStream in = ElicitRequestKeySchemaValidationTest.class.getClassLoader()
                .getResourceAsStream("schemas/ikanos-schema.json")) {
            assertNotNull(in, "schemas/ikanos-schema.json must be on the test classpath");
            schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                    .getSchema(JSON.readTree(in));
        }
    }

    private static List<Error> validate(String requestKey) throws Exception {
        String yaml = """
                ikanos: "%s"
                info:
                  title: "Elicit request key"
                  description: "elicit requestKey test"
                capability:
                  exposes:
                  - type: mcp
                    address: localhost
                    port: 9315
                    namespace: crew-desk
                    description: Crew desk
                    tools:
                      greet:
                        description: Ask for a name
                        steps:
                          - name: user-name
                            type: elicit
                            requestKey: %s
                            fields:
                              name:
                                type: string
                """.formatted(VersionHelper.getSchemaVersion(), requestKey);
        return schema.validate(YAML.readTree(yaml));
    }

    @ParameterizedTest
    @ValueSource(strings = {"user_name", "userName", "_confirm", "crew.confirm-2"})
    void schemaShouldAcceptRequestKey(String requestKey) throws Exception {
        List<Error> errors = validate(requestKey);
        assertTrue(errors.isEmpty(),
                "Expected no errors for " + requestKey + ", got: " + errors);
    }

    @ParameterizedTest
    @ValueSource(strings = {"steps/user-name", "user_name@2", "'2fa'", "'-name'", "''",
            "'user name'"})
    void schemaShouldRejectRequestKey(String requestKey) throws Exception {
        assertFalse(validate(requestKey).isEmpty(), requestKey + " must be rejected");
    }
}
