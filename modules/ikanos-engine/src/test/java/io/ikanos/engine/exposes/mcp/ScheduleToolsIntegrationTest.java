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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.sun.net.httpserver.HttpServer;

import io.ikanos.Capability;
import io.ikanos.durable.store.StoredSchedule;
import io.ikanos.engine.exposes.CallerClaims;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.exposes.mcp.McpSchedulesSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import io.modelcontextprotocol.spec.McpSchema;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The tools that create, list and cancel schedules on a {@code schedulable} flow, in a capability
 * loaded under {@code local} durability: what {@code tools/list} advertises, who owns a schedule
 * and what is stored of them, what the load refuses, the control port's view, a restart, and one
 * schedule run through to the upstream call. Each call is made as the transport makes it: under
 * the owner of the request and the caller's validated claims.
 */
class ScheduleToolsIntegrationTest {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final String SEALING_KEY = java.util.Base64.getEncoder().encodeToString(
            new byte[16]);
    private static final String CREATE = "schedule-quote-check";
    private static final String LIST = "list-schedules";
    private static final String CANCEL = "cancel-schedule";
    private static final String IN_A_WEEK = "{\"at\": \"" + Instant.now().plus(Duration.ofDays(7))
            + "\"}";

    @TempDir
    Path folder;

    private final HttpClient client = HttpClient.newHttpClient();
    private final List<HttpServer> servers = new ArrayList<>();
    /** The queries the quotes API received. */
    private final List<String> checked = new CopyOnWriteArrayList<>();
    private Capability capability;
    private int upstreamPort;
    private int mcpPort;
    private int controlPort;

    @AfterEach
    void stop() throws Exception {
        if (capability != null) {
            capability.stop();
        }
        servers.forEach(server -> server.stop(0));
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private int upstream() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/quotes", exchange -> {
            checked.add(String.valueOf(exchange.getRequestURI().getQuery()));
            byte[] body = "{\"status\":\"answered\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        servers.add(server);
        return server.getAddress().getPort();
    }

    private String document(String durability, String step) {
        return """
                ikanos: "%s"
                info:
                  title: Sales
                  description: Checks quotes later
                capability:
                  consumes:
                    - type: http
                      namespace: quotes
                      baseUri: "http://127.0.0.1:%d/api"
                      resources:
                        quotes:
                          path: /quotes
                          operations:
                            get-quote:
                              method: GET
                              inputParameters:
                                quoteId: { in: query }
                                owner: { in: query }
                                scheduleId: { in: query }
                  aggregates:
                    - title: Sales
                      namespace: sales
                      flows:
                        check-quote-reply:
                          description: Checks whether a quote was answered
                          schedulable:
                            forms: [at, everyMs]
                            minIntervalMs: 3600000
                            maxPerPrincipal: 2
                            maxLifetimeMs: 7776000000
                            with:
                              owner: "$.data.principal.subject"
                              scheduleId: "$.data.scheduleId"
                          inputParameters:
                            quoteId: { type: string, description: The quote, required: true }
                            owner: { type: string, description: Who asked for the check }
                            scheduleId: { type: string, description: The schedule }
                          steps:
                            - name: quote
                              type: call
                              what: quotes.get-quote
                %s
                  exposes:
                    - type: mcp
                      namespace: sales-agent
                      address: localhost
                      port: %d
                      hints: { readOnly: true }
                %s
                      tools:
                        schedule-quote-check:
                          description: Check a quote's reply later, once or on a schedule.
                          schedule: sales.check-quote-reply
                      schedules:
                        list: list-schedules
                        cancel: cancel-schedule
                %s
                    - type: control
                      address: localhost
                      port: %d
                %s
                """.formatted(VersionHelper.getSchemaVersion(), upstreamPort, step, mcpPort,
                authentication, sharedOwner, controlPort, durability);
    }

