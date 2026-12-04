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

import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Issue #1305, over real HTTP: a prompt keyed by a snake_case, camelCase or dotted name is listed
 * under that exact name by {@code prompts/list}, and {@code prompts/get} renders it by that name,
 * sent in the body and in the {@code Mcp-Name} header alike.
 */
class McpPromptNameIntegrationTest {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final String FIXTURE = "src/test/resources/mcp/mcp-prompt-names-capability.yaml";

    private static McpHttpTestClient client;

    @BeforeAll
    static void startServer() throws Exception {
        client = McpHttpTestClient.start(FIXTURE);
    }

    @AfterAll
    static void stopServer() throws Exception {
        client.close();
    }

    @Test
    void promptsListShouldAdvertiseEveryPromptNameUnchanged() throws Exception {
        HttpResponse<String> response = client.listPrompts();
        assertEquals(200, response.statusCode(), response.body());

        List<String> names = new ArrayList<>();
        JSON.readTree(response.body()).path("result").path("prompts")
                .forEach(prompt -> names.add(prompt.path("name").asString()));
        // prompts/list does not keep the declaration order, so compare as sets
        assertEquals(Set.of("test_prompt_with_arguments", "summarizeRepo", "repo.review.v2",
                "repo-details"), Set.copyOf(names));
        assertEquals(4, names.size(), "Each prompt is listed once: " + names);
    }

    @Test
    void promptsGetShouldRenderSnakeCasePromptWithArguments() throws Exception {
        ObjectNode arguments = JSON.createObjectNode();
        arguments.put("arg1", "first");
        arguments.put("arg2", "second");

        assertEquals("Prompt with arguments: arg1='first', arg2='second'",
                firstMessageText(client.getPrompt("test_prompt_with_arguments", arguments)));
    }

    @Test
    void promptsGetShouldRenderCamelCasePrompt() throws Exception {
        assertEquals("Summarize the repository.",
                firstMessageText(client.getPrompt("summarizeRepo", JSON.createObjectNode())));
    }

    @Test
    void promptsGetShouldRenderPromptWithDotsInItsName() throws Exception {
        assertEquals("Review the repository.",
                firstMessageText(client.getPrompt("repo.review.v2", JSON.createObjectNode())));
    }

    @Test
    void promptsGetShouldStillRenderKebabCasePrompt() throws Exception {
        assertEquals("Show the repository details.",
                firstMessageText(client.getPrompt("repo-details", JSON.createObjectNode())));
    }

    private static String firstMessageText(HttpResponse<String> response) throws Exception {
        assertEquals(200, response.statusCode(), response.body());
        JsonNode result = JSON.readTree(response.body()).path("result");
        return result.path("messages").path(0).path("content").path("text").asString();
    }
}
