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
package io.ikanos.spec.consumes.oas;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.io.InputStream;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.dataformat.yaml.YAMLMapper;
import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.consumes.ClientSpecTypes;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/** Keeps the schema and the runtime model of {@code consumes: type: oas} in step (#1417). */
class OasClientSchemaValidationTest {

    private static final YAMLMapper YAML = IkanosMappers.yaml();
    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final String IKANOS = VersionHelper.getSchemaVersion();
    private static Schema schema;

    private static final String OAS = """
                - type: oas
                  namespace: petstore
                  description: "Pet store."
                  spec: ./contracts/petstore.yaml
                  descriptions: contract
                  authentication: { type: bearer, token: "{{TOKEN}}" }
                  operations:
                    getPetById:
                      description: "One pet."
                      outputParameters:
                        name: { type: string, value: "$.name" }
                    list-pets:
                      operationId: listPets
                      inputParameters:
                        page-size: { wireName: limit, type: integer, default: 50 }
                        api-version: { wireName: X-Api-Version, in: header, value: "2026-01" }
                    createPet:
                      contentType: application/json
            """;

    @BeforeAll
    static void loadSchema() throws Exception {
        try (InputStream in = OasClientSchemaValidationTest.class.getClassLoader()
                .getResourceAsStream("schemas/ikanos-schema.json")) {
            assertNotNull(in, "schemas/ikanos-schema.json must be on the test classpath");
            schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                    .getSchema(JSON.readTree(in));
        }
    }

    private static String capability(String consumes) {
        return """
                ikanos: "%s"
                info:
                  title: "OpenAPI client"
                  description: "OpenAPI client schema test"
                capability:
                  consumes:
                %s
                  exposes:
                    - type: mcp
                      namespace: pets-mcp
                      port: 3001
                      tools:
                        get-pet:
                          description: "One pet."
                          call: petstore.getPetById
                """.formatted(IKANOS, consumes);
    }

    private static List<Error> validate(String consumes) throws Exception {
        return schema.validate(YAML.readTree(capability(consumes)));
    }

    @Test
    void schemaShouldAcceptAFullEntry() throws Exception {
        List<Error> errors = validate(OAS);

        assertTrue(errors.isEmpty(), errors.toString());
    }

    @Test
    void schemaShouldRequireSpec() throws Exception {
        assertFalse(validate(OAS.replace("      spec: ./contracts/petstore.yaml\n", ""))
                .isEmpty());
    }

    @Test
    void schemaShouldRefuseSpecThatIsNotYamlOrJson() throws Exception {
        assertFalse(validate(OAS.replace("petstore.yaml", "petstore.txt")).isEmpty());
    }

    @Test
    void schemaShouldRefuseInlineDocument() throws Exception {
        assertFalse(validate(OAS.replace("spec: ./contracts/petstore.yaml",
                "spec: { openapi: 3.0.3 }")).isEmpty());
    }

    @Test
    void schemaShouldRefuseMethodOnOperation() throws Exception {
        assertFalse(validate(OAS.replace("contentType: application/json", "method: POST"))
                .isEmpty(), "the method comes from the contract");
    }

    @Test
    void schemaShouldAcceptPlaceholderFollowedByPathAsBaseUri() throws Exception {
        List<Error> errors = validate(withBaseUri("{{PETS_URL}}/v2"));

        assertTrue(errors.isEmpty(), errors.toString());
    }

    @Test
    void schemaShouldRefusePlaceholderInsideBaseUriPath() throws Exception {
        assertFalse(validate(withBaseUri("{{PETS_URL}}/{{V}}")).isEmpty());
    }

    private static String withBaseUri(String baseUri) {
        return OAS.replace("      spec: ./contracts/petstore.yaml\n",
                "      spec: ./contracts/petstore.yaml\n      baseUri: \"" + baseUri + "\"\n");
    }

    @Test
    void schemaShouldAcceptMtlsAuthentication() throws Exception {
        List<Error> errors = validate(OAS.replace(
                "authentication: { type: bearer, token: \"{{TOKEN}}\" }",
                "authentication: { type: mtls, clientCertificate: \"{{CERT}}\","
                        + " clientPrivateKey: \"{{KEY}}\" }"));
        assertTrue(errors.isEmpty(), errors.toString());
    }

    @Test
    void schemaShouldAcceptShapedBodyAndUndeclaredInput() throws Exception {
        List<Error> errors = validate(OAS.replace("      descriptions: contract\n",
                "      descriptions: contract\n      undeclaredInputs: ignore\n")
                .replace("          contentType: application/json\n",
                        "          contentType: application/json\n"
                        + "          inputParameters:\n"
                        + "            trace-id: { wireName: X-Trace-Id, in: header }\n"
                        + "          body:\n"
                        + "            type: json\n"
                        + "            data: { pet: { name: \"{{name}}\" } }\n"));

        assertTrue(errors.isEmpty(), errors.toString());
    }

    @Test
    void schemaShouldRefuseUnknownUndeclaredInputsMode() throws Exception {
        assertFalse(validate(OAS.replace("      descriptions: contract\n",
                "      descriptions: contract\n      undeclaredInputs: refuse\n")).isEmpty());
    }

    @Test
    void schemaShouldRefuseUnknownDescriptionsMode() throws Exception {
        assertFalse(validate(OAS.replace("descriptions: contract", "descriptions: both"))
                .isEmpty());
    }

    @Test
    @DisplayName("The shipped capability-oas-client.yml example validates against the schema")
    void shippedExampleShouldValidate() throws Exception {
        try (InputStream in = getClass().getClassLoader()
                .getResourceAsStream("schemas/examples/capability-oas-client.yml")) {
            assertNotNull(in);
            List<Error> errors = schema.validate(YAML.readTree(in));
            assertTrue(errors.isEmpty(), errors.toString());
        }
    }

    @Test
    void typeShouldBeRegisteredCoreType() {
        assertEquals(OasClientSpec.class, ClientSpecTypes.resolve("oas"));
    }

    @Test
    void runtimeShouldReadEveryFieldOfAnEntry() throws Exception {
        IkanosSpec spec = YAML.readValue(capability(OAS), IkanosSpec.class);
        OasClientSpec oas = assertInstanceOf(OasClientSpec.class,
                spec.getCapability().getConsumes().get(0));

        assertEquals("./contracts/petstore.yaml", oas.getSpec());
        assertTrue(oas.contractDescriptions());
        assertEquals("bearer", oas.getAuthentication().getType());
        assertEquals("listPets", oas.getOperations().get("list-pets").contractOperationId());
        assertEquals("getPetById", oas.getOperations().get("getPetById").contractOperationId());
        assertEquals("application/json", oas.getOperations().get("createPet").getContentType());
        assertEquals("header", oas.getOperations().get("list-pets").getInputParameters().get(1)
                .getIn());
    }

    @Test
    void runtimeShouldReadShapedBodyAndUndeclaredInputsMode() throws Exception {
        IkanosSpec spec = YAML.readValue(capability(OAS.replace("      descriptions: contract\n",
                "      descriptions: contract\n      undeclaredInputs: ignore\n")
                .replace("          contentType: application/json\n",
                        "          contentType: application/json\n          body: \"{{text}}\"\n")),
                IkanosSpec.class);
        OasClientSpec oas = (OasClientSpec) spec.getCapability().getConsumes().get(0);

        assertFalse(oas.warnUndeclaredInputs());
        assertEquals("{{text}}", oas.getOperations().get("createPet").getBody());
    }
}