    private static final String OAUTH2 = """
                  authentication:
                    type: oauth2
                    authorizationServerUri: "https://idp.example"
                    resource: "https://sales.example/mcp"
            """;
    /** The adapter's authentication: tokens that name each caller, unless a test says otherwise. */
    private String authentication = OAUTH2;
    private String sharedOwner = "";

    /** Makes the adapter one whose callers share an owner, before it is loaded. */
    private void shareTheOwner() {
        authentication = "";
        sharedOwner = "        sharedOwner: true\n";
    }

    private static final String STEP = """
                          with:
                            quoteId: "{{quoteId}}"
                            owner: "{{owner}}"
                            scheduleId: "{{scheduleId}}"
            """;

    private String local() {
        return "      durability:\n        mode: local\n        store:\n          path: \""
                + folder.resolve("store").toString().replace('\\', '/')
                + "\"\n        sealingKey: \"" + SEALING_KEY + "\"\n";
    }

    private Capability load(String durability, String step) throws Exception {
        if (upstreamPort == 0) {
            upstreamPort = upstream();
            mcpPort = freePort();
            controlPort = freePort();
        }
        return new Capability(IkanosMappers.yaml().readValue(document(durability, step),
                IkanosSpec.class));
    }

    private void start() throws Exception {
        capability = load(local(), STEP);
        capability.start();
    }

    private McpServerAdapter adapter() {
        return (McpServerAdapter) capability.getServerAdapters().stream()
                .filter(McpServerAdapter.class::isInstance).findFirst().orElseThrow();
    }

    /** The owner of the schedules of {@code subject}, which names no adapter. */
    private static String scheduleOwner(String subject) {
        return "[\"issuer\",\"https://idp.example\",\"sub\",\"" + subject + "\"]";
    }

    /** Calls a tool as a caller that neither a token nor a gateway names. */
    private McpSchema.CallToolResult callUnnamed(String tool, Map<String, Object> arguments) {
        return McpCallContext.as(AgentIdentityResolver.anonymousOwner("sales-agent"),
                () -> CallerClaims.runAs(null, false, () -> handle(tool, arguments)));
    }

