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
package io.ikanos.spec.exposes;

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

/** The schema of a port written as a number or as one placeholder (#1646). */
class ExposedPortSchemaValidationTest {

    private static Schema schema;

    @BeforeAll
    static void loadSchema() throws Exception {
        try (InputStream in = ExposedPortSchemaValidationTest.class.getClassLoader()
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
                  exposes:
                    - type: rest
                      address: localhost
                      port: %s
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
    @ValueSource(strings = {"3001", "\"{{PORT}}\"", "\"{{env.PORT}}\""})
    void aNumberOrOnePlaceholderShouldBeAccepted(String port) throws Exception {
        assertEquals(List.of(), validate(port));
    }

    @ParameterizedTest
    @ValueSource(strings = {"mcp", "control"})
    void theOtherAdaptersShouldTakeAPlaceholderToo(String type) throws Exception {
        String rest = "mcp".equals(type) ? """

                      namespace: tools
                      tools:
                        ping:
                          description: Ping
                          outputParameters:
                            status: { type: string, value: ok }
                """ : "";
        List<Error> accepted = validateAdapter(type, "\"{{PORT}}\"", rest);
        List<Error> refused = validateAdapter(type, "\"80{{PORT}}\"", rest);

        assertEquals(List.of(), accepted);
        assertFalse(refused.isEmpty());
    }

    private static List<Error> validateAdapter(String type, String port, String rest)
            throws Exception {
        return schema.validate(IkanosMappers.yaml().readTree("""
                ikanos: "%s"
                info:
                  title: "Schema test"
                  description: "Schema test"
                capability:
                  exposes:
                    - type: %s
                      address: localhost
                      port: %s%s
                """.formatted(VersionHelper.getSchemaVersion(), type, port, rest)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "65536", "\"3001\"", "\"80{{PORT}}\"", "http"})
    void anotherValueShouldBeRefused(String port) throws Exception {
        assertFalse(validate(port).isEmpty(), port);
    }
}
