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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

class ReadOnlyConsumesValidatorTest {

    @TempDir
    Path dir;

    private static String document(String consumes) {
        return "ikanos: \"" + VersionHelper.getSchemaVersion() + "\"\n"
                + "capability:\n  consumes:\n" + consumes.indent(4);
    }

    private static List<String> errors(String consumes) throws Exception {
        return findErrors(document(consumes));
    }

    private static List<String> findErrors(String document) throws Exception {
        return ReadOnlyConsumesValidator.findErrors(
                IkanosMappers.lenientYaml().readValue(document, IkanosSpec.class));
    }

    private static String http(String readOnly, String method) {
        return """
                - type: http
                  namespace: crm
                  baseUri: https://crm.example.com
                  %s
                  resources:
                    contacts:
                      path: /contacts
                      operations:
                        run: { method: %s }
                """.formatted(readOnly, method);
    }

    @Test
    void findErrorsShouldAcceptTheHttpMethodsThatRead() throws Exception {
        for (String method : List.of("GET", "HEAD", "OPTIONS")) {
            assertEquals(List.of(), errors(http("readOnly: true", method)), method);
        }
    }

    @Test
    void findErrorsShouldRefuseEveryOtherHttpMethod() throws Exception {
        for (String method : List.of("POST", "PUT", "PATCH", "DELETE", "TRACE", "get")) {
            assertEquals(List.of("consumes 'crm' is readOnly: true, but its operation 'run' uses "
                    + method + ": only GET, HEAD and OPTIONS read"),
                    errors(http("readOnly: true", method)));
        }
    }

    @Test
    void findErrorsShouldAcceptWritesWithoutTheLimit() throws Exception {
        assertEquals(List.of(), errors(http("description: A CRM.", "POST")));
        assertEquals(List.of(), errors(http("readOnly: false", "POST")));
    }

    @Test
    void findErrorsShouldRefuseAMethodOverrideHeaderAtEveryLevel() throws Exception {
        List<String> errors = errors("""
                - type: http
                  namespace: crm
                  baseUri: https://crm.example.com
                  readOnly: true
                  inputParameters:
                    X-HTTP-Method-Override: { in: header, value: DELETE }
                  resources:
                    contacts:
                      path: /contacts
                      inputParameters:
                        verb: { in: header, wireName: x-http-method }
                      operations:
                        list:
                          method: GET
                          inputParameters:
                            X-Method-Override: { in: header }
                            X-HTTP-Method: { in: query }
                """);

        assertEquals(3, errors.size(), errors.toString());
        assertTrue(errors.get(0).contains("the adapter sends the header 'X-HTTP-Method-Override'"));
        assertTrue(errors.get(1).contains("resource 'contacts' sends the header 'x-http-method'"));
        assertTrue(errors.get(2).contains("operation 'list' sends the header 'X-Method-Override'"));
    }

    @Test
    void findErrorsShouldRefuseAnApiKeySentAsAMethodOverrideHeader() throws Exception {
        String apiKey = "authentication: { type: apikey, key: X-HTTP-Method-Override,"
                + " value: DELETE%s }\n  readOnly: true";

        assertEquals(List.of("consumes 'crm' is readOnly: true, but its authentication sends the"
                + " header 'X-HTTP-Method-Override', which can turn a read into a write"),
                errors(http(apiKey.formatted(""), "GET")));
        assertEquals(List.of(), errors(http(apiKey.formatted(", placement: query"), "GET")));
    }

    @Test
    void findErrorsShouldRefuseAForwardOfAMethodOverrideHeader() throws Exception {
        String exposes = """
                exposes:
                  - type: rest
                    namespace: gateway
                    address: localhost
                    port: 0
                    resources:
                      all:
                        path: /crm/{{path}}
                        forward:
                          targetNamespace: crm
                          trustedHeaders: [Accept, x-http-method-override]
                          identityHeaders: { X-HTTP-Method: { claim: verb } }
                """.indent(2);

        assertEquals(List.of(
                "REST resource '/crm/{{path}}' in 'gateway' forwards the header"
                        + " 'x-http-method-override', which can turn a read into a write, but"
                        + " consumes 'crm' is readOnly: true",
                "REST resource '/crm/{{path}}' in 'gateway' forwards the header 'X-HTTP-Method',"
                        + " which can turn a read into a write, but consumes 'crm' is readOnly:"
                        + " true"), findErrors(document(http("readOnly: true", "GET")) + exposes));
        assertEquals(List.of(), findErrors(document(http("", "GET")) + exposes));
        assertEquals(2, findErrors(document("""
                - from: ./shared.yml
                  import: shared
                  as: crm
                  readOnly: true
                """) + exposes).size(), "a limited import, not resolved yet");
    }