    private McpSchema.CallToolResult handle(String tool, Map<String, Object> arguments) {
        try {
            return adapter().getToolHandler().handleToolCall(tool, arguments);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** The owner the transport binds a request of {@code subject} to, as for a task. */
    private static String owner(String subject) {
        return "[\"sales-agent\",\"sub\",\"https://idp.example\",\"" + subject + "\"]";
    }

    private static Map<String, Object> claims(String subject) {
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("iss", "https://idp.example");
        claims.put("sub", subject);
        claims.put("client_id", "desk");
        claims.put("scope", "quotes:read");
        claims.put("jti", "TOKEN-ID-" + subject);
        claims.put("session", "SESSION-SECRET-" + subject);
        return claims;
    }

    /** Calls a tool as the caller {@code subject}, with their validated claims. */
    private McpSchema.CallToolResult call(String subject, String tool,
            Map<String, Object> arguments) {
        return McpCallContext.as(owner(subject), () -> CallerClaims.runAs(
                CallerClaims.of(claims(subject)), false, () -> {
                    try {
                        return adapter().getToolHandler().handleToolCall(tool, arguments);
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                }));
    }

    private static Map<String, Object> arguments(String quoteId, String schedule) {
        Map<String, Object> arguments = new LinkedHashMap<>();
        arguments.put("quoteId", quoteId);
        arguments.put("schedule", JSON.convertValue(JSON.readTree(schedule), Map.class));
        return arguments;
    }

    private static JsonNode content(McpSchema.CallToolResult result) {
        assertFalse(Boolean.TRUE.equals(result.isError()), String.valueOf(result.content()));
        return JSON.valueToTree(result.structuredContent());
    }

    private static String error(McpSchema.CallToolResult result) {
        assertTrue(Boolean.TRUE.equals(result.isError()), String.valueOf(result.content()));
        return ((McpSchema.TextContent) result.content().get(0)).text();
    }

    private String create(String subject, String quoteId, String schedule) {
        return content(call(subject, CREATE, arguments(quoteId, schedule))).path("scheduleId")
                .asString();
    }

    private JsonNode listed(String subject) {
        return content(call(subject, LIST, Map.of())).path("schedules");
    }

    private static void await(BooleanSupplier condition, String what) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(40).toNanos();
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        assertTrue(condition.getAsBoolean(), what);
    }

    private HttpResponse<String> control(String method, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(
                URI.create("http://localhost:" + controlPort + path))
                .method(method, HttpRequest.BodyPublishers.noBody())
                .header("Accept", "application/json").build(),
                HttpResponse.BodyHandlers.ofString());
    }

    // ── What tools/list advertises ──

    @Test
    void theCreateToolShouldTakeTheFlowsInputsAndAScheduleOfTheAllowedForms() throws Exception {
        start();

        McpSchema.Tool tool = adapter().getTools().stream()
                .filter(each -> CREATE.equals(each.name())).findFirst().orElseThrow();
        JsonNode schema = JSON.valueToTree(tool.inputSchema());

        assertEquals(List.of("quoteId", "schedule"),
                List.copyOf(schema.path("properties").propertyNames()),
                "The inputs the flow binds itself are not the caller's to give");
        JsonNode schedule = schema.path("properties").path("schedule");
        assertEquals(List.of("at", "everyMs", "endAt"),
                List.copyOf(schedule.path("properties").propertyNames()),
                "Only the forms the flow allows");
        assertEquals(3_600_000, schedule.path("properties").path("everyMs").path("minimum")
                .asInt());
        assertFalse(schedule.path("additionalProperties").asBoolean(true));
        assertTrue(JSON.convertValue(schema.path("required"), List.class).containsAll(
                List.of("quoteId", "schedule")), schema.toString());
        assertEquals(Boolean.FALSE, tool.annotations().readOnlyHint(),
                "Creating a schedule writes, whatever the adapter's default hint");
    }

    @Test
    void theListAndCancelToolsShouldBeGeneratedUnderTheNamesTheAdapterGives() throws Exception {
        start();

        List<String> names = adapter().getTools().stream().map(McpSchema.Tool::name).toList();

        assertEquals(List.of(CREATE, LIST, CANCEL), names);
        McpSchema.Tool cancel = adapter().getTools().get(2);
        assertEquals(List.of("scheduleId"), List.copyOf(JSON.valueToTree(cancel.inputSchema())
                .path("properties").propertyNames()));
        assertEquals(Boolean.TRUE, adapter().getTools().get(1).annotations().readOnlyHint());
    }

    // ── Creating, listing, cancelling ──

    @Test
    void aCallerShouldCreateAScheduleAndSeeItInItsList() throws Exception {
        start();

        JsonNode created = content(call("alice", CREATE, arguments("Q-1", IN_A_WEEK)));

        assertTrue(created.path("scheduleId").asString().startsWith("sch_"));
        assertNotNull(Instant.parse(created.path("nextAt").asString()));
        JsonNode mine = listed("alice");
        assertEquals(1, mine.size());
        assertEquals(created.path("scheduleId").asString(),
                mine.get(0).path("scheduleId").asString());
        assertEquals("sales.check-quote-reply", mine.get(0).path("flow").asString());
        assertEquals("Q-1", mine.get(0).path("inputs").path("quoteId").asString());
    }

    @Test
    void aCallerShouldNeitherSeeNorCancelAnotherCallersSchedule() throws Exception {
        start();
        String alices = create("alice", "Q-1", IN_A_WEEK);

        assertEquals(0, listed("bob").size());
        JsonNode answer = content(call("bob", CANCEL, Map.of("scheduleId", alices)));

        assertFalse(answer.path("active").asBoolean(true),
                "The answer tells nothing of another caller's schedule");
        assertEquals(1, listed("alice").size(), "The schedule is still there");
    }

    @Test
    void aCallerShouldCancelItsOwnScheduleAndGetTheSameAnswerTwice() throws Exception {
        start();
        String mine = create("alice", "Q-1", IN_A_WEEK);

        JsonNode first = content(call("alice", CANCEL, Map.of("scheduleId", mine)));
        JsonNode second = content(call("alice", CANCEL, Map.of("scheduleId", mine)));

        assertEquals(first, second);
        assertEquals(0, listed("alice").size());
    }

    @Test
    void aBoundShouldComeBackAsAToolErrorThatSaysWhich() throws Exception {
        start();
        create("alice", "Q-1", IN_A_WEEK);
        create("alice", "Q-2", IN_A_WEEK);

        assertTrue(error(call("alice", CREATE, arguments("Q-3", IN_A_WEEK)))
                .contains("already hold 2 schedule(s)"));
        assertTrue(error(call("bob", CREATE, arguments("Q-3", "{\"everyMs\": 60000}")))
                .contains("'everyMs' is at least 3600000"));
        Map<String, Object> noQuote = arguments("Q-3", IN_A_WEEK);
        noQuote.remove("quoteId");
        assertEquals("Input 'quoteId' is required", error(call("bob", CREATE, noQuote)));
    }

    @Test
    void anArgumentTheFlowBindsItselfShouldNotReachTheSchedule() throws Exception {
        start();
        Map<String, Object> arguments = arguments("Q-1", IN_A_WEEK);
        arguments.put("owner", "mallory");

        String id = content(call("alice", CREATE, arguments)).path("scheduleId").asString();

        assertFalse(listed("alice").get(0).path("inputs").has("owner"),
                "An undeclared argument is dropped before the schedule is made: " + id);
    }

    // ── Who owns a schedule, and what is stored of them ──

    @Test
    void aScheduleShouldStoreWhoCreatedItAndNothingOfTheirToken() throws Exception {
        start();
        String id = create("alice", "Q-1", IN_A_WEEK);

        StoredSchedule stored = capability.getDurability().stores().schedules().get(id)
                .orElseThrow();

        assertEquals(scheduleOwner("alice"), stored.owner());
        assertEquals("alice", stored.subject());
        assertEquals("desk", stored.clientId());
        String everything = String.join("\n", stored.id(), stored.flow(), stored.owner(),
                stored.subject(), stored.clientId(), stored.form(), stored.expression(),
                String.valueOf(stored.timezone()),
                new String(stored.data(), StandardCharsets.ISO_8859_1));
        for (String secret : List.of("TOKEN-ID-alice", "SESSION-SECRET-alice", "quotes:read",
                "Bearer")) {
            assertFalse(everything.contains(secret), "The schedule keeps '" + secret + "'");
        }
    }

    @Test
    void aCallerWithoutACredentialShouldCreateNoSchedule() throws Exception {
        start();

        McpSchema.CallToolResult result = McpCallContext.as(
                AgentIdentityResolver.guestOwner("sales-agent"), () -> CallerClaims.runAs(null,
                        true, () -> {
                            try {
                                return adapter().getToolHandler().handleToolCall(CREATE,
                                        arguments("Q-1", IN_A_WEEK));
                            } catch (Exception e) {
                                throw new IllegalStateException(e);
                            }
                        }));

        assertTrue(error(result).contains("carries no credential"));
    }

    @Test
    void callersOfAnAdapterWithASharedOwnerShouldShareOneSetOfSchedules() throws Exception {
        shareTheOwner();
        start();

        String id = content(callUnnamed(CREATE, arguments("Q-1", IN_A_WEEK)))
                .path("scheduleId").asString();

        assertEquals(id, content(callUnnamed(LIST, Map.of())).path("schedules").get(0)
                .path("scheduleId").asString());
        StoredSchedule stored = capability.getDurability().stores().schedules().get(id)
                .orElseThrow();
        assertEquals("[\"adapter\",\"sales-agent\",\"shared\"]", stored.owner());
        assertEquals(null, stored.subject());
    }

    @Test
    void aCallerNothingNamesShouldBeRefusedWhereTheOwnerIsNotShared() throws Exception {
        start();
        String alices = create("alice", "Q-1", IN_A_WEEK);

        for (McpSchema.CallToolResult result : List.of(
                callUnnamed(CREATE, arguments("Q-1", IN_A_WEEK)), callUnnamed(LIST, Map.of()),
                callUnnamed(CANCEL, Map.of("scheduleId", alices)))) {
            assertTrue(error(result).contains("who is calling"), error(result));
        }
        assertEquals(1, listed("alice").size());
    }

    @Test
    void theClaimsAnEmbeddingApplicationValidatedShouldNameTheOwner() throws Exception {
        start();
        String alices = create("alice", "Q-1", IN_A_WEEK);

        // An application that embeds the engine binds the claims, with no transport around (#1126)
        JsonNode own = content(CallerClaims.runAs(CallerClaims.of(claims("alice")),
                () -> handle(LIST, Map.of())));
        JsonNode others = content(CallerClaims.runAs(CallerClaims.of(claims("bob")),
                () -> handle(LIST, Map.of())));

        assertEquals(alices, own.path("schedules").get(0).path("scheduleId").asString());
        assertEquals(0, others.path("schedules").size());
    }

    @Test
    void aCallerWhoseTokenNamesNobodyShouldCreateNoSchedule() throws Exception {
        start();

        McpSchema.CallToolResult result = McpCallContext.as(
                "[\"sales-agent\",\"token\",\"0f0f\"]", () -> CallerClaims.runAs(
                        CallerClaims.of(Map.of("scope", "quotes:read")), false, () -> {
                            try {
                                return adapter().getToolHandler().handleToolCall(CREATE,
                                        arguments("Q-1", IN_A_WEEK));
                            } catch (Exception e) {
                                throw new IllegalStateException(e);
                            }
                        }));

        assertTrue(error(result).contains("names neither a subject (sub) nor a client"));
    }

    @Test
    void anAdministratorShouldBeACallerWhoseTokenCarriesTheAdminScope() {
        McpServerSpec server = new McpServerSpec();
        McpSchedulesSpec schedules = new McpSchedulesSpec();
        schedules.setAdminScope("schedules:admin");
        server.setSchedules(schedules);

        assertTrue(CallerClaims.runAs(CallerClaims.of(Map.of("sub", "root", "scope",
                "quotes:read schedules:admin")), false,
                () -> ScheduleTools.isAdministrator(server)));
        assertFalse(CallerClaims.runAs(CallerClaims.of(Map.of("sub", "alice", "scope",
                "quotes:read schedules:administrator")), false,
                () -> ScheduleTools.isAdministrator(server)));
        assertFalse(CallerClaims.runAs(null, false, () -> ScheduleTools.isAdministrator(server)),
                "Without a validated token, nobody is an administrator");
        schedules.setAdminScope(null);
        assertFalse(CallerClaims.runAs(CallerClaims.of(Map.of("sub", "root", "scope",
                "schedules:admin")), false, () -> ScheduleTools.isAdministrator(server)),
                "Without a declared scope, nobody is an administrator");
    }

    // ── The control port ──

    @Test
    void theControlPortShouldListASchedulesCreatorAndCancelIt() throws Exception {
        start();
        String id = create("alice", "Q-1", IN_A_WEEK);

        HttpResponse<String> list = control("GET", "/events/schedules");
        assertEquals(200, list.statusCode(), list.body());
        JsonNode schedule = JSON.readTree(list.body()).path("schedules").get(0);
        assertEquals("agent", schedule.path("kind").asString());
        assertEquals(id, schedule.path("scheduleId").asString());
        assertEquals("alice", schedule.path("subject").asString());
        assertFalse(schedule.has("inputs"));

        assertEquals(200, control("POST", "/events/schedules/" + id + "/cancel").statusCode());
        assertEquals(404, control("POST", "/events/schedules/" + id + "/cancel").statusCode());
        assertEquals(0, listed("alice").size());
    }

    @Test
    void theControlPortShouldCancelAScheduleOnceNoFlowTakesAnyMore() throws Exception {
        start();
        String id = create("alice", "Q-1", IN_A_WEEK);
        capability.stop();
        String clock = document(local(), STEP)
                .replaceAll("(?s) +schedulable:.*?(?= +inputParameters:\\R +quoteId: \\{ type)",
                        "          on: { schedule: { everyMs: 86400000 } }\n")
                .replace("required: true", "default: Q-0")
                .replaceAll("(?s) +tools:\\R.*?(?= +- type: control)", """
                              tools:
                                read-quote:
                                  description: Reads a quote.
                                  call: quotes.get-quote
                        """);
        capability = new Capability(IkanosMappers.yaml().readValue(clock, IkanosSpec.class));
        capability.start();

        assertEquals(0, JSON.readTree(control("GET", "/events/schedules").body())
                .path("schedules").valueStream()
                .filter(schedule -> schedule.has("scheduleId")).count());
        assertEquals(200, control("POST", "/events/schedules/" + id + "/cancel").statusCode());
        assertEquals(404, control("POST", "/events/schedules/" + id + "/cancel").statusCode());
    }

    // ── A restart, and a run ──

    @Test
    void aScheduleShouldStillBeThereAfterARestart() throws Exception {
        start();
        String id = create("alice", "Q-1", IN_A_WEEK);
        capability.stop();

        start();

        JsonNode mine = listed("alice");
        assertEquals(1, mine.size());
        assertEquals(id, mine.get(0).path("scheduleId").asString());
        assertEquals("Q-1", mine.get(0).path("inputs").path("quoteId").asString());
    }

    @Test
    void aScheduleShouldRunItsFlowWithItsInputsAndWhoCreatedIt() throws Exception {
        start();
        String id = create("alice", "Q-7", "{\"at\": \"" + Instant.now().plusSeconds(6)
                + "\"}");

        // The reader looks at the store every 15 s at most: the wait is for it, not for a time
        await(() -> !checked.isEmpty(), "the schedule ran its flow");

        List<String> query = List.of(checked.get(0).split("&"));
        assertEquals(java.util.Set.of("quoteId=Q-7", "owner=alice", "scheduleId=" + id),
                java.util.Set.copyOf(query), "The stored input, and what the flow binds itself");
        await(() -> listed("alice").size() == 0, "a schedule that ran once is removed");
        assertEquals(1, checked.size());
    }

    // ── What the load refuses ──

    @Test
    void theLoadShouldRefuseASchedulableFlowUnderMemory() throws Exception {
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> load("      durability:\n        mode: memory\n", STEP));

        assertTrue(refused.getMessage().contains("durability mode 'memory'"),
                refused.getMessage());
    }

    @Test
    void theLoadShouldRefuseScheduleToolsOnAnAdapterThatNamesNoCaller() throws Exception {
        authentication = "";

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> load(local(), STEP));

        assertTrue(refused.getMessage().contains("schedules.sharedOwner: true"),
                refused.getMessage());
    }

    @Test
    void theLoadShouldRefuseASchedulableFlowWithoutASealingKey() throws Exception {
        String unsealed = local().replace("        sealingKey: \"" + SEALING_KEY + "\"\n", "");

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> load(unsealed, STEP));

        assertTrue(refused.getMessage().contains("durability.sealingKey"), refused.getMessage());
    }

    @Test
    void theLoadShouldRefuseASchedulableFlowThatForwardsTheCallersIdentity() throws Exception {
        String forwarding = STEP.replace("owner: \"{{owner}}\"",
                "owner: \"{{auth.claims.sub}}\"");

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> load(local(), forwarding));

        assertTrue(refused.getMessage().contains("reads the caller's token (auth.claims)"),
                refused.getMessage());
    }
}
