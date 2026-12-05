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
package io.ikanos.engine.exposes.mcp.handler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import io.ikanos.spec.exposes.mcp.McpCompletionSpec;
import io.ikanos.spec.exposes.mcp.McpPromptArgumentSpec;
import io.ikanos.spec.exposes.mcp.McpServerPromptSpec;
import io.ikanos.spec.exposes.mcp.McpServerResourceSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;

/**
 * Unit tests for {@link CompletionCompleteHandler}'s matching and its registration rule (#1210).
 */
class CompletionCompleteHandlerTest {

    @Test
    void matchingShouldKeepTheDeclaredOrderAndIgnoreCase() {
        McpCompletionSpec completion = new McpCompletionSpec(List.of("Paris", "park", "lyon", "PARTY"));

        assertEquals(List.of("Paris", "park", "PARTY"),
                CompletionCompleteHandler.matching(completion, "par"));
        assertEquals(List.of("Paris", "park", "lyon", "PARTY"),
                CompletionCompleteHandler.matching(completion, ""));
        assertEquals(List.of(), CompletionCompleteHandler.matching(completion, "x"));
    }

    @Test
    void matchingShouldReturnNothingWithoutCompletions() {
        assertEquals(List.of(), CompletionCompleteHandler.matching(null, "a"));
    }

    @Test
    void servesCompletionsShouldBeFalseWithoutAnyCompletions() {
        McpServerSpec spec = new McpServerSpec();
        McpServerPromptSpec prompt = new McpServerPromptSpec();
        prompt.setName("p");
        McpPromptArgumentSpec argument = new McpPromptArgumentSpec();
        argument.setName("a");
        prompt.setArguments(Map.of("a", argument));
        spec.getPrompts().put("p", prompt);

        assertFalse(CompletionCompleteHandler.servesCompletions(spec));
        assertFalse(CompletionCompleteHandler.servesCompletions(null));
    }

    @Test
    void servesCompletionsShouldBeTrueForAPromptArgument() {
        McpServerSpec spec = new McpServerSpec();
        McpServerPromptSpec prompt = new McpServerPromptSpec();
        prompt.setName("p");
        McpPromptArgumentSpec argument = new McpPromptArgumentSpec();
        argument.setName("a");
        argument.setCompletions(new McpCompletionSpec(List.of("x")));
        prompt.setArguments(Map.of("a", argument));
        spec.getPrompts().put("p", prompt);

        assertTrue(CompletionCompleteHandler.servesCompletions(spec));
    }

    @Test
    void servesCompletionsShouldCountResourceTemplatesOnly() {
        McpServerSpec spec = new McpServerSpec();
        McpServerResourceSpec plain = new McpServerResourceSpec();
        plain.setName("plain");
        plain.setUri("data://plain");
        plain.setCompletions(Map.of("id", new McpCompletionSpec(List.of("x"))));
        spec.getResources().put("plain", plain);

        assertFalse(CompletionCompleteHandler.servesCompletions(spec));

        McpServerResourceSpec template = new McpServerResourceSpec();
        template.setName("template");
        template.setUri("data://items/{id}");
        template.setCompletions(Map.of("id", new McpCompletionSpec(List.of("x"))));
        spec.getResources().put("template", template);

        assertTrue(CompletionCompleteHandler.servesCompletions(spec));
    }
}
