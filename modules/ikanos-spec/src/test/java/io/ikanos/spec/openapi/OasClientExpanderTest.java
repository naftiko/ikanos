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
package io.ikanos.spec.openapi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.ArrayList;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.http.ConsumedMtlsAuthenticationSpec;
import io.ikanos.spec.consumes.http.HttpClientOperationSpec;
import io.ikanos.spec.consumes.http.HttpClientResourceSpec;
import io.ikanos.spec.consumes.http.HttpClientSpec;
import io.ikanos.spec.consumes.oas.OasClientSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import io.swagger.v3.core.util.Json;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.security.SecurityScheme;
import io.swagger.v3.parser.util.DeserializationUtils;
import tools.jackson.databind.JsonNode;

/** Expansion of {@code consumes: type: oas} into the HTTP adapter its document describes. */
class OasClientExpanderTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();

    private static final String PETSTORE = """
            openapi: 3.0.3
            info: { title: Pet store, version: 1.0.0 }
            servers:
              - url: https://api.example.com/{version}
                variables:
                  version: { default: v1 }
            components:
              securitySchemes:
                bearerAuth: { type: http, scheme: bearer }
                apiKeyAuth: { type: apiKey, in: header, name: X-Api-Key }
              parameters:
                ApiVersion:
                  name: X-Api-Version
                  in: header
                  schema: { type: string }
              schemas:
                Pet:
                  type: object
                  required: [name]
                  properties:
                    id: { type: integer, readOnly: true }
                    name: { type: string, description: Name of the pet. }
                    status: { type: string }
                    owner:
                      type: object
                      properties:
                        email: { type: string }
            security:
              - bearerAuth: []
            paths:
              /pets:
                parameters:
                  - $ref: '#/components/parameters/ApiVersion'
                get:
                  operationId: listPets
                  summary: List pets
                  description: Pets, filtered by status.
                  parameters:
                    - { name: status, in: query, schema: { type: string } }
                    - { name: limit, in: query, description: Most pets., schema: { type: integer } }
                    - { name: 'tags[]', in: query, schema: { type: array, items: { type: string } } }
                    - { name: X-Api-Key, in: header, schema: { type: string } }
                  responses: { '200': { description: ok } }
                post:
                  operationId: createPet
                  requestBody:
                    required: true
                    content:
                      application/json:
                        schema: { $ref: '#/components/schemas/Pet' }
                  responses: { '201': { description: created } }
              /pets/{petId}:
                get:
                  operationId: getPetById
                  parameters:
                    - { name: petId, in: path, required: true, schema: { type: integer } }
                  responses: { '200': { description: ok } }
              /items/{id}:
                get:
                  operationId: getItem
                  parameters:
                    - { name: id, in: path, required: true, schema: { type: string } }
                    - { name: id, in: query, schema: { type: string } }
                  responses: { '200': { description: ok } }
              /search:
                get:
                  operationId: search
                  parameters:
                    - name: filter
                      in: query
                      style: deepObject
                      schema: { type: object }
                  responses: { '200': { description: ok } }
              /upload:
                put:
                  operationId: upload
                  requestBody:
                    content:
                      application/octet-stream:
                        schema: { type: string, format: binary }
                  responses: { '200': { description: ok } }
              /trace:
                options:
                  operationId: probe
                  responses: { '200': { description: ok } }
            """;

    @TempDir
    Path dir;

    // -- operations and paths -----------------------------------------------------------------

    @Test
    void expandShouldTakeMethodPathAndBaseUriFromContract() throws IOException {
        HttpClientSpec http = expanded("""
                getPetById:
                  description: "One pet."
                """);

        HttpClientOperationSpec op = operation(http, "getPetById");
        assertEquals("https://api.example.com/v1", http.getBaseUri());
        assertEquals("GET", op.getMethod());
        assertEquals("/pets/{{petId}}", resource(http, "getPetById").getPath());
    }

    @Test
    void expandShouldKeepDeclaredBaseUri() throws IOException {
        HttpClientSpec http = expanded("https://staging.example.com/v2/", """
                getPetById: {}
                """);

        assertEquals("https://staging.example.com/v2", http.getBaseUri());
    }

    @Test
    void expandShouldTypePathParameterAsRequiredInput() throws IOException {
        InputParameterSpec petId = contractInput(operation(expanded("""
                getPetById: {}
                """), "getPetById"), "petId");

        assertEquals("integer", petId.getType());
        assertTrue(petId.isRequired());
    }

    @Test
    void expandShouldFindOperationByExplicitOperationId() throws IOException {
        HttpClientSpec http = expanded("""
                list-pets:
                  operationId: listPets
                """);

        assertEquals("/pets", resource(http, "list-pets").getPath());
    }

    @Test
    void expandShouldRefuseOperationIdAbsentFromContract() throws IOException {
        assertError("""
                deletePet: {}
                """, "operationId 'deletePet' is not in");
    }

    @Test
    void expandShouldRefuseMethodTheHttpAdapterCannotSend() throws IOException {
        assertError("""
                probe: {}
                """, "method OPTIONS");
    }

    // -- parameters -----------------------------------------------------------------------------

    @Test
    void expandShouldMergePathItemParameters() throws IOException {
        HttpClientOperationSpec op = operation(expanded("""
                listPets: {}
                """), "listPets");

        assertEquals("header", httpInput(op, "X-Api-Version").getIn());
    }

    @Test
    void expandShouldLeaveApiKeyOfSecuritySchemesOut() throws IOException {
        HttpClientOperationSpec op = operation(expanded("""
                listPets: {}
                """), "listPets");

        assertNull(httpInput(op, "X-Api-Key"));
    }

    @Test
    void expandShouldLeaveOutRequiredParameterTheAdapterAlreadySends() throws IOException {
        Files.writeString(dir.resolve("required-version.yaml"), PETSTORE.replace(
                "name: X-Api-Version\n      in: header\n",
                "name: X-Api-Version\n      in: header\n      required: true\n"));
        HttpClientOperationSpec op = operation(expand(client("./required-version.yaml", null, """
                inputParameters:
                  x-api-version: { in: header, value: "2026-01" }
                """, """
                listPets: {}
                """)), "listPets");

        assertNull(contractInput(op, "X-Api-Version"));
    }

    @Test
    void expandShouldResolveInternalParameterReferenceOfOpenApi31() throws IOException {
        Files.writeString(dir.resolve("api.yaml"), """
                openapi: 3.1.0
                info: { title: t, version: '1' }
                servers: [ { url: 'https://api.example.com' } ]
                components:
                  parameters:
                    page:
                      name: page
                      in: query
                      schema: { type: integer }
                paths:
                  /pets:
                    get:
                      operationId: listPets
                      parameters:
                        - $ref: '#/components/parameters/page'
                      responses: { '200': { description: ok } }
                """);
        HttpClientOperationSpec op = operation(expand(client("./api.yaml", null, "",
                "listPets: {}\n")), "listPets");

        assertEquals("integer", contractInput(op, "page").getType());
    }

    @Test
    void expandShouldReadJsonContractIndentedWithTabs() throws IOException {
        Files.writeString(dir.resolve("api.json"), String.join("\n",
                "{",
                "\t\"swagger\": \"2.0\",",
                "\t\"info\": { \"title\": \"t\", \"version\": \"1\" },",
                "\t\"host\": \"api.example.com\",",
                "\t\"schemes\": [\"https\"],",
                "\t\"paths\": {",
                "\t\t\"/pets\": { \"get\": { \"operationId\": \"listPets\",",
                "\t\t\t\"responses\": { \"200\": { \"description\": \"ok\" } } } }",
                "\t}",
                "}"));

        HttpClientSpec http = expand(client("./api.json", null, "", "listPets: {}\n"));

        assertEquals("/pets", resource(http, "listPets").getPath());
    }

    @Test
    void readTreeShouldReadYamlAboveThreeMillionCodePoints() {
        // 250,000 lines of 14 code points: 3.5 Mi code points
        String yaml = "items:\n" + "  - abcdefghij\n".repeat(250_000);

        JsonNode tree = OasClientExpander.readTree(yaml.getBytes(StandardCharsets.UTF_8));

        assertEquals(250_000, tree.path("items").size());
    }

    @Test
    void raiseParserYamlLimitShouldLetParserReadContractAsLargeAsSizeCap() {
        OasClientExpander.raiseParserYamlLimit();

        assertTrue(DeserializationUtils.getOptions().getMaxYamlCodePoints()
                >= OasClientExpander.MAX_YAML_CODE_POINTS);
    }

    @Test
    void expandShouldReadSwagger2YamlContractAboveThreeMillionCodePoints() throws IOException {
        // 250,000 lines of 14 code points under a vendor extension: 3.5 Mi code points
        Files.writeString(dir.resolve("api.yaml"), """
                swagger: '2.0'
                info: { title: t, version: '1' }
                host: api.example.com
                schemes: [ https ]
                paths:
                  /pets:
                    get:
                      operationId: listPets
                      responses: { '200': { description: ok } }
                x-padding:
                """ + "  - abcdefghij\n".repeat(250_000));

        HttpClientSpec http = expand(client("./api.yaml", null, "", "listPets: {}\n"));

        assertEquals("/pets", resource(http, "listPets").getPath());
    }

    @Test
    void expandShouldIgnoreAuthorizationAcceptAndContentTypeHeaders() throws IOException {
        Files.writeString(dir.resolve("api.yaml"), """
                openapi: 3.0.3
                info: { title: t, version: '1' }
                servers: [ { url: 'https://api.example.com' } ]
                paths:
                  /pets:
                    get:
                      operationId: listPets
                      parameters:
                        - { name: Authorization, in: header, required: true, schema: { type: string } }
                        - { name: accept, in: header, required: true, schema: { type: string } }
                        - { name: Content-Type, in: header, schema: { type: string } }
                      responses: { '200': { description: ok } }
                """);
        HttpClientOperationSpec op = operation(expand(client("./api.yaml", null, "",
                "listPets: {}\n")), "listPets");

        assertEquals(List.of(), op.getContractInputs());
    }

    @Test
    void expandShouldCopyContractEnumOntoInput() throws IOException {
        Files.writeString(dir.resolve("api.yaml"), """
                openapi: 3.0.3
                info: { title: t, version: '1' }
                servers: [ { url: 'https://api.example.com' } ]
                paths:
                  /pets:
                    get:
                      operationId: listPets
                      parameters:
                        - { name: status, in: query, schema: { type: string, enum: [sold, pending] } }
                      responses: { '200': { description: ok } }
                """);
        HttpClientOperationSpec op = operation(expand(client("./api.yaml", null, "",
                "listPets: {}\n")), "listPets");

        assertEquals(List.of("sold", "pending"), contractInput(op, "status").getEnumeration());
    }

    @Test
    void expandShouldKeepRequiredParameterTheAdapterDeclaresWithoutValue() throws IOException {
        Files.writeString(dir.resolve("required-version.yaml"), PETSTORE.replace(
                "name: X-Api-Version\n      in: header\n",
                "name: X-Api-Version\n      in: header\n      required: true\n"));
        HttpClientOperationSpec op = operation(expand(client("./required-version.yaml", null, """
                inputParameters:
                  X-Api-Version: { in: header }
                """, """
                listPets: {}
                """)), "listPets");

        assertTrue(contractInput(op, "X-Api-Version").isRequired());
    }

    @Test
    void expandShouldKeepPathParameterTheAdapterAlsoDeclares() throws IOException {
        HttpClientSpec http = expand(client(null, """
                inputParameters:
                  petId: { in: path, value: "7" }
                """, """
                getPetById: {}
                """));

        assertEquals("/pets/{{petId}}", resource(http, "getPetById").getPath());
        assertFalse(contractInput(operation(http, "getPetById"), "petId").isRequired());
    }

    @Test
    void expandShouldKeepRenamedPathParameterRequiredWhenAdapterFillsAnotherName()
            throws IOException {
        HttpClientSpec http = expand(client(null, """
                inputParameters:
                  pet-id: { in: path, wireName: petId, value: "7" }
                """, """
                getPetById: {}
                """));

        assertTrue(contractInput(operation(http, "getPetById"), "petId").isRequired());
    }

    @Test
    void expandShouldStillRefuseRequiredCookieTheAdapterAlsoDeclares() throws IOException {
        Files.writeString(dir.resolve("api.yaml"), """
                openapi: 3.0.3
                info: { title: t, version: '1' }
                servers: [ { url: 'https://api.example.com' } ]
                paths:
                  /pets:
                    get:
                      operationId: listPets
                      parameters:
                        - { name: session, in: cookie, required: true, schema: { type: string } }
                      responses: { '200': { description: ok } }
                """);
        OasClientExpander.Result result = expandAll(client("./api.yaml", null, """
                inputParameters:
                  session: { in: cookie, value: "abc" }
                """, "listPets: {}\n"));

        assertTrue(result.errors().stream().anyMatch(e -> e.contains("sends no cookie")),
                result.errors().toString());
    }

    @Test
    void expandShouldDeriveKeyForBracketedParameterName() throws IOException {
        InputParameterSpec tags = httpInput(operation(expanded("""
                listPets: {}
                """), "listPets"), "tags");

        assertEquals("tags[]", tags.getWireName());
    }

    @Test
    void expandShouldRenameInputByWireName() throws IOException {
        InputParameterSpec pageSize = httpInput(operation(expanded("""
                listPets:
                  inputParameters:
                    page-size:
                      wireName: limit
                """), "listPets"), "page-size");

        assertEquals("limit", pageSize.getWireName());
    }

    @Test
    void expandShouldCarryLocalDefaultOnTypedInput() throws IOException {
        InputParameterSpec pageSize = contractInput(operation(expanded("""
                listPets:
                  inputParameters:
                    page-size:
                      wireName: limit
                      default: 50
                """), "listPets"), "page-size");

        assertEquals(50, pageSize.getDefaultValue().asInt());
    }

    @Test
    void expandShouldSendFixedValueWithoutCallerInput() throws IOException {
        HttpClientOperationSpec op = operation(expanded("""
                listPets:
                  inputParameters:
                    api-version:
                      wireName: X-Api-Version
                      value: "2026-01"
                """), "listPets");

        assertEquals("2026-01", httpInput(op, "api-version").getValue());
        assertNull(contractInput(op, "api-version"));
    }

    @Test
    void expandShouldNarrowNumberToInteger() throws IOException {
        InputParameterSpec limit = contractInput(operation(expanded("""
                listPets:
                  inputParameters:
                    limit:
                      type: integer
                """), "listPets"), "limit");

        assertEquals("integer", limit.getType());
    }

    @Test
    void expandShouldRefuseWideningType() throws IOException {
        assertError("""
                getPetById:
                  inputParameters:
                    petId:
                      type: string
                """, "a type can only be narrowed");
    }

    @Test
    void expandShouldRefuseWireNameAbsentFromContract() throws IOException {
        assertError("""
                listPets:
                  inputParameters:
                    page:
                      wireName: offset
                """, "which the contract operation does not have");
    }

    @Test
    void expandShouldRefuseNameUsedInTwoLocations() throws IOException {
        assertError("""
                getItem: {}
                """, "input 'id' is both the path parameter 'id' and the query parameter 'id'");
    }

    @Test
    void expandShouldAcceptNameUsedInTwoLocationsWithDistinctKeys() throws IOException {
        HttpClientSpec http = expanded("""
                getItem:
                  inputParameters:
                    item-id:
                      wireName: id
                      in: path
                    version-id:
                      wireName: id
                      in: query
                """);

        assertEquals("/items/{{item-id}}", resource(http, "getItem").getPath());
        assertEquals("id", httpInput(operation(http, "getItem"), "version-id").getWireName());
    }

    @Test
    void expandShouldAskForInWhenWireNameIsAmbiguous() throws IOException {
        assertError("""
                getItem:
                  inputParameters:
                    item-id:
                      wireName: id
                """, "add in to choose one");
    }

    @Test
    void expandShouldRefuseDeepObjectParameter() throws IOException {
        assertError("""
                search: {}
                """, "style deepObject");
    }

    // -- request body ---------------------------------------------------------------------------

    @Test
    void expandShouldSendJsonBodyPropertiesAsInputs() throws IOException {
        HttpClientOperationSpec op = operation(expanded("""
                createPet: {}
                """), "createPet");

        Map<?, ?> body = (Map<?, ?>) op.getBody();
        assertEquals("json", body.get("type"));
        assertEquals(Map.of("name", "{{name}}", "status", "{{status}}", "owner", "{{owner}}"),
                body.get("data"));
    }

    @Test
    void expandShouldRequireRequiredBodyProperty() throws IOException {
        assertTrue(contractInput(operation(expanded("""
                createPet: {}
                """), "createPet"), "name").isRequired());
    }

    @Test
    void expandShouldWriteDottedWireNameInsideBodyProperty() throws IOException {
        HttpClientOperationSpec op = operation(expanded("""
                createPet:
                  inputParameters:
                    owner-email:
                      wireName: owner.email
                """), "createPet");

        Map<?, ?> data = (Map<?, ?>) ((Map<?, ?>) op.getBody()).get("data");
        assertEquals(Map.of("email", "{{owner-email}}"), data.get("owner"));
    }

    @Test
    void expandShouldRefuseDottedWireNameAbsentFromBodySchema() throws IOException {
        assertError("""
                createPet:
                  inputParameters:
                    owner-phone:
                      wireName: owner.phone
                """, "which the contract operation does not have");
    }

    @Test
    void expandShouldSendFixedBodyValueWithContractType() throws IOException {
        Files.writeString(dir.resolve("api.yaml"), """
                openapi: 3.0.3
                info: { title: t, version: '1' }
                servers: [ { url: 'https://api.example.com' } ]
                paths:
                  /orders:
                    post:
                      operationId: createOrder
                      requestBody:
                        content:
                          application/json; charset=utf-8:
                            schema:
                              type: object
                              properties:
                                quantity: { type: integer }
                                note: { type: string }
                      responses: { '200': { description: ok } }
                """);
        OasClientSpec oas = client("./api.yaml", null, "", """
                createOrder:
                  inputParameters:
                    quantity: { value: "5" }
                """);

        Map<?, ?> body = (Map<?, ?>) operation(expand(oas), "createOrder").getBody();

        assertEquals("json", body.get("type"));
        assertEquals(Map.of("quantity", java.math.BigInteger.valueOf(5), "note", "{{note}}"),
                body.get("data"));
    }

    @Test
    void expandShouldSendBinaryBodyFromBase64Input() throws IOException {
        Map<?, ?> body = (Map<?, ?>) operation(expanded("""
                upload: {}
                """), "upload").getBody();

        assertEquals(Map.of("type", "binary", "data", "{{body}}",
                "contentType", "application/octet-stream"), body);
    }

    @Test
    void expandShouldRefuseContentTypeTheContractDoesNotOffer() throws IOException {
        assertError("""
                createPet:
                  contentType: application/xml
                """, "contentType 'application/xml' is not one of");
    }

    // -- descriptions ---------------------------------------------------------------------------

    @Test
    void expandShouldKeepDescriptionsLocalByDefault() throws IOException {
        assertNull(operation(expanded("""
                listPets: {}
                """), "listPets").getDescription());
    }

    @Test
    void expandShouldFillDescriptionsFromContractWhenAsked() throws IOException {
        OasClientSpec oas = client(null, "descriptions: contract\n", """
                listPets: {}
                """);
        HttpClientOperationSpec op = operation(expand(oas), "listPets");

        assertEquals("Pets, filtered by status.", op.getDescription());
        assertEquals("Most pets.", contractInput(op, "limit").getDescription());
    }

    // -- authentication -------------------------------------------------------------------------

    @Test
    void expandShouldWarnWhenContractRequiresAuthenticationNoneDeclared() throws IOException {
        OasClientExpander.Result result = expandAll(client(null, "", """
                listPets: {}
                """));

        assertTrue(result.warnings().get(0).contains("declares no authentication"),
                result.warnings().toString());
    }

    @Test
    void expandShouldNotWarnWhenAuthenticationMatchesScheme() throws IOException {
        OasClientExpander.Result result = expandAll(client(null,
                "authentication: { type: bearer, token: \"{{TOKEN}}\" }\n", """
                        listPets: {}
                        """));

        assertEquals(List.of(), result.warnings());
    }

    @Test
    void expandShouldWarnWhenAuthenticationMatchesNoScheme() throws IOException {
        OasClientExpander.Result result = expandAll(client(null,
                "authentication: { type: basic, username: u, password: p }\n", """
                        listPets: {}
                        """));

        assertTrue(result.warnings().get(0).contains("matches none of the securitySchemes"),
                result.warnings().toString());
    }

    @Test
    void expandShouldKeepMtlsAuthenticationOnExpandedAdapter() throws IOException {
        HttpClientSpec http = expand(client(null, """
                authentication:
                  type: mtls
                  clientCertificate: "{{CLIENT_CERT}}"
                  clientPrivateKey: "{{CLIENT_KEY}}"
                """, "listPets: {}\n"));

        assertInstanceOf(ConsumedMtlsAuthenticationSpec.class, http.getAuthentication());
    }

    @Test
    void expandShouldRefuseMtlsWhenContractServerIsNotHttps() throws IOException {
        Files.writeString(dir.resolve("plain.yaml"),
                PETSTORE.replace("https://api.example.com", "http://api.example.com"));

        assertErrors(expandAll(client("./plain.yaml", null, """
                authentication:
                  type: mtls
                  clientCertificate: "{{CLIENT_CERT}}"
                  clientPrivateKey: "{{CLIENT_KEY}}"
                """, "listPets: {}\n")), "mtls authentication needs an https:// baseUri");
    }

    @Test
    void matchesShouldPairMtlsWithMutualTlsScheme() {
        SecurityScheme mutualTls = new SecurityScheme().type(SecurityScheme.Type.MUTUALTLS);

        assertTrue(OasClientExpander.matches(new ConsumedMtlsAuthenticationSpec(), mutualTls));
    }

    // -- contract file --------------------------------------------------------------------------

    @Test
    void expandShouldRefuseSpecOutsideCapabilityDirectory() throws IOException {
        Path capabilityDir = Files.createDirectory(dir.resolve("capability"));
        OasClientSpec oas = client("../petstore.yaml", null, "", "getPetById: {}\n");

        OasClientExpander.Result result = OasClientExpander.expandAll(spec(oas), capabilityDir);

        assertTrue(result.errors().get(0).contains("inside the capability's directory"),
                result.errors().toString());
    }

    @Test
    void expandShouldRefuseRemoteSpec() throws IOException {
        OasClientSpec oas = client("https://example.com/petstore.yaml", null, "",
                "getPetById: {}\n");

        assertTrue(expandAll(oas).errors().get(0).contains("contracts are never fetched"));
    }

    @Test
    void expandShouldRefuseExternalReferenceOutsideDirectory() throws IOException {
        Path capabilityDir = Files.createDirectory(dir.resolve("capability"));
        Files.writeString(dir.resolve("pet.yaml"), "type: object\n");
        Files.writeString(capabilityDir.resolve("api.yaml"), """
                openapi: 3.0.3
                info: { title: t, version: '1' }
                servers: [ { url: 'https://api.example.com' } ]
                paths:
                  /pets:
                    post:
                      operationId: createPet
                      requestBody:
                        content:
                          application/json:
                            schema: { $ref: '../pet.yaml' }
                      responses: { '200': { description: ok } }
                """);
        OasClientSpec oas = client("./api.yaml", null, "", "createPet: {}\n");

        OasClientExpander.Result result = OasClientExpander.expandAll(spec(oas), capabilityDir);

        assertTrue(result.errors().get(0).contains("$ref '../pet.yaml'"),
                result.errors().toString());
    }

    @Test
    void expandShouldRefusePercentEncodedReference() throws IOException {
        // A decoy with the literal name passes a path check; the 3.1 resolver decodes the $ref
        Path decoy = Files.createDirectories(dir.resolve("%2e%2e"));
        Files.writeString(decoy.resolve("pet.yaml"), "type: object\n");
        assertError(referencing("3.1.0", "'%2e%2e/pet.yaml'"), "createPet: {}\n",
                "is percent-encoded");
    }

    @Test
    void expandShouldRefuseReferenceWithQuery() throws IOException {
        // The 3.1 resolver drops the query, so it would load ../outside.yaml, while the path
        // check normalizes the whole text to pet.yaml, inside the directory
        Files.writeString(dir.resolve("pet.yaml"), "type: object\n");
        assertError(referencing("3.1.0", "'../outside.yaml?/../pet.yaml'"), "createPet: {}\n",
                "has a query");
    }

    @Test
    void expandShouldRefuseReferenceWithFragmentThatIsNotPointer() throws IOException {
        // The 3.0 resolver splits at "#/", so its file part is pet.yaml#x/../../outside.yaml
        Files.writeString(dir.resolve("pet.yaml"), "type: object\n");
        assertError(referencing("3.0.3", "'pet.yaml#x/../../outside.yaml#/Secret'"),
                "createPet: {}\n", "has a fragment that is not a JSON pointer");
    }

    @Test
    void expandShouldRefuseExternalReferenceWithPlainNameFragment() throws IOException {
        // In 3.0 the file part is pet.yaml#x..-secret.yaml, which does not exist: the
        // resolver's fallback would then climb one directory per '..' in the text
        Files.writeString(dir.resolve("pet.yaml"), "type: object\n");
        assertError(referencing("3.0.3", "'pet.yaml#x..-secret.yaml'"), "createPet: {}\n",
                "has a fragment that is not a JSON pointer");
    }

    @Test
    void expandShouldRefuseReferenceFromFileInOtherDirectory() throws IOException {
        // swagger-parser may resolve sub/pet.yaml's $ref against api.yaml's directory instead
        Path sub = Files.createDirectories(dir.resolve("sub"));
        Files.writeString(sub.resolve("pet.yaml"),
                "type: object\nproperties: { owner: { $ref: 'owner.yaml' } }\n");
        Files.writeString(sub.resolve("owner.yaml"), "type: string\n");
        assertError(referencing("3.0.3", "'sub/pet.yaml'"), "createPet: {}\n",
                "only the files in the directory of the contract itself");
    }

    @Test
    void expandShouldRefuseBinaryTaggedReferenceInOpenApi30() throws IOException {
        // swagger-parser would read the base64 text, an absolute path, as the $ref
        assertError(referencing("3.0.3", "!!binary /etc//passwd"), "createPet: {}\n",
                "YAML tag");
    }

    @Test
    void expandShouldRefuseBinaryTaggedReferenceInOpenApi31() throws IOException {
        assertError(referencing("3.1.0", "!!binary /etc//passwd"), "createPet: {}\n",
                "YAML tag");
    }

    @Test
    void expandShouldRefuseReferenceThatIsNotString() throws IOException {
        assertError(referencing("3.0.3", "15"), "createPet: {}\n", "$ref 15 is not a string");
    }

    @Test
    void expandShouldAcceptSchemaPropertyNamedLikeKeyword() throws IOException {
        // A property named $id is an object, not the $id keyword
        Files.writeString(dir.resolve("pet.yaml"), """
                type: object
                properties: { $id: { type: string } }
                """);
        OasClientExpander.Result result = expandAll(client(
                referencing("3.0.3", "'pet.yaml'"), null, "", "createPet: {}\n"));
        assertTrue(result.errors().isEmpty(), result.errors().toString());
    }

    @Test
    void readShouldRefuseSwagger12ResourceListing() throws IOException {
        // Its API declarations are named by paths no $ref check ever reads
        Files.writeString(dir.resolve("api.json"), """
                {"swaggerVersion": "1.2", "apis": [{"path": "/../../outside.json"}]}
                """);
        List<String> errors = new ArrayList<>();
        assertNull(OasClientExpander.read("./api.json", dir, "test", errors));
        assertTrue(errors.stream().anyMatch(e -> e.contains("must declare either openapi")),
                errors.toString());
    }

    @Test
    void readShouldRefuseSwagger12KeyBesideOpenApiVersion() throws IOException {
        // A swaggerVersion key is refused whatever openapi says
        assertVersionRefused("""
                {"openapi": "3.1.0", "swaggerVersion": "1.2", "apis": [{"path": "/x.json"}]}
                """);
    }

    @Test
    void readShouldRefuseOpenApiVersionOtherThan30Or31() throws IOException {
        assertVersionRefused("""
                {"openapi": "3.2.0", "info": {"title": "t", "version": "1"}, "paths": {}}
                """);
    }

    @Test
    void readShouldRefuseDocumentDeclaringBothVersions() throws IOException {
        assertVersionRefused("""
                {"openapi": "3.0.3", "swagger": "2.0", "info": {"title": "t", "version": "1"},
                 "paths": {}}
                """);
    }

    private void assertVersionRefused(String document) throws IOException {
        Files.writeString(dir.resolve("api.json"), document);
        List<String> errors = new ArrayList<>();
        assertNull(OasClientExpander.read("./api.json", dir, "test", errors));
        assertTrue(errors.stream().anyMatch(e -> e.contains("must declare either openapi")),
                errors.toString());
    }

    @Test
    void jsonShouldEscapeDeleteCharacter() {
        JsonNode tree = IkanosMappers.lenientJson().createArrayNode().add("a" + (char) 0x7F);
        assertEquals("[\"a\\u007f\"]",
                new String(OasClientExpander.json(tree), StandardCharsets.US_ASCII));
    }

    @Test
    void readShouldNotFollowReferenceHiddenByLineSeparator() throws IOException {
        // SnakeYAML ends the comment at NEL and reads a $ref key; the check reads a comment
        String nel = String.valueOf((char) 0x85);
        assertNotLeaked(withSchema("type: object # note" + nel + "              $ref: 'leak.yaml'"));
    }

    @Test
    void readShouldNotMergeDiscriminatorMapping() throws IOException {
        // SnakeYAML merges '<<'; the check reads it as a key like any other
        assertNotLeaked(withSchema("""
                type: object
                              discriminator:
                                propertyName: kind
                                mapping: { <<: { dog: 'leak.yaml' } }"""));
    }

    @Test
    void readShouldNotMergeTaggedKey() throws IOException {
        assertNotLeaked(withSchema("""
                type: object
                              discriminator:
                                propertyName: kind
                                mapping: { !!merge zz: { dog: 'leak.yaml' } }"""));
    }

    @Test
    void expandShouldAcceptReferenceToFileInSubdirectory() throws IOException {
        Path sub = Files.createDirectories(dir.resolve("sub"));
        Files.writeString(sub.resolve("pet.yaml"), """
                type: object
                properties: { name: { type: string } }
                """);
        OasClientExpander.Result result = expandAll(client(
                referencing("3.0.3", "'sub/pet.yaml'"), null, "", "createPet: {}\n"));
        assertTrue(result.errors().isEmpty(), result.errors().toString());
    }

    @Test
    void expandShouldRefuseDiscriminatorMappingOutsideDirectory() throws IOException {
        assertError(discriminated("'../outside.yaml#/Secret'"), "createPet: {}\n",
                "../outside.yaml");
    }

    @Test
    void expandShouldRefuseRemoteDiscriminatorMapping() throws IOException {
        assertError(discriminated("'http://127.0.0.1:9/x.yaml#/S'"), "createPet: {}\n",
                "http://127.0.0.1:9/x.yaml");
    }

    @Test
    void expandShouldAcceptDiscriminatorMappingToSchemaName() throws IOException {
        OasClientExpander.Result result = expandAll(client(discriminated("Dog"), null, "",
                "createPet: {}\n"));
        assertTrue(result.errors().isEmpty(), result.errors().toString());
    }

    @Test
    void expandShouldAcceptPercentEncodedFragment() throws IOException {
        // A JSON pointer in a fragment is URI-encoded: only the path before '#' is refused
        Files.writeString(dir.resolve("pet.yaml"), """
                components:
                  schemas:
                    Pet One: { type: object, properties: { name: { type: string } } }
                """);
        OasClientExpander.Result result = expandAll(client(
                referencing("3.1.0", "'pet.yaml#/components/schemas/Pet%20One'"), null, "",
                "createPet: {}\n"));
        // The 3.1 resolver decodes the pointer, so the reference resolves: no error at all
        assertTrue(result.errors().isEmpty(), result.errors().toString());
    }

    @Test
    void expandShouldRefuseRemoteReference() throws IOException {
        assertError(referencing("3.0.3", "'https://example.com/pet.yaml'"), "createPet: {}\n",
                "$ref 'https://example.com/pet.yaml'");
    }

    @Test
    void expandShouldRefuseYamlAlias() throws IOException {
        Files.writeString(dir.resolve("api.yaml"), """
                openapi: 3.0.3
                info: { title: t, version: '1' }
                servers: [ { url: 'https://api.example.com' } ]
                x-shared: &shared { description: ok }
                paths:
                  /pets:
                    get:
                      operationId: listPets
                      responses: { '200': *shared }
                """);

        OasClientExpander.Result result = expandAll(client("./api.yaml", null, "",
                "listPets: {}\n"));

        assertTrue(result.errors().stream().anyMatch(e -> e.contains("YAML alias '*shared'")),
                result.errors().toString());
    }

    /** Writes a 3.0.3 api.yaml whose createPet body schema maps "dog" to the given value. */
    private String discriminated(String mapping) throws IOException {
        Files.writeString(dir.resolve("api.yaml"), """
                openapi: 3.0.3
                info: { title: t, version: '1' }
                servers: [ { url: 'https://api.example.com' } ]
                paths:
                  /pets:
                    post:
                      operationId: createPet
                      requestBody:
                        content:
                          application/json:
                            schema:
                              type: object
                              properties: { kind: { type: string } }
                              discriminator:
                                propertyName: kind
                                mapping: { dog: %s }
                      responses: { '200': { description: ok } }
                components:
                  schemas:
                    Dog: { type: object, properties: { kind: { type: string } } }
                """.formatted(mapping));
        return "./api.yaml";
    }

    /** Writes api.yaml with the given createPet body schema, and a decoy leak.yaml. */
    private String withSchema(String schema) throws IOException {
        Files.writeString(dir.resolve("leak.yaml"),
                "type: object\nproperties: { LEAKED: { type: string } }\n");
        Files.writeString(dir.resolve("api.yaml"), """
                openapi: 3.0.3
                info: { title: t, version: '1' }
                servers: [ { url: 'https://api.example.com' } ]
                paths:
                  /pets:
                    post:
                      operationId: createPet
                      requestBody:
                        content:
                          application/json:
                            schema:
                              %s
                      responses: { '200': { description: ok } }
                """.formatted(schema));
        return "./api.yaml";
    }

    /** The decoy is never part of what swagger-parser read, whatever the check made of it. */
    private void assertNotLeaked(String specPath) {
        List<String> errors = new ArrayList<>();
        OpenAPI api = OasClientExpander.read(specPath, dir, "test", errors);
        assertTrue(errors.isEmpty(), errors.toString());
        assertFalse(Json.pretty(api).contains("LEAKED"), Json.pretty(api));
    }

    /** Writes api.yaml, whose createPet body schema is the given $ref, quoted. */
    private String referencing(String version, String ref) throws IOException {
        Files.writeString(dir.resolve("api.yaml"), """
                openapi: %s
                info: { title: t, version: '1' }
                servers: [ { url: 'https://api.example.com' } ]
                paths:
                  /pets:
                    post:
                      operationId: createPet
                      requestBody:
                        content:
                          application/json:
                            schema: { $ref: %s }
                      responses: { '200': { description: ok } }
                """.formatted(version, ref));
        return "./api.yaml";
    }

    @Test
    void expandShouldFollowExternalReferenceInsideDirectory() throws IOException {
        Files.createDirectory(dir.resolve("schemas"));
        Files.writeString(dir.resolve("schemas/pet.yaml"), """
                type: object
                properties:
                  name: { type: string }
                """);
        Files.writeString(dir.resolve("api.yaml"), """
                openapi: 3.0.3
                info: { title: t, version: '1' }
                servers: [ { url: 'https://api.example.com' } ]
                paths:
                  /pets:
                    post:
                      operationId: createPet
                      requestBody:
                        content:
                          application/json:
                            schema: { $ref: './schemas/pet.yaml' }
                      responses: { '200': { description: ok } }
                """);
        OasClientSpec oas = client("./api.yaml", null, "", "createPet: {}\n");

        HttpClientSpec http = expand(oas);

        assertEquals(Map.of("name", "{{name}}"),
                ((Map<?, ?>) operation(http, "createPet").getBody()).get("data"));
    }

    @Test
    void expandShouldRefuseIdThatMovesReferenceResolution() throws IOException {
        Files.writeString(dir.resolve("pet.yaml"), "type: object\n");
        Files.writeString(dir.resolve("api.yaml"), """
                openapi: 3.1.0
                info: { title: t, version: '1' }
                servers: [ { url: 'https://api.example.com' } ]
                paths:
                  /pets:
                    post:
                      operationId: createPet
                      requestBody:
                        content:
                          application/json:
                            schema:
                              $id: 'http://127.0.0.1:9/x/'
                              $ref: pet.yaml
                      responses: { '200': { description: ok } }
                """);
        OasClientSpec oas = client("./api.yaml", null, "", "createPet: {}\n");

        OasClientExpander.Result result = expandAll(oas);

        assertTrue(result.errors().stream().anyMatch(e -> e.contains("has $id")),
                result.errors().toString());
    }

    @Test
    void expandShouldRefuseReferenceThatDoesNotResolve() throws IOException {
        Files.writeString(dir.resolve("parts.yaml"), "other: { name: x, in: query }\n");
        Files.writeString(dir.resolve("api.yaml"), """
                openapi: 3.0.3
                info: { title: t, version: '1' }
                servers: [ { url: 'https://api.example.com' } ]
                paths:
                  /pets:
                    get:
                      operationId: listPets
                      parameters:
                        - $ref: 'parts.yaml#/nope'
                      responses: { '200': { description: ok } }
                """);
        OasClientSpec oas = client("./api.yaml", null, "", "listPets: {}\n");

        OasClientExpander.Result result = expandAll(oas);

        assertTrue(result.errors().stream().anyMatch(e -> e.contains("does not resolve")),
                result.errors().toString());
    }

    @Test
    void expandShouldRefuseRequiredCookieParameter() throws IOException {
        assertCookie(true, "is required, but the HTTP adapter sends no cookie");
    }

    @Test
    void expandShouldLeaveOptionalCookieParameterOutWithWarning() throws IOException {
        OasClientExpander.Result result = assertCookie(false, null);

        assertTrue(result.warnings().stream().anyMatch(w -> w.contains("cookie parameter 'session'")),
                result.warnings().toString());
    }

    private OasClientExpander.Result assertCookie(boolean required, String error)
            throws IOException {
        Files.writeString(dir.resolve("api.yaml"), """
                openapi: 3.0.3
                info: { title: t, version: '1' }
                servers: [ { url: 'https://api.example.com' } ]
                paths:
                  /pets:
                    get:
                      operationId: listPets
                      parameters:
                        - { name: session, in: cookie, required: %s, schema: { type: string } }
                      responses: { '200': { description: ok } }
                """.formatted(required));
        OasClientExpander.Result result = expandAll(client("./api.yaml", null, "",
                "listPets: {}\n"));
        if (error != null) {
            assertTrue(result.errors().stream().anyMatch(e -> e.contains(error)),
                    result.errors().toString());
        } else {
            assertEquals(List.of(), result.errors());
        }
        return result;
    }

    @Test
    void expandShouldSendTextBodyWithItsContentType() throws IOException {
        Files.writeString(dir.resolve("api.yaml"), """
                openapi: 3.0.3
                info: { title: t, version: '1' }
                servers: [ { url: 'https://api.example.com' } ]
                paths:
                  /notes:
                    post:
                      operationId: addNote
                      requestBody:
                        content:
                          text/plain:
                            schema: { type: string }
                      responses: { '200': { description: ok } }
                """);
        HttpClientOperationSpec op = operation(expand(client("./api.yaml", null, "",
                "addNote: {}\n")), "addNote");

        assertEquals("text/plain", httpInput(op, "Content-Type").getValue());
    }

    @Test
    void expandShouldTypeNestedBodyInputFromContract() throws IOException {
        HttpClientOperationSpec op = operation(expand(nestedOrder("""
                createOrder:
                  inputParameters:
                    quantity: { wireName: item.quantity }
                """)), "createOrder");

        InputParameterSpec quantity = contractInput(op, "quantity");
        assertEquals("integer", quantity.getType());
        assertTrue(quantity.isRequired());
    }

    @Test
    void expandShouldSendFixedNestedBodyValueWithContractType() throws IOException {
        Map<?, ?> data = (Map<?, ?>) ((Map<?, ?>) operation(expand(nestedOrder("""
                createOrder:
                  inputParameters:
                    quantity: { wireName: item.quantity, value: "5" }
                """)), "createOrder").getBody()).get("data");

        assertEquals(Map.of("quantity", java.math.BigInteger.valueOf(5)), data.get("item"));
    }

    @Test
    void expandShouldRefuseWideningNestedBodyInputType() throws IOException {
        OasClientExpander.Result result = expandAll(nestedOrder("""
                createOrder:
                  inputParameters:
                    quantity: { wireName: item.quantity, type: string }
                """));

        assertTrue(result.errors().stream().anyMatch(e -> e.contains("can only be narrowed")),
                result.errors().toString());
    }

    private OasClientSpec nestedOrder(String operations) throws IOException {
        Files.writeString(dir.resolve("api.yaml"), """
                openapi: 3.0.3
                info: { title: t, version: '1' }
                servers: [ { url: 'https://api.example.com' } ]
                paths:
                  /orders:
                    post:
                      operationId: createOrder
                      requestBody:
                        required: true
                        content:
                          application/json:
                            schema:
                              type: object
                              required: [item]
                              properties:
                                item:
                                  type: object
                                  required: [quantity]
                                  properties:
                                    quantity: { type: integer }
                      responses: { '200': { description: ok } }
                """);
        return client("./api.yaml", null, "", operations);
    }

    @Test
    void expandShouldRequireBaseUriWhenServerIsRelative() throws IOException {
        Files.writeString(dir.resolve("api.json"), """
                {"openapi": "3.0.3", "info": {"title": "t", "version": "1"},
                 "servers": [{"url": "/v1"}],
                 "paths": {"/pets": {"get": {"operationId": "listPets",
                   "responses": {"200": {"description": "ok"}}}}}}
                """);
        OasClientSpec oas = client("./api.json", null, "", "listPets: {}\n");

        assertTrue(expandAll(oas).errors().get(0).contains("declare baseUri"));
    }

    @Test
    void expandShouldReadSwagger2Document() throws IOException {
        Files.writeString(dir.resolve("swagger.yaml"), """
                swagger: '2.0'
                info: { title: t, version: '1' }
                host: api.example.com
                basePath: /v2
                schemes: [https]
                paths:
                  /pets/{petId}:
                    get:
                      operationId: getPetById
                      parameters:
                        - { name: petId, in: path, required: true, type: integer }
                      responses: { '200': { description: ok } }
                """);
        OasClientSpec oas = client("./swagger.yaml", null, "", "getPetById: {}\n");

        HttpClientSpec http = expand(oas);

        assertEquals("https://api.example.com/v2", http.getBaseUri());
        assertEquals("/pets/{{petId}}", resource(http, "getPetById").getPath());
    }

    @Test
    void expandAllShouldReplaceOasEntryWithHttpAdapter() throws IOException {
        IkanosSpec spec = spec(client(null, "", "getPetById: {}\n"));

        OasClientExpander.expandAll(spec, dir);

        ClientSpec consumed = spec.getCapability().getConsumes().get(0);
        assertInstanceOf(HttpClientSpec.class, consumed);
        assertEquals("petstore", consumed.getNamespace());
    }

    @Test
    void expandAllShouldLeaveEntryInErrorUnchanged() throws IOException {
        IkanosSpec spec = spec(client(null, "", "deletePet: {}\n"));

        OasClientExpander.Result result = OasClientExpander.expandAll(spec, dir);

        assertFalse(result.errors().isEmpty());
        assertInstanceOf(OasClientSpec.class, spec.getCapability().getConsumes().get(0));
    }

    // -- inputs the document does not declare (#1427) ------------------------------------------

    @Test
    void expandShouldSendUndeclaredQueryParameterGivenIn() throws IOException {
        HttpClientOperationSpec op = operation(expanded("""
                listPets:
                  inputParameters:
                    page: { in: query, type: integer, default: 1 }
                """), "listPets");

        assertEquals("query", httpInput(op, "page").getIn());
        InputParameterSpec page = contractInput(op, "page");
        assertEquals("integer", page.getType());
        assertFalse(page.isRequired());
    }

    @Test
    void expandShouldSendUndeclaredHeaderUnderItsWireName() throws IOException {
        HttpClientOperationSpec op = operation(expanded("""
                listPets:
                  inputParameters:
                    trace-id: { wireName: X-Trace-Id, in: header, required: true }
                """), "listPets");

        InputParameterSpec header = httpInput(op, "trace-id");
        assertEquals("header", header.getIn());
        assertEquals("X-Trace-Id", header.getWireName());
        assertTrue(contractInput(op, "trace-id").isRequired());
    }

    @Test
    void expandShouldSendFixedUndeclaredQueryValue() throws IOException {
        HttpClientOperationSpec op = operation(expanded("""
                listPets:
                  inputParameters:
                    per-page: { wireName: per_page, in: query, value: "100" }
                """), "listPets");

        assertEquals("100", httpInput(op, "per-page").getValue());
        assertNull(contractInput(op, "per-page"));
    }

    @Test
    void expandShouldWriteUndeclaredBodyFieldsInsideJsonBody() throws IOException {
        Map<?, ?> data = (Map<?, ?>) ((Map<?, ?>) operation(expanded("""
                createPet:
                  inputParameters:
                    color: { in: body }
                    nickname: { wireName: owner.nickname, in: body }
                """), "createPet").getBody()).get("data");

        assertEquals("{{color}}", data.get("color"));
        assertEquals(Map.of("nickname", "{{nickname}}"), data.get("owner"));
        assertEquals("{{name}}", data.get("name"));
    }

    @Test
    void expandShouldKeepDeclaredSiblingsOfUndeclaredNestedField() throws IOException {
        HttpClientOperationSpec op = operation(expanded("""
                createPet:
                  inputParameters:
                    owner-email: { wireName: owner.email }
                    nickname: { wireName: owner.nickname, in: body }
                """), "createPet");

        Map<?, ?> data = (Map<?, ?>) ((Map<?, ?>) op.getBody()).get("data");
        assertEquals(Map.of("email", "{{owner-email}}", "nickname", "{{nickname}}"),
                data.get("owner"));
        assertNull(contractInput(op, "owner"));
    }

    @Test
    void expandShouldFillUndeclaredPathPlaceholder() throws IOException {
        Files.writeString(dir.resolve("api.yaml"), """
                openapi: 3.0.3
                info: { title: t, version: '1' }
                servers: [ { url: 'https://api.example.com' } ]
                paths:
                  /things/{thingId}:
                    get:
                      operationId: getThing
                      responses: { '200': { description: ok } }
                """);
        HttpClientSpec http = expand(client("./api.yaml", null, "", """
                getThing:
                  inputParameters:
                    thing-id: { wireName: thingId, in: path }
                """));
        HttpClientOperationSpec op = operation(http, "getThing");

        assertEquals("/things/{{thing-id}}", resource(http, "getThing").getPath());
        assertTrue(contractInput(op, "thing-id").isRequired());
    }

    @Test
    void expandShouldRefuseUndeclaredPathInputThePathDoesNotHave() throws IOException {
        assertError("""
                getPetById:
                  inputParameters:
                    owner-id: { wireName: ownerId, in: path }
                """, "path has no placeholder '{ownerId}'");
    }

    @Test
    void expandShouldStillRefuseUndeclaredNameWithoutIn() throws IOException {
        assertError("""
                listPets:
                  inputParameters:
                    statuss: {}
                """, "names 'statuss', which the contract operation does not have: add in");
    }

    @Test
    void expandShouldRefuseInThatContradictsTheContract() throws IOException {
        assertError("""
                listPets:
                  inputParameters:
                    status: { in: header }
                """, "names 'status' in header, but the contract has it in query");
    }

    @Test
    void expandShouldRefuseUndeclaredBodyFieldWithoutJsonBody() throws IOException {
        assertError("""
                getPetById:
                  inputParameters:
                    color: { in: body }
                """, "the contract operation has no JSON object body");
    }

    @Test
    void expandShouldWarnAboutUndeclaredInputs() throws IOException {
        OasClientExpander.Result result = expandAll(client(null, "", """
                listPets:
                  inputParameters:
                    page: { in: query }
                    trace-id: { wireName: X-Trace-Id, in: header }
                """));

        assertEquals(List.of(), result.errors());
        assertTrue(result.warnings().stream().anyMatch(w -> w.contains("listPets")
                && w.contains("query 'page'") && w.contains("header 'X-Trace-Id'")),
                result.warnings().toString());
    }

    @Test
    void expandShouldNotWarnAboutUndeclaredInputsWhenIgnored() throws IOException {
        OasClientExpander.Result result = expandAll(client(null, "undeclaredInputs: ignore\n", """
                listPets:
                  inputParameters:
                    page: { in: query }
                """));

        assertEquals(List.of(), result.errors());
        assertFalse(result.warnings().stream().anyMatch(w -> w.contains("not in the contract")),
                result.warnings().toString());
    }

    @Test
    void expandShouldBindHeaderNamedInOtherCase() throws IOException {
        HttpClientOperationSpec op = operation(expanded("""
                listPets:
                  inputParameters:
                    api: { wireName: x-api-version, in: header }
                """), "listPets");

        assertEquals("X-Api-Version", httpInput(op, "api").getWireName());
        assertNull(contractInput(op, "X-Api-Version"));
    }

    @Test
    void expandShouldRefuseApiKeyOfSecuritySchemesAsUndeclaredInput() throws IOException {
        assertError("""
                listPets:
                  inputParameters:
                    key: { wireName: X-Api-Key, in: header }
                """, "is an API key of the document's securitySchemes");
    }

    @Test
    void expandShouldRefuseUndeclaredInputTheAdapterAlreadySends() throws IOException {
        assertErrors(expandAll(client(null, """
                inputParameters:
                  x-api-version: { in: header, value: "2026-01" }
                """, """
                listPets:
                  inputParameters:
                    version: { wireName: X-Api-Version, in: header }
                    trace: { wireName: X-Trace-Id, in: header }
                """)), "the adapter's own inputParameters already send");
    }

    @Test
    void expandShouldRefuseUndeclaredMemberBelowScalarField() throws IOException {
        assertError("""
                createPet:
                  inputParameters:
                    x: { wireName: status.foo, in: body }
                """, "types 'status' as no object");
    }

    @Test
    void expandShouldRefuseTwoUndeclaredInputsForOneParameter() throws IOException {
        assertError("""
                listPets:
                  inputParameters:
                    a: { wireName: page, in: query }
                    b: { wireName: page, in: query }
                """, "two inputs name the query parameter 'page'");
    }

    @Test
    void expandShouldAddFieldsToFreeFormObjectBody() throws IOException {
        Files.writeString(dir.resolve("api.yaml"), """
                openapi: 3.0.3
                info: { title: t, version: '1' }
                servers: [ { url: 'https://api.example.com' } ]
                paths:
                  /events:
                    post:
                      operationId: sendEvent
                      requestBody:
                        content:
                          application/json:
                            schema: { type: object }
                      responses: { '200': { description: ok } }
                """);
        HttpClientOperationSpec op = operation(expand(client("./api.yaml", null, "", """
                sendEvent:
                  inputParameters:
                    kind: { in: body }
                """)), "sendEvent");

        Map<?, ?> body = (Map<?, ?>) op.getBody();
        assertEquals("json", body.get("type"));
        assertEquals(Map.of("kind", "{{kind}}"), body.get("data"));
        assertNull(contractInput(op, "body"));
    }

    @Test
    void expandShouldRefuseUndeclaredApiKeyAuthorizationAndContentType() throws IOException {
        assertError("""
                createPet:
                  inputParameters:
                    key: { wireName: X-Api-Key, in: header, value: other }
                """, "is an API key of the document's securitySchemes");
        assertError("""
                createPet:
                  inputParameters:
                    auth: { wireName: Authorization, in: header, value: Bearer x }
                """, "which authentication sends");
        assertError("""
                createPet:
                  inputParameters:
                    ct: { wireName: content-type, in: header, value: application/json }
                """, "set contentType instead");
    }

    @Test
    void expandShouldExplainWhyDeclaredParameterIsNoInputWithoutIn() throws IOException {
        assertError("""
                listPets:
                  inputParameters:
                    key: { wireName: X-Api-Key }
                """, "names the header parameter 'X-Api-Key', which is an API key");
    }

    @Test
    void expandShouldNotWarnWhenOperationFailsAfterBinding() throws IOException {
        OasClientExpander.Result result = expandAll(client(null, "", """
                listPets:
                  inputParameters:
                    limit: { wireName: page, in: query }
                """));

        assertFalse(result.errors().isEmpty());
        assertFalse(result.warnings().stream().anyMatch(w -> w.contains("not in the contract")),
                result.warnings().toString());
    }

    @Test
    void expandShouldTypeFixedUndeclaredBodyValueByEntryType() throws IOException {
        Map<?, ?> data = (Map<?, ?>) ((Map<?, ?>) operation(expanded("""
                createPet:
                  inputParameters:
                    age: { in: body, type: integer, value: "5" }
                    flag: { in: body, type: boolean, value: "true" }
                """), "createPet").getBody()).get("data");

        assertEquals(java.math.BigInteger.valueOf(5), data.get("age"));
        assertEquals(Boolean.TRUE, data.get("flag"));
    }

    @Test
    void expandShouldRefuseKeyNamedLikeGeneratedContentTypeHeader() throws IOException {
        assertError("""
                createPet:
                  contentType: application/merge-patch+json
                  inputParameters:
                    Content-Type: { wireName: X-Ct, in: header, value: zzz }
                  body: { type: json, data: { name: "{{name}}" } }
                """, "has the name of the Content-Type header the body is sent with");
    }

    @Test
    void expandShouldRefuseReadOnlyBodyField() throws IOException {
        assertError("""
                createPet:
                  inputParameters:
                    id: { in: body }
                """, "names the body field 'id', which the contract marks readOnly");
        assertError("""
                createPet:
                  inputParameters:
                    id: {}
                """, "names the body field 'id', which the contract marks readOnly");
    }

    @Test
    void expandShouldSendDeclaredAcceptHeaderWithoutCallingItUndeclared() throws IOException {
        Files.writeString(dir.resolve("api.yaml"), """
                openapi: 3.0.3
                info: { title: t, version: '1' }
                servers: [ { url: 'https://api.example.com' } ]
                paths:
                  /pets:
                    get:
                      operationId: listPets
                      parameters:
                        - { name: Accept, in: header, schema: { type: string } }
                        - { name: session, in: cookie, schema: { type: string } }
                      responses: { '200': { description: ok } }
                """);
        OasClientExpander.Result result = expandAll(client("./api.yaml", null, "", """
                listPets:
                  inputParameters:
                    accept: { in: header, value: application/vnd.raw+json }
                """));

        assertEquals(List.of(), result.errors());
        assertFalse(result.warnings().stream().anyMatch(w -> w.contains("not in the contract")),
                result.warnings().toString());
        assertErrors(expandAll(client("./api.yaml", null, "", """
                listPets:
                  inputParameters:
                    accept: {}
                """)), "OpenAPI says to ignore in the document: add in: header");
        assertErrors(expandAll(client("./api.yaml", null, "", """
                listPets:
                  inputParameters:
                    session: {}
                """)), "is a cookie, which the HTTP adapter does not send");
    }

    @Test
    void expandShouldWarnAboutShapedBodyWithoutContractRequestBody() throws IOException {
        OasClientExpander.Result result = expandAll(client(null, "", """
                listPets:
                  body: { type: json, data: { q: "{{q}}" } }
                """));

        assertEquals(List.of(), result.errors());
        assertTrue(result.warnings().stream().anyMatch(w -> w.contains("no request body")),
                result.warnings().toString());
    }

    @Test
    void expandShouldNotAdviseInForParameterRefusedForItsSerialization() throws IOException {
        OasClientExpander.Result result = expandAll(client(null, "", """
                search:
                  inputParameters:
                    filter: { value: x }
                """));

        assertErrors(result, "style deepObject");
        assertFalse(result.errors().stream().anyMatch(e -> e.contains("add in")),
                result.errors().toString());
    }

    @Test
    void expandShouldRefuseNestedReadOnlyBodyField() throws IOException {
        Files.writeString(dir.resolve("api.yaml"), """
                openapi: 3.0.3
                info: { title: t, version: '1' }
                servers: [ { url: 'https://api.example.com' } ]
                paths:
                  /pets:
                    post:
                      operationId: createPet
                      requestBody:
                        content:
                          application/json:
                            schema:
                              type: object
                              properties:
                                owner:
                                  type: object
                                  properties:
                                    id: { type: integer, readOnly: true }
                                    meta:
                                      type: object
                                      readOnly: true
                                      properties:
                                        y: { type: string }
                      responses: { '200': { description: ok } }
                """);
        for (String entry : List.of("{ wireName: owner.id }",
                "{ wireName: owner.id, in: body }")) {
            assertErrors(expandAll(client("./api.yaml", null, "", """
                    createPet:
                      inputParameters:
                        oid: %s
                    """.formatted(entry))), "'owner.id', which the contract marks readOnly");
        }
        assertErrors(expandAll(client("./api.yaml", null, "", """
                createPet:
                  inputParameters:
                    mx: { wireName: owner.meta.x }
                """)), "'owner.meta', which the contract marks readOnly");
    }

    @Test
    void expandShouldNotWarnWhenAnEntryFails() throws IOException {
        OasClientExpander.Result result = expandAll(client(null, "", """
                listPets:
                  inputParameters:
                    page: { in: query }
                    statuss: {}
                """));

        assertFalse(result.errors().isEmpty());
        assertFalse(result.warnings().stream().anyMatch(w -> w.contains("not in the contract")),
                result.warnings().toString());
    }

    // -- a body the capability shapes (#1427) ---------------------------------------------------

    @Test
    void expandShouldSendShapedBodyWithContentTypeItSets() throws IOException {
        HttpClientOperationSpec op = operation(expanded("""
                createPet:
                  contentType: application/merge-patch+json
                  body: { type: json, data: { name: "{{name}}" } }
                """), "createPet");

        assertEquals("application/merge-patch+json", httpInput(op, "Content-Type").getValue());
    }

    @Test
    void expandShouldRefuseBodyFieldEntryNextToShapedBodyOfOtherMediaType()
            throws IOException {
        assertError("""
                createPet:
                  contentType: text/plain
                  inputParameters:
                    name: {}
                  body: "Pet {{name}}"
                """, "input 'name' writes the request body, which body replaces");
    }

    @Test
    void expandShouldSendShapedBodyInPlaceOfContractBody() throws IOException {
        HttpClientOperationSpec op = operation(expanded("""
                createPet:
                  body:
                    type: json
                    data:
                      pet: { name: "{{name}}", tags: ["{{tag}}"] }
                """), "createPet");

        Map<?, ?> body = (Map<?, ?>) op.getBody();
        assertEquals("json", body.get("type"));
        assertEquals(Map.of("pet", Map.of("name", "{{name}}", "tags", List.of("{{tag}}"))),
                body.get("data"));
        assertNull(contractInput(op, "name"));
        assertNull(contractInput(op, "status"));
        assertEquals("POST", op.getMethod());
    }

    @Test
    void expandShouldKeepContractParametersNextToShapedBody() throws IOException {
        Files.writeString(dir.resolve("api.yaml"), """
                openapi: 3.0.3
                info: { title: t, version: '1' }
                servers: [ { url: 'https://api.example.com' } ]
                paths:
                  /projects/{id}/notes:
                    post:
                      operationId: addNote
                      parameters:
                        - { name: id, in: path, required: true, schema: { type: integer } }
                      requestBody:
                        content:
                          application/json:
                            schema:
                              type: object
                              properties:
                                body: { type: string }
                      responses: { '200': { description: ok } }
                """);
        HttpClientOperationSpec op = operation(expand(client("./api.yaml", null, "", """
                addNote:
                  body: { type: json, data: { body: "Note: {{text}}" } }
                """)), "addNote");

        assertEquals("integer", contractInput(op, "id").getType());
        assertNull(contractInput(op, "body"));
    }

    @Test
    void expandShouldSendShapedTextBodyWithContractContentType() throws IOException {
        Files.writeString(dir.resolve("api.yaml"), """
                openapi: 3.0.3
                info: { title: t, version: '1' }
                servers: [ { url: 'https://api.example.com' } ]
                paths:
                  /notes:
                    post:
                      operationId: addNote
                      requestBody:
                        content:
                          text/plain:
                            schema: { type: string }
                      responses: { '200': { description: ok } }
                """);
        HttpClientOperationSpec op = operation(expand(client("./api.yaml", null, "", """
                addNote:
                  body: { type: text, data: "Note: {{text}}" }
                """)), "addNote");

        assertEquals(Map.of("type", "text", "data", "Note: {{text}}"), op.getBody());
        assertEquals("text/plain", httpInput(op, "Content-Type").getValue());
    }

    @Test
    void expandShouldRefuseBodyFieldEntryNextToShapedBody() throws IOException {
        assertError("""
                createPet:
                  inputParameters:
                    name: { default: Rex }
                  body: { type: json, data: { pet: { name: "{{name}}" } } }
                """, "input 'name' writes the request body, which body replaces");
    }

    @Test
    void expandShouldRefuseUndeclaredBodyEntryNextToShapedBody() throws IOException {
        assertError("""
                createPet:
                  inputParameters:
                    color: { in: body }
                  body: { type: json, data: { pet: { color: "{{color}}" } } }
                """, "input 'color' writes the request body, which body replaces");
    }

    // -- wrapping objects (#1511) ---------------------------------------------------------------

    /** A body wrapped in one object, as Lago's {"invoice": {...}}. */
    private static final String WRAPPED = """
            openapi: 3.0.3
            info: { title: t, version: '1' }
            servers: [ { url: 'https://api.example.com' } ]
            paths:
              /invoices/{id}:
                put:
                  operationId: updateInvoice
                  parameters:
                    - { name: id, in: path, required: true, schema: { type: string } }
                  requestBody:
                    required: true
                    content:
                      application/json:
                        schema:
                          type: object
                          required: [invoice]
                          properties:
                            invoice:
                              type: object
                              required: [payment_status]
                              properties:
                                lago_id: { type: string, readOnly: true }
                                payment_status:
                                  type: string
                                  enum: [pending, succeeded]
                                metadata: { type: array, items: { type: object } }
                  responses: { '200': { description: ok } }
              /metrics:
                post:
                  operationId: createMetric
                  requestBody:
                    content:
                      application/json:
                        schema:
                          type: object
                          properties:
                            billable_metric:
                              type: object
                              properties:
                                code: { type: string }
                                name: { type: string }
                  responses: { '200': { description: ok } }
              /things/{id}:
                put:
                  operationId: updateThing
                  parameters:
                    - { name: id, in: path, required: true, schema: { type: string } }
                  requestBody:
                    content:
                      application/json:
                        schema:
                          type: object
                          properties:
                            thing:
                              type: object
                              properties:
                                id: { type: string }
                                label: { type: string }
                  responses: { '200': { description: ok } }
              /notes:
                post:
                  operationId: createNote
                  requestBody:
                    content:
                      application/json:
                        schema:
                          type: object
                          properties:
                            note:
                              type: object
                              properties:
                                $inputs: { type: string }
                                $$tag: { type: string }
                                text: { type: string }
                  responses: { '200': { description: ok } }
            """;

    private HttpClientOperationSpec wrapped(String operations, String name) throws IOException {
        Files.writeString(dir.resolve("api.yaml"), WRAPPED);
        return operation(expand(client("./api.yaml", null, "", operations)), name);
    }

    private static Map<?, ?> bodyData(HttpClientOperationSpec op) {
        return (Map<?, ?>) ((Map<?, ?>) op.getBody()).get("data");
    }

    @Test
    void expandShouldWriteFieldsOfWrappingObjectFromInputsOfTheirName() throws IOException {
        HttpClientOperationSpec op = wrapped("""
                updateInvoice: {}
                """, "updateInvoice");

        Map<String, Object> invoice = new java.util.LinkedHashMap<>();
        invoice.put("payment_status", "{{payment_status}}");
        invoice.put("metadata", "{{metadata}}");
        invoice.put("$keep", true);
        assertEquals(Map.of("invoice", invoice), bodyData(op));
    }

    @Test
    void expandShouldTypeFieldInputsOfWrappingObjectFromContract() throws IOException {
        HttpClientOperationSpec op = wrapped("""
                updateInvoice: {}
                """, "updateInvoice");

        InputParameterSpec status = contractInput(op, "payment_status");
        assertTrue(status.isRequired());
        assertEquals(List.of("pending", "succeeded"), status.getEnumeration());
        assertEquals("array", contractInput(op, "metadata").getType());
    }

    @Test
    void expandShouldOfferNoInputForWrappingObjectNorItsReadOnlyFields() throws IOException {
        HttpClientOperationSpec op = wrapped("""
                updateInvoice: {}
                """, "updateInvoice");

        assertNull(contractInput(op, "invoice"));
        assertNull(contractInput(op, "lago_id"));
    }

    @Test
    void expandShouldLeaveOptionalWrappingObjectOutWhenNoFieldIsSent() throws IOException {
        HttpClientOperationSpec op = wrapped("""
                createMetric: {}
                """, "createMetric");

        assertEquals(Map.of("billable_metric", Map.of("code", "{{code}}", "name", "{{name}}")),
                bodyData(op));
    }

    @Test
    void expandShouldKeepWrappingObjectAsOneInputWhenAnEntrySelectsIt() throws IOException {
        HttpClientOperationSpec op = wrapped("""
                updateInvoice:
                  inputParameters:
                    invoice: {}
                """, "updateInvoice");

        assertEquals(Map.of("invoice", "{{invoice}}"), bodyData(op));
        assertNull(contractInput(op, "payment_status"));
    }

    @Test
    void expandShouldKeepOtherFieldsAsInputsWhenDottedEntryRenamesOne() throws IOException {
        HttpClientOperationSpec op = wrapped("""
                createMetric:
                  inputParameters:
                    new_code: { wireName: billable_metric.code }
                """, "createMetric");

        assertEquals(Map.of("billable_metric",
                Map.of("code", "{{new_code}}", "name", "{{name}}")), bodyData(op));
    }

    @Test
    void expandShouldKeepWrappingObjectAsOneInputWhenFieldNameIsTaken() throws IOException {
        HttpClientOperationSpec op = wrapped("""
                updateThing: {}
                """, "updateThing");

        assertEquals(Map.of("thing", "{{thing}}"), bodyData(op));
    }

    @Test
    void expandShouldEscapeFieldsNamedLikeBodyMarkers() throws IOException {
        HttpClientOperationSpec op = wrapped("""
                createNote: {}
                """, "createNote");

        assertEquals(Map.of("note", Map.of("$$inputs", "{{inputs}}", "$$$tag", "{{tag}}",
                "text", "{{text}}")), bodyData(op));
    }

    // -- helpers --------------------------------------------------------------------------------

    private HttpClientSpec expanded(String operations) throws IOException {
        return expanded(null, operations);
    }

    private HttpClientSpec expanded(String baseUri, String operations) throws IOException {
        return expand(client(baseUri, "", operations));
    }

    private HttpClientSpec expand(OasClientSpec oas) {
        IkanosSpec spec = spec(oas);
        OasClientExpander.Result result = OasClientExpander.expandAll(spec, dir);
        assertEquals(List.of(), result.errors());
        return (HttpClientSpec) spec.getCapability().getConsumes().get(0);
    }

    private OasClientExpander.Result expandAll(OasClientSpec oas) {
        return OasClientExpander.expandAll(spec(oas), dir);
    }

    private void assertError(String operations, String expected) throws IOException {
        assertErrors(expandAll(client(null, "", operations)), expected);
    }

    private void assertError(String specPath, String operations, String expected)
            throws IOException {
        assertErrors(expandAll(client(specPath, null, "", operations)), expected);
    }

    private static void assertErrors(OasClientExpander.Result result, String expected) {
        assertTrue(result.errors().stream().anyMatch(error -> error.contains(expected)),
                "expected an error containing '" + expected + "', got " + result.errors());
    }

    private OasClientSpec client(String baseUri, String extra, String operations)
            throws IOException {
        Files.writeString(dir.resolve("petstore.yaml"), PETSTORE);
        return client("./petstore.yaml", baseUri, extra, operations);
    }

    private OasClientSpec client(String specPath, String baseUri, String extra,
            String operations) throws IOException {
        StringBuilder yaml = new StringBuilder()
                .append("type: oas\nnamespace: petstore\nspec: \"").append(specPath)
                .append("\"\n");
        if (baseUri != null) {
            yaml.append("baseUri: \"").append(baseUri).append("\"\n");
        }
        yaml.append(extra).append("operations:\n");
        operations.lines().forEach(line -> yaml.append("  ").append(line).append('\n'));
        return (OasClientSpec) IkanosMappers.lenientYaml().readValue(yaml.toString(),
                ClientSpec.class);
    }

    private static IkanosSpec spec(OasClientSpec oas) {
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue("""
                ikanos: "%s"
                capability:
                  consumes: []
                  exposes: []
                """.formatted(IKANOS), IkanosSpec.class);
        spec.getCapability().getConsumes().add(oas);
        return spec;
    }

    private static HttpClientResourceSpec resource(HttpClientSpec http, String name) {
        return http.getResources().get(name);
    }

    private static HttpClientOperationSpec operation(HttpClientSpec http, String name) {
        return resource(http, name).getOperations().get(name);
    }

    private static InputParameterSpec httpInput(HttpClientOperationSpec op, String name) {
        return op.getInputParameters().stream().filter(p -> name.equals(p.getName()))
                .findFirst().orElse(null);
    }

    private static InputParameterSpec contractInput(HttpClientOperationSpec op, String name) {
        return op.getContractInputs().stream().filter(p -> name.equals(p.getName()))
                .findFirst().orElse(null);
    }
}
