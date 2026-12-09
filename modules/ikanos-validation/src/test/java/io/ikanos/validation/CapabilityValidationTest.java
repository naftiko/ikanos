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
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * {@link CapabilityValidation}, which {@code ikanos validate} prints and other tools run without
 * the engine (#1280). The output of {@code ikanos validate} is covered by its own tests.
 */
class CapabilityValidationTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();

    private static JsonNode schema() throws java.io.IOException {
        try (java.io.InputStream in = CapabilityValidationTest.class.getClassLoader()
                .getResourceAsStream("schemas/ikanos-schema.json")) {
            return IkanosMappers.json().readTree(in);
        }
    }

    @Test
    public void collectRemovedDisplayKeysShouldFindADisplayLeftOnAPromptArgument()
            throws Exception {
        JsonNode data = IkanosMappers.yaml().readTree("""
                capability:
                  exposes:
                    - type: mcp
                      prompts:
                        outreach:
                          display: "Outreach"
                          arguments:
                            name:
                              display: "Name"
                              description: "Who to write to"
                """);
        java.util.List<String> paths = CapabilityValidation.collectRemovedDisplayKeys(data, schema());

        assertEquals(java.util.List.of("$.capability.exposes[0].prompts.outreach.display",
                "$.capability.exposes[0].prompts.outreach.arguments.name.display"), paths);
    }

    @Test
    public void collectRemovedDisplayKeysShouldLeaveADisplayKeyInUserDataAlone()
            throws Exception {
        JsonNode data = IkanosMappers.yaml().readTree("""
                capability:
                  exposes:
                    - type: mcp
                      definitions:
                        schemas:
                          card:
                            type: object
                            properties:
                              display:
                                type: string
                      skills:
                        cards:
                          metadata:
                            display: "compact"
                      tools:
                        get-card:
                          display: "Get card"
                          call: cards.get
                          outputParameters:
                            - schema: card
                              mappings:
                                display: "$.display"
                """);
        java.util.List<String> paths = CapabilityValidation.collectRemovedDisplayKeys(data, schema());

        assertEquals(java.util.List.of("$.capability.exposes[0].tools.get-card.display"), paths);
    }

    @Test
    public void collectRemovedDisplayKeysShouldLeaveAnOutputPropertyNamedLikeASpecMapAlone()
            throws Exception {
        // An output property named "tools" holding a property named "display": user data, under
        // a key that names a map of spec elements elsewhere.
        JsonNode data = IkanosMappers.yaml().readTree("""
                capability:
                  exposes:
                    - type: mcp
                      tools:
                        list-servers:
                          title: "List servers"
                          call: servers.list
                          outputParameters:
                            - type: object
                              mapping: "$."
                              properties:
                                tools:
                                  type: object
                                  mapping: "$.tools"
                                  properties:
                                    display:
                                      type: string
                                      mapping: "$.display"
                """);

        assertEquals(java.util.List.of(),
                CapabilityValidation.collectRemovedDisplayKeys(data, schema()));
    }

    @Test
    public void collectRemovedDisplayKeysShouldLeaveAFormBodyFieldNamedDisplayAlone()
            throws Exception {
        JsonNode data = IkanosMappers.yaml().readTree("""
                capability:
                  consumes:
                    - type: http
                      namespace: crm
                      baseUri: "https://crm.example.com"
                      resources:
                        contacts:
                          path: "/contacts"
                          operations:
                            create:
                              method: POST
                              body:
                                type: formUrlEncoded
                                data:
                                  display: "full"
                """);

        assertEquals(java.util.List.of(),
                CapabilityValidation.collectRemovedDisplayKeys(data, schema()));
    }

    @Test
    public void collectRemovedDisplayKeysShouldFindADisplayLeftOnRestAndConsumedElements()
            throws Exception {
        JsonNode data = IkanosMappers.yaml().readTree("""
                info:
                  display: "Contacts"
                capability:
                  consumes:
                    - type: http
                      namespace: crm
                      baseUri: "https://crm.example.com"
                      resources:
                        contacts:
                          display: "Contacts"
                          path: "/contacts"
                          operations:
                            list:
                              display: "List contacts"
                              method: GET
                  exposes:
                    - type: rest
                      port: 3000
                      namespace: api
                      resources:
                        contacts:
                          display: "Contacts"
                          path: "/contacts"
                          operations:
                            list:
                              display: "List contacts"
                              method: GET
                              call: crm.list
                """);

        assertEquals(java.util.List.of("$.info.display",
                "$.capability.consumes[0].resources.contacts.display",
                "$.capability.consumes[0].resources.contacts.operations.list.display",
                "$.capability.exposes[0].resources.contacts.display",
                "$.capability.exposes[0].resources.contacts.operations.list.display"),
                CapabilityValidation.collectRemovedDisplayKeys(data, schema()));
    }

    @Test
    public void removedSkillAdaptersShouldBeFoundInStandaloneExposesFiles() throws Exception {
        JsonNode data = IkanosMappers.yaml().readTree("""
                ikanos: "1.0.0-beta9"
                exposes:
                  - type: "rest"
                    port: 3000
                  - type: "skill"
                    port: 3001
                  - from: "./shared.yml"
                    type: "skill"
                """);

        assertEquals(java.util.List.of("$.exposes[1]"), CapabilityValidation.removedSkillAdapters(data));
    }

    @Test
    public void removedSkillAdaptersShouldSkipRootExposesOfACapabilityDocument() throws Exception {
        JsonNode data = IkanosMappers.yaml().readTree("""
                ikanos: "%s"
                exposes:
                  - type: "skill"
                    port: 3001
                capability:
                  exposes:
                    - type: "skill"
                      port: 3002
                """.formatted(IKANOS));

        assertEquals(java.util.List.of("$.capability.exposes[0]"),
                CapabilityValidation.removedSkillAdapters(data));
    }
}
