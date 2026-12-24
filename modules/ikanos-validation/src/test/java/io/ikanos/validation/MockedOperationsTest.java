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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * The mocked consumed operations {@code ikanos validate} lists and {@code ikanos serve} warns
 * about, and the constants of a called operation whose tag is not resolved (#1543).
 */
class MockedOperationsTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();

    private static IkanosSpec spec() throws Exception {
        return IkanosMappers.lenientYaml().readValue("""
                ikanos: "%s"
                capability:
                  consumes:
                    - namespace: registry
                      type: http
                      baseUri: "https://registry.example.test"
                      resources:
                        ships:
                          path: "/ships"
                          operations:
                            get-ship:
                              method: GET
                              outputParameters:
                                name: { type: string, value: "Northern Star" }
                            register-ship:
                              method: POST
                              outputParameters:
                                id: { type: string, value: "$.id" }
                                by: { type: string, value: "{{user}}" }
                            list-ships:
                              method: GET
                    - namespace: crm
                      type: mcp
                      endpoint: "https://crm.example.test/mcp"
                      tools:
                        find-owner:
                          description: Find the owner of a ship
                          outputParameters:
                            owner: { type: object, value: { name: "Fjord Lines" } }
                """.formatted(IKANOS), IkanosSpec.class);
    }

    @Test
    void findShouldListEveryOperationWhoseOutputsAreAllStatic() throws Exception {
        assertEquals(List.of("registry.get-ship", "crm.find-owner"),
                MockedOperations.find(spec()),
                "a mixed operation and one without outputs are called");
    }

    @Test
    void findWarningsShouldReportATagInAConstantOfACalledOperation() throws Exception {
        List<String> warnings = MockedOperations.findWarnings(spec());

        assertEquals(1, warnings.size(), String.valueOf(warnings));
        assertTrue(warnings.get(0).contains("'registry.register-ship', output 'by'"));
    }

    @Test
    void findShouldListNothingWithoutASpec() {
        assertTrue(MockedOperations.find(null).isEmpty());
    }
}
