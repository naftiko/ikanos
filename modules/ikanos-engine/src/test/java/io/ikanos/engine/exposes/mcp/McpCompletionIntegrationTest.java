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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.mcp.model.JsonRpcError;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * {@code completion/complete} through the protocol dispatcher, from a capability whose prompt
 * arguments and resource-template variables declare completions (#1210).
 */
class McpCompletionIntegrationTest {

    private ObjectMapper json;
    private ProtocolDispatcher dispatcher;

    @BeforeEach
    void setUp() throws Exception {
        dispatcher = dispatcherFor("src/test/resources/mcp/mcp-completions-capability.yaml");
        json = IkanosMappers.json();
    }

    @Test
    void discoverShouldAdvertiseTheCompletionsCapability() throws Exception {
        JsonNode result = dispatch("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"server/discover\"}")
                .get("result");

        assertTrue(result.path("capabilities").has("completions"), result.toString());
    }

    @Test
    void discoverShouldNotAdvertiseCompletionsWhenNoneIsDeclared() throws Exception {
        dispatcher = dispatcherFor("src/test/resources/mcp/mcp-resources-prompts-capability.yaml");

        JsonNode result = dispatch("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"server/discover\"}")
                .get("result");

        assertFalse(result.path("capabilities").has("completions"), result.toString());
    }

    @Test
    void completeShouldBeUnknownWhenNoCompletionIsDeclared() throws Exception {
        dispatcher = dispatcherFor("src/test/resources/mcp/mcp-resources-prompts-capability.yaml");

        JsonNode response = dispatch(complete(
                "{\"type\":\"ref/prompt\",\"name\":\"summary-prompt\"}", "format", "b"));

        assertEquals(JsonRpcError.METHOD_NOT_FOUND.getCode(),
                response.path("error").path("code").asInt(), response.toString());
    }

    @Test
    void completeShouldFilterPromptArgumentValuesByPrefixIgnoringCase() throws Exception {
        JsonNode completion = completion(
                "{\"type\":\"ref/prompt\",\"name\":\"summarize-ship\"}", "ship_class", "f");

        assertEquals(List.of("frigate", "Freighter"), values(completion));
        assertEquals(2, completion.path("total").asInt());
        assertFalse(completion.path("hasMore").asBoolean());
    }

    @Test
    void completeShouldReturnEveryValueForAnEmptyPrefix() throws Exception {
        JsonNode completion = completion(
                "{\"type\":\"ref/prompt\",\"name\":\"summarize-ship\"}", "ship_class", "");

        assertEquals(List.of("frigate", "Freighter", "cruiser"), values(completion));
    }

    @Test
    void completeShouldFilterResourceTemplateVariableValues() throws Exception {
        JsonNode completion = completion(
                "{\"type\":\"ref/resource\",\"uri\":\"data://ships/{ship_class}/{ship_name}\"}",
                "ship_class", "CR");

        assertEquals(List.of("cruiser"), values(completion));
        assertEquals(1, completion.path("total").asInt());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            // An argument without completions
            "{\"type\":\"ref/prompt\",\"name\":\"summarize-ship\"}|tone",
            // An unknown argument
            "{\"type\":\"ref/prompt\",\"name\":\"summarize-ship\"}|other",
            // A template variable without completions
            "{\"type\":\"ref/resource\",\"uri\":\"data://ships/{ship_class}/{ship_name}\"}|ship_name",
            // A template variable that is not declared
            "{\"type\":\"ref/resource\",\"uri\":\"data://ships/{ship_class}/{ship_name}\"}|other"})
    void completeShouldReturnNoValueWhenNothingIsDeclared(String refAndArgument)
            throws Exception {
        String[] parts = refAndArgument.split("\\|");

        JsonNode completion = completion(parts[0], parts[1], "");

        assertNotNull(completion.get("values"));
        assertTrue(completion.get("values").isArray());
        assertEquals(0, completion.get("values").size());
        assertEquals(0, completion.path("total").asInt());
        assertFalse(completion.path("hasMore").asBoolean());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            // No ref
            "{\"argument\":{\"name\":\"ship_class\",\"value\":\"f\"}}",
            // An unknown ref type
            "{\"ref\":{\"type\":\"ref/tool\",\"name\":\"x\"},\"argument\":{\"name\":\"a\",\"value\":\"\"}}",
            // A prompt ref without a name
            "{\"ref\":{\"type\":\"ref/prompt\"},\"argument\":{\"name\":\"a\",\"value\":\"\"}}",
            // A resource ref without a uri
            "{\"ref\":{\"type\":\"ref/resource\"},\"argument\":{\"name\":\"a\",\"value\":\"\"}}",
            // No argument
            "{\"ref\":{\"type\":\"ref/prompt\",\"name\":\"summarize-ship\"}}",
            // An argument without a name
            "{\"ref\":{\"type\":\"ref/prompt\",\"name\":\"summarize-ship\"},\"argument\":{\"value\":\"f\"}}",
            // A value that is not a string
            "{\"ref\":{\"type\":\"ref/prompt\",\"name\":\"summarize-ship\"},\"argument\":{\"name\":\"ship_class\",\"value\":3}}",
            // An unknown prompt
            "{\"ref\":{\"type\":\"ref/prompt\",\"name\":\"unknown-prompt\"},\"argument\":{\"name\":\"ship_class\",\"value\":\"\"}}",
            // A resource that is not a template
            "{\"ref\":{\"type\":\"ref/resource\",\"uri\":\"data://plain\"},\"argument\":{\"name\":\"ship_class\",\"value\":\"\"}}",
            // A URI that matches no template
            "{\"ref\":{\"type\":\"ref/resource\",\"uri\":\"data://unknown/{ship_class}\"},\"argument\":{\"name\":\"ship_class\",\"value\":\"\"}}"})
    void completeShouldRejectAMalformedRequest(String params) throws Exception {
        JsonNode response = dispatch("{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"completion/complete\","
                + "\"params\":" + params + "}");

        assertEquals(JsonRpcError.INVALID_PARAMS.getCode(),
                response.path("error").path("code").asInt(), response.toString());
        assertNull(response.get("result"));
    }

    @Test
    void completeShouldRefuseARequestWithoutClientCapabilities() throws Exception {
        ObjectNode request = (ObjectNode) json.readTree(complete(
                "{\"type\":\"ref/prompt\",\"name\":\"summarize-ship\"}", "ship_class", "f"));
        ((ObjectNode) request.get("params")).putObject("_meta").put(
                "io.modelcontextprotocol/protocolVersion", ProtocolDispatcher.MCP_PROTOCOL_VERSION);

        JsonNode response = dispatcher.dispatch(request).responseBody();

        // SEP-2575: every 2026-07-28 request carries a complete _meta, as on the other methods
        assertEquals(JsonRpcError.INVALID_PARAMS.getCode(),
                response.path("error").path("code").asInt(), response.toString());
    }

    @Test
    void completeShouldCapTheValuesAtOneHundred(@TempDir Path dir) throws Exception {
        StringBuilder values = new StringBuilder();
        for (int i = 0; i < 150; i++) {
            values.append(i == 0 ? "" : ", ").append("v").append(i);
        }
        Path file = dir.resolve("completions.yaml");
        Files.writeString(file, """
                ikanos: "%s"
                capability:
                  exposes:
                  - type: mcp
                    port: 9098
                    namespace: many
                    description: Many completion values
                    tools:
                      hello:
                        description: Say hello
                        outputParameters:
                          msg:
                            type: string
                            value: hi
                    prompts:
                      pick:
                        title: Pick
                        description: Pick a value
                        arguments:
                          value:
                            description: The value
                            completions:
                              values: [%s]
                        template:
                        - role: user
                          content: Pick {{value}}
                """.formatted(VersionHelper.getSchemaVersion(), values));
        dispatcher = dispatcherFor(file.toString());

        JsonNode completion = completion("{\"type\":\"ref/prompt\",\"name\":\"pick\"}", "value", "v");

        assertEquals(100, completion.get("values").size());
        assertEquals("v0", completion.get("values").get(0).asString());
        assertEquals(150, completion.path("total").asInt());
        assertTrue(completion.path("hasMore").asBoolean());
    }

    private static ProtocolDispatcher dispatcherFor(String path) throws Exception {
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(new File(path), IkanosSpec.class);
        Capability capability = new Capability(spec);
        return new ProtocolDispatcher((McpServerAdapter) capability.getServerAdapters().get(0));
    }

    private JsonNode completion(String ref, String argument, String value) throws Exception {
        JsonNode response = dispatch(complete(ref, argument, value));
        assertNull(response.get("error"), response.toString());
        return response.path("result").path("completion");
    }

    private static String complete(String ref, String argument, String value) {
        return "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"completion/complete\",\"params\":{"
                + "\"ref\":" + ref + ",\"argument\":{\"name\":\"" + argument + "\",\"value\":\""
                + value + "\"}}}";
    }

    private static List<String> values(JsonNode completion) {
        List<String> values = new ArrayList<>();
        completion.get("values").forEach(value -> values.add(value.asString()));
        return values;
    }

    private JsonNode dispatch(String requestJson) throws Exception {
        ObjectNode request = (ObjectNode) json.readTree(requestJson);
        ObjectNode params = request.has("params") && request.get("params").isObject()
                ? (ObjectNode) request.get("params")
                : request.putObject("params");
        ObjectNode meta = params.putObject("_meta").put("io.modelcontextprotocol/protocolVersion",
                ProtocolDispatcher.MCP_PROTOCOL_VERSION);
        meta.putObject("io.modelcontextprotocol/clientCapabilities");
        return dispatcher.dispatch(request).responseBody();
    }
}
