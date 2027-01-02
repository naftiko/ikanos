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
import java.util.Base64;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import io.ikanos.Capability;
import io.ikanos.durable.store.StoredSchedule;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Who owns a schedule when one capability exposes the same schedulable flow through several MCP
 * adapters, each with its own way to know its callers. Real HTTP calls, with tokens signed by two
 * authorization servers, a gateway's header and a shared credential.
 */
class ScheduleOwnersIntegrationTest {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final String CREATE = "schedule-check";
    private static final String LIST = "list-schedules";
    private static final String CANCEL = "cancel-schedule";
    /** The most schedules one owner holds, as the capability declares it. */
    private static final int MOST = 2;

    /** An authorization server: its metadata, its keys, and the tokens it signs. */
    private static final class Issuer implements AutoCloseable {

        private final RSAKey key;
        private final HttpServer server;
        private final String uri;

        Issuer(String keyId) throws Exception {
            key = new RSAKeyGenerator(2048).keyID(keyId).generate();
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            uri = "http://127.0.0.1:" + server.getAddress().getPort();
            serve("/.well-known/oauth-authorization-server", "{\"issuer\":\"" + uri
                    + "\",\"jwks_uri\":\"" + uri + "/jwks\"}");
            serve("/jwks", new JWKSet(key.toPublicJWK()).toString());
            server.start();
        }

        private void serve(String path, String json) {
            server.createContext(path, exchange -> {
                byte[] body = json.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
            });
        }

