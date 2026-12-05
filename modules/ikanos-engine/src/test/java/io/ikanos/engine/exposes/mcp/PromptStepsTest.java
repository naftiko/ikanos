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
package io.ikanos.engine.exposes.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import io.ikanos.spec.exposes.mcp.McpPromptArgumentSpec;
import io.ikanos.spec.exposes.mcp.McpServerPromptSpec;
import io.ikanos.spec.util.OperationStepCallSpec;
import io.ikanos.spec.util.OperationStepSpec;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.ObjectMapper;

/**
 * Unit tests for {@link PromptSteps}: how step outputs become template values, and how the
 * template reads them.
 */
class PromptStepsTest {

    private final ObjectMapper mapper = IkanosMappers.json();

    @Test
    void flattenShouldKeyEachFieldByItsDottedPath() throws Exception {
        Map<String, Object> values = new LinkedHashMap<>();

        PromptSteps.flatten("lookup",
                mapper.readTree("{\"team\":\"flight\",\"lead\":{\"name\":\"Ada\",\"rank\":3}}"),
                values);

        assertEquals("flight", values.get("lookup.team"));
        assertEquals("Ada", values.get("lookup.lead.name"));
        assertEquals("3", values.get("lookup.lead.rank"));
    }

    @Test
    void flattenShouldRenderAnObjectOrAnArrayAsJson() throws Exception {
        Map<String, Object> values = new LinkedHashMap<>();

        PromptSteps.flatten("lookup", mapper.readTree("{\"tags\":[\"a\",\"b\"]}"), values);

        assertEquals("{\"tags\":[\"a\",\"b\"]}", values.get("lookup"));
        assertEquals("[\"a\",\"b\"]", values.get("lookup.tags"));
    }

    @Test
    void flattenShouldLeaveOutANullValue() throws Exception {
        Map<String, Object> values = new LinkedHashMap<>();

        PromptSteps.flatten("lookup", mapper.readTree("{\"team\":null}"), values);

        assertFalse(values.containsKey("lookup.team"));
    }

    /** A prompt that declares the argument {@code topic}, and the steps given. */
    private static McpServerPromptSpec prompt(String... steps) {
        McpServerPromptSpec prompt = new McpServerPromptSpec();
        prompt.setName("brief");
        prompt.setArguments(Map.of("topic", new McpPromptArgumentSpec()));
        Map<String, OperationStepSpec> declared = new LinkedHashMap<>();
        for (String step : steps) {
            OperationStepCallSpec call = new OperationStepCallSpec();
            call.setName(step);
            call.setCall("crew.get-team");
            declared.put(step, call);
        }
        prompt.setSteps(declared);
        return prompt;
    }

    @Test
    void runShouldKeepTheDeclaredArgumentsWhenThePromptHasNoSteps() {
        Map<String, Object> values = new PromptSteps(null, "ns")
                .run(prompt(), Map.of("topic", "orbits"));

        assertEquals(Map.of("topic", "orbits"), values);
    }

    @Test
    void runShouldDropAForgedClaimArgument() {
        Map<String, Object> values = new PromptSteps(null, "ns")
                .run(prompt(), Map.of("topic", "orbits", "auth.claims.sub", "admin"));

        assertEquals(Map.of("topic", "orbits"), values);
    }

    @Test
    void declaredArgumentsShouldDropEveryUndeclaredName() {
        Map<String, Object> kept = PromptSteps.declaredArguments(prompt(),
                Map.of("topic", "orbits", "lookup", "forged", "user-context.context", "forged"));

        assertEquals(Map.of("topic", "orbits"), kept);
    }

    @Test
    void requireDistinctNamesShouldRefuseAnArgumentNamedLikeAStep() {
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> PromptSteps.requireDistinctNames(List.of(prompt("topic"))));

        assertTrue(refused.getMessage().contains("'brief'")
                && refused.getMessage().contains("'topic'"), refused.getMessage());
    }

    @Test
    void requireDistinctNamesShouldAcceptDistinctNames() {
        assertDoesNotThrow(() -> PromptSteps.requireDistinctNames(List.of(prompt("lookup"))));
    }

    @Test
    void substituteShouldReplaceTheDottedPathOfAStepValue() {
        String rendered = PromptHandler.substitute("On {{user-context.context}}.",
                Map.of("user-context.context", "Apollo"));

        assertEquals("On Apollo.", rendered);
    }

    @Test
    void substituteShouldNotReinterpolateAStepValue() {
        String rendered = PromptHandler.substitute("On {{user-context.context}}.",
                Map.of("user-context.context", "{{secret}}", "secret", "leaked"));

        assertEquals("On {{secret}}.", rendered);
    }
}
