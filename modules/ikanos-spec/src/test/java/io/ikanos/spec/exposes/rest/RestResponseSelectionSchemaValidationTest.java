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
package io.ikanos.spec.exposes.rest;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.dataformat.yaml.YAMLMapper;
import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SpecificationVersion;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.IkanosMetaSchemaFactory;
import io.ikanos.spec.util.VersionHelper;

/**
 * {@code when}, a response body and {@code headers} on the declared responses of a REST
 * operation, in the Ikanos schema (#1546).
 */
class RestResponseSelectionSchemaValidationTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();
    private static final YAMLMapper YAML_MAPPER = IkanosMappers.yaml();
    private static Schema schema;

    @BeforeAll
    static void loadSchema() throws Exception {
        InputStream schemaStream = RestResponseSelectionSchemaValidationTest.class
                .getClassLoader().getResourceAsStream("schemas/ikanos-schema.json");
        JsonNode schemaNode = IkanosMappers.json().readTree(schemaStream);
        schema = IkanosMetaSchemaFactory.getInstance(SpecificationVersion.DRAFT_2020_12)
                .getSchema(schemaNode);
    }

    /** A {@code call:} operation with the given responses. */
    static String callOperation(String responses) {
        return capability("""
                call: rules.apply-command
                outputParameters:
                  - type: object
                    mapping: "$.body"
                """, responses);
    }

    /** A {@code steps:} operation with the given responses. */
    static String stepsOperation(String responses) {
        return capability("""
                steps:
                  - name: apply
                    type: call
                    what: rules.apply-command
                mappings:
                  - target: result
                    value: "$.apply.body"
                outputParameters:
                  result:
                    type: object
                """, responses);
    }

    static String capability(String body, String responses) {
        return """
                ikanos: "%s"
                capability:
                  consumes:
                    - type: http
                      namespace: rules
                      baseUri: "https://rules.example.com"
                      resources:
                        commands:
                          path: "/commands"
                          operations:
                            apply-command:
                              method: POST
                  exposes:
                    - type: rest
                      port: 8080
                      namespace: rules-api
                      resources:
                        commands:
                          path: "/commands"
                          description: "Commands"
                          operations:
                            apply:
                              method: POST
                              description: "Apply a command"
                %s
                              responses:
                %s
                """.formatted(IKANOS, body.indent(14).stripTrailing(),
                        responses.indent(16).stripTrailing());
    }

    @Test
    void schemaShouldAcceptResponsesThatOnlyDocumentTheOperation() throws Exception {
        assertValid(callOperation("""
                "200":
                  description: Accepted
                "404":
                  description: Not found
                  content:
                    application/json:
                      schema:
                        type: object
                """));
    }

    @Test
    void schemaShouldAcceptAWhenWithAMappedBodyInCallMode() throws Exception {
        assertValid(callOperation("""
                "200":
                  description: Accepted
                "422":
                  description: A rule refused the command
                  when: "output.ok == false"
                  outputParameters:
                    - type: object
                      mapping: "$.body.refusal"
                """));
    }

    @Test
    void schemaShouldAcceptHeadersWithAValueOrAMapping() throws Exception {
        assertValid(callOperation("""
                "201":
                  headers:
                    Location:
                      mapping: "$.body.href"
                "503":
                  when: "output.reloading == true"
                  headers:
                    Retry-After:
                      value: 120
                """));
    }

    @Test
    void schemaShouldAcceptMappingsShapedByOutputParametersInStepsMode() throws Exception {
        assertValid(stepsOperation("""
                "422":
                  when: "apply.ok == false"
                  outputParameters:
                    errors:
                      type: array
                  mappings:
                    - target: errors
                      value: "$.apply.errors"
                """));
    }

    @Test
    void schemaShouldRejectAHeaderOtherThanRetryAfterAndLocation() throws Exception {
        assertInvalid(callOperation("""
                "200":
                  headers:
                    X-Rule:
                      value: refused
                """));
    }

    @Test
    void schemaShouldRejectAHeaderWithBothAValueAndAMapping() throws Exception {
        assertInvalid(callOperation("""
                "201":
                  headers:
                    Location:
                      value: /commands/1
                      mapping: "$.body.href"
                """));
    }

    @Test
    void schemaShouldRejectAHeaderWithNeitherAValueNorAMapping() throws Exception {
        assertInvalid(callOperation("""
                "201":
                  headers:
                    Location: {}
                """));
    }

    @Test
    void schemaShouldRejectAHeaderMappingThatIsNotAJsonPath() throws Exception {
        assertInvalid(callOperation("""
                "201":
                  headers:
                    Location:
                      mapping: "body.href"
                """));
    }

    @Test
    void schemaShouldRejectAnEmptyWhen() throws Exception {
        assertInvalid(callOperation("""
                "422":
                  when: ""
                """));
    }

    @Test
    void schemaShouldRejectAStatusMappingOnAResponse() throws Exception {
        assertInvalid(callOperation("""
                "422":
                  status: "$.body.status"
                """));
    }

    @Test
    void schemaShouldRejectEmptyHeaders() throws Exception {
        assertInvalid(callOperation("""
                "201":
                  headers: {}
                """));
    }

    static void assertValid(String yaml) throws Exception {
        List<Error> errors = schema.validate(YAML_MAPPER.readTree(yaml));
        assertTrue(errors.isEmpty(), "Expected valid capability, got:\n" + errors + "\n" + yaml);
    }

    static void assertInvalid(String yaml) throws Exception {
        List<Error> errors = schema.validate(YAML_MAPPER.readTree(yaml));
        assertFalse(errors.isEmpty(), "Expected schema errors for:\n" + yaml);
    }
}
