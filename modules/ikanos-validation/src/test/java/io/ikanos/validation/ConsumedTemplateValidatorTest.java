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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.consumes.http.HttpClientSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

public class ConsumedTemplateValidatorTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();

    @Test
    void findErrorsShouldReportUnclosedSectionInBodyWithOperationName() throws Exception {
        List<String> errors = ConsumedTemplateValidator.findErrors(spec("""
                              body:
                                type: "json"
                                data: '{"a":1{{#x}},"x":{{x}}}'
                """, "/items"));

        assertEquals(1, errors.size(), errors.toString());
        assertTrue(errors.get(0).contains("svc.create"), errors.get(0));
        assertTrue(errors.get(0).contains("body"), errors.get(0));
    }

    @Test
    void findErrorsShouldReportInvalidTemplateInResourcePath() throws Exception {
        List<String> errors = ConsumedTemplateValidator.findErrors(spec("", "/items/{{#id}}"));

        assertEquals(1, errors.size(), errors.toString());
        assertTrue(errors.get(0).contains("path"), errors.get(0));
    }

    @Test
    void findErrorsShouldReportInvalidTemplateInInputParameterValue() throws Exception {
        List<String> errors = ConsumedTemplateValidator.findErrors(spec("""
                              inputParameters:
                                X-Trace:
                                  in: "header"
                                  value: "trace-{{/id}}"
                """, "/items"));

        assertEquals(1, errors.size(), errors.toString());
        assertTrue(errors.get(0).contains("X-Trace"), errors.get(0));
    }

    @Test
    void findErrorsShouldReportInvalidTemplateInsideStructuredBody() throws Exception {
        List<String> errors = ConsumedTemplateValidator.findErrors(spec("""
                              body:
                                type: "json"
                                data:
                                  name: "{{#n}}"
                """, "/items"));

        assertEquals(1, errors.size(), errors.toString());
    }

    @Test
    void findErrorsShouldReportInvalidTemplateInFormField() throws Exception {
        List<String> errors = ConsumedTemplateValidator.findErrors(spec("""
                              body:
                                type: "formUrlEncoded"
                                data:
                                  scope: "{{^s}}"
                """, "/items"));

        assertEquals(1, errors.size(), errors.toString());
    }

    @Test
    void findErrorsShouldAcceptValidTemplates() throws Exception {
        List<String> errors = ConsumedTemplateValidator.findErrors(spec("""
                              inputParameters:
                                q:
                                  in: "query"
                                  value: "{{q}}"
                              body:
                                type: "json"
                                data: '{"a":1{{#x}},"x":"{{x}}"{{/x}}}'
                """, "/items/{{id}}"));

        assertTrue(errors.isEmpty(), errors.toString());
    }

    @Test
    void findErrorsShouldAcceptLiteralBraceBeforeSectionTag() throws Exception {
        // #848: the Lago update-invoice body renders correctly, so it must not fail at load time.
        List<String> errors = ConsumedTemplateValidator.findErrors(spec("""
                              body:
                                type: "text"
                                data: '{"invoice":{{{#status}}"payment_status":"{{status}}"{{/status}}}}'
                """, "/items"));

        assertTrue(errors.isEmpty(), errors.toString());
    }

    @Test
    void findErrorsShouldNotEchoTemplateTextInMessage() throws Exception {
        List<String> errors = ConsumedTemplateValidator.findErrors(spec("""
                              body:
                                type: "text"
                                data: "static-secret-value {{#x}}"
                """, "/items"));

        assertFalse(errors.get(0).contains("static-secret-value"), errors.get(0));
    }

    @Test
    void findErrorsShouldReportErrorKindAndLineWithoutTagName() throws Exception {
        List<String> errors = ConsumedTemplateValidator.findErrors(spec("""
                              body:
                                type: "text"
                                data: "{{#s3cr3t}}"
                """, "/items"));

        assertEquals("svc.create body: Section missing close tag (line 1)", errors.get(0));
    }

    @Test
    void findErrorsShouldCheckFieldNamedTypeInsideStructuredBody() throws Exception {
        List<String> errors = ConsumedTemplateValidator.findErrors(spec("""
                              body:
                                type: "json"
                                data:
                                  data:
                                    type: "{{#t}}"
                """, "/items"));

        assertEquals(1, errors.size(), errors.toString());
    }

    @Test
    void findErrorsShouldReportInvalidTemplateInHttpAuthentication() throws Exception {
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue("""
                ikanos: "%s"
                capability:
                  consumes:
                    - type: "http"
                      namespace: "svc"
                      baseUri: "https://api.example.com"
                      authentication:
                        type: "bearer"
                        token: "{{#token}}"
                """.formatted(IKANOS), IkanosSpec.class);

        List<String> errors = ConsumedTemplateValidator.findErrors(spec);

        assertEquals(List.of("svc authentication token: Section missing close tag (line 1)"),
                errors);
    }

    @Test
    void findErrorsShouldReportInvalidTemplateInMcpAuthentication() throws Exception {
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue("""
                ikanos: "%s"
                capability:
                  consumes:
                    - type: "mcp"
                      namespace: "up"
                      endpoint: "https://mcp.example.com/mcp"
                      authentication:
                        type: "apikey"
                        key: "X-Api-Key"
                        value: "{{/key}}"
                        placement: "header"
                """.formatted(IKANOS), IkanosSpec.class);

        List<String> errors = ConsumedTemplateValidator.findErrors(spec);

        assertEquals(1, errors.size(), errors.toString());
        assertTrue(errors.get(0).startsWith("up authentication value: "), errors.get(0));
    }

    @Test
    void findErrorsShouldAcceptAuthenticationBoundToVariables() throws Exception {
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue("""
                ikanos: "%s"
                capability:
                  consumes:
                    - type: "http"
                      namespace: "svc"
                      baseUri: "https://api.example.com"
                      authentication:
                        type: "basic"
                        username: "{{USER}}"
                        password: "{{PASSWORD}}"
                """.formatted(IKANOS), IkanosSpec.class);

        assertTrue(ConsumedTemplateValidator.findErrors(spec).isEmpty());
    }

    @Test
    void validateShouldThrowWithAllErrors() throws Exception {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> ConsumedTemplateValidator.validate(spec("""
                              body:
                                type: "json"
                                data: '{{#a}}'
                """, "/items/{{#id}}")));

        assertTrue(e.getMessage().contains("path") && e.getMessage().contains("body"),
                e.getMessage());
    }

    @Test
    void findErrorsShouldReportMisusedMarkerInStructuredBodyWithItsPath() throws Exception {
        List<String> errors = ConsumedTemplateValidator.findErrors(spec("""
                              body:
                                type: "json"
                                data:
                                  filter: {$keep: false, team: "{{team}}"}
                """, "/items"));

        assertEquals(List.of("svc.create body /filter: $keep must be true; leave it out"
                + " otherwise; write $$keep to send a member named $keep"), errors);
    }

    @Test
    void findErrorsShouldReportMarkerInFormFields() throws Exception {
        // In a form map, a marker would be sent as a form field named $onlyIf
        List<String> errors = ConsumedTemplateValidator.findErrors(spec("""
                              body:
                                type: "formUrlEncoded"
                                data:
                                  $onlyIf: "silent"
                                  scope: "read"
                """, "/items"));

        assertEquals(List.of("svc.create body: $onlyIf applies to structured json data only: a"
                + " form field cannot be named $onlyIf"), errors);
    }

    @Test
    void findErrorsShouldAcceptMarkersInStructuredBody() throws Exception {
        List<String> errors = ConsumedTemplateValidator.findErrors(spec("""
                              body:
                                type: "json"
                                data:
                                  icon:
                                    $first:
                                      - {$onlyIf: emoji, type: emoji, emoji: "{{emoji}}"}
                                      - {type: external, external: {url: "{{url}}"}}
                                  filter: {$keep: true, team: "{{team}}"}
                                  notifications: {$onlyIf: silent, mode: silent}
                """, "/items"));

        assertTrue(errors.isEmpty(), errors.toString());
    }

    @Test
    void validateShouldRejectMisusedMarkerWhenCapabilityLoads() throws Exception {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> ConsumedTemplateValidator.validate(spec("""
                              body:
                                type: "json"
                                data:
                                  icon: {$first: []}
                """, "/items")));

        assertTrue(e.getMessage().contains("/icon: $first must be a non-empty list of objects"),
                e.getMessage());
    }

    @Test
    void validateShouldAcceptNullSpec() {
        assertDoesNotThrow(() -> ConsumedTemplateValidator.validate(null));
    }

    @Test
    void expandBodyInputsShouldReplaceMarkerByTheMembersItStandsFor() throws Exception {
        IkanosSpec spec = spec("""
                              body:
                                type: "json"
                                data:
                                  invoice: { $inputs: [status, note] }
                """, "/items");

        ConsumedTemplateValidator.expandBodyInputs(spec);

        assertEquals(Map.of("invoice", Map.of("status", "{{status}}", "note", "{{note}}")),
                ((Map<?, ?>) bodyOf(spec)).get("data"));
    }

    @Test
    void expandBodyInputsShouldLeaveFormFieldsForTheMarkerCheck() throws Exception {
        IkanosSpec spec = spec("""
                              body:
                                type: "formUrlEncoded"
                                data:
                                  $inputs: [status]
                """, "/items");

        ConsumedTemplateValidator.expandBodyInputs(spec);

        assertEquals(1, ConsumedTemplateValidator.findErrors(spec).size());
    }

    private static Object bodyOf(IkanosSpec spec) {
        HttpClientSpec http = (HttpClientSpec) spec.getCapability().getConsumes().get(0);
        return http.getResources().get("items").getOperations().get("create").getBody();
    }

    private static IkanosSpec spec(String operationYaml, String path) throws Exception {
        String yaml = """
                ikanos: "%s"
                capability:
                  consumes:
                    - type: "http"
                      namespace: "svc"
                      baseUri: "https://api.example.com"
                      resources:
                        items:
                          path: "%s"
                          operations:
                            create:
                              method: "POST"
                """.formatted(IKANOS, path) + operationYaml;
        return IkanosMappers.lenientYaml().readValue(yaml, IkanosSpec.class);
    }
}
