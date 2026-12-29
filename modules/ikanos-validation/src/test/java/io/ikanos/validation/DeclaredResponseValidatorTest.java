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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/** Load checks of declared REST responses that select the answer (#1546). */
public class DeclaredResponseValidatorTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();

    private static final String WHERE = "REST operation 'POST /commands'";

    /** A {@code call:} operation whose body maps the upstream's {@code body}, and responses. */
    private static IkanosSpec callOperation(String responses) {
        return operation("""
                call: rules.apply-command
                outputParameters:
                  - type: object
                    mapping: "$.body"
                """, responses);
    }

    /** A {@code steps:} operation that maps the step {@code apply}, and responses. */
    private static IkanosSpec stepsOperation(String responses) {
        return operation("""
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

    private static IkanosSpec operation(String body, String responses) {
        return IkanosMappers.lenientYaml().readValue("""
                ikanos: "%s"
                capability:
                  exposes:
                    - type: rest
                      port: 0
                      namespace: rules-api
                      resources:
                        commands:
                          path: "/commands"
                          operations:
                            apply:
                              method: POST
                %s
                              responses:
                %s
                """.formatted(IKANOS, body.indent(14).stripTrailing(),
                        responses.indent(16).stripTrailing()), IkanosSpec.class);
    }

    private static void assertOneError(List<String> errors, String expected) {
        assertEquals(1, errors.size(), errors.toString());
        assertTrue(errors.get(0).contains(expected), errors.get(0));
    }

    @Test
    void findErrorsShouldAcceptResponsesThatOnlyDocumentTheOperation() {
        List<String> errors = DeclaredResponseValidator.findErrors(callOperation("""
                "200":
                  description: Accepted
                "201":
                  description: Created
                "404":
                  description: Not found
                """));

        assertEquals(List.of(), errors);
    }

    @Test
    void findErrorsShouldAcceptWhenResponsesWithOneDefault() {
        List<String> errors = DeclaredResponseValidator.findErrors(callOperation("""
                "200":
                  description: Accepted
                "422":
                  description: Refused
                  when: "output.ok == false"
                  outputParameters:
                    - type: object
                      mapping: "$.body.errors"
                "404":
                  when: "output == null"
                "502":
                  description: An upstream call failed
                """));

        assertEquals(List.of(), errors);
    }

    @Test
    void findErrorsShouldNotCountADocumentedRangeAsASecondDefault() {
        List<String> errors = DeclaredResponseValidator.findErrors(callOperation("""
                "200":
                  description: Accepted
                "2XX":
                  description: Any success
                "404":
                  when: "output == null"
                """));

        assertEquals(List.of(), errors);
    }

    @Test
    void findErrorsShouldReportAWhenThatIsNotValidCel() {
        List<String> errors = DeclaredResponseValidator.findErrors(callOperation("""
                "422":
                  when: "output.ok =="
                """));

        assertOneError(errors, "The 'when' of response '422' of " + WHERE
                + " is not a valid CEL expression");
    }

    @Test
    void findErrorsShouldReportAWhenThatComparesAnOutcomeWithAnUnknownWord() {
        List<String> errors = DeclaredResponseValidator.findErrors(stepsOperation("""
                "404":
                  when: "outcome.apply == 'missing'"
                """));

        assertOneError(errors, "compares an outcome with 'missing', which is not one");
    }

    @Test
    void findErrorsShouldReportTwoDefaults() {
        List<String> errors = DeclaredResponseValidator.findErrors(callOperation("""
                "200":
                  description: Accepted
                "201":
                  description: Created
                "422":
                  when: "output.ok == false"
                """));

        assertOneError(errors, WHERE + " has more than one 2xx or 3xx response without 'when'"
                + " (200, 201)");
    }

    @Test
    void findErrorsShouldReportAnErrorResponseWithoutWhenThatHasHeaders() {
        List<String> errors = DeclaredResponseValidator.findErrors(callOperation("""
                "503":
                  headers:
                    Retry-After:
                      value: 30
                """));

        assertOneError(errors, "Response '503' of " + WHERE + " has no 'when', so it is never"
                + " selected");
    }

    @Test
    void findErrorsShouldReportAStatusRangeOnAResponseWithWhen() {
        List<String> errors = DeclaredResponseValidator.findErrors(callOperation("""
                "4XX":
                  when: "output.ok == false"
                """));

        assertOneError(errors, "its status must be a concrete code from 200 to 599, not '4XX'");
    }

    @Test
    void findErrorsShouldReportLocationOnA200() {
        List<String> errors = DeclaredResponseValidator.findErrors(callOperation("""
                "200":
                  headers:
                    Location:
                      value: /commands/1
                """));

        assertOneError(errors, "sets Location, which is only for a 201, a 202 or a 3xx answer");
    }

    @Test
    void findErrorsShouldReportRetryAfterOnA422() {
        List<String> errors = DeclaredResponseValidator.findErrors(callOperation("""
                "422":
                  when: "output.ok == false"
                  headers:
                    Retry-After:
                      value: 30
                """));

        assertOneError(errors, "sets Retry-After, which is only for a 429, a 503 or a 3xx");
    }

    @Test
    void findErrorsShouldAcceptLocationOnA201AndRetryAfterOnA503() {
        List<String> errors = DeclaredResponseValidator.findErrors(callOperation("""
                "201":
                  headers:
                    Location:
                      mapping: "$.body.href"
                "503":
                  when: "output.reloading == true"
                  headers:
                    Retry-After:
                      mapping: "$.body.retryAfter"
                """));

        assertEquals(List.of(), errors);
    }

    @Test
    void findErrorsShouldReportAHeaderMappingThatDoesNotCompile() {
        List<String> errors = DeclaredResponseValidator.findErrors(callOperation("""
                "201":
                  headers:
                    Location:
                      mapping: "$.body[?("
                """));

        assertOneError(errors, "The mapping of header Location of response '201' of " + WHERE
                + " is not a valid JSONPath");
    }

    @Test
    void findErrorsShouldReportAHeaderWithBothAValueAndAMapping() {
        List<String> errors = DeclaredResponseValidator.findErrors(callOperation("""
                "201":
                  headers:
                    Location:
                      value: /commands/1
                      mapping: "$.body.href"
                """));

        assertOneError(errors, "needs either a 'value' or a 'mapping', not both");
    }

    @Test
    void findErrorsShouldReportWhenOnAnOperationThatAnswersBinaryContent() {
        List<String> errors = DeclaredResponseValidator.findErrors(callOperation("""
                "200":
                  content:
                    image/jpeg:
                      binary: true
                "404":
                  when: "output == null"
                """));

        assertOneError(errors, WHERE + " answers binary content, so it cannot select its answer");
    }

    @Test
    void findErrorsShouldReportWhenOnAnOperationThatDeclaresDownload() {
        List<String> errors = DeclaredResponseValidator.findErrors(operation("""
                call: rules.apply-command
                outputParameters:
                  - type: object
                    mapping: "$.body"
                download:
                  url: href
                """, """
                "404":
                  when: "output == null"
                """));

        assertOneError(errors, WHERE + " declares download, which already picks its answer");
    }

    @Test
    void findErrorsShouldAcceptDocumentedResponsesOnAnOperationThatDeclaresDownload() {
        List<String> errors = DeclaredResponseValidator.findErrors(operation("""
                call: rules.apply-command
                download:
                  url: href
                """, """
                "303":
                  description: See the file
                """));

        assertEquals(List.of(), errors);
    }

    @Test
    void findErrorsShouldReportMappingsOnAResponseInCallMode() {
        List<String> errors = DeclaredResponseValidator.findErrors(callOperation("""
                "422":
                  when: "output.ok == false"
                  mappings:
                    - target: errors
                      value: "$.apply.errors"
                """));

        assertOneError(errors, "declares mappings, which are only for an operation with steps");
    }

    @Test
    void findErrorsShouldReportAListBodyOnAResponseInStepsMode() {
        List<String> errors = DeclaredResponseValidator.findErrors(stepsOperation("""
                "422":
                  when: "apply.ok == false"
                  outputParameters:
                    - type: object
                      mapping: "$.errors"
                """));

        assertEquals(2, errors.size(), errors.toString());
        assertTrue(errors.get(0).contains("is in an operation with steps, so its"
                + " outputParameters are a map"), errors.get(0));
        assertTrue(errors.get(1).contains("declares outputParameters but no mappings"),
                errors.get(1));
    }

    @Test
    void findErrorsShouldAcceptMappingsShapedByOutputParametersInStepsMode() {
        List<String> errors = DeclaredResponseValidator.findErrors(stepsOperation("""
                "422":
                  when: "apply.ok == false"
                  outputParameters:
                    errors:
                      type: array
                  mappings:
                    - target: errors
                      value: "$.apply.errors"
                """));

        assertEquals(List.of(), errors);
    }

    @Test
    void findErrorsShouldReportABodyOnA204() {
        List<String> errors = DeclaredResponseValidator.findErrors(callOperation("""
                "204":
                  when: "output == null"
                  outputParameters:
                    - type: object
                      mapping: "$.body"
                """));

        assertOneError(errors, "Response '204' of " + WHERE + " cannot have a body");
    }

    @Test
    void validateShouldThrowWithEveryError() {
        IkanosSpec spec = callOperation("""
                "200":
                  description: Accepted
                "201":
                  description: Created
                "422":
                  when: "output.ok =="
                """);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> DeclaredResponseValidator.validate(spec));

        assertTrue(error.getMessage().contains("is not a valid CEL expression")
                && error.getMessage().contains("more than one 2xx or 3xx response"),
                error.getMessage());
    }
    @Test
    void findErrorsShouldReportALiteralLocationOnAnotherServer() {
        List<String> errors = DeclaredResponseValidator.findErrors(callOperation("""
                "201":
                  headers:
                    Location:
                      value: "https://evil.example/commands/1"
                """));

        assertOneError(errors, "The value of header Location of response '201' of " + WHERE
                + " must be relative");
    }

    @Test
    void locationErrorShouldAcceptOnlyRelativeReferences() {
        assertEquals(null, DeclaredResponseValidator.locationError("/commands/1?view=full"));
        assertEquals(null, DeclaredResponseValidator.locationError("commands/1"));
        for (String refused : new String[] {"//evil.example/x", "https://evil.example/x",
                "javascript:alert(1)", "/a\\b", "/a b", "/a\r\nSet-Cookie: x=y", "",
                "/caf\u00e9"}) {
            assertTrue(DeclaredResponseValidator.locationError(refused) != null, refused);
        }
        assertTrue(DeclaredResponseValidator.locationError(42) != null);
    }

    @Test
    void findErrorsShouldReportALiteralRetryAfterThatIsNeitherSecondsNorADate() {
        List<String> errors = DeclaredResponseValidator.findErrors(callOperation("""
                "503":
                  when: "output.reloading == true"
                  headers:
                    Retry-After:
                      value: soon
                """));

        assertOneError(errors, "The value of header Retry-After of response '503' of " + WHERE
                + " must be a number of seconds from 0 or an HTTP date");
    }

    @Test
    void retryAfterShouldReadSecondsAndHttpDates() {
        assertEquals(120L, DeclaredResponseValidator.retryAfterSeconds(120));
        assertEquals(120L, DeclaredResponseValidator.retryAfterSeconds("120"));
        assertEquals(null, DeclaredResponseValidator.retryAfterSeconds(-1));
        assertEquals(null, DeclaredResponseValidator.retryAfterSeconds(1.5));
        assertEquals(DeclaredResponseValidator.MAX_RETRY_AFTER_SECONDS,
                DeclaredResponseValidator.retryAfterSeconds("999999999999999999"));
        assertEquals(null, DeclaredResponseValidator.retryAfterError(
                "Wed, 21 Oct 2026 07:28:00 GMT"));
        assertTrue(DeclaredResponseValidator.retryAfterError("tomorrow") != null);
    }
    /** A capability whose REST operations reach a binary consumed operation in each way. */
    private static IkanosSpec binaryTargets(String responses) {
        String indented = responses.indent(16).stripTrailing();
        return IkanosMappers.lenientYaml().readValue("""
                ikanos: "%s"
                capability:
                  consumes:
                    - type: http
                      namespace: files
                      baseUri: "http://localhost:1"
                      resources:
                        file:
                          path: /file
                          operations:
                            download:
                              method: GET
                              outputRawFormat: binary
                            describe:
                              method: GET
                  aggregates:
                    - namespace: docs
                      flows:
                        fetch:
                          description: Fetches the file.
                          call: files.download
                        nested:
                          description: Fetches the file through a step.
                          steps:
                            - name: inner
                              type: call
                              what: docs.fetch
                  exposes:
                    - type: rest
                      port: 0
                      namespace: files-api
                      resources:
                        direct:
                          path: /direct
                          operations:
                            get:
                              method: GET
                              call: files.download
                              responses:
                %s
                        flow:
                          path: /flow
                          operations:
                            get:
                              method: GET
                              ref: docs.nested
                              responses:
                %s
                        steps:
                          path: /steps
                          operations:
                            get:
                              method: GET
                              steps:
                                - name: route
                                  type: choice
                                  if: "true"
                                  then:
                                    type: call
                                    what: files.download
                              responses:
                %s
                        text:
                          path: /text
                          operations:
                            get:
                              method: GET
                              call: files.describe
                              responses:
                %s
                """.formatted(IKANOS, indented, indented, indented, indented), IkanosSpec.class);
    }

    @Test
    void findErrorsShouldReportSelectionOnAnOperationThatCanAnswerBinaryOutput() {
        List<String> errors = DeclaredResponseValidator.findErrors(binaryTargets("""
                "404":
                  when: "output == null"
                """));

        assertEquals(3, errors.size(), errors.toString());
        for (String path : new String[] {"/direct", "/flow", "/steps"}) {
            assertTrue(errors.stream().anyMatch(error -> error.contains("GET " + path + "'")
                    && error.contains("binary output of consumed operation 'files.download'")),
                    path + ": " + errors);
        }
    }

    @Test
    void findErrorsShouldAcceptDocumentationResponsesOnABinaryOperation() {
        assertEquals(List.of(), DeclaredResponseValidator.findErrors(binaryTargets("""
                "200":
                  description: The file
                """)));
    }
}
