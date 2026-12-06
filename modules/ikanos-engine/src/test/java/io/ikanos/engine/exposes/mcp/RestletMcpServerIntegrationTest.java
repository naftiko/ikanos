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
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.ikanos.Capability;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.util.IkanosMappers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.io.File;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The Restlet MCP server ({@link RestletMcpServer}, #838) against the default one: the same
 * capability runs on both, over HTTP, and the tools they list and the results of their calls
 * must match. The {@code _meta} of results is left out, as Restlet merges it where the default
 * server replaces it, a wire change #838 accepts.
 */
class RestletMcpServerIntegrationTest {

    private static final ObjectMapper JSON = IkanosMappers.lenientJson();
    private static final String CAPABILITY =
            "src/test/resources/mcp/mcp-untyped-input-capability.yaml";
    private static final String VERSION = ProtocolDispatcher.MCP_PROTOCOL_VERSION;
    private static final String RESOURCES =
            "src/test/resources/mcp/mcp-resources-prompts-capability.yaml";
    private static final String VIEWS =
            "src/test/resources/mcp/mcp-output-schema-ui-capability.yaml";
    private static final String VIEW = "ui://ships/card/index.html";
    private static final String FLEET_OPS = "skill://fleet-ops";
    private static final String SKILLS = "src/test/resources/conformance/sep-2640/capability.yml";
    private static final String TITLED = "src/test/resources/mcp/mcp-hints-capability.yaml";
    private static final String TAGGED = "src/test/resources/mcp/mcp-tool-catalog-capability.yaml";
    private static final String COMPLETIONS =
            "src/test/resources/mcp/mcp-completions-capability.yaml";

    private static McpServerAdapter restlet;
    private static McpServerAdapter standard;
    private static HttpClient client;

    @BeforeAll
    static void startBoth() throws Exception {
        client = HttpClient.newHttpClient();
        standard = start(false);
        restlet = start(true);
    }

    @AfterAll
    static void stopBoth() throws Exception {
        if (restlet != null) {
            restlet.stop();
        }
        if (standard != null) {
            standard.stop();
        }
        client.close();
    }

    @Test
    void serverDiscoverShouldNameTheNamespaceAndAdvertiseTools() throws Exception {
        JsonNode result = send(restlet, "server/discover", JSON.createObjectNode(), null)
                .path("result");

        assertTrue(result.path("supportedVersions").toString().contains(VERSION),
                "supportedVersions: " + result);
        assertEquals("untyped-mcp", result.path("_meta")
                .path("io.modelcontextprotocol/serverInfo").path("name").asString());
        assertTrue(result.path("capabilities").has("tools"), "capabilities: " + result);
    }

    @Test
    void toolsListShouldMatchTheDefaultServer() throws Exception {
        assertEquals(tools(standard), tools(restlet));
    }

    @Test
    void toolsCallShouldMatchTheDefaultServerForAFlowTool() throws Exception {
        ObjectNode arguments = JSON.createObjectNode().put("name", "Ada");

        JsonNode result = call(restlet, "hello", arguments);

        assertFalse(result.path("isError").asBoolean(), "tool call failed: " + result);
        assertEquals(call(standard, "hello", arguments), result);
    }

    @Test
    void toolsCallShouldMatchTheDefaultServerForAnInlineTool() throws Exception {
        ObjectNode arguments = JSON.createObjectNode().put("owner", "naftiko");

        assertEquals(call(standard, "echo-owner", arguments), call(restlet, "echo-owner",
                arguments));
    }

    /**
     * Arguments that break the tool's {@code inputSchema} are a tool error the model can act on,
     * as MCP asks since {@code 2025-11-25}, on both servers: the SDK checks them before the call
     * on Restlet's, Ikanos's handler on the default one. Only the message differs (the SDK's
     * {@code Invalid arguments: ...} against {@code Invalid arguments for <tool>: ...}).
     */
    @Test
    void toolsCallShouldAnswerAToolErrorWhenArgumentsBreakTheInputSchema() throws Exception {
        ObjectNode arguments = JSON.createObjectNode();
        arguments.putArray("name").add("a").add("b");

        JsonNode result = call(restlet, "hello", arguments);
        JsonNode standardResult = call(standard, "hello", arguments);

        assertTrue(result.path("isError").asBoolean(), "expected a tool error: " + result);
        assertTrue(result.path("content").toString().contains("/name"),
                "the error names the input: " + result);
        assertEquals(standardResult.path("isError"), result.path("isError"),
                "the default server answers a tool error too: " + standardResult);
    }

    /**
     * A tool with an {@code outputSchema} whose upstream answers 2xx with no body is a tool error
     * on both servers (MCP 2026-07-28, {@code server/tools}), not the SDK's {@code -32603} from its
     * output check.
     */
    @Test
    void toolsCallShouldMatchTheDefaultServerWhenAToolWithAnOutputSchemaGetsNoBody()
            throws Exception {
        org.restlet.Component upstream = noContentUpstream();
        upstream.start();
        int upstreamPort = upstream.getServers().getFirst().getEphemeralPort();
        McpServerAdapter onRestlet = start(IkanosMappers.lenientYaml()
                .readValue(outputSchemaCapability(upstreamPort), IkanosSpec.class), true);
        McpServerAdapter onStandard = start(IkanosMappers.lenientYaml()
                .readValue(outputSchemaCapability(upstreamPort), IkanosSpec.class), false);
        try {
            ObjectNode arguments = JSON.createObjectNode().put("id", "42");

            JsonNode result = call(onRestlet, "get-item", arguments);

            assertTrue(result.path("isError").asBoolean(), "expected a tool error: " + result);
            assertEquals(call(onStandard, "get-item", arguments), result);
        } finally {
            onRestlet.stop();
            onStandard.stop();
            upstream.stop();
        }
    }

    /** A request without {@code clientCapabilities} in {@code _meta} gets -32602 and 400 on both. */
    @Test
    void requestsShouldNeedClientCapabilitiesOnBothServers() throws Exception {
        ObjectNode meta = JSON.createObjectNode().put("io.modelcontextprotocol/protocolVersion",
                VERSION);

        HttpResponse<String> response = post(restlet, "", "tools/list", meta, null,
                "application/json, text/event-stream");
        HttpResponse<String> standardResponse = post(standard, "", "tools/list", meta.deepCopy(),
                null, "application/json, text/event-stream");

        assertEquals(400, response.statusCode(), response.body());
        assertEquals(-32602, JSON.readTree(response.body()).path("error").path("code").asInt());
        assertEquals(400, standardResponse.statusCode(), standardResponse.body());
        assertEquals(-32602,
                JSON.readTree(standardResponse.body()).path("error").path("code").asInt());
    }

    /** {@code Accept} must list both {@code application/json} and {@code text/event-stream}. */
    @Test
    void requestsShouldNeedBothMediaTypesInAcceptOnTheRestletServer() throws Exception {
        HttpResponse<String> response = post(restlet, "", "tools/list", clientMeta(), null,
                "application/json");

        assertEquals(406, response.statusCode(), response.body());
    }

    /** An unsupported version gets -32022, whose {@code data.supported} lists the legacy one. */
    @Test
    void anUnsupportedVersionShouldListTheLegacyVersionOnTheRestletServer() throws Exception {
        ObjectNode meta = clientMeta().put("io.modelcontextprotocol/protocolVersion",
                "1999-01-01");

        JsonNode error = JSON.readTree(post(restlet, "", "tools/list", meta, null,
                "application/json, text/event-stream").body()).path("error");

        assertEquals(-32022, error.path("code").asInt(), "error: " + error);
        assertTrue(error.path("data").path("supported").toString().contains("2025-11-25"),
                "error: " + error);
    }

    /** Restlet gives {@code tools/list} its own cache hints. */
    @Test
    void toolsListShouldCarryRestletsCacheHints() throws Exception {
        JsonNode result = send(restlet, "tools/list", JSON.createObjectNode(), null)
                .path("result");

        assertEquals(0, result.path("ttlMs").asInt(-1), "result: " + result);
        assertEquals("private", result.path("cacheScope").asString(), "result: " + result);
    }

    @Test
    void toolsCallShouldAnswerInvalidRequestForAnUnknownToolSearchMode() throws Exception {
        ObjectNode params = JSON.createObjectNode().put("name", "hello");
        params.putObject("arguments").put("name", "Ada");

        JsonNode error = send(restlet, "?toolSearch=bogus", "tools/call", params, "hello")
                .path("error");

        assertEquals(-32600, error.path("code").asInt(), "error: " + error);
        assertEquals(send(standard, "?toolSearch=bogus", "tools/call", params.deepCopy(),
                "hello").path("error").path("code").asInt(), error.path("code").asInt());
    }

    @Test
    void toolsListShouldMatchTheDefaultServerForATagFilter() throws Exception {
        McpServerAdapter tagged = start(TAGGED, true);
        McpServerAdapter taggedStandard = start(TAGGED, false);
        try {
            JsonNode listed = send(tagged, "?tags=billing", "tools/list",
                    JSON.createObjectNode(), null).path("result").path("tools");

            assertFalse(listed.isEmpty(), "no billing tool listed");
            assertTrue(listed.size() < tools(tagged).size(), "the tag filter must narrow the list");
            assertEquals(send(taggedStandard, "?tags=billing", "tools/list",
                    JSON.createObjectNode(), null).path("result").path("tools"), listed);
        } finally {
            tagged.stop();
            taggedStandard.stop();
        }
    }

    @Test
    void toolsListShouldMatchTheDefaultServerForAToolWithATitle() throws Exception {
        McpServerAdapter titled = start(TITLED, true);
        McpServerAdapter titledStandard = start(TITLED, false);
        try {
            JsonNode listed = tools(titled);

            assertTrue(listed.toString().contains("\"title\":\"Read Data\""),
                    "the tool's title is listed: " + listed);
            assertEquals(tools(titledStandard), listed);
        } finally {
            titled.stop();
            titledStandard.stop();
        }
    }

    @Test
    void toolsListShouldAnswerInvalidRequestForAnUnknownToolSearchMode() throws Exception {
        JsonNode error = send(restlet, "?toolSearch=bogus", "tools/list",
                JSON.createObjectNode(), null).path("error");

        assertEquals(-32600, error.path("code").asInt(), "error: " + error);
    }

    @Test
    void skillsListShouldMatchTheDefaultServer() throws Exception {
        McpServerAdapter onRestlet = startText(skills(), true);
        McpServerAdapter onDefault = startText(skills(), false);
        try {
            JsonNode result = result(onRestlet, "skills/list", JSON.createObjectNode(), null);

            assertFalse(result.path("skills").isEmpty(), "skills: " + result);
            assertTrue(result.has("ttlMs") && result.has("cacheScope"), "hints: " + result);
            assertEquals(result(onDefault, "skills/list", JSON.createObjectNode(), null), result);
        } finally {
            onRestlet.stop();
            onDefault.stop();
        }
    }

    @Test
    void skillsGetAndDirectoryReadShouldMatchTheDefaultServer() throws Exception {
        McpServerAdapter onRestlet = startText(skills(), true);
        McpServerAdapter onDefault = startText(skills(), false);
        try {
            for (String method : new String[] {"skills/get", "resources/directory/read"}) {
                for (String uri : new String[] {FLEET_OPS + "/SKILL.md", FLEET_OPS,
                        FLEET_OPS + "/templates", "skill://nothing", "skill://fleet-ops/../x"}) {
                    ObjectNode params = JSON.createObjectNode().put("uri", uri);

                    JsonNode result = result(onRestlet, method, params.deepCopy(), null);

                    assertEquals(result(onDefault, method, params, null), result,
                            method + " " + uri);
                }
            }
        } finally {
            onRestlet.stop();
            onDefault.stop();
        }
    }

    /** Files at every depth: the one directory deep, the nested ones, and the SKILL.md. */
    @Test
    void resourcesReadShouldMatchTheDefaultServerForTheFilesOfASkill() throws Exception {
        McpServerAdapter onRestlet = startText(skills(), true);
        McpServerAdapter onDefault = startText(skills(), false);
        try {
            for (String file : new String[] {"SKILL.md", "lookup-fallback.md",
                    "templates/ship-report.md", "templates/regional/eu.md"}) {
                String uri = FLEET_OPS + "/" + file;
                ObjectNode params = JSON.createObjectNode().put("uri", uri);

                JsonNode result = result(onRestlet, "resources/read", params.deepCopy(), uri);

                assertFalse(result.path("contents").isEmpty(), file + ": " + result);
                assertEquals(result(onDefault, "resources/read", params, uri), result, file);
            }
        } finally {
            onRestlet.stop();
            onDefault.stop();
        }
    }

    /** Unknown skill URIs a template matches get the default server's error; the rest, Restlet's. */
    @Test
    void resourcesReadOfUnknownSkillFilesShouldMatchTheDefaultServerWhereATemplateMatches()
            throws Exception {
        McpServerAdapter onRestlet = startText(skills(), true);
        McpServerAdapter onDefault = startText(skills(), false);
        try {
            for (String uri : new String[] {FLEET_OPS + "/missing.md", "skill://nothing/SKILL.md",
                    "skill://fleet-ops/../SKILL.md", FLEET_OPS + "/templates/missing.md"}) {
                ObjectNode params = JSON.createObjectNode().put("uri", uri);

                JsonNode error = result(onRestlet, "resources/read", params.deepCopy(), uri);

                assertTrue(error.has("code"), uri + ": " + error);
                assertEquals(result(onDefault, "resources/read", params, uri), error, uri);
            }
        } finally {
            onRestlet.stop();
            onDefault.stop();
        }
    }

    @Test
    void resourcesListShouldMatchTheDefaultServerWithSkills() throws Exception {
        McpServerAdapter onRestlet = startText(skills(), true);
        McpServerAdapter onDefault = startText(skills(), false);
        try {
            JsonNode listed = result(onRestlet, "resources/list", JSON.createObjectNode(), null);

            assertTrue(listed.toString().contains(FLEET_OPS + "/SKILL.md"), "listed: " + listed);
            assertEquals(result(onDefault, "resources/list", JSON.createObjectNode(), null),
                    listed);
        } finally {
            onRestlet.stop();
            onDefault.stop();
        }
    }

    @Test
    void serverDiscoverShouldAdvertiseTheSkillsExtensionAndTheirInstructions() throws Exception {
        McpServerAdapter onRestlet = startText(skills(), true);
        McpServerAdapter onDefault = startText(skills(), false);
        try {
            JsonNode result = result(onRestlet, "server/discover", JSON.createObjectNode(), null);

            assertTrue(result.path("capabilities").path("extensions")
                    .path("io.modelcontextprotocol/skills").path("directoryRead").asBoolean(),
                    "extensions: " + result);
            assertTrue(result.path("capabilities").has("resources"), "resources: " + result);
            assertTrue(result.path("instructions").asString().contains(FLEET_OPS + "/SKILL.md"),
                    "instructions: " + result);
            assertEquals(result(onDefault, "server/discover", JSON.createObjectNode(), null)
                    .path("instructions"), result.path("instructions"));
        } finally {
            onRestlet.stop();
            onDefault.stop();
        }
    }

    /** The templates that let Restlet resolve a skill's files; Restlet matches one segment each. */
    @Test
    void resourcesTemplatesListShouldAddOneTemplateForEachDepthOfSkillFile() throws Exception {
        McpServerAdapter onRestlet = startText(skills(), true);
        try {
            JsonNode templates = result(onRestlet, "resources/templates/list",
                    JSON.createObjectNode(), null).path("resourceTemplates");

            assertEquals(java.util.List.of("skill://{p1}/{p2}", "skill://{p1}/{p2}/{p3}",
                    "skill://{p1}/{p2}/{p3}/{p4}"),
                    templates.valueStream().map(t -> t.path("uriTemplate").asString()).toList());
        } finally {
            onRestlet.stop();
        }
    }

    /**
     * {@code server/discover} advertises {@code resources} without {@code subscribe} nor
     * {@code listChanged}: Ikanos never sends resource updates, and its lists are fixed at start.
     */
    @Test
    void serverDiscoverShouldNotAdvertiseResourceSubscriptions() throws Exception {
        McpServerAdapter onRestlet = start(RESOURCES, true);
        try {
            JsonNode capabilities = result(onRestlet, "server/discover", JSON.createObjectNode(),
                    null).path("capabilities");

            assertTrue(capabilities.has("resources"), "capabilities: " + capabilities);
            assertFalse(capabilities.path("resources").has("subscribe"),
                    "capabilities: " + capabilities);
            for (String feature : new String[] {"tools", "resources", "prompts"}) {
                assertFalse(capabilities.path(feature).has("listChanged"),
                        feature + ": " + capabilities);
            }
        } finally {
            onRestlet.stop();
        }
    }

    /**
     * A {@code subscriptions/listen} asking for resource updates and list changes gets an
     * acknowledgment without {@code resourceSubscriptions}, {@code toolsListChanged},
     * {@code resourcesListChanged} or {@code promptsListChanged}: Ikanos never sends
     * {@code notifications/resources/updated}, and its lists never change after start, so it
     * must not agree to send them.
     */
    @Test
    void subscriptionsListenShouldNotAcknowledgeWhatIkanosNeverSends() throws Exception {
        McpServerAdapter onRestlet = start(RESOURCES, true);
        try {
            ObjectNode notifications = JSON.createObjectNode();
            notifications.putArray("resourceSubscriptions")
                    .add("data://databases/pre-release/schema");
            notifications.put("toolsListChanged", true);
            notifications.put("resourcesListChanged", true);
            notifications.put("promptsListChanged", true);

            JsonNode honoured = acknowledged(onRestlet, notifications).path("params")
                    .path("notifications");

            for (String field : new String[] {"resourceSubscriptions", "toolsListChanged",
                "resourcesListChanged", "promptsListChanged"}) {
                assertFalse(honoured.has(field), field + " honoured: " + honoured);
            }
        } finally {
            onRestlet.stop();
        }
    }

    /**
     * Both servers advertise the same capabilities for the same capability, but {@code logging}:
     * the Restlet server does not stream log messages yet (#73), so it does not advertise them.
     */
    @Test
    void serverDiscoverShouldAdvertiseTheCapabilitiesOfTheDefaultServer() throws Exception {
        McpServerAdapter onRestlet = start(RESOURCES, true);
        McpServerAdapter onDefault = start(RESOURCES, false);
        try {
            JsonNode capabilities = result(onRestlet, "server/discover",
                    JSON.createObjectNode(), null).path("capabilities");

            JsonNode expected = result(onDefault, "server/discover", JSON.createObjectNode(), null)
                    .path("capabilities").deepCopy();
            ((tools.jackson.databind.node.ObjectNode) expected).remove("logging");
            assertEquals(expected, capabilities);
        } finally {
            onRestlet.stop();
            onDefault.stop();
        }
    }

    /**
     * An adapter that declares completions advertises them on both servers (#1210): Restlet
     * advertises them once its prompts and templates have completion handlers.
     */
    @Test
    void serverDiscoverShouldAdvertiseCompletionsAsTheDefaultServer() throws Exception {
        McpServerAdapter onRestlet = start(COMPLETIONS, true);
        McpServerAdapter onDefault = start(COMPLETIONS, false);
        try {
            JsonNode capabilities = result(onRestlet, "server/discover",
                    JSON.createObjectNode(), null).path("capabilities");

            assertTrue(capabilities.has("completions"), "capabilities: " + capabilities);
            JsonNode expected = result(onDefault, "server/discover", JSON.createObjectNode(), null)
                    .path("capabilities").deepCopy();
            ((ObjectNode) expected).remove("logging");
            assertEquals(expected, capabilities);
        } finally {
            onRestlet.stop();
            onDefault.stop();
        }
    }

    /**
     * {@code completion/complete} is answered by the same handler on both servers: the values
     * that match, an empty list for an argument without completions, and {@code -32602} for an
     * unknown prompt or template or a malformed request.
     */
    @Test
    void completionCompleteShouldMatchTheDefaultServer() throws Exception {
        McpServerAdapter onRestlet = start(COMPLETIONS, true);
        McpServerAdapter onDefault = start(COMPLETIONS, false);
        try {
            String[] requests = {
                    // A prompt argument, filtered by prefix
                    "{\"ref\":{\"type\":\"ref/prompt\",\"name\":\"summarize-ship\"},"
                            + "\"argument\":{\"name\":\"ship_class\",\"value\":\"f\"}}",
                    // A resource-template variable
                    "{\"ref\":{\"type\":\"ref/resource\","
                            + "\"uri\":\"data://ships/{ship_class}/{ship_name}\"},"
                            + "\"argument\":{\"name\":\"ship_class\",\"value\":\"CR\"}}",
                    // An argument without completions
                    "{\"ref\":{\"type\":\"ref/prompt\",\"name\":\"summarize-ship\"},"
                            + "\"argument\":{\"name\":\"tone\",\"value\":\"\"}}",
                    // An unknown prompt
                    "{\"ref\":{\"type\":\"ref/prompt\",\"name\":\"unknown-prompt\"},"
                            + "\"argument\":{\"name\":\"ship_class\",\"value\":\"\"}}",
                    // A URI that matches no template
                    "{\"ref\":{\"type\":\"ref/resource\",\"uri\":\"data://unknown/{x}\"},"
                            + "\"argument\":{\"name\":\"x\",\"value\":\"\"}}",
                    // An argument without a name
                    "{\"ref\":{\"type\":\"ref/prompt\",\"name\":\"summarize-ship\"},"
                            + "\"argument\":{\"value\":\"f\"}}"};
            for (String request : requests) {
                ObjectNode params = (ObjectNode) JSON.readTree(request);

                JsonNode result = result(onRestlet, "completion/complete", params.deepCopy(),
                        null);

                JsonNode expected = result(onDefault, "completion/complete", params, null);
                if (expected.has("code")) {
                    // Each error is worded by its server: the code is what both share
                    assertEquals(expected.path("code"), result.path("code"), request);
                } else {
                    assertEquals(expected, result, request);
                }
            }
            JsonNode matched = result(onRestlet, "completion/complete",
                    (ObjectNode) JSON.readTree(requests[0]), null);
            assertEquals("[\"frigate\",\"Freighter\"]",
                    matched.path("completion").path("values").toString(), "values: " + matched);
        } finally {
            onRestlet.stop();
            onDefault.stop();
        }
    }

    /** Without declared completions, neither server knows the method. */
    @Test
    void completionCompleteShouldBeUnknownOnBothServersWhenNoneIsDeclared() throws Exception {
        McpServerAdapter onRestlet = start(RESOURCES, true);
        McpServerAdapter onDefault = start(RESOURCES, false);
        try {
            ObjectNode params = (ObjectNode) JSON.readTree(
                    "{\"ref\":{\"type\":\"ref/prompt\",\"name\":\"summary-prompt\"},"
                            + "\"argument\":{\"name\":\"format\",\"value\":\"b\"}}");

            JsonNode result = result(onRestlet, "completion/complete", params.deepCopy(), null);

            assertEquals(-32601, result.path("code").asInt(), "error: " + result);
            assertEquals(result(onDefault, "completion/complete", params, null).path("code"),
                    result.path("code"));
        } finally {
            onRestlet.stop();
            onDefault.stop();
        }
    }

    /**
     * Two resources with the same URI, or the same template, start on this server as on the
     * default one, which serves the first declared: Restlet refuses a duplicate at start.
     */
    @Test
    void startShouldKeepTheFirstOfTwoResourcesWithTheSameUri() throws Exception {
        String yaml = Files.readString(Path.of(RESOURCES)).replace("    prompts:\n", """
                      schema-copy:
                        title: Schema Copy
                        uri: data://databases/pre-release/schema
                        description: The same URI under another name
                        mimeType: text/plain
                        call: mock-api.query-db
                        with:
                          datasource_id: test-db-id-123
                      profile-copy:
                        title: Profile Copy
                        uri: data://users/{userId}/profile
                        description: The same template under another name
                        mimeType: text/plain
                        call: mock-api.query-db
                        with:
                          datasource_id: '{{userId}}'
                    prompts:
                """);
        McpServerAdapter onRestlet = startText(yaml, true);
        McpServerAdapter onDefault = startText(yaml, false);
        try {
            JsonNode templates = result(onRestlet, "resources/templates/list",
                    JSON.createObjectNode(), null).path("resourceTemplates");
            JsonNode resources = result(onRestlet, "resources/list", JSON.createObjectNode(),
                    null).path("resources");

            assertEquals(1, templates.size(), "templates: " + templates);
            assertEquals("User profile by ID", templates.get(0).path("description").asString());
            assertEquals(1, resources.size(), "resources: " + resources);
            assertEquals("application/json", resources.get(0).path("mimeType").asString());
        } finally {
            onRestlet.stop();
            onDefault.stop();
        }
    }

    /** The acknowledgment that opens a {@code subscriptions/listen} stream. */
    private static JsonNode acknowledged(McpServerAdapter adapter, ObjectNode notifications)
            throws Exception {
        ObjectNode params = JSON.createObjectNode();
        params.set("notifications", notifications);
        ObjectNode meta = params.putObject("_meta");
        meta.put("io.modelcontextprotocol/protocolVersion", VERSION);
        meta.putObject("io.modelcontextprotocol/clientCapabilities");
        ObjectNode request = JSON.createObjectNode().put("jsonrpc", "2.0").put("id", 1)
                .put("method", "subscriptions/listen");
        request.set("params", params);
        HttpRequest http = HttpRequest
                .newBuilder(URI.create("http://127.0.0.1:"
                        + adapter.getMcpServerSpec().getPort() + "/"))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", VERSION)
                .header("Mcp-Method", "subscriptions/listen")
                .timeout(java.time.Duration.ofSeconds(30))
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(request)))
                .build();
        HttpResponse<java.util.stream.Stream<String>> response =
                client.send(http, HttpResponse.BodyHandlers.ofLines());
        try (java.util.stream.Stream<String> lines = response.body()) {
            return lines.filter(line -> line.startsWith("data:"))
                    .map(line -> JSON.readTree(line.substring("data:".length()).trim()))
                    .filter(message -> "notifications/subscriptions/acknowledged"
                            .equals(message.path("method").asString()))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("no acknowledgment"));
        }
    }

    @Test
    void resourcesListShouldMatchTheDefaultServer() throws Exception {
        assertListingsMatch(RESOURCES, "resources/list");
    }

    @Test
    void resourcesTemplatesListShouldMatchTheDefaultServer() throws Exception {
        assertListingsMatch(RESOURCES, "resources/templates/list");
    }

    @Test
    void promptsListShouldMatchTheDefaultServer() throws Exception {
        assertListingsMatch(RESOURCES, "prompts/list");
    }

    /** The adapter's ttlMs and cacheScope, which CacheDataAppender writes on every listing. */
    @Test
    void toolsListShouldCarryTheAdapterCacheHintsOfTheDefaultServer() throws Exception {
        assertListingsMatch(RESOURCES, "tools/list");
    }

    /**
     * Restlet keeps a filtered {@code tools/list} private, and the tag filter is always there, so
     * a public adapter's tool list is private on this server: the safer answer, as the list
     * depends on the URL. Its {@code server/discover} stays public, as on the default server.
     */
    @Test
    void toolsListShouldStayPrivateOnAPublicAdapter() throws Exception {
        String yaml = Files.readString(Path.of(CAPABILITY)).replace("    namespace: untyped-mcp\n",
                "    namespace: untyped-mcp\n    ttlMs: 60000\n    cacheScope: public\n");
        McpServerAdapter onRestlet = startText(yaml, true);
        McpServerAdapter onDefault = startText(yaml, false);
        try {
            JsonNode tools = result(onRestlet, "tools/list", JSON.createObjectNode(), null);
            JsonNode discover = result(onRestlet, "server/discover", JSON.createObjectNode(),
                    null);

            assertEquals("public", result(onDefault, "tools/list", JSON.createObjectNode(), null)
                    .path("cacheScope").asString());
            assertEquals("private", tools.path("cacheScope").asString(), "tools/list: " + tools);
            assertEquals(60000, tools.path("ttlMs").asInt());
            assertEquals("public", discover.path("cacheScope").asString(),
                    "server/discover: " + discover);
        } finally {
            onRestlet.stop();
            onDefault.stop();
        }
    }

    @Test
    void promptsGetShouldMatchTheDefaultServer() throws Exception {
        McpServerAdapter onRestlet = start(RESOURCES, true);
        McpServerAdapter onDefault = start(RESOURCES, false);
        try {
            ObjectNode params = JSON.createObjectNode().put("name", "participant-outreach");
            params.putObject("arguments").put("participant_name", "Ada")
                    .put("product_name", "Ikanos");

            JsonNode result = result(onRestlet, "prompts/get", params.deepCopy(),
                    "participant-outreach");

            assertTrue(result.toString().contains("Ada"), "rendered prompt: " + result);
            assertEquals(result(onDefault, "prompts/get", params, "participant-outreach"),
                    result);
        } finally {
            onRestlet.stop();
            onDefault.stop();
        }
    }

    @Test
    void resourcesReadShouldMatchTheDefaultServerForAStaticView() throws Exception {
        McpServerAdapter onRestlet = startText(views(), true);
        McpServerAdapter onDefault = startText(views(), false);
        try {
            ObjectNode params = JSON.createObjectNode().put("uri", VIEW);

            JsonNode result = result(onRestlet, "resources/read", params.deepCopy(), VIEW);

            assertFalse(result.path("contents").isEmpty(), "contents: " + result);
            assertEquals(result(onDefault, "resources/read", params, VIEW), result);
        } finally {
            onRestlet.stop();
            onDefault.stop();
        }
    }

    /**
     * Restlet resolves a URI against the templates registered at startup, then the handler
     * re-matches it: the two matchers must agree, or the read is Restlet's not-found where the
     * default server serves it. The upstream of the fixture is not running, so the answer is the
     * same upstream failure code on both servers, and never a not-found.
     */
    @Test
    void resourcesReadShouldMatchTheDefaultServerForATemplatedResource() throws Exception {
        McpServerAdapter onRestlet = start(RESOURCES, true);
        McpServerAdapter onDefault = start(RESOURCES, false);
        try {
            String uri = "data://users/42/profile";
            ObjectNode params = JSON.createObjectNode().put("uri", uri);

            JsonNode result = result(onRestlet, "resources/read", params.deepCopy(), uri);

            assertFalse(result.toString().toLowerCase().contains("not found"),
                    "the template was not matched: " + result);
            // Each failure carries its own reference: the code is what both servers share
            assertEquals(result(onDefault, "resources/read", params, uri).path("code"),
                    result.path("code"));
        } finally {
            onRestlet.stop();
            onDefault.stop();
        }
    }

    @Test
    void resourcesReadShouldMatchTheDefaultServerForAnUnknownUri() throws Exception {
        McpServerAdapter onRestlet = start(RESOURCES, true);
        McpServerAdapter onDefault = start(RESOURCES, false);
        try {
            String uri = "data://nothing/here";
            ObjectNode params = JSON.createObjectNode().put("uri", uri);

            JsonNode result = result(onRestlet, "resources/read", params.deepCopy(), uri);

            assertTrue(result.has("code"), "an error was expected: " + result);
            assertEquals(result(onDefault, "resources/read", params, uri).path("code"),
                    result.path("code"));
        } finally {
            onRestlet.stop();
            onDefault.stop();
        }
    }

    @Test
    void promptsGetShouldMatchTheDefaultServerForAnUnknownPrompt() throws Exception {
        McpServerAdapter onRestlet = start(RESOURCES, true);
        McpServerAdapter onDefault = start(RESOURCES, false);
        try {
            ObjectNode params = JSON.createObjectNode().put("name", "no-such-prompt");

            JsonNode result = result(onRestlet, "prompts/get", params.deepCopy(),
                    "no-such-prompt");

            assertTrue(result.has("code"), "an error was expected: " + result);
            assertEquals(result(onDefault, "prompts/get", params, "no-such-prompt").path("code"),
                    result.path("code"));
        } finally {
            onRestlet.stop();
            onDefault.stop();
        }
    }

    /**
     * An app-only tool is listed only to a client that declares the MCP Apps extension, on both
     * servers: a client that renders no views would show it to its model.
     */
    @Test
    void toolsListShouldKeepAnAppOnlyToolFromAClientThatRendersNoViews() throws Exception {
        McpServerAdapter onRestlet = startText(views(), true);
        McpServerAdapter onDefault = startText(views(), false);
        try {
            ObjectNode viewClient = JSON.createObjectNode();
            viewClient.putObject("_meta").putObject("io.modelcontextprotocol/clientCapabilities")
                    .putObject("extensions").putObject("io.modelcontextprotocol/ui")
                    .putArray("mimeTypes").add("text/html;profile=mcp-app");

            JsonNode plain = tools(onRestlet);
            JsonNode withViews = send(onRestlet, "tools/list", viewClient.deepCopy(), null)
                    .path("result").path("tools");

            assertEquals(tools(onDefault), plain);
            assertEquals(send(onDefault, "tools/list", viewClient, null).path("result")
                    .path("tools"), withViews);
            assertEquals(withViews.size() - 1, plain.size(),
                    "the app-only tool is kept from a client that renders no views: " + plain);
        } finally {
            onRestlet.stop();
            onDefault.stop();
        }
    }

    @Test
    void serverDiscoverShouldAdvertiseTheAppsExtensionForAToolWithAView() throws Exception {
        McpServerAdapter onRestlet = startText(views(), true);
        try {
            JsonNode extensions = send(onRestlet, "server/discover", JSON.createObjectNode(),
                    null).path("result").path("capabilities").path("extensions");

            assertTrue(extensions.has("io.modelcontextprotocol/ui"), "extensions: " + extensions);
        } finally {
            onRestlet.stop();
        }
    }

    /** The same listing, without {@code _meta}, from both servers for one capability. */
    private static void assertListingsMatch(String capability, String method) throws Exception {
        McpServerAdapter onRestlet = start(capability, true);
        McpServerAdapter onDefault = start(capability, false);
        try {
            JsonNode listed = result(onRestlet, method, JSON.createObjectNode(), null);

            assertTrue(listed.has("ttlMs") && listed.has("cacheScope"), "hints: " + listed);
            assertEquals(result(onDefault, method, JSON.createObjectNode(), null), listed);
        } finally {
            onRestlet.stop();
            onDefault.stop();
        }
    }

    /** A request's result, or its error, without {@code _meta}. */
    private static JsonNode result(McpServerAdapter adapter, String method, ObjectNode params,
            String name) throws Exception {
        JsonNode response = send(adapter, method, params, name);
        if (response.has("error")) {
            return response.path("error");
        }
        ObjectNode result = (ObjectNode) response.path("result");
        result.remove("_meta");
        return result;
    }

    /** The Skills fixture, its skill locations made absolute: the tests run in the module. */
    private static String skills() throws Exception {
        return Files.readString(Path.of(SKILLS)).replace("file:///./modules/ikanos-engine/",
                Path.of("").toAbsolutePath().toUri().toString());
    }

    /** The Apps fixture, its views directory resolved. */
    private static String views() throws Exception {
        return Files.readString(Path.of(VIEWS)).replace("file:///@VIEWS_DIR@/",
                Path.of("src/test/resources/mcp/views").toAbsolutePath().toUri().toString());
    }

    private static JsonNode tools(McpServerAdapter adapter) throws Exception {
        return send(adapter, "tools/list", JSON.createObjectNode(), null).path("result")
                .path("tools");
    }

    /** The result of a call, or its error, without {@code _meta}. */
    private static JsonNode call(McpServerAdapter adapter, String tool, ObjectNode arguments)
            throws Exception {
        ObjectNode params = JSON.createObjectNode().put("name", tool);
        params.set("arguments", arguments.deepCopy());
        JsonNode response = send(adapter, "tools/call", params, tool);
        if (response.has("error")) {
            return response.path("error");
        }
        ObjectNode result = (ObjectNode) response.path("result");
        result.remove("_meta");
        return result;
    }

    private static JsonNode send(McpServerAdapter adapter, String method, ObjectNode params,
            String name) throws Exception {
        return send(adapter, "", method, params, name);
    }

    private static JsonNode send(McpServerAdapter adapter, String query, String method,
            ObjectNode params, String name) throws Exception {
        // A test may set its own clientCapabilities
        ObjectNode meta = params.has("_meta") ? (ObjectNode) params.get("_meta")
                : params.putObject("_meta");
        meta.put("io.modelcontextprotocol/protocolVersion", VERSION);
        if (!meta.has("io.modelcontextprotocol/clientCapabilities")) {
            meta.putObject("io.modelcontextprotocol/clientCapabilities");
        }
        return JSON.readTree(post(adapter, query, method, params, name,
                "application/json, text/event-stream").body());
    }

    /** The {@code _meta} of a 2026-07-28 client that declares no capability. */
    private static ObjectNode clientMeta() {
        ObjectNode meta = JSON.createObjectNode();
        meta.put("io.modelcontextprotocol/protocolVersion", VERSION);
        meta.putObject("io.modelcontextprotocol/clientCapabilities");
        return meta;
    }

    /**
     * Posts a request: {@code paramsOrMeta} is its {@code params} when it holds {@code _meta},
     * else the {@code _meta} of empty params.
     */
    private static HttpResponse<String> post(McpServerAdapter adapter, String query,
            String method, ObjectNode paramsOrMeta, String name, String accept) throws Exception {
        ObjectNode params = paramsOrMeta;
        if (!paramsOrMeta.has("_meta")) {
            params = JSON.createObjectNode();
            params.set("_meta", paramsOrMeta);
        }
        ObjectNode request = JSON.createObjectNode().put("jsonrpc", "2.0").put("id", 1)
                .put("method", method);
        request.set("params", params);
        McpServerSpec spec = adapter.getMcpServerSpec();
        HttpRequest.Builder http = HttpRequest
                .newBuilder(URI.create("http://127.0.0.1:" + spec.getPort() + "/" + query))
                .header("Content-Type", "application/json")
                .header("Accept", accept)
                .header("MCP-Protocol-Version", params.path("_meta")
                        .path("io.modelcontextprotocol/protocolVersion").asString(VERSION))
                .header("Mcp-Method", method)
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(request)));
        if (name != null) {
            http.header("Mcp-Name", name);
        }
        return client.send(http.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** An upstream that answers every request with 204 and no body. */
    private static org.restlet.Component noContentUpstream() {
        org.restlet.Component component = new org.restlet.Component();
        component.getServers().add(org.restlet.data.Protocol.HTTP, "127.0.0.1", 0);
        component.getDefaultHost().attach(new org.restlet.Restlet() {
            @Override
            public void handle(org.restlet.Request request, org.restlet.Response response) {
                response.setStatus(org.restlet.data.Status.SUCCESS_NO_CONTENT);
            }
        });
        return component;
    }

    /** A capability with a consumed {@code call} tool that advertises an outputSchema. */
    private static String outputSchemaCapability(int upstreamPort) {
        return """
                ikanos: "%s"
                capability:
                  consumes:
                  - namespace: items
                    type: http
                    baseUri: http://127.0.0.1:%d
                    resources:
                      item:
                        path: /items/{{id}}
                        operations:
                          get-item:
                            method: GET
                            inputParameters:
                              id:
                                in: path
                  exposes:
                  - type: mcp
                    transport: http
                    port: 0
                    namespace: items-mcp
                    tools:
                      get-item:
                        description: Get an item
                        inputParameters:
                          id:
                            type: string
                            required: true
                        call: items.get-item
                        with:
                          id: "{{id}}"
                        outputParameters:
                        - type: object
                          properties:
                            name:
                              type: string
                              mapping: "$.name"
                """.formatted(io.ikanos.spec.util.VersionHelper.getSchemaVersion(), upstreamPort);
    }

    /** A listener that can't bind must not leave Restlet's adapter started, with its executors. */
    @Test
    void startShouldStopTheRestletServerWhenTheListenerCannotStart() throws Exception {
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(new File(CAPABILITY),
                IkanosSpec.class);
        McpServerSpec serverSpec = (McpServerSpec) spec.getCapability().getExposes().getFirst();
        serverSpec.setAddress("127.0.0.1");
        try (ServerSocket taken = new ServerSocket(0, 1,
                java.net.InetAddress.getLoopbackAddress())) {
            serverSpec.setPort(taken.getLocalPort());
            McpServerAdapter adapter = build(spec, true);

            try {
                adapter.start();
                org.junit.jupiter.api.Assertions.fail("start must fail on a bound port");
            } catch (Exception expected) {
                // the listener could not start
            }

            assertFalse(adapter.isRestletServerStarted(),
                    "Restlet's adapter was left started after a failed start");
        }
    }

    private static McpServerAdapter start(boolean onRestlet) throws Exception {
        return start(CAPABILITY, onRestlet);
    }

    private static McpServerAdapter start(String capability, boolean onRestlet)
            throws Exception {
        return startText(Files.readString(Path.of(capability)), onRestlet);
    }

    private static McpServerAdapter startText(String yaml, boolean onRestlet) throws Exception {
        return start(IkanosMappers.lenientYaml().readValue(yaml, IkanosSpec.class), onRestlet);
    }

    private static McpServerAdapter start(IkanosSpec spec, boolean onRestlet)
            throws Exception {
        McpServerSpec serverSpec = (McpServerSpec) spec.getCapability().getExposes().getFirst();
        serverSpec.setPort(freePort());
        serverSpec.setAddress("127.0.0.1");
        McpServerAdapter adapter = build(spec, onRestlet);
        adapter.start();
        return adapter;
    }

    /** The spec's first adapter, built on the Restlet server or the default one. */
    static McpServerAdapter build(IkanosSpec spec, boolean onRestlet) throws Exception {
        // The property is read when the adapter is built, so it is set only around that
        String previous = System.getProperty(McpServerAdapter.SERVER_PROPERTY);
        try {
            if (onRestlet) {
                System.setProperty(McpServerAdapter.SERVER_PROPERTY,
                        McpServerAdapter.RESTLET_SERVER);
            } else {
                System.clearProperty(McpServerAdapter.SERVER_PROPERTY);
            }
            return (McpServerAdapter) new Capability(spec).getServerAdapters().getFirst();
        } finally {
            if (previous == null) {
                System.clearProperty(McpServerAdapter.SERVER_PROPERTY);
            } else {
                System.setProperty(McpServerAdapter.SERVER_PROPERTY, previous);
            }
        }
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