        private String token(JWTClaimsSet.Builder claims) throws Exception {
            SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256)
                    .keyID(key.getKeyID()).build(), claims.issuer(uri).audience("urn:sales")
                            .expirationTime(new Date(System.currentTimeMillis() + 300_000))
                            .build());
            jwt.sign(new RSASSASigner(key));
            return "Bearer " + jwt.serialize();
        }

        /** What a person signed in as {@code subject} sends. */
        Map<String, String> user(String subject) throws Exception {
            return Map.of("Authorization", token(new JWTClaimsSet.Builder().subject(subject)
                    .claim("client_id", "web")));
        }

        /** What a client with a token that has no subject sends. */
        Map<String, String> client(String clientId) throws Exception {
            return Map.of("Authorization",
                    token(new JWTClaimsSet.Builder().claim("client_id", clientId)));
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    private static Issuer company;
    private static Issuer partner;

    @TempDir
    Path folder;

    private final HttpClient client = HttpClient.newHttpClient();
    private final Map<String, Integer> ports = new LinkedHashMap<>();
    private Capability capability;

    @BeforeAll
    static void startIssuers() throws Exception {
        company = new Issuer("company");
        partner = new Issuer("partner");
    }

    @AfterAll
    static void stopIssuers() {
        company.close();
        partner.close();
    }

    @BeforeEach
    void start() throws Exception {
        String adapters = adapter("desk", oauth2(company), "")
                + adapter("mobile", oauth2(company), "")
                + adapter("partners", oauth2(partner), "")
                + adapter("gateway", """
                              trust:
                                mode: forwarded
                                agentIdentityHeader: X-Agent-Id
                                trustedNetworks: ["127.0.0.1/32"]
                        """, "")
                + adapter("kiosk", "      authentication: { type: bearer, token: kiosk-token }\n",
                        "        sharedOwner: true\n")
                + adapter("open", "", "        sharedOwner: true\n");
        String yaml = """
                ikanos: "%s"
                info:
                  title: Sales
                  description: Checks quotes later
                capability:
                  aggregates:
                    - title: Sales
                      namespace: sales
                      flows:
                        check:
                          description: Checks a quote
                          schedulable:
                            forms: [at]
                            minIntervalMs: 3600000
                            maxPerPrincipal: %d
                            maxLifetimeMs: 7776000000
                          outputParameters:
                            done: { type: string, value: "yes" }
                  exposes:
                %s
                    - type: control
                      address: 127.0.0.1
                      port: %d
                      durability:
                        mode: local
                        store:
                          path: "%s"
                        sealingKey: "%s"
                """.formatted(VersionHelper.getSchemaVersion(), MOST, adapters, freePort(),
                folder.resolve("store").toString().replace('\\', '/'),
                Base64.getEncoder().encodeToString(new byte[16]));
        capability = new Capability(IkanosMappers.yaml().readValue(yaml, IkanosSpec.class));
        capability.start();
    }

    @AfterEach
    void stop() throws Exception {
        if (capability != null) {
            capability.stop();
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static String oauth2(Issuer issuer) {
        return """
                      authentication:
                        type: oauth2
                        authorizationServerUri: "%s"
                        resource: "urn:sales"
                """.formatted(issuer.uri);
    }

    private String adapter(String namespace, String authentication, String schedules)
            throws IOException {
        int port = freePort();
        ports.put(namespace, port);
        return """
                    - type: mcp
                      namespace: %s
                      address: 127.0.0.1
                      port: %d
                %s
                      tools:
                        schedule-check:
                          description: Checks a quote later.
                          schedule: sales.check
                      schedules:
                        list: list-schedules
                        cancel: cancel-schedule
                %s
                """.formatted(namespace, port, authentication, schedules);
    }

    // ── Calls ──

    /** Calls a tool of the adapter {@code namespace} with what the caller sends, over HTTP. */
    private JsonNode call(String namespace, Map<String, String> caller, String tool,
            String arguments) throws Exception {
        String body = """
                {"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"%s",
                 "arguments":%s,"_meta":{"io.modelcontextprotocol/protocolVersion":"%s",
                 "io.modelcontextprotocol/clientCapabilities":{}}}}
                """.formatted(tool, arguments, ProtocolDispatcher.MCP_PROTOCOL_VERSION);
        HttpRequest.Builder request = HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + ports.get(namespace) + "/"))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                .header("Mcp-Method", "tools/call").header("Mcp-Name", tool);
        caller.forEach(request::header);
        HttpResponse<String> response = client.send(request.build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());
        return JSON.readTree(response.body()).path("result");
    }

    private JsonNode create(String namespace, Map<String, String> caller) throws Exception {
        return call(namespace, caller, CREATE, "{\"schedule\":{\"at\":\""
                + Instant.now().plus(Duration.ofDays(7)) + "\"}}");
    }

    /** Creates a schedule, and gives its identifier. */
    private String created(String namespace, Map<String, String> caller) throws Exception {
        JsonNode result = create(namespace, caller);
        assertFalse(result.path("isError").asBoolean(false), result.toString());
        return result.path("structuredContent").path("scheduleId").asString();
    }

    private List<String> listed(String namespace, Map<String, String> caller) throws Exception {
        JsonNode result = call(namespace, caller, LIST, "{}");
        assertFalse(result.path("isError").asBoolean(false), result.toString());
        return result.path("structuredContent").path("schedules").valueStream()
                .map(schedule -> schedule.path("scheduleId").asString()).toList();
    }

    private void cancel(String namespace, Map<String, String> caller, String id)
            throws Exception {
        JsonNode result = call(namespace, caller, CANCEL, "{\"scheduleId\":\"" + id + "\"}");
        assertFalse(result.path("isError").asBoolean(false), result.toString());
    }

    private boolean isStored(String id) {
        return capability.getDurability().stores().schedules().get(id)
                .map(StoredSchedule::id).isPresent();
    }

    private static String text(JsonNode result) {
        return result.path("content").path(0).path("text").asString();
    }

    /**
     * Asserts that {@code other} neither sees nor cancels {@code id}, and that the schedules
     * of its owner, who holds as many as the flow allows, do not count against it.
     */
    private void assertNotTheirs(String id, String namespace, Map<String, String> other)
            throws Exception {
        assertEquals(List.of(), listed(namespace, other), namespace);
        cancel(namespace, other, id);
        assertTrue(isStored(id), "Cancelled through " + namespace);
        String own = created(namespace, other);
        assertEquals(List.of(own), listed(namespace, other), namespace);
        cancel(namespace, other, own);
    }

    // ── One owner across adapters ──

    @Test
    void aCallerShouldSeeAndCancelThroughOneAdapterWhatItCreatedThroughAnother()
            throws Exception {
        String id = created("desk", company.user("alice"));

        assertEquals(List.of(id), listed("mobile", company.user("alice")));
        cancel("mobile", company.user("alice"), id);

        assertFalse(isStored(id));
        assertEquals(List.of(), listed("desk", company.user("alice")));
    }

    @Test
    void theLimitShouldCountTheCallersSchedulesOverItsAdapters() throws Exception {
        created("desk", company.user("alice"));
        created("mobile", company.user("alice"));

        for (String namespace : List.of("desk", "mobile")) {
            JsonNode refused = create(namespace, company.user("alice"));
            assertTrue(refused.path("isError").asBoolean(false), refused.toString());
            assertTrue(text(refused).contains("already hold " + MOST), text(refused));
        }
    }

    // ── Never another caller's ──

    @Test
    void noOtherCallerShouldReachASchedule() throws Exception {
        String id = created("desk", company.user("alice"));
        created("mobile", company.user("alice"));

        assertNotTheirs(id, "desk", company.user("bob"));
        assertNotTheirs(id, "mobile", company.user("bob"));
        assertNotTheirs(id, "partners", partner.user("alice"));
        assertNotTheirs(id, "desk", company.client("alice"));
        assertNotTheirs(id, "mobile", company.client("alice"));
        assertNotTheirs(id, "gateway", Map.of("X-Agent-Id", "alice"));
        assertNotTheirs(id, "kiosk", Map.of("Authorization", "Bearer kiosk-token"));
        assertNotTheirs(id, "open", Map.of());
        assertEquals(2, listed("desk", company.user("alice")).size());
    }

    @Test
    void aTokenOfAnotherIssuerShouldNotReachTheAdapterAtAll() throws Exception {
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + ports.get("desk") + "/"))
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .header("Authorization", partner.user("alice").get("Authorization")).build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(401, response.statusCode());
    }

    @Test
    void aSubjectThatSpellsAnotherOwnerShouldNotBecomeIt() throws Exception {
        String id = created("desk", company.user("alice"));
        created("desk", company.user("alice"));

        for (String subject : List.of("alice\"", "alice\",\"", "alice ", "Alice", "\\u0061lice",
                "[\"issuer\",\"" + company.uri + "\",\"sub\",\"alice\"]")) {
            assertNotTheirs(id, "mobile", company.user(subject));
        }
    }

    // ── Owners of one adapter ──

    @Test
    void aClientWithoutASubjectShouldOwnItsSchedulesOnOneAdapter() throws Exception {
        String id = created("desk", company.client("batch"));
        created("desk", company.client("batch"));

        assertEquals(2, listed("desk", company.client("batch")).size());
        assertNotTheirs(id, "mobile", company.client("batch"));
        assertNotTheirs(id, "desk", company.user("batch"));
    }

    @Test
    void theCallersOfAnAdapterWithASharedOwnerShouldShareNothingWithAnotherSuchAdapter()
            throws Exception {
        String id = created("open", Map.of());
        created("open", Map.of());

        assertEquals(2, listed("open", Map.of()).size());
        assertNotTheirs(id, "kiosk", Map.of("Authorization", "Bearer kiosk-token"));
    }

    @Test
    void aGatewaysRequestWithoutAnIdentityShouldBeRefused() throws Exception {
        String id = created("gateway", Map.of("X-Agent-Id", "agent-7"));

        assertEquals(List.of(id), listed("gateway", Map.of("X-Agent-Id", "agent-7")));
        for (Map<String, String> unnamed : List.of(Map.<String, String>of(),
                Map.of("X-Agent-Id", "not an identity"))) {
            JsonNode refused = create("gateway", unnamed);
            assertTrue(refused.path("isError").asBoolean(false), refused.toString());
            assertTrue(text(refused).contains("who is calling"), text(refused));
        }
    }
}
