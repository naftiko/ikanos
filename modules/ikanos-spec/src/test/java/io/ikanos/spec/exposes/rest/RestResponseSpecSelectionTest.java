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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;

/** The spec model of declared REST responses that select the answer (#1546). */
class RestResponseSpecSelectionTest {

    private static RestServerOperationSpec operation(String body, String responses) {
        IkanosSpec spec = IkanosMappers.yaml().readValue(
                RestResponseSelectionSchemaValidationTest.capability(body, responses),
                IkanosSpec.class);
        RestServerSpec rest = (RestServerSpec) spec.getCapability().getExposes().get(0);
        return rest.getResources().values().iterator().next().getOperations().values()
                .iterator().next();
    }

    private static Map<String, RestResponseSpec> callResponses(String responses) {
        return operation("""
                call: rules.apply-command
                outputParameters:
                  - type: object
                    mapping: "$.body"
                """, responses).getResponses();
    }

    @Test
    void responsesShouldReadWhenBodyAndHeaders() {
        Map<String, RestResponseSpec> responses = callResponses("""
                "200":
                  description: Accepted
                "422":
                  when: "output.ok == false"
                  outputParameters:
                    - type: object
                      mapping: "$.body.errors"
                "503":
                  when: "output.reloading == true"
                  headers:
                    Retry-After:
                      mapping: "$.body.retryAfter"
                """);

        RestResponseSpec refused = responses.get("422");
        assertEquals("output.ok == false", refused.getWhen());
        assertEquals(1, refused.getOutputParameters().size());
        assertEquals("$.body.errors", refused.getOutputParameters().get(0).getMapping());
        RestResponseHeaderSpec retryAfter = responses.get("503").getHeaders().get("Retry-After");
        assertEquals("$.body.retryAfter", retryAfter.getMapping());
        assertNull(retryAfter.getValue());
    }

    @Test
    void headerShouldKeepAnIntegerValue() {
        RestResponseHeaderSpec header = callResponses("""
                "503":
                  when: "output.reloading == true"
                  headers:
                    Retry-After:
                      value: 120
                """).get("503").getHeaders().get("Retry-After");

        assertEquals(120, header.getValue());
    }

    @Test
    void responsesShouldReadMappingsInStepsMode() {
        RestResponseSpec refused = operation("""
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
                """, """
                "422":
                  when: "apply.ok == false"
                  outputParameters:
                    errors:
                      type: array
                  mappings:
                    - target: errors
                      value: "$.apply.errors"
                """).getResponses().get("422");

        assertEquals("errors", refused.getOutputParameters().get(0).getName());
        assertEquals("$.apply.errors", refused.getMappings().get(0).getValue());
        assertTrue(refused.declaresBody());
    }

    @Test
    void selectsAnswerShouldBeFalseForAResponseThatOnlyDocuments() {
        Map<String, RestResponseSpec> responses = callResponses("""
                "200":
                  description: Accepted
                  content:
                    application/json:
                      schema:
                        type: object
                """);

        assertFalse(responses.get("200").selectsAnswer());
    }

    @Test
    void selectsAnswerShouldBeTrueForEachNewField() {
        Map<String, RestResponseSpec> responses = callResponses("""
                "201":
                  headers:
                    Location:
                      value: /commands/1
                "404":
                  when: "output == null"
                "422":
                  outputParameters:
                    - type: object
                      mapping: "$.body.errors"
                """);

        assertTrue(responses.get("201").selectsAnswer());
        assertTrue(responses.get("404").selectsAnswer());
        assertTrue(responses.get("422").selectsAnswer());
    }

    @Test
    void responseShouldWriteBackItsNewFields() throws Exception {
        RestResponseSpec response = callResponses("""
                "201":
                  when: "output.created"
                  headers:
                    Location:
                      mapping: "$.body.href"
                """).get("201");

        String json = IkanosMappers.json().writeValueAsString(response);

        assertTrue(json.contains("\"when\":\"output.created\""), json);
        assertTrue(json.contains("\"Location\":{\"mapping\":\"$.body.href\"}"), json);
        assertFalse(json.contains("selectsAnswer") || json.contains("declaresBody"), json);
    }

    @Test
    void responseWithoutNewFieldsShouldWriteOnlyItsDescription() throws Exception {
        RestResponseSpec response = callResponses("""
                "200":
                  description: Accepted
                """).get("200");

        assertEquals("{\"description\":\"Accepted\"}",
                IkanosMappers.json().writeValueAsString(response));
    }
}
