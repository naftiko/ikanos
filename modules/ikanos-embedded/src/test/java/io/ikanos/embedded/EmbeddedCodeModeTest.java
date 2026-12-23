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
package io.ikanos.embedded;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import com.sun.net.httpserver.HttpServer;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.mcp.codemode.CodeMode;
import io.ikanos.engine.util.JsonPathLimits;
import io.ikanos.spec.exposes.mcp.McpCodeModeSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import io.modelcontextprotocol.spec.McpSchema;
import tools.jackson.databind.JsonNode;

/**
 * Code mode in the harness's process, over capabilities embedded with their upstream stubbed
 * on a local port.
 */
class EmbeddedCodeModeTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();

    private static final String SHIP_NAMES = """
            steps:
              - {name: fleet, type: call, what: list-ships}
            mappings:
              - {target: names, value: "$.fleet.ships[*].name"}
            """;

    private static final String NOTIFY = """
            steps:
              - {name: fleet, type: call, what: list-ships}
              - {name: send, type: call, what: notify, with: {text: "{{fleet.ships.0.name}}"}}
            """;

    private static final String SCOPED = "{ scopes: [\"fleet:read\"] }";

    private HttpServer upstream;
    private final AtomicInteger notifications = new AtomicInteger();
    private EmbeddedCapabilities capabilities;

    @BeforeEach
    void startUpstream() throws IOException {
        upstream = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        upstream.createContext("/ships", exchange -> {
            byte[] body = "{\"ships\": [{\"name\": \"Aurora\"}, {\"name\": \"Borealis\"}]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        upstream.createContext("/notifications", exchange -> {
            notifications.incrementAndGet();
            byte[] body = "{\"sent\": true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        upstream.start();
    }

    @AfterEach
    void stop() {
        if (capabilities != null) {
            capabilities.close();
        }
        upstream.stop(0);
    }

    private EmbeddedToolCatalog catalog() throws IOException {
        return catalog(null, "");
    }

    /**
     * @param authorization the {@code authorization} of {@code list-ships}, or {@code null} for
     *        none; it needs an adapter that validates tokens: {@code oauth2}
     * @param prefix the prefix of the names the catalog shows
     */
    private EmbeddedToolCatalog catalog(String authorization, String prefix) throws IOException {
        return catalog(authorization, prefix, "");
    }

    /** @param extra YAML appended to the capability, such as another exposed adapter */
    private EmbeddedToolCatalog catalog(String authorization, String prefix, String extra)
            throws IOException {
        String yaml = """
                ikanos: "%s"
                info:
                  title: Fleet
                  description: Embedded code mode test capability
                capability:
                  consumes:
                  - namespace: registry
                    type: http
                    baseUri: "http://localhost:%d"
                    resources:
                      ships:
                        path: /ships
                        operations:
                          list-ships:
                            method: GET
                      notifications:
                        path: /notifications
                        operations:
                          notify:
                            method: POST
                            body: { type: json, data: { text: "{{text}}" } }
                  exposes:
                  - type: mcp
                    address: localhost
                    port: 0
                    namespace: fleet
                    description: Fleet tools
                %s
                    tools:
                      list-ships:
                        description: List the ships of the fleet
                        hints: { readOnly: true }
                        codeMode: { dataFlow: source }
                %s
                        call: registry.list-ships
                      notify:
                        description: Send a notification to the operations channel
                        hints: { readOnly: false, destructive: false }
                        codeMode: { dataFlow: sink }
                        inputParameters:
                          text: { type: string, required: true, description: Text }
                        call: registry.notify
                        with:
                          text: "{{text}}"
                """.formatted(IKANOS, upstream.getAddress().getPort(), authorization != null ? """
                    authentication:
                      type: oauth2
                      authorizationServerUri: "https://auth.example.com"
                      resource: "https://fleet.example.com/mcp"
                      scopes: ["fleet:read"]
                """ : "", authorization != null ? "        authorization: " + authorization : "")
                + extra;
        Capability capability = EmbeddedCapabilities.load(
                new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)), false);
        capabilities = EmbeddedCapabilities.of(capability).start();
        return EmbeddedToolCatalog.builder().capabilities(capabilities).toolNamePrefix(prefix)
                .build();
    }

    private static EmbeddedTool tool(EmbeddedCodeMode codeMode, String name) {
        return codeMode.tools().stream().filter(t -> t.exposedName().equals(name)).findFirst()
                .orElseThrow();
    }

    private static JsonNode structured(ToolOutcome outcome) {
        McpSchema.CallToolResult result = outcome instanceof ToolOutcome.Success success
                ? success.result() : ((ToolOutcome.VisibleError) outcome).result();
        return IkanosMappers.json().valueToTree(result.structuredContent());
    }

    @Test
    void toolsShouldBeTheThreeMetaTools() throws IOException {
        EmbeddedCodeMode codeMode = EmbeddedCodeMode.builder().catalog(catalog()).build();
        assertEquals(List.of("search-tools", "get-schema", "run-flow"),
                codeMode.tools().stream().map(EmbeddedTool::exposedName).toList());
    }

    @Test
    void runFlowShouldReturnOnlyTheMappedResultWhenTheFlowNeedsNoApproval()
            throws IOException {
        EmbeddedCodeMode codeMode = EmbeddedCodeMode.builder().catalog(catalog()).build();
        ToolOutcome outcome = tool(codeMode, "run-flow").call(Map.of("flow", SHIP_NAMES));
        assertInstanceOf(ToolOutcome.Success.class, outcome, outcome::toString);
        assertEquals("[\"Aurora\",\"Borealis\"]",
                structured(outcome).path("result").path("names").toString());
    }

    @Test
    void runFlowShouldRecordNoFlowWhenItRunsEmbedded() throws IOException {
        EmbeddedCodeMode codeMode = EmbeddedCodeMode.builder().catalog(catalog()).build();
        ToolOutcome outcome = tool(codeMode, "run-flow").call(Map.of("flow", SHIP_NAMES));
        assertInstanceOf(ToolOutcome.Success.class, outcome, outcome::toString);
        assertTrue(codeMode.flag().flows().list().isEmpty());
    }

    @Test
    void runFlowShouldFailAFlowWhoseMappingReturnsPastTheJsonPathLimitOfItsLimits()
            throws IOException {
        EmbeddedCodeMode codeMode = EmbeddedCodeMode.builder().catalog(catalog())
                .limits(CodeModeLimits.defaults().withMaxJsonPathResults(1)).build();
        ToolOutcome outcome = tool(codeMode, "run-flow").call(Map.of("flow", SHIP_NAMES));
        assertInstanceOf(ToolOutcome.VisibleError.class, outcome, outcome::toString);
        assertTrue(structured(outcome).toString().contains("more than 1 values"),
                structured(outcome)::toString);
    }

    @Test
    void endpointShouldLowerTheJsonPathLimitsToThoseOfTheCatalogsCapabilities()
            throws IOException {
        EmbeddedToolCatalog catalog = catalog(null, "", """
                  - type: control
                    port: 0
                    management:
                      jsonPath: { maxNodes: 500, maxResults: 50000 }
                """);
        JsonPathLimits engine =
                EmbeddedCodeMode.endpoint(catalog, CodeModeLimits.defaults()).jsonPathLimits();
        assertEquals(new JsonPathLimits(500, 50000), engine);
        EmbeddedCodeMode codeMode = EmbeddedCodeMode.builder().catalog(catalog).build();
        ToolOutcome outcome = tool(codeMode, "run-flow").call(Map.of("flow", SHIP_NAMES));
        assertInstanceOf(ToolOutcome.Success.class, outcome, outcome::toString);
    }

    @Test
    void runFlowShouldRefuseAFlowThatNeedsApprovalWhenTheHarnessTakesNone() throws IOException {
        EmbeddedCodeMode codeMode = EmbeddedCodeMode.builder().catalog(catalog()).build();
        ToolOutcome outcome = tool(codeMode, "run-flow").call(Map.of("flow", NOTIFY));
        assertEquals("approval-required", structured(outcome).path("code").asString());
        assertEquals(0, notifications.get());
    }

    @Test
    void runFlowShouldNotRunAFlowWhenTheHarnessDeclinesIt() throws IOException {
        List<CodeMode.ApprovalRequest> asked = new ArrayList<>();
        EmbeddedCodeMode codeMode = EmbeddedCodeMode.builder().catalog(catalog())
                .approvals(request -> {
                    asked.add(request);
                    return false;
                }).build();
        ToolOutcome outcome = tool(codeMode, "run-flow").call(Map.of("flow", NOTIFY));
        assertEquals("declined", structured(outcome).path("code").asString());
        assertEquals(0, notifications.get());
        assertEquals(1, asked.size());
        assertEquals(NOTIFY, asked.get(0).flow());
        assertEquals(List.of("list-ships", "notify"), asked.get(0).tools());
        assertFalse(asked.get(0).reasons().isEmpty());
        assertEquals(Map.of(), asked.get(0).inputs());
    }

    @Test
    void runFlowShouldShowTheHarnessTheInputsOfTheFlowItApproves() throws IOException {
        List<CodeMode.ApprovalRequest> asked = new ArrayList<>();
        EmbeddedCodeMode codeMode = EmbeddedCodeMode.builder().catalog(catalog())
                .approvals(request -> {
                    asked.add(request);
                    return false;
                }).build();
        String flow = "inputParameters: [{name: channel, type: string, required: true}]\n"
                + NOTIFY;
        tool(codeMode, "run-flow").call(Map.of("flow", flow, "inputs",
                Map.of("channel", "ops")));
        assertEquals(1, asked.size());
        assertEquals(Map.of("channel", "ops"), asked.get(0).inputs());
    }

    @Test
    void runFlowShouldRunAFlowOnceWhenTheHarnessApprovesIt() throws IOException {
        AtomicInteger asked = new AtomicInteger();
        EmbeddedCodeMode codeMode = EmbeddedCodeMode.builder().catalog(catalog())
                .approvals(request -> asked.incrementAndGet() > 0).build();
        ToolOutcome outcome = tool(codeMode, "run-flow").call(Map.of("flow", NOTIFY));
        assertInstanceOf(ToolOutcome.Success.class, outcome, outcome::toString);
        assertEquals(1, notifications.get());
        assertEquals(1, asked.get());
    }

    @Test
    void closeShouldRefuseEveryLaterCall() throws IOException {
        EmbeddedCodeMode codeMode = EmbeddedCodeMode.builder().catalog(catalog()).build();
        codeMode.close();
        assertFalse(codeMode.isOpen());
        ToolOutcome outcome = tool(codeMode, "run-flow").call(Map.of("flow", SHIP_NAMES));
        assertEquals("code-mode-disabled", structured(outcome).path("code").asString());
    }

    @Test
    void searchToolsShouldFindATool() throws IOException {
        EmbeddedCodeMode codeMode = EmbeddedCodeMode.builder().catalog(catalog()).build();
        ToolOutcome outcome = tool(codeMode, "search-tools")
                .call(Map.of("query", "notification"));
        assertTrue(structured(outcome).toString().contains("notify"),
                structured(outcome)::toString);
    }

    @Test
    void runFlowShouldRefuseAFlowOverTheToolCallLimitOfItsLimits() throws IOException {
        EmbeddedCodeMode codeMode = EmbeddedCodeMode.builder().catalog(catalog())
                .limits(CodeModeLimits.defaults().withMaxToolCalls(1))
                .approvals(request -> true).build();
        ToolOutcome outcome = tool(codeMode, "run-flow").call(Map.of("flow", NOTIFY));
        assertTrue(outcome instanceof ToolOutcome.VisibleError, outcome::toString);
        assertTrue(structured(outcome).toString().contains("too-costly"),
                structured(outcome)::toString);
        assertEquals(0, notifications.get());
    }

    @Test
    void codeModeLimitsShouldKeepTheDefaultsOfTheSpec() {
        CodeModeLimits limits = CodeModeLimits.defaults();
        assertEquals(McpCodeModeSpec.DEFAULT_MAX_TOOL_CALLS, limits.maxToolCalls());
        assertEquals(McpCodeModeSpec.DEFAULT_TIMEOUT_MS, limits.timeoutMs());
        assertEquals(7, limits.withMaxSteps(7).maxSteps());
        assertEquals(McpCodeModeSpec.DEFAULT_MAX_JSON_PATH_NODES, limits.maxJsonPathNodes());
        assertEquals(McpCodeModeSpec.DEFAULT_MAX_JSON_PATH_RESULTS, limits.maxJsonPathResults());
        McpCodeModeSpec spec = limits.withMaxJsonPathNodes(500).withMaxJsonPathResults(5)
                .toSpec();
        assertEquals(500, spec.maxJsonPathNodesOrDefault());
        assertEquals(5, spec.maxJsonPathResultsOrDefault());
    }

    @Test
    void codeModeLimitsShouldRefuseALimitOutsideTheRangeOfTheSpec() {
        assertThrows(IllegalArgumentException.class,
                () -> CodeModeLimits.defaults().withMaxToolCalls(0));
        assertThrows(IllegalArgumentException.class,
                () -> CodeModeLimits.defaults().withMaxParallelTracks(17));
        assertThrows(IllegalArgumentException.class,
                () -> CodeModeLimits.defaults().withMaxJsonPathNodes(1_000_001));
        assertThrows(IllegalArgumentException.class,
                () -> CodeModeLimits.defaults().withMaxJsonPathResults(0));
    }

    @Test
    void buildShouldFailWithoutACatalog() {
        assertThrows(IllegalStateException.class, () -> EmbeddedCodeMode.builder().build());
    }

    @Test
    void runFlowShouldNotRunAFlowWhenTheApprovalCallbackFails() throws IOException {
        EmbeddedCodeMode codeMode = EmbeddedCodeMode.builder().catalog(catalog())
                .approvals(request -> {
                    throw new IllegalStateException("the user interface is gone");
                }).build();
        ToolOutcome outcome = tool(codeMode, "run-flow").call(Map.of("flow", NOTIFY));
        assertEquals("declined", structured(outcome).path("code").asString());
        assertEquals(0, notifications.get());
    }

    @Test
    void runFlowShouldNotAskForApprovalWhenNoRunSlotIsFree() throws IOException {
        List<String> inner = new ArrayList<>();
        AtomicInteger asked = new AtomicInteger();
        EmbeddedCodeMode[] holder = new EmbeddedCodeMode[1];
        holder[0] = EmbeddedCodeMode.builder().catalog(catalog())
                .limits(CodeModeLimits.defaults().withMaxRunsInProgress(1))
                .approvals(request -> {
                    if (asked.incrementAndGet() == 1) {
                        // While this flow holds the one slot, the same caller submits another
                        ToolOutcome again =
                                tool(holder[0], "run-flow").call(Map.of("flow", NOTIFY));
                        inner.add(structured(again).path("code").asString());
                    }
                    return true;
                }).build();

        ToolOutcome outcome = tool(holder[0], "run-flow").call(Map.of("flow", NOTIFY));

        assertInstanceOf(ToolOutcome.Success.class, outcome, outcome::toString);
        assertEquals(List.of("too-many-runs"), inner);
        assertEquals(1, asked.get());
        assertEquals(1, notifications.get());
    }

    @Test
    void toolsShouldShareTheLimitsOfOneCallerAcrossItsToolLists() throws IOException {
        EmbeddedCodeMode codeMode = EmbeddedCodeMode.builder().catalog(catalog())
                .limits(CodeModeLimits.defaults().withMaxRunsPerHour(1)).build();
        Map<String, Object> alice = Map.of("sub", "alice");

        ToolOutcome first = runFlow(codeMode.tools(alice), SHIP_NAMES);
        ToolOutcome second = runFlow(codeMode.tools(alice), SHIP_NAMES);
        ToolOutcome bob = runFlow(codeMode.tools(Map.of("sub", "bob")), SHIP_NAMES);

        assertInstanceOf(ToolOutcome.Success.class, first, first::toString);
        assertEquals("too-many-runs", structured(second).path("code").asString());
        assertInstanceOf(ToolOutcome.Success.class, bob, bob::toString);
    }

    @Test
    void runFlowShouldCallAScopedToolOnlyForACallerWithItsScope() throws IOException {
        EmbeddedCodeMode codeMode = EmbeddedCodeMode.builder().catalog(catalog(SCOPED, ""))
                .build();

        ToolOutcome granted = runFlow(
                codeMode.tools(Map.of("sub", "alice", "scope", "fleet:read")), SHIP_NAMES);
        ToolOutcome refused = runFlow(
                codeMode.tools(Map.of("sub", "bob", "scope", "fleet:write")), SHIP_NAMES);

        assertInstanceOf(ToolOutcome.Success.class, granted, granted::toString);
        assertTrue(structured(refused).toString().contains("unknown-tool"),
                structured(refused)::toString);
    }

    @Test
    void runFlowShouldRefuseAnAuthenticatedToolToACallerWithoutClaims() throws IOException {
        // As a bridge's AccessControl.check refuses a direct call: no claims, no caller
        EmbeddedCodeMode codeMode = EmbeddedCodeMode.builder()
                .catalog(catalog("{ access: authenticated }", "")).build();

        ToolOutcome refused = runFlow(codeMode.tools(), SHIP_NAMES);
        ToolOutcome granted = runFlow(codeMode.tools(Map.of("sub", "alice")), SHIP_NAMES);

        assertTrue(structured(refused).toString().contains("unknown-tool"),
                structured(refused)::toString);
        assertInstanceOf(ToolOutcome.Success.class, granted, granted::toString);
    }

    @Test
    void runFlowShouldCallToolsByTheNamesTheCatalogShows() throws IOException {
        EmbeddedCodeMode codeMode = EmbeddedCodeMode.builder().catalog(catalog(null, "fleet_"))
                .build();

        ToolOutcome shown = runFlow(codeMode.tools(), SHIP_NAMES.replace("what: list-ships",
                "what: fleet_list-ships"));
        ToolOutcome declared = runFlow(codeMode.tools(), SHIP_NAMES);

        assertInstanceOf(ToolOutcome.Success.class, shown, shown::toString);
        assertTrue(structured(declared).toString().contains("unknown-tool"),
                structured(declared)::toString);
    }

    @Test
    void closeShouldSayCodeModeIsClosed() throws IOException {
        EmbeddedCodeMode codeMode = EmbeddedCodeMode.builder().catalog(catalog()).build();
        codeMode.close();
        ToolOutcome outcome = tool(codeMode, "run-flow").call(Map.of("flow", SHIP_NAMES));
        assertEquals("Code mode is closed.", structured(outcome).path("message").asString());
    }

    @Test
    void runFlowShouldFreeTheRunSlotWhenTheApprovalCallbackThrowsAnError() throws IOException {
        AtomicInteger asked = new AtomicInteger();
        EmbeddedCodeMode codeMode = EmbeddedCodeMode.builder().catalog(catalog())
                .limits(CodeModeLimits.defaults().withMaxRunsInProgress(1))
                .approvals(request -> {
                    if (asked.incrementAndGet() == 1) {
                        throw new AssertionError("the approval dialog crashed");
                    }
                    return true;
                }).build();

        assertThrows(AssertionError.class,
                () -> tool(codeMode, "run-flow").call(Map.of("flow", NOTIFY)));
        ToolOutcome outcome = tool(codeMode, "run-flow").call(Map.of("flow", NOTIFY));

        assertInstanceOf(ToolOutcome.Success.class, outcome, outcome::toString);
        assertEquals(2, asked.get());
        assertEquals(1, notifications.get());
    }

    @Test
    void toolsShouldRefuseClaimsWithoutASubject() throws IOException {
        EmbeddedCodeMode codeMode = EmbeddedCodeMode.builder().catalog(catalog()).build();
        assertThrows(IllegalArgumentException.class,
                () -> codeMode.tools(Map.of("email", "alice@example.com")));
        assertThrows(IllegalArgumentException.class, () -> EmbeddedCodeMode.builder()
                .catalog(catalog()).caller(Map.of("email", "alice@example.com")).build());
    }

    @Test
    void toolsShouldAcceptAClaimWithANullValueBesideASubject() throws IOException {
        Map<String, Object> claims = new HashMap<>();
        claims.put("sub", "alice");
        claims.put("email", null);
        EmbeddedCodeMode codeMode = EmbeddedCodeMode.builder().catalog(catalog()).caller(claims)
                .build();

        ToolOutcome asBuilt = runFlow(codeMode.tools(), SHIP_NAMES);
        ToolOutcome asOther = runFlow(codeMode.tools(claims), SHIP_NAMES);

        assertInstanceOf(ToolOutcome.Success.class, asBuilt, asBuilt::toString);
        assertInstanceOf(ToolOutcome.Success.class, asOther, asOther::toString);
    }

    @Test
    void buildShouldNameTheCatalogRemedyWhenAToolTakesAMetaToolName() throws IOException {
        catalog();
        EmbeddedToolCatalog colliding = EmbeddedToolCatalog.builder().capabilities(capabilities)
                .nameMapper((namespace, tool) -> "notify".equals(tool.name()) ? "run-flow"
                        : tool.name())
                .build();

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> EmbeddedCodeMode.builder().catalog(colliding).build());

        assertTrue(error.getMessage().contains("toolNamePrefix"), error::getMessage);
        assertFalse(error.getMessage().contains("runToolName"), error::getMessage);
    }

    @Test
    void endpointShouldKeepTheBindingsOfEveryCapabilityUnderOneName() throws IOException {
        EmbeddedCapabilities both = EmbeddedCapabilities.of(boundCapability("alpha", "a-secret"),
                boundCapability("beta", "b-secret")).start();
        try {
            EmbeddedToolCatalog catalog =
                    EmbeddedToolCatalog.builder().capabilities(both).build();

            CodeMode.Endpoint endpoint =
                    EmbeddedCodeMode.endpoint(catalog, CodeModeLimits.defaults());

            assertTrue(endpoint.bindings().values().containsAll(List.of("a-secret", "b-secret")),
                    endpoint.bindings()::toString);
        } finally {
            both.close();
        }
    }

    /** A capability with one tool, {@code ping-<name>}, that binds {@code TOKEN} to a secret. */
    private Capability boundCapability(String name, String secret) throws IOException {
        java.nio.file.Path secrets = java.nio.file.Files.createTempFile("secrets-", ".yaml");
        secrets.toFile().deleteOnExit();
        java.nio.file.Files.writeString(secrets, "token: \"" + secret + "\"\n");
        String yaml = """
                ikanos: "%s"
                info:
                  title: Bound %2$s
                  description: A capability that binds a token
                capability:
                  binds:
                  - namespace: %2$s-secrets
                    description: The token
                    location: "%3$s"
                    keys:
                      TOKEN: token
                  consumes:
                  - namespace: %2$s-api
                    type: http
                    baseUri: "http://localhost:%4$d"
                    resources:
                      ships:
                        path: /ships
                        operations:
                          list:
                            method: GET
                  exposes:
                  - type: mcp
                    address: localhost
                    port: 0
                    namespace: %2$s
                    description: Tools of %2$s
                    tools:
                      ping-%2$s:
                        description: Ping %2$s
                        hints: { readOnly: true }
                        call: %2$s-api.list
                """.formatted(IKANOS, name, secrets.toUri(), upstream.getAddress().getPort());
        return EmbeddedCapabilities.load(
                new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)), false);
    }

    private static ToolOutcome runFlow(List<EmbeddedTool> tools, String flow) {
        return tools.stream().filter(t -> t.exposedName().equals("run-flow")).findFirst()
                .orElseThrow().call(Map.of("flow", flow));
    }
}
