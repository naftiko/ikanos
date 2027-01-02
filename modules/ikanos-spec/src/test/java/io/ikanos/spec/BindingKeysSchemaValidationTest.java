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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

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

/** The schema of a bind variable with a default (#1405). */
class BindingKeysSchemaValidationTest {

    private static Schema schema;

    @BeforeAll
    static void loadSchema() throws Exception {
        try (InputStream in = BindingKeysSchemaValidationTest.class.getClassLoader()
                .getResourceAsStream("schemas/ikanos-schema.json")) {
            assertNotNull(in, "schemas/ikanos-schema.json must be on the test classpath");
            schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                    .getSchema(IkanosMappers.json().readTree(in));
        }
    }

    private static List<Error> validate(String value) throws Exception {
        return schema.validate(IkanosMappers.yaml().readTree("""
                ikanos: "%s"
                info:
                  title: "Schema test"
                  description: "Schema test"
                capability:
                  binds:
                    - namespace: env
                      keys:
                        API_URL: %s
                  exposes:
                    - type: rest
                      address: localhost
                      port: 3001
                      namespace: api
                      resources:
                        ping:
                          path: /ping
                          operations:
                            ping:
                              method: GET
                              outputParameters:
                                status: { type: string, value: ok }
                """.formatted(VersionHelper.getSchemaVersion(), value)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"API_URL", "{ key: API_URL, default: \"https://api.example.com\" }",
            "{ key: PORT, default: 8080 }", "{ key: SUFFIX, default: \"\" }"})
    void aKeyWithOrWithoutADefaultShouldBeAccepted(String key) throws Exception {
        assertEquals(List.of(), validate(key));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{ default: x }", "{ key: API_URL }", "{ key: A, default: null }",
            "{ key: A, default: 1.10 }", "{ key: A, default: x, other: y }"})
    void anIncompleteOrUnknownFormShouldBeRefused(String key) throws Exception {
        assertFalse(validate(key).isEmpty(), key);
    }
}