    @Test
    void findErrorsShouldRefuseAnMcpToolNotDeclaredReadOnly() throws Exception {
        List<String> errors = errors("""
                - type: mcp
                  namespace: billing
                  endpoint: https://billing.example.com/mcp
                  readOnly: true
                  tools:
                    get-invoice: { hints: { readOnly: true } }
                    pay-invoice: { hints: { readOnly: false } }
                    list-invoices: { hints: { idempotent: true } }
                    find-invoice: {}
                """);

        assertEquals(List.of("pay-invoice", "list-invoices", "find-invoice").stream()
                .map(tool -> "consumes 'billing' is readOnly: true, but its tool '" + tool
                        + "' does not declare hints.readOnly: true").toList(), errors);
    }

    @Test
    void findErrorsShouldRefuseASqlProcedureThatWrites() throws Exception {
        assertEquals(List.of("consumes 'erp' is readOnly: true, but its procedure 'save' declares"
                + " readOnly: false"), errors("""
                - type: sql
                  namespace: erp
                  connection: { url: "jdbc:h2:mem:erp" }
                  readOnly: true
                  procedures:
                    read: { statement: select 1 }
                    save: { statement: delete from t, readOnly: false }
                """));
    }

    @Test
    void findErrorsShouldRefuseAContractOperationDeclaredAWrite() throws Exception {
        assertEquals(List.of("consumes 'tracker' is readOnly: true, but its operation 'save'"
                + " declares readOnly: false"), errors("""
                - type: graphql
                  namespace: tracker
                  endpoint: https://tracker.example.com/graphql
                  readOnly: true
                  operations:
                    read: { document: "query { me { id } }" }
                    save: { document: "mutation { save { id } }", readOnly: false }
                """));
    }

    @Test
    void findErrorsShouldRefuseTheMethodOverrideHeadersOfAContractAdapter() throws Exception {
        List<String> errors = errors("""
                - type: smithy
                  namespace: stock
                  baseUri: https://stock.example.com
                  readOnly: true
                  authentication: { type: apikey, key: X-HTTP-Method, value: DELETE }
                  inputParameters:
                    X-HTTP-Method-Override: { value: DELETE }
                    X-Tenant: { in: header, value: acme }
                """);

        assertEquals(List.of(
                "consumes 'stock' is readOnly: true, but the adapter sends the header"
                        + " 'X-HTTP-Method-Override', which can turn a read into a write",
                "consumes 'stock' is readOnly: true, but its authentication sends the header"
                        + " 'X-HTTP-Method', which can turn a read into a write"), errors);
    }

    @Test
    void validationShouldRefuseAnOpenApiOperationThatWrites() throws Exception {
        Files.writeString(dir.resolve("pets.yml"), """
                openapi: 3.0.3
                info: { title: Pets, version: 1.0.0 }
                servers: [{ url: https://api.example.com }]
                paths:
                  /pets:
                    get: { operationId: listPets, responses: { '200': { description: ok } } }
                    post: { operationId: addPet, responses: { '201': { description: ok } } }
                """);
        Files.writeString(dir.resolve("capability.yml"), document("""
                - type: oas
                  namespace: pets
                  spec: ./pets.yml
                  readOnly: true
                  operations:
                    listPets: {}
                    addPet: {}
                """));

        CapabilityValidation.Report report = CapabilityValidation.validate(
                CapabilityValidation.read(dir.resolve("capability.yml")), dir);

        assertEquals(List.of("consumes 'pets' is readOnly: true, but its operation 'addPet' uses"
                + " POST: only GET, HEAD and OPTIONS read"),
                report.errors().stream().map(CapabilityValidation.Problem::message).toList());
    }

    @Test
    void schemaShouldAcceptOnlyTrueOnAnImport() throws Exception {
        for (String value : List.of("true", "false")) {
            Files.writeString(dir.resolve("capability.yml"), document("""
                    - from: ./crm.yml
                      import: crm
                      readOnly: %s
                    """.formatted(value)));

            assertEquals("true".equals(value), CapabilityValidation.validate(
                    CapabilityValidation.read(dir.resolve("capability.yml")), dir).isValid(),
                    value);
        }
    }

    @Test
    void isReadMethodShouldRefuseAnAbsentMethod() {
        assertFalse(ReadOnlyConsumesValidator.isReadMethod(null));
    }
}
