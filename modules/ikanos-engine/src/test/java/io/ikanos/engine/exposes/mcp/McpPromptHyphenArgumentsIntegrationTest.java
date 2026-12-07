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
import static org.junit.jupiter.api.Assertions.assertNull;

import java.io.File;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import io.ikanos.Capability;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Issue #1347: a prompt argument whose name has a hyphen, as the schema allows, is filled in by
 * {@code prompts/get}, from the capability file through the protocol dispatcher.
 */
class McpPromptHyphenArgumentsIntegrationTest {

    private static final String FIXTURE =
            "src/test/resources/mcp/mcp-prompt-hyphen-arguments-capability.yaml";
    private static final ObjectMapper JSON = IkanosMappers.lenientJson();

    private McpServerAdapter adapter;

    @BeforeEach
    void loadCapability() throws Exception {
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(new File(FIXTURE), IkanosSpec.class);
        adapter = (McpServerAdapter) new Capability(spec).getServerAdapters().get(0);
    }

    @Test
    void promptsGetShouldFillInHyphenatedArguments() throws Exception {
        ObjectNode arguments = JSON.createObjectNode();
        arguments.put("ship-id", "IMO-9321483");
        arguments.put("port-code", "NLRTM");

        assertEquals("Summarize ship IMO-9321483, bound for NLRTM.",
                firstMessageText(getPrompt("ship-brief", arguments)));
    }

    @Test
    void promptsGetShouldLeaveHyphenatedPlaceholderWithoutArgumentAsWritten() throws Exception {
        ObjectNode arguments = JSON.createObjectNode();
        arguments.put("ship-id", "IMO-9321483");

        assertEquals("Summarize ship IMO-9321483, bound for {{port-code}}.",
                firstMessageText(getPrompt("ship-brief", arguments)));
    }

    private ObjectNode getPrompt(String name, ObjectNode arguments) throws Exception {
        ObjectNode request = JSON.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", 1);
        request.put("method", "prompts/get");
        ObjectNode params = request.putObject("params");
        params.put("name", name);
        params.set("arguments", arguments);
        params.putObject("_meta").put("io.modelcontextprotocol/protocolVersion",
                ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                .putObject("io.modelcontextprotocol/clientCapabilities");
        return new ProtocolDispatcher(adapter).dispatch(request).responseBody();
    }

    private static String firstMessageText(ObjectNode response) {
        assertNull(response.get("error"), "prompts/get should not fail: " + response);
        JsonNode messages = response.path("result").path("messages");
        return messages.path(0).path("content").path("text").asString();
    }
}
