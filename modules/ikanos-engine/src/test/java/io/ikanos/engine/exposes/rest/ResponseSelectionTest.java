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
package io.ikanos.engine.exposes.rest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.restlet.data.Reference;
import tools.jackson.databind.node.NullNode;

import io.ikanos.spec.exposes.rest.RestServerOperationSpec;
import io.ikanos.spec.util.IkanosMappers;

/** Selection order, the default response, and the header values of declared responses. */
class ResponseSelectionTest {

    private static final long LIMIT = 10_000;

    private static RestServerOperationSpec operation(String responses) {
        return IkanosMappers.lenientYaml().readValue("""
                method: POST
                call: rules.apply-command
                responses:
                %s
                """.formatted(responses.indent(2).stripTrailing()),
                RestServerOperationSpec.class);
    }

    private static Map<String, Object> output(Object output) {
        Map<String, Object> variables = new HashMap<>();
        variables.put(ResponseSelection.OUTPUT, output == null ? NullNode.getInstance()
                : IkanosMappers.json().valueToTree(output));
        return variables;
    }

    private static final String RESPONSES = """
            "503":
              when: "output.reloading == true"
            "200":
              description: Accepted
            "422":
              when: "output.ok == false"
            "404":
              when: "output == null"
            "502":
              description: Documentation only
            """;

    @Test
    void selectShouldTryGuardedResponsesInAscendingStatusOrder() {
        RestServerOperationSpec operation = operation(RESPONSES);

        assertEquals(422, ResponseSelection.select(operation,
                output(Map.of("ok", false, "reloading", true)), LIMIT).status());
        assertEquals(503, ResponseSelection.select(operation,
                output(Map.of("ok", true, "reloading", true)), LIMIT).status());
        assertEquals(404, ResponseSelection.select(operation, output(null), LIMIT).status(),
                "a field of a null output is absent: output.ok == false does not fail");
    }

    @Test
    void selectShouldFallBackToTheDefaultThenToNothing() {
        assertEquals(200, ResponseSelection.select(operation(RESPONSES),
                output(Map.of("ok", true)), LIMIT).status());
        assertNull(ResponseSelection.select(operation("""
                "422":
                  when: "output.ok == false"
                "502":
                  description: Documentation only
                """), output(Map.of("ok", true)), LIMIT));
        assertNull(ResponseSelection.select(operation("""
                "2XX":
                  description: A range is no status
                "422":
                  when: "output.ok == false"
                """), output(Map.of("ok", true)), LIMIT));
    }

    @Test
    void selectShouldReadTheInputsBesideTheOutput() {
        Map<String, Object> variables = output(Map.of("ok", true));
        variables.put("dryRun", true);

        assertEquals(202, ResponseSelection.select(operation("""
                "202":
                  when: "dryRun"
                "200":
                  description: Applied
                """), variables, LIMIT).status());
    }

    @Test
    void selectShouldFailOnAGuardThatCannotBeEvaluated() {
        assertThrows(IllegalArgumentException.class, () -> ResponseSelection.select(operation("""
                "422":
                  when: "int(output.name) > 0"
                """), output(Map.of("name", "Ship")), LIMIT));
    }

    @Test
    void appliesShouldBeFalseForResponsesThatOnlyDocument() {
        assertFalse(ResponseSelection.applies(operation("""
                "200":
                  description: Accepted
                "404":
                  description: Not found
                """)));
        assertTrue(ResponseSelection.applies(operation(RESPONSES)));
    }

    @Test
    void locationShouldKeepRelativeReferencesAndTheRequestOriginOnly() {
        Reference request = new Reference("https://api.example:8443/commands?x=1");

        assertEquals("/commands/1", ResponseSelection.location("/commands/1", request));
        assertEquals("1", ResponseSelection.location("1", request));
        assertEquals("/commands/1?view=full", ResponseSelection.location(
                "https://API.example:8443/commands/1?view=full#top", request));
        assertEquals("/", ResponseSelection.location("https://api.example:8443", request));
        for (String refused : new String[] {"https://evil.example/x",
                "http://api.example:8443/x", "https://api.example/x",
                "https://user@api.example:8443/x", "https://api.example:8443//evil.example/x",
                "//evil.example/x", "javascript:alert(1)", "/a\\b", "/a b", "\r\n/x"}) {
            assertNull(ResponseSelection.location(refused, request), refused);
        }
        assertNull(ResponseSelection.location("https://api.example:8443/x", null));
        assertNull(ResponseSelection.location(42, request));
    }

    @Test
    void retryAfterShouldReadSecondsAndHttpDates() {
        assertEquals(new Date(1_000_000L + 120_000L),
                ResponseSelection.retryAfter(120, 1_000_000L));
        assertEquals(new Date(1_000_000L + 30_000L),
                ResponseSelection.retryAfter("30", 1_000_000L));
        assertEquals(Date.from(java.time.Instant.parse("2026-10-21T07:28:00Z")),
                ResponseSelection.retryAfter("Wed, 21 Oct 2026 07:28:00 GMT", 0));
        assertNull(ResponseSelection.retryAfter("soon", 0));
        assertNull(ResponseSelection.retryAfter(-5, 0));
    }

    @Test
    void scalarShouldReadStringsNumbersAndListsOfOne() {
        var json = IkanosMappers.json();
        assertEquals("a", ResponseSelection.scalar(json.valueToTree("a")));
        assertEquals(3, ((Number) ResponseSelection.scalar(json.valueToTree(3))).intValue());
        assertEquals("a", ResponseSelection.scalar(json.valueToTree(java.util.List.of("a"))));
        assertNull(ResponseSelection.scalar(json.valueToTree(java.util.List.of("a", "b"))));
        assertNull(ResponseSelection.scalar(json.valueToTree(Map.of("a", 1))));
        assertNull(ResponseSelection.scalar(NullNode.getInstance()));
    }
    @Test
    void readJsonShouldReadOnlyOneCompleteJsonValueAsJson() {
        assertEquals("2 rows deleted", ResourceRestlet.readJson("2 rows deleted").asString());
        assertTrue(ResourceRestlet.readJson("2 rows deleted").isString());
        assertTrue(ResourceRestlet.readJson("null pointer").isString());
        assertTrue(ResourceRestlet.readJson("{\"ok\":false} trailing").isString());
        assertTrue(ResourceRestlet.readJson("").isString());
        assertTrue(ResourceRestlet.readJson("null").isNull());
        assertEquals(2, ResourceRestlet.readJson(" 2 ").asInt());
        assertFalse(ResourceRestlet.readJson("{\"ok\":false}").path("ok").asBoolean(true));
    }
}
