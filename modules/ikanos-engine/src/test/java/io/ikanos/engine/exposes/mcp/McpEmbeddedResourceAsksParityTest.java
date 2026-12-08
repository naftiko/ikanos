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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import io.ikanos.Capability;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.util.IkanosMappers;

/**
 * The engine's load check {@link McpServerAdapter#requireEmbeddedResourcesThatDoNotAsk} and the
 * Polychro rule {@code ikanos-mcp-embedded-resource-asks} agree on the rule's fixtures: the
 * engine refuses each prompt and each tool content (#1214) the rule reports in the violations
 * one, and loads the compliant one.
 */
class McpEmbeddedResourceAsksParityTest {

    private static final Path RULES = Path.of("../ikanos-spec/src/test/resources/rules");

    @Test
    void constructorShouldLoadTheCompliantFixtureOfTheLintRule() throws Exception {
        IkanosSpec spec = read("polychro-mcp-embedded-resource-asks-compliant.yaml");

        assertDoesNotThrow(() -> new Capability(spec));
    }

    @Test
    void constructorShouldRefuseEachPromptTheLintRuleReports() throws Exception {
        List<String> prompts = List.copyOf(
                server(read("polychro-mcp-embedded-resource-asks-violations.yaml")).getPrompts()
                        .keySet());
        assertEquals(List.of("confirm-inline", "approve-nested", "review-through-flow",
                "audit-two-flows", "sign-off-upstream", "draft-reply", "list-roots"), prompts);

        for (String prompt : prompts) {
            IkanosSpec spec = read("polychro-mcp-embedded-resource-asks-violations.yaml");
            server(spec).getPrompts().keySet().retainAll(Set.of(prompt));
            server(spec).getTools().values().forEach(tool -> tool.getContent().clear());

            String message = refusal(spec);

            assertTrue(message.contains("MCP prompt '" + prompt + "' embeds resource '")
                    && message.contains("which may ask for input"), prompt + ": " + message);
        }
    }

    @Test
    void constructorShouldRefuseEachToolContentTheLintRuleReports() throws Exception {
        List<String> tools = List.copyOf(
                server(read("polychro-mcp-embedded-resource-asks-violations.yaml")).getTools()
                        .keySet());
        assertEquals(List.of("confirm-report", "sign-off-report"), tools);

        for (String tool : tools) {
            IkanosSpec spec = read("polychro-mcp-embedded-resource-asks-violations.yaml");
            server(spec).getPrompts().clear();
            server(spec).getTools().keySet().retainAll(Set.of(tool));

            String message = refusal(spec);

            assertTrue(message.contains("MCP tool '" + tool + "' embeds resource '")
                    && message.contains("which may ask for input"), tool + ": " + message);
        }
    }

    private static String refusal(IkanosSpec spec) {
        StringBuilder all = new StringBuilder();
        for (Throwable t = assertThrows(Exception.class, () -> new Capability(spec)); t != null;
                t = t.getCause()) {
            all.append(t.getMessage()).append(" | ");
        }
        return all.toString();
    }

    private static IkanosSpec read(String fixture) throws Exception {
        return IkanosMappers.lenientYaml().readValue(RULES.resolve(fixture).toFile(),
                IkanosSpec.class);
    }

    private static McpServerSpec server(IkanosSpec spec) {
        return (McpServerSpec) spec.getCapability().getExposes().stream()
                .filter(McpServerSpec.class::isInstance).findFirst().orElseThrow();
    }
}
