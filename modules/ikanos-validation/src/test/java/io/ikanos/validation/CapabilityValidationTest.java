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

    /** #1290: a ui block left on an MCP tool or resource, outside meta, in map or list form. */
    @Test
    public void movedUiBlocksShouldFindUiOutsideMetaOnMcpToolsAndResourcesOnly() throws Exception {
        JsonNode data = IkanosMappers.yaml().readTree("""
                ikanos: "%s"
                capability:
                  exposes:
                    - type: "rest"
                      port: 3000
                      resources:
                        items:
                          ui: {}
                    - type: "mcp"
                      port: 3001
                      tools:
                        legacy:
                          ui:
                            resourceUri: "ui://app/view/index.html"
                        migrated:
                          meta:
                            ui:
                              resourceUri: "ui://app/view/index.html"
                      resources:
                        - name: "view"
                          ui:
                            prefersBorder: true
                """.formatted(IKANOS));

        assertEquals(java.util.List.of("$.capability.exposes[1].tools.legacy.ui",
                "$.capability.exposes[1].resources[0].ui"),
                CapabilityValidation.movedUiBlocks(data));
    }

    @Test
    public void movedUiBlocksShouldBeFoundInStandaloneExposesFiles() throws Exception {
        JsonNode data = IkanosMappers.yaml().readTree("""
                ikanos: "%s"
                exposes:
                  - type: "mcp"
                    port: 3001
                    tools:
                      legacy:
                        ui:
                          resourceUri: "ui://app/view/index.html"
                """.formatted(IKANOS));

        assertEquals(java.util.List.of("$.exposes[0].tools.legacy.ui"),
                CapabilityValidation.movedUiBlocks(data));
    }

    @Test
    public void withoutMovedUiShouldLeaveTheDocumentItselfUntouched() throws Exception {
        JsonNode data = IkanosMappers.yaml().readTree("""
                capability:
                  exposes:
                    - type: "mcp"
                      tools:
                        legacy:
                          ui: {}
                """);

        JsonNode stripped = CapabilityValidation.withoutMovedUi(data);

        org.junit.jupiter.api.Assertions.assertFalse(stripped.path("capability").path("exposes")
                .path(0).path("tools").path("legacy").has("ui"));
        org.junit.jupiter.api.Assertions.assertTrue(data.path("capability").path("exposes")
                .path(0).path("tools").path("legacy").has("ui"));
    }

    // ------------------------------------------------------------------ the API, without the engine

    @org.junit.jupiter.api.io.TempDir
    java.nio.file.Path folder;

    /** A document with one consumed operation and the REST route that calls it. */
    private static String capability(String inputParameters) {
        return """
                ikanos: "%s"
                info:
                  title: "Items"
                  description: "Items, for agents"
                capability:
                  consumes:
                    - namespace: "up"
                      type: "http"
                      baseUri: "https://api.example.com"
                      resources:
                        items:
                          path: "/items"
                          operations:
                            update:
                              method: "PUT"
                %s
                  exposes:
                    - type: "rest"
                      port: 3000
                      namespace: "demo"
                      resources:
                        items:
                          path: "/items"
                          operations:
                            put:
                              method: "PUT"
                              call: "up.update"
                """.formatted(IKANOS, inputParameters);
    }

    /** The file a tool reads, then validates, through the API alone. */
    private CapabilityValidation.Report validateFile(String yaml) throws java.io.IOException {
        java.nio.file.Path file = java.nio.file.Files.writeString(folder.resolve("items.ikanos.yaml"), yaml);
        return CapabilityValidation.validate(CapabilityValidation.read(file),
                file.toAbsolutePath().getParent());
    }

    /**
     * These tests are the API without the engine: no engine class is on this module's class path, so the
     * header checks run the module's own strict grammar, not the engine's HeaderValues.
     */
    @Test
    public void theEngineIsNotOnTheClassPath() {
        org.junit.jupiter.api.Assertions.assertThrows(ClassNotFoundException.class,
                () -> Class.forName("io.ikanos.engine.Capability"));
    }

    @Test
    public void aValidDocumentGivesAnEmptyReport() throws Exception {
        CapabilityValidation.Report report = validateFile(capability(""));

        assertEquals(java.util.List.of(), report.errors());
        org.junit.jupiter.api.Assertions.assertTrue(report.isValid());
    }

    /** naftiko/platform-cli#44: a consumed Content-Length header input can never be sent. */
    @Test
    public void aConsumedContentLengthHeaderInputIsRefused() throws Exception {
        CapabilityValidation.Report report = validateFile(capability(
                "              inputParameters:\n                Content-Length:\n                  in: \"header\""));

        org.junit.jupiter.api.Assertions.assertFalse(report.isValid());
        org.junit.jupiter.api.Assertions.assertTrue(report.errors().stream()
                .anyMatch(error -> error.message().contains("Content-Length is set by the HTTP connector")),
                report.errors().toString());
    }

    /** A fixed If-Match that isn't an entity tag: the strict grammar refuses it, as the engine would. */
    @Test
    public void aStaticIfMatchThatIsNotAnEntityTagIsRefused() throws Exception {
        CapabilityValidation.Report report = validateFile(capability("              inputParameters:\n"
                + "                If-Match:\n                  in: \"header\"\n                  value: \"v1\""));

        org.junit.jupiter.api.Assertions.assertFalse(report.isValid());
        org.junit.jupiter.api.Assertions.assertTrue(report.errors().stream()
                .anyMatch(error -> error.message().contains("Invalid value for the If-Match header")),
                report.errors().toString());
    }

    @Test
    public void aSchemaErrorComesWithItsPath() throws Exception {
        CapabilityValidation.Report report = validateFile(capability("").replace("method: \"PUT\"\n\n",
                "method: \"FETCH\"\n\n"));

        org.junit.jupiter.api.Assertions.assertFalse(report.isValid());
        org.junit.jupiter.api.Assertions.assertTrue(report.errors().stream().anyMatch(error -> error.path() != null
                && error.path().equals("$.capability.consumes[0].resources.items.operations.update.method")),
                report.errors().toString());
    }

    /** #1290: a ui block outside meta gets its migration message, and no schema error besides. */
    @Test
    public void aUiBlockOutsideMetaIsReportedWithItsMigrationMessageOnly() throws Exception {
        CapabilityValidation.Report report = validateFile("""
                ikanos: "%s"
                info:
                  title: "Weather"
                  description: "Weather, for agents"
                capability:
                  exposes:
                    - type: "mcp"
                      port: 3000
                      namespace: "weather"
                      description: "Weather"
                      tools:
                        get-forecast:
                          description: "Forecast"
                          ui:
                            resourceUri: "ui://weather/forecast/index.html"
                          outputParameters:
                            summary:
                              type: "string"
                              value: "sunny"
                """.formatted(IKANOS));

        org.junit.jupiter.api.Assertions.assertFalse(report.isValid());
        assertEquals(java.util.List.of("$.capability.exposes[0].tools.get-forecast.ui"),
                report.errors().stream().map(CapabilityValidation.Problem::path).toList(),
                report.errors().toString());
        assertEquals(io.ikanos.spec.exposes.mcp.McpMetaSpec.UI_MOVED,
                report.errors().getFirst().message());
    }

    /** A consumed OpenAPI adapter (#1417), its contract next to the capability. */
    private static String oasCapability(String spec) {
        return """
                ikanos: "%s"
                info:
                  title: "Pets"
                  description: "Pets, for agents"
                capability:
                  consumes:
                    - type: "oas"
                      namespace: "petstore"
                      spec: "%s"
                      operations:
                        list-pets:
                          operationId: "listPets"
                  exposes:
                    - type: "rest"
                      port: 3000
                      namespace: "demo"
                      resources:
                        pets:
                          path: "/pets"
                          operations:
                            list:
                              method: "GET"
                              call: "petstore.list-pets"
                """.formatted(IKANOS, spec);
    }

    private void writeContract(java.nio.file.Path dir) throws java.io.IOException {
        java.nio.file.Files.writeString(dir.resolve("api.yaml"), """
                openapi: 3.0.3
                info: { title: t, version: '1' }
                servers: [ { url: 'https://api.example.com' } ]
                paths:
                  /pets:
                    get:
                      operationId: listPets
                      responses: { '200': { description: ok } }
                """);
    }

    /**
     * The consumed OpenAPI adapter is expanded from the document in the capability's folder, as
     * the engine does at load, through the API alone.
     */
    @Test
    public void aConsumedOpenApiAdapterIsExpandedFromTheCapabilitysFolder() throws Exception {
        writeContract(folder);

        CapabilityValidation.Report report = validateFile(oasCapability("./api.yaml"));

        assertEquals(java.util.List.of(), report.errors());
    }

    /** The folder is where the contract is read: without it there, the adapter is refused. */
    @Test
    public void aConsumedOpenApiAdapterWhoseContractIsMissingIsRefused() throws Exception {
        org.junit.jupiter.api.Assertions.assertFalse(validateFile(oasCapability("./missing.yaml")).isValid());

        writeContract(folder);
        JsonNode document = CapabilityValidation.read(java.nio.file.Files.writeString(
                folder.resolve("pets.ikanos.yaml"), oasCapability("./api.yaml")));
        java.nio.file.Path elsewhere = java.nio.file.Files.createDirectory(folder.resolve("elsewhere"));
        org.junit.jupiter.api.Assertions.assertTrue(CapabilityValidation.validate(document, folder).isValid());
        org.junit.jupiter.api.Assertions.assertFalse(CapabilityValidation.validate(document, elsewhere).isValid());
    }
}
