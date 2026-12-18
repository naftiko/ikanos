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
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The Restlet MCP server ({@link RestletMcpServer}, #838) over HTTP: the tools it lists, the
 * results of its calls, and its skills, resources, prompts and views. The {@code _meta} of results
 * is left out of the helpers' answers.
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
    private static HttpClient client;

    @BeforeAll
    static void startServer() throws Exception {
        // TODO(restlet-framework-java#1782): back to the default version with Restlet 3.0.0-m5.
        // Its h2c upgrade offer makes m4 stop reading a connection when it answers before the
        // request's body has arrived.
        client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        restlet = start();
    }

    @AfterAll
    static void stopServer() throws Exception {
        if (restlet != null) {
            restlet.stop();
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
    void toolsListShouldListTheDeclaredTools() throws Exception {
        String listed = tools(restlet).toString();

        assertTrue(listed.contains("\"name\":\"hello\""), "tools: " + listed);
        assertTrue(listed.contains("\"name\":\"echo-owner\""), "tools: " + listed);
    }

    @Test
    void toolsCallShouldAnswerAFlowTool() throws Exception {
        ObjectNode arguments = JSON.createObjectNode().put("name", "Ada");

        JsonNode result = call(restlet, "hello", arguments);

        assertFalse(result.path("isError").asBoolean(), "tool call failed: " + result);
        assertEquals("Hello, Ada!", JSON.readTree(result.path("content").path(0).path("text")
                .asString()).path("message").asString(), "result: " + result);
    }

    @Test
    void toolsCallShouldAnswerAnInlineTool() throws Exception {
        ObjectNode arguments = JSON.createObjectNode().put("owner", "naftiko");

        JsonNode result = call(restlet, "echo-owner", arguments);

        assertFalse(result.path("isError").asBoolean(), "tool call failed: " + result);
        assertEquals(JSON.readTree("{\"owner\":\"naftiko\"}"),
                JSON.readTree(result.path("content").path(0).path("text").asString()),
                "result: " + result);
    }

    /**
     * Arguments that break the tool's {@code inputSchema} are a tool error the model can act on,
     * as MCP asks since {@code 2025-11-25}: the SDK checks them before the call.
     */
    @Test
    void toolsCallShouldAnswerAToolErrorWhenArgumentsBreakTheInputSchema() throws Exception {
        ObjectNode arguments = JSON.createObjectNode();
        arguments.putArray("name").add("a").add("b");

        JsonNode result = call(restlet, "hello", arguments);

        assertTrue(result.path("isError").asBoolean(), "expected a tool error: " + result);
        assertTrue(result.path("content").toString().contains("/name"),
                "the error names the input: " + result);
    }

    /**
     * A tool with an {@code outputSchema} whose upstream answers 2xx with no body is a tool error
     * (MCP 2026-07-28, {@code server/tools}), not the SDK's {@code -32603} from its output check.
     */
    @Test
    void toolsCallShouldAnswerAToolErrorWhenAToolWithAnOutputSchemaGetsNoBody()
            throws Exception {
        org.restlet.Component upstream = noContentUpstream();
        upstream.start();
        int upstreamPort = upstream.getServers().getFirst().getEphemeralPort();
        McpServerAdapter adapter = startText(outputSchemaCapability(upstreamPort));
        try {
            ObjectNode arguments = JSON.createObjectNode().put("id", "42");

            JsonNode result = call(adapter, "get-item", arguments);

            assertTrue(result.path("isError").asBoolean(), "expected a tool error: " + result);
        } finally {
            adapter.stop();
            upstream.stop();
        }
    }

    /** A request without {@code clientCapabilities} in {@code _meta} gets -32602 and 400. */
    @Test
    void requestsShouldNeedClientCapabilities() throws Exception {
        ObjectNode meta = JSON.createObjectNode().put("io.modelcontextprotocol/protocolVersion",
                VERSION);

        HttpResponse<String> response = post(restlet, "", "tools/list", meta, null,
                "application/json, text/event-stream");

        assertEquals(400, response.statusCode(), response.body());
        assertEquals(-32602, JSON.readTree(response.body()).path("error").path("code").asInt());
    }

    /** {@code Accept} must list both {@code application/json} and {@code text/event-stream}. */
    @Test
    void requestsShouldNeedBothMediaTypesInAccept() throws Exception {
        HttpResponse<String> response = post(restlet, "", "tools/list", clientMeta(), null,
                "application/json");

        assertEquals(406, response.statusCode(), response.body());
    }

    /** An unsupported version gets -32022, whose {@code data.supported} lists the legacy one. */
    @Test
    void anUnsupportedVersionShouldListTheLegacyVersion() throws Exception {
        ObjectNode meta = clientMeta().put("io.modelcontextprotocol/protocolVersion",
                "1999-01-01");

        JsonNode error = JSON.readTree(post(restlet, "", "tools/list", meta, null,
                "application/json, text/event-stream").body()).path("error");

        assertEquals(-32022, error.path("code").asInt(), "error: " + error);
        assertTrue(error.path("data").path("supported").toString().contains("2025-11-25"),
                "error: " + error);
    }

    /**
     * The versions the {@code -32022} of Restlet's edge names in {@code data.supported} are the
     * ones {@code server/discover} lists, as SEP-2575 asks (conformance scenario
     * {@code sep-2575-server-unsupported-version-error}): a client that discovers first and a
     * client that is refused are told the same.
     */
    @Test
    void discoveryAndVersionErrorsShouldListTheSameVersionsOnTheEndpoint() throws Exception {
        JsonNode discovered = send(restlet, "server/discover", JSON.createObjectNode(), null)
                .path("result").path("supportedVersions");
        ObjectNode meta = clientMeta().put("io.modelcontextprotocol/protocolVersion",
                "1900-01-01");
        JsonNode refused = JSON.readTree(post(restlet, "", "tools/list", meta, null,
                "application/json, text/event-stream").body()).path("error");

        assertEquals(-32022, refused.path("code").asInt(), "error: " + refused);
        assertEquals(VERSION, discovered.path(0).asString(), "supportedVersions: " + discovered);
        assertEquals(versions(refused.path("data").path("supported")), versions(discovered),
                "data.supported: " + refused + ", supportedVersions: " + discovered);
    }

    private static Set<String> versions(JsonNode array) {
        Set<String> versions = new HashSet<>();
        array.forEach(version -> versions.add(version.asString()));
        assertFalse(versions.isEmpty(), "no version listed");
        return versions;
    }

    /** Restlet gives {@code tools/list} its own cache hints. */
    @Test
    void toolsListShouldCarryRestletsCacheHints() throws Exception {
        JsonNode result = send(restlet, "tools/list", JSON.createObjectNode(), null)
                .path("result");

        assertEquals(0, result.path("ttlMs").asInt(-1), "result: " + result);
        assertEquals("private", result.path("cacheScope").asString(), "result: " + result);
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
        McpServerAdapter adapter = start(RESOURCES);
        try {
            ObjectNode notifications = JSON.createObjectNode();
            notifications.putArray("resourceSubscriptions")
                    .add("data://databases/pre-release/schema");
            notifications.put("toolsListChanged", true);
            notifications.put("resourcesListChanged", true);
            notifications.put("promptsListChanged", true);

            JsonNode honoured = acknowledged(adapter, notifications).path("params")
                    .path("notifications");

            for (String field : new String[] {"resourceSubscriptions", "toolsListChanged",
                "resourcesListChanged", "promptsListChanged"}) {
                assertFalse(honoured.has(field), field + " honoured: " + honoured);
            }
        } finally {
            adapter.stop();
        }
    }

    /**
     * Two resources with the same URI, or the same template, start, and the first declared is
     * served: Restlet refuses a duplicate at start, so only the first is registered.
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
        McpServerAdapter adapter = startText(yaml);
        try {
            JsonNode templates = result(adapter, "resources/templates/list",
                    JSON.createObjectNode(), null).path("resourceTemplates");
            JsonNode resources = result(adapter, "resources/list", JSON.createObjectNode(),
                    null).path("resources");

            assertEquals(1, templates.size(), "templates: " + templates);
            assertEquals("User profile by ID", templates.get(0).path("description").asString());
            assertEquals(1, resources.size(), "resources: " + resources);
            assertEquals("application/json", resources.get(0).path("mimeType").asString());
        } finally {
            adapter.stop();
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
        HttpRequest.Builder http = HttpRequest
                .newBuilder(URI.create("http://127.0.0.1:" + adapter.getMcpServerSpec().getPort()
                        + "/" + query))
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

    @Test
    void toolsCallShouldAnswerInvalidRequestForAnUnknownToolSearchMode() throws Exception {
        ObjectNode params = JSON.createObjectNode().put("name", "hello");
        params.putObject("arguments").put("name", "Ada");

        JsonNode error = send(restlet, "?toolSearch=bogus", "tools/call", params, "hello")
                .path("error");

        assertEquals(-32600, error.path("code").asInt(), "error: " + error);
    }

    @Test
    void toolsListShouldNarrowTheListForATagFilter() throws Exception {
        McpServerAdapter tagged = start(TAGGED);
        try {
            JsonNode listed = send(tagged, "?tags=billing", "tools/list",
                    JSON.createObjectNode(), null).path("result").path("tools");

            assertFalse(listed.isEmpty(), "no billing tool listed");
            assertTrue(listed.size() < tools(tagged).size(), "the tag filter must narrow the list");
        } finally {
            tagged.stop();
        }
    }

    @Test
    void toolsListShouldListTheTitleOfATool() throws Exception {
        McpServerAdapter titled = start(TITLED);
        try {
            JsonNode listed = tools(titled);

            assertTrue(listed.toString().contains("\"title\":\"Read Data\""),
                    "the tool's title is listed: " + listed);
        } finally {
            titled.stop();
        }
    }

    @Test
    void toolsListShouldAnswerInvalidRequestForAnUnknownToolSearchMode() throws Exception {
        JsonNode error = send(restlet, "?toolSearch=bogus", "tools/list",
                JSON.createObjectNode(), null).path("error");

        assertEquals(-32600, error.path("code").asInt(), "error: " + error);
    }

    @Test
    void skillsListShouldListTheSkillsWithCacheHints() throws Exception {
        McpServerAdapter adapter = startText(skills());
        try {
            JsonNode result = result(adapter, "skills/list", JSON.createObjectNode(), null);

            assertFalse(result.path("skills").isEmpty(), "skills: " + result);
            assertTrue(result.has("ttlMs") && result.has("cacheScope"), "hints: " + result);
        } finally {
            adapter.stop();
        }
    }

    @Test
    void skillsGetAndDirectoryReadShouldAnswerForEachSkillUri() throws Exception {
        McpServerAdapter adapter = startText(skills());
        try {
            // skills/get takes a skill's SKILL.md; resources/directory/read a skill or a directory
            String[][] served = {{"skills/get", FLEET_OPS + "/SKILL.md"},
                {"resources/directory/read", FLEET_OPS},
                {"resources/directory/read", FLEET_OPS + "/templates"}};
            for (String[] request : served) {
                ObjectNode params = JSON.createObjectNode().put("uri", request[1]);

                JsonNode result = result(adapter, request[0], params.deepCopy(), null);

                assertFalse(result.has("code"), request[0] + " " + request[1] + ": " + result);
                // Every result carries resultType: what each method serves is checked instead
                if (request[0].equals("skills/get")) {
                    assertTrue(result.path("skill").isObject(), "skills/get: " + result);
                } else {
                    assertTrue(result.path("resources").isArray()
                            && !result.path("resources").isEmpty(),
                            "resources/directory/read " + request[1] + ": " + result);
                }
            }
        } finally {
            adapter.stop();
        }
    }

    /** An unknown skill, and a URI that climbs out of one, get {@code -32602}, never content. */
    @Test
    void skillsGetAndDirectoryReadShouldRefuseAnUnknownOrEscapingSkillUri() throws Exception {
        McpServerAdapter adapter = startText(skills());
        try {
            for (String method : new String[] {"skills/get", "resources/directory/read"}) {
                for (String uri : new String[] {"skill://nothing", "skill://fleet-ops/../x"}) {
                    ObjectNode params = JSON.createObjectNode().put("uri", uri);

                    JsonNode result = result(adapter, method, params.deepCopy(), null);

                    assertEquals(-32602, result.path("code").asInt(),
                            method + " " + uri + ": " + result);
                }
            }
        } finally {
            adapter.stop();
        }
    }

    /** Files at every depth: the one directory deep, the nested ones, and the SKILL.md. */
    @Test
    void resourcesReadShouldReadTheFilesOfASkill() throws Exception {
        McpServerAdapter adapter = startText(skills());
        try {
            for (String file : new String[] {"SKILL.md", "lookup-fallback.md",
                    "templates/ship-report.md", "templates/regional/eu.md"}) {
                String uri = FLEET_OPS + "/" + file;
                ObjectNode params = JSON.createObjectNode().put("uri", uri);

                JsonNode result = result(adapter, "resources/read", params.deepCopy(), uri);

                assertFalse(result.path("contents").isEmpty(), file + ": " + result);
            }
        } finally {
            adapter.stop();
        }
    }

    /** Unknown skill URIs answer a JSON-RPC error. */
    @Test
    void resourcesReadOfUnknownSkillFilesShouldAnswerAnError() throws Exception {
        McpServerAdapter adapter = startText(skills());
        try {
            for (String uri : new String[] {FLEET_OPS + "/missing.md", "skill://nothing/SKILL.md",
                    "skill://fleet-ops/../SKILL.md", FLEET_OPS + "/templates/missing.md"}) {
                ObjectNode params = JSON.createObjectNode().put("uri", uri);

                JsonNode error = result(adapter, "resources/read", params.deepCopy(), uri);

                assertTrue(error.has("code"), uri + ": " + error);
            }
        } finally {
            adapter.stop();
        }
    }

    @Test
    void resourcesListShouldListTheFilesOfASkill() throws Exception {
        McpServerAdapter adapter = startText(skills());
        try {
            JsonNode listed = result(adapter, "resources/list", JSON.createObjectNode(), null);

            assertTrue(listed.toString().contains(FLEET_OPS + "/SKILL.md"), "listed: " + listed);
        } finally {
            adapter.stop();
        }
    }

    @Test
    void serverDiscoverShouldAdvertiseTheSkillsExtensionAndTheirInstructions() throws Exception {
        McpServerAdapter adapter = startText(skills());
        try {
            JsonNode result = result(adapter, "server/discover", JSON.createObjectNode(), null);

            assertTrue(result.path("capabilities").path("extensions")
                    .path("io.modelcontextprotocol/skills").path("directoryRead").asBoolean(),
                    "extensions: " + result);
            assertTrue(result.path("capabilities").has("resources"), "resources: " + result);
            assertTrue(result.path("instructions").asString().contains(FLEET_OPS + "/SKILL.md"),
                    "instructions: " + result);
        } finally {
            adapter.stop();
        }
    }

    /** The templates that let Restlet resolve a skill's files; Restlet matches one segment each. */
    @Test
    void resourcesTemplatesListShouldAddOneTemplateForEachDepthOfSkillFile() throws Exception {
        McpServerAdapter adapter = startText(skills());
        try {
            JsonNode templates = result(adapter, "resources/templates/list",
                    JSON.createObjectNode(), null).path("resourceTemplates");

            assertEquals(java.util.List.of("skill://{p1}/{p2}", "skill://{p1}/{p2}/{p3}",
                    "skill://{p1}/{p2}/{p3}/{p4}"),
                    templates.valueStream().map(t -> t.path("uriTemplate").asString()).toList());
        } finally {
            adapter.stop();
        }
    }

    /** TODO(Restlet M4, #1269): replaced by {@code setResourceSubscriptions(false)}. */
    @Test
    void serverDiscoverShouldNotAdvertiseResourceSubscriptions() throws Exception {
        McpServerAdapter onRestlet = start(RESOURCES);
        try {
            JsonNode capabilities = result(onRestlet, "server/discover", JSON.createObjectNode(),
                    null).path("capabilities");

            assertTrue(capabilities.has("resources"), "capabilities: " + capabilities);
            assertFalse(capabilities.path("resources").has("subscribe"),
                    "capabilities: " + capabilities);
        } finally {
            onRestlet.stop();
        }
    }

    @Test
    void resourcesListShouldCarryTheAdapterCacheHints() throws Exception {
        assertListingCarriesCacheHints(RESOURCES, "resources/list");
    }

    @Test
    void resourcesTemplatesListShouldCarryTheAdapterCacheHints() throws Exception {
        assertListingCarriesCacheHints(RESOURCES, "resources/templates/list");
    }

    @Test
    void promptsListShouldCarryTheAdapterCacheHints() throws Exception {
        assertListingCarriesCacheHints(RESOURCES, "prompts/list");
    }

    /** The adapter's ttlMs and cacheScope, which CacheDataAppender writes on every listing. */
    @Test
    void toolsListShouldCarryTheAdapterCacheHints() throws Exception {
        assertListingCarriesCacheHints(RESOURCES, "tools/list");
    }

    /**
     * Restlet keeps a filtered {@code tools/list} private, and the tag filter is always there, so
     * a public adapter's tool list is private on this server: the safer answer, as the list
     * depends on the URL. Its {@code server/discover} stays public.
     */
    @Test
    void toolsListShouldStayPrivateOnAPublicAdapter() throws Exception {
        String yaml = Files.readString(Path.of(CAPABILITY)).replace("    namespace: untyped-mcp\n",
                "    namespace: untyped-mcp\n    ttlMs: 60000\n    cacheScope: public\n");
        McpServerAdapter adapter = startText(yaml);
        try {
            JsonNode tools = result(adapter, "tools/list", JSON.createObjectNode(), null);
            JsonNode discover = result(adapter, "server/discover", JSON.createObjectNode(),
                    null);

            assertEquals("private", tools.path("cacheScope").asString(), "tools/list: " + tools);
            assertEquals(60000, tools.path("ttlMs").asInt());
            assertEquals("public", discover.path("cacheScope").asString(),
                    "server/discover: " + discover);
        } finally {
            adapter.stop();
        }
    }

    @Test
    void promptsGetShouldRenderThePrompt() throws Exception {
        McpServerAdapter adapter = start(RESOURCES);
        try {
            ObjectNode params = JSON.createObjectNode().put("name", "participant-outreach");
            params.putObject("arguments").put("participant_name", "Ada")
                    .put("product_name", "Ikanos");

            JsonNode result = result(adapter, "prompts/get", params.deepCopy(),
                    "participant-outreach");

            assertTrue(result.toString().contains("Ada"), "rendered prompt: " + result);
        } finally {
            adapter.stop();
        }
    }

    @Test
    void resourcesReadShouldReadAStaticView() throws Exception {
        McpServerAdapter adapter = startText(views());
        try {
            ObjectNode params = JSON.createObjectNode().put("uri", VIEW);

            JsonNode result = result(adapter, "resources/read", params.deepCopy(), VIEW);

            assertFalse(result.path("contents").isEmpty(), "contents: " + result);
        } finally {
            adapter.stop();
        }
    }

    /**
     * A resource's {@code meta} reaches the wire one-to-one (#1290): Restlet registers the
     * resources from the JSON Ikanos lists and converts each read to the SDK's types, and both
     * keep {@code ui} and the free-form keys next to it.
     */
    @Test
    void resourcesListAndReadShouldCarryTheFreeFormMetaKeysOfAView() throws Exception {
        McpServerAdapter adapter = startText(views().replace(
                "        mimeType: text/html;profile=mcp-app\n", """
                        mimeType: text/html;profile=mcp-app
                        meta:
                          ui:
                            prefersBorder: true
                          openai/widgetDescription: Ship card
                          vendor/hints:
                            layout: card
                """));
        try {
            JsonNode listed = result(adapter, "resources/list", JSON.createObjectNode(), null);
            JsonNode read = result(adapter, "resources/read",
                    JSON.createObjectNode().put("uri", VIEW), VIEW);

            JsonNode entry = null;
            for (JsonNode resource : listed.path("resources")) {
                if (VIEW.equals(resource.path("uri").asString())) {
                    entry = resource;
                }
            }
            assertTrue(entry != null, "resources/list: " + listed);
            for (JsonNode meta : new JsonNode[] {entry.path("_meta"),
                    read.path("contents").path(0).path("_meta")}) {
                assertTrue(meta.path("ui").path("prefersBorder").asBoolean(), "_meta: " + meta);
                assertEquals("Ship card", meta.path("openai/widgetDescription").asString(),
                        "_meta: " + meta);
                assertEquals("card", meta.path("vendor/hints").path("layout").asString(),
                        "_meta: " + meta);
            }
        } finally {
            adapter.stop();
        }
    }

    /** A templated resource lists its {@code meta} on its template, as a static one does. */
    @Test
    void resourcesTemplatesListShouldCarryTheMetaOfATemplatedResource() throws Exception {
        McpServerAdapter adapter = startText(Files.readString(Path.of(RESOURCES)).replace(
                "        uri: data://users/{userId}/profile\n", """
                        uri: data://users/{userId}/profile
                        meta:
                          vendor/hints:
                            layout: card
                """));
        try {
            JsonNode templates = result(adapter, "resources/templates/list",
                    JSON.createObjectNode(), null).path("resourceTemplates");

            JsonNode template = templates.valueStream()
                    .filter(t -> "data://users/{userId}/profile".equals(
                            t.path("uriTemplate").asString()))
                    .findFirst().orElseThrow();
            assertEquals("card", template.path("_meta").path("vendor/hints").path("layout")
                    .asString(), "template: " + template);
        } finally {
            adapter.stop();
        }
    }

    /**
     * Restlet resolves a URI against the templates registered at startup, then the handler
     * re-matches it: the two matchers must agree, or the read is Restlet's not-found where the
     * handler serves it. The upstream of the fixture is not running, so the answer is the
     * upstream failure, and never a not-found.
     */
    @Test
    void resourcesReadShouldReachTheHandlerForATemplatedResource() throws Exception {
        McpServerAdapter adapter = start(RESOURCES);
        try {
            String uri = "data://users/42/profile";

            JsonNode result = result(adapter, "resources/read",
                    JSON.createObjectNode().put("uri", uri), uri);

            assertFalse(result.toString().toLowerCase().contains("not found"),
                    "the template was not matched: " + result);
        } finally {
            adapter.stop();
        }
    }

    @Test
    void resourcesReadShouldAnswerAnErrorForAnUnknownUri() throws Exception {
        McpServerAdapter adapter = start(RESOURCES);
        try {
            String uri = "data://nothing/here";

            JsonNode result = result(adapter, "resources/read",
                    JSON.createObjectNode().put("uri", uri), uri);

            assertTrue(result.has("code"), "an error was expected: " + result);
        } finally {
            adapter.stop();
        }
    }

    @Test
    void promptsGetShouldAnswerAnErrorForAnUnknownPrompt() throws Exception {
        McpServerAdapter adapter = start(RESOURCES);
        try {
            JsonNode result = result(adapter, "prompts/get",
                    JSON.createObjectNode().put("name", "no-such-prompt"), "no-such-prompt");

            assertTrue(result.has("code"), "an error was expected: " + result);
        } finally {
            adapter.stop();
        }
    }

    /**
     * An app-only tool is listed only to a client that declares the MCP Apps extension: a client
     * that renders no views would show it to its model.
     */
    @Test
    void toolsListShouldKeepAnAppOnlyToolFromAClientThatRendersNoViews() throws Exception {
        McpServerAdapter adapter = startText(views());
        try {
            ObjectNode viewClient = JSON.createObjectNode();
            viewClient.putObject("_meta").putObject("io.modelcontextprotocol/clientCapabilities")
                    .putObject("extensions").putObject("io.modelcontextprotocol/ui")
                    .putArray("mimeTypes").add("text/html;profile=mcp-app");

            JsonNode plain = tools(adapter);
            JsonNode withViews = send(adapter, "tools/list", viewClient, null).path("result")
                    .path("tools");

            assertEquals(withViews.size() - 1, plain.size(),
                    "the app-only tool is kept from a client that renders no views: " + plain);
        } finally {
            adapter.stop();
        }
    }

    @Test
    void serverDiscoverShouldAdvertiseTheAppsExtensionForAToolWithAView() throws Exception {
        McpServerAdapter adapter = startText(views());
        try {
            JsonNode extensions = send(adapter, "server/discover", JSON.createObjectNode(),
                    null).path("result").path("capabilities").path("extensions");

            assertTrue(extensions.has("io.modelcontextprotocol/ui"), "extensions: " + extensions);
        } finally {
            adapter.stop();
        }
    }

    /**
     * A directory or a malformed path under a static resource is invalid, not missing: -32602
     * without data, as the Ikanos handler answers it, where a missing file keeps the SEP-2164
     * data.uri (#1309, e2e resource-not-found).
     */
    @Test
    void resourcesReadOfADirectoryShouldBeInvalidParamsWithoutData() throws Exception {
        McpServerAdapter adapter = startText(views());
        try {
            String directory = "ui://ships/card";
            String malformed = directory + "/bad~name.html";
            String missing = directory + "/missing.html";

            JsonNode read = result(adapter, "resources/read",
                    JSON.createObjectNode().put("uri", VIEW), VIEW);
            JsonNode ofDirectory = result(adapter, "resources/read",
                    JSON.createObjectNode().put("uri", directory), directory);
            JsonNode ofMalformed = result(adapter, "resources/read",
                    JSON.createObjectNode().put("uri", malformed), malformed);
            JsonNode ofMissing = result(adapter, "resources/read",
                    JSON.createObjectNode().put("uri", missing), missing);

            assertEquals(VIEW, read.path("contents").path(0).path("uri").asString(),
                    "a listed file still reads: " + read);
            assertEquals(-32602, ofDirectory.path("code").asInt(), "directory: " + ofDirectory);
            assertFalse(ofDirectory.has("data"), "directory: " + ofDirectory);
            assertTrue(ofDirectory.path("message").asString().contains("directory"),
                    "directory: " + ofDirectory);
            assertEquals(-32602, ofMalformed.path("code").asInt(), "malformed: " + ofMalformed);
            assertFalse(ofMalformed.has("data"), "malformed: " + ofMalformed);
            assertEquals(-32602, ofMissing.path("code").asInt(), "missing: " + ofMissing);
            assertEquals(missing, ofMissing.path("data").path("uri").asString(),
                    "missing: " + ofMissing);
        } finally {
            adapter.stop();
        }
    }

    /** A listing of one capability carries the adapter's cache hints. */
    private static void assertListingCarriesCacheHints(String capability, String method)
            throws Exception {
        McpServerAdapter adapter = start(capability);
        try {
            JsonNode listed = result(adapter, method, JSON.createObjectNode(), null);

            assertTrue(listed.has("ttlMs") && listed.has("cacheScope"), "hints: " + listed);
        } finally {
            adapter.stop();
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
        ObjectNode request = JSON.createObjectNode().put("jsonrpc", "2.0").put("id", 1)
                .put("method", method);
        request.set("params", params);
        McpServerSpec spec = adapter.getMcpServerSpec();
        HttpRequest.Builder http = HttpRequest
                .newBuilder(URI.create("http://127.0.0.1:" + spec.getPort() + "/" + query))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", VERSION).header("Mcp-Method", method)
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(request)));
        if (name != null) {
            http.header("Mcp-Name", name);
        }
        HttpResponse<String> response =
                client.send(http.build(), HttpResponse.BodyHandlers.ofString());
        return JSON.readTree(response.body());
    }

    /** A listener that can't bind must not leave Restlet's adapter started, with its executors. */
    @Test
    void startShouldStopTheRestletServerWhenTheListenerCannotStart() throws Exception {
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(
                Files.readString(Path.of(CAPABILITY)), IkanosSpec.class);
        McpServerSpec serverSpec = (McpServerSpec) spec.getCapability().getExposes().getFirst();
        serverSpec.setAddress("127.0.0.1");
        try (ServerSocket taken = new ServerSocket(0, 1,
                java.net.InetAddress.getLoopbackAddress())) {
            serverSpec.setPort(taken.getLocalPort());
            McpServerAdapter adapter = build(spec);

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

    private static McpServerAdapter start() throws Exception {
        return start(CAPABILITY);
    }

    private static McpServerAdapter start(String capability) throws Exception {
        return startText(Files.readString(Path.of(capability)));
    }

    private static McpServerAdapter startText(String yaml) throws Exception {
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(yaml, IkanosSpec.class);
        McpServerSpec serverSpec = (McpServerSpec) spec.getCapability().getExposes().getFirst();
        serverSpec.setPort(freePort());
        serverSpec.setAddress("127.0.0.1");
        McpServerAdapter adapter = build(spec);
        adapter.start();
        return adapter;
    }

    /** The spec's first adapter. */
    static McpServerAdapter build(IkanosSpec spec) throws Exception {
        return (McpServerAdapter) new Capability(spec).getServerAdapters().getFirst();
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
