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
package io.ikanos.engine.exposes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.mcp.ProtocolDispatcher;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import io.ikanos.utils.TestUtils;

/**
 * End to end: REST, MCP and control adapters with {@code tokenValidation: introspection} ask a
 * mock authorization server about each token (RFC 7662), with the credentials of their
 * {@code introspection} block read from {@code binds}, and pass the answer's members to
 * {@code authorization} and {@code {{auth.claims...}}} (#1444).
 */
class TokenIntrospectionIntegrationTest {

    private static final String CLIENT_ID = "ikanos-rs";
    private static final String CLIENT_SECRET = "rs-secret";

    @TempDir
    Path secrets;

    private HttpServer authorizationServer;
    private HttpServer upstream;
    private String issuer;
    private final Map<String, String> answers = new ConcurrentHashMap<>();
    private final AtomicInteger introspections = new AtomicInteger();
    private final List<String> refusedClients = new CopyOnWriteArrayList<>();
    private final List<String> upstreamUsers = new CopyOnWriteArrayList<>();
    private final List<ServerAdapter> adapters = new ArrayList<>();
    private final HttpClient client =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private int restPort;
    private int mcpPort;
    private int controlPort;

    @BeforeEach
    void startServers() throws Exception {
        authorizationServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        issuer = "http://127.0.0.1:" + authorizationServer.getAddress().getPort();
        authorizationServer.createContext("/.well-known/oauth-authorization-server",
                exchange -> respond(exchange, 200, "{\"issuer\":\"" + issuer
                        + "\",\"introspection_endpoint\":\"" + issuer + "/introspect\"}"));
        authorizationServer.createContext("/introspect", this::introspect);
        authorizationServer.start();

        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", exchange -> {
            upstreamUsers.add(String.valueOf(exchange.getRequestHeaders().getFirst("X-User-Id")));
            respond(exchange, 200, "{\"ok\":true}");
        });
        upstream.start();

        int[] ports = TestUtils.freePorts(3);
        restPort = ports[0];
        mcpPort = ports[1];
        controlPort = ports[2];
    }

    @AfterEach
    void stopServers() throws Exception {
        for (ServerAdapter adapter : adapters) {
            adapter.stop();
        }
        upstream.stop(0);
        authorizationServer.stop(0);
    }

    @Test
    void restOperationShouldRunForAnActiveTokenAndPassItsClaimsUpstream() throws Exception {
        startCapability("PT1M");
        answers.put("opaque-reader", active("agent-42", "records.read", restResource()));

        HttpResponse<String> response = rest("/records", "opaque-reader");

        assertEquals(200, response.statusCode(), response.body());
        assertEquals(List.of("agent-42"), upstreamUsers);
    }

    @Test
    void restOperationShouldRunWhenTheActiveAnswerHasNullMembers() throws Exception {
        startCapability("PT1M");
        answers.put("opaque-nulls", withNullMembers(
                active("agent-42", "records.read", restResource())));

        HttpResponse<String> response = rest("/records", "opaque-nulls");

        assertEquals(200, response.statusCode(), response.body());
        assertEquals(List.of("agent-42"), upstreamUsers);
    }

    @Test
    void restOperationShouldStillRequireAScopeTheAnswerSetsToNull() throws Exception {
        startCapability("PT1M");
        answers.put("opaque-null-scope", active("agent-42", "records.read", restResource())
                .replace("\"scope\":\"records.read\"", "\"scope\":null"));

        HttpResponse<String> response = rest("/records", "opaque-null-scope");

        assertEquals(403, response.statusCode(), response.body());
        assertTrue(upstreamUsers.isEmpty());
    }

    @Test
    void mcpToolsCallShouldRunWhenTheActiveAnswerHasNullMembers() throws Exception {
        startCapability("PT1M");
        answers.put("opaque-nulls", withNullMembers(
                active("agent-7", "tools.read", mcpResource())));

        HttpResponse<String> response = mcpToolsCall("opaque-nulls", "list-records");

        assertEquals(200, response.statusCode(), response.body());
        assertFalse(response.body().contains("\"error\""), response.body());
        assertEquals(List.of("agent-7"), upstreamUsers);
    }

    @Test
    void restOperationShouldBeRefusedForARefreshToken() throws Exception {
        startCapability("PT1M");
        String answer = active("agent-42", "records.read", restResource());
        answers.put("opaque-refresh", answer.replace("{\"active\":true,",
                "{\"active\":true,\"token_type\":\"refresh_token\",\"typ\":\"Refresh\","));

        HttpResponse<String> response = rest("/records", "opaque-refresh");

        assertEquals(401, response.statusCode(), response.body());
        assertTrue(response.headers().firstValue("WWW-Authenticate").orElse("")
                .contains("error=\"invalid_token\""));
        assertTrue(upstreamUsers.isEmpty());
    }

    @Test
    void credentialOfAnotherSchemeShouldNeverReachTheAuthorizationServer() throws Exception {
        startCapability("PT1M");
        answers.put("opaque-reader", active("agent-42", "records.read", restResource()));

        for (String authorization : List.of("DPoP opaque-reader", "Basic YWxpY2U6cHc=",
                "Foo opaque-reader")) {
            HttpResponse<String> response = client.send(HttpRequest.newBuilder(
                    URI.create(restResource() + "/records"))
                    .header("Authorization", authorization).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(401, response.statusCode(), authorization);
            assertTrue(response.headers().allValues("WWW-Authenticate").stream()
                    .anyMatch(value -> value.startsWith("Bearer")),
                    authorization + " " + response.headers().map());
        }

        assertEquals(0, introspections.get());
        assertTrue(upstreamUsers.isEmpty());
    }

    @Test
    void restOperationShouldBeRefusedForAnInactiveToken() throws Exception {
        startCapability("PT1M");
        answers.put("revoked", "{\"active\":false}");

        HttpResponse<String> response = rest("/records", "revoked");

        assertEquals(401, response.statusCode(), response.body());
        assertTrue(response.headers().firstValue("WWW-Authenticate").orElse("")
                .contains("error=\"invalid_token\""));
        assertTrue(upstreamUsers.isEmpty());
    }

    @Test
    void restOperationShouldBeRefusedWhenTheAnswerLacksTheRequiredScope() throws Exception {
        startCapability("PT1M");
        answers.put("opaque-other", active("agent-42", "other.scope", restResource()));

        HttpResponse<String> response = rest("/records", "opaque-other");

        assertEquals(403, response.statusCode(), response.body());
        assertTrue(upstreamUsers.isEmpty());
    }

    @Test
    void restOperationShouldBeRefusedWhenTheAnswerIsForAnotherResource() throws Exception {
        startCapability("PT1M");
        answers.put("opaque-elsewhere",
                active("agent-42", "records.read", "https://elsewhere.example.com"));

        HttpResponse<String> response = rest("/records", "opaque-elsewhere");

        assertEquals(401, response.statusCode(), response.body());
    }

    @Test
    void restOperationShouldAnswerServiceUnavailableWhenTheAuthorizationServerIsDown()
            throws Exception {
        startCapability("PT1M");
        authorizationServer.stop(0);

        HttpResponse<String> response = rest("/records", "opaque-reader");

        assertEquals(503, response.statusCode(), response.body());
        assertTrue(response.headers().firstValue("Retry-After").isPresent(),
                response.headers().map().toString());
        assertTrue(upstreamUsers.isEmpty());
    }

    @Test
    void activeAnswerShouldBeCachedAcrossRequests() throws Exception {
        startCapability("PT1M");
        answers.put("opaque-reader", active("agent-42", "records.read", restResource()));

        rest("/records", "opaque-reader");
        rest("/records", "opaque-reader");

        assertEquals(1, introspections.get());
    }

    @Test
    void zeroCacheTtlShouldAskAboutEveryRequest() throws Exception {
        startCapability("PT0S");
        answers.put("opaque-reader", active("agent-42", "records.read", restResource()));

        rest("/records", "opaque-reader");
        rest("/records", "opaque-reader");

        assertEquals(2, introspections.get());
    }

    @Test
    void mcpAdapterShouldAcceptAnActiveTokenAndRefuseAnInactiveOne() throws Exception {
        startCapability("PT1M");
        answers.put("opaque-agent", active("agent-7", "tools.read", mcpResource()));
        answers.put("revoked", "{\"active\":false}");

        HttpResponse<String> accepted = mcpToolsList("opaque-agent");
        HttpResponse<String> refused = mcpToolsList("revoked");

        assertEquals(200, accepted.statusCode(), accepted.body());
        assertTrue(accepted.body().contains("list-records"), accepted.body());
        assertEquals(401, refused.statusCode(), refused.body());
        assertTrue(refused.headers().firstValue("WWW-Authenticate").orElse("")
                .contains("resource_metadata="));
    }

    @Test
    void controlAdapterShouldRequireItsScopesFromTheIntrospectionAnswer() throws Exception {
        startCapability("PT1M");
        answers.put("opaque-operator", active("operator", "control.read", controlResource()));
        answers.put("opaque-guest", active("guest", "other.scope", controlResource()));

        HttpResponse<String> allowed = control("/health/live", "opaque-operator");
        HttpResponse<String> forbidden = control("/health/live", "opaque-guest");

        assertEquals(200, allowed.statusCode(), allowed.body());
        assertEquals(403, forbidden.statusCode(), forbidden.body());
    }

    @Test
    void introspectionRequestShouldCarryTheBoundClientCredentials() throws Exception {
        startCapability("PT1M");
        answers.put("opaque-reader", active("agent-42", "records.read", restResource()));

        rest("/records", "opaque-reader");

        assertTrue(refusedClients.isEmpty(), refusedClients.toString());
        assertEquals(1, introspections.get());
    }

    @Test
    void capabilityShouldBeRefusedWhenTheIntrospectionClientSecretIsUnbound() throws Exception {
        String yaml = capabilityYaml("PT1M").replace("{{IDP_CLIENT_SECRET}}", "{{MISSING}}");
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(yaml, IkanosSpec.class);

        Exception refused = assertThrows(Exception.class, () -> {
            for (ServerAdapter adapter : new Capability(spec).getServerAdapters()) {
                adapters.add(adapter);
                adapter.start();
            }
        });

        assertTrue(messages(refused).contains("introspection clientSecret"), messages(refused));
    }

    // ─── Helpers ────────────────────────────────────────────────────────────────

    private void startCapability(String cacheTtl) throws Exception {
        IkanosSpec spec =
                IkanosMappers.lenientYaml().readValue(capabilityYaml(cacheTtl), IkanosSpec.class);
        for (ServerAdapter adapter : new Capability(spec).getServerAdapters()) {
            adapters.add(adapter);
            adapter.start();
        }
    }

    private String capabilityYaml(String cacheTtl) throws IOException {
        Path file = Files.writeString(secrets.resolve("idp.yaml"),
                "idp-client-id: \"" + CLIENT_ID + "\"\nidp-client-secret: \"" + CLIENT_SECRET
                        + "\"\n");
        String authentication = """
                      authentication:
                        type: "oauth2"
                        authorizationServerUri: "%s"
                        resource: "%%s"
                        scopes: [%%s]
                        tokenValidation: "introspection"
                        introspection:
                          clientId: "{{IDP_CLIENT_ID}}"
                          clientSecret: "{{IDP_CLIENT_SECRET}}"
                          cacheTtl: "%s"
                """.formatted(issuer, cacheTtl);
        return """
                ikanos: "%s"
                capability:
                  binds:
                    - namespace: "idp"
                      location: "%s"
                      keys:
                        IDP_CLIENT_ID: "idp-client-id"
                        IDP_CLIENT_SECRET: "idp-client-secret"
                  exposes:
                    - type: "rest"
                      address: "127.0.0.1"
                      port: %d
                      namespace: "records-api"
                %s
                      resources:
                        records:
                          path: "/records"
                          authorization:
                            scopes: ["records.read"]
                          operations:
                            list-records:
                              method: "GET"
                              call: "domain.list-records"
                    - type: "mcp"
                      address: "127.0.0.1"
                      port: %d
                      namespace: "records-mcp"
                      description: "Records tools."
                %s
                      tools:
                        list-records:
                          description: "Lists the records."
                          call: "domain.list-records"
                    - type: "control"
                      address: "127.0.0.1"
                      port: %d
                %s
                      management:
                        health: true
                  consumes:
                    - type: "http"
                      namespace: "domain"
                      baseUri: "http://127.0.0.1:%d"
                      inputParameters:
                        X-User-Id:
                          in: "header"
                          value: "{{auth.claims.sub}}"
                      resources:
                        records:
                          path: "/records"
                          operations:
                            list-records:
                              method: "GET"
                """.formatted(VersionHelper.getSchemaVersion(), file.toUri(), restPort,
                authentication.formatted(restResource(), "\"records.read\""), mcpPort,
                authentication.formatted(mcpResource(), "\"tools.read\""), controlPort,
                authentication.formatted(controlResource(), "\"control.read\""),
                upstream.getAddress().getPort());
    }

    private String restResource() {
        return "http://127.0.0.1:" + restPort;
    }

    private String mcpResource() {
        return "http://127.0.0.1:" + mcpPort;
    }

    private String controlResource() {
        return "http://127.0.0.1:" + controlPort;
    }

    private String active(String subject, String scope, String audience) {
        return "{\"active\":true,\"iss\":\"" + issuer + "\",\"aud\":\"" + audience
                + "\",\"sub\":\"" + subject + "\",\"scope\":\"" + scope + "\",\"exp\":"
                + (System.currentTimeMillis() / 1000 + 300) + "}";
    }

    private void introspect(HttpExchange exchange) throws IOException {
        String expected = "Basic " + Base64.getEncoder().encodeToString(
                (CLIENT_ID + ":" + CLIENT_SECRET).getBytes(StandardCharsets.UTF_8));
        String authorization = exchange.getRequestHeaders().getFirst("Authorization");
        if (!expected.equals(authorization)) {
            refusedClients.add(String.valueOf(authorization));
            respond(exchange, 401, "{\"error\":\"invalid_client\"}");
            return;
        }
        introspections.incrementAndGet();
        String form = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String token = null;
        for (String pair : form.split("&")) {
            if (pair.startsWith("token=")) {
                token = URLDecoder.decode(pair.substring(6), StandardCharsets.UTF_8);
            }
        }
        respond(exchange, 200, answers.getOrDefault(token, "{\"active\":false}"));
    }

    private HttpResponse<String> rest(String path, String token) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(restResource() + path))
                .header("Authorization", "Bearer " + token).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> control(String path, String token) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(controlResource() + path))
                .header("Authorization", "Bearer " + token).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> mcpToolsList(String token) throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\","
                + "\"params\":{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\""
                + ProtocolDispatcher.MCP_PROTOCOL_VERSION
                + "\",\"io.modelcontextprotocol/clientCapabilities\":{}}}}";
        return client.send(HttpRequest.newBuilder(URI.create(mcpResource()))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .header("Content-Type", "application/json")
                .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                .header("Mcp-Method", "tools/list")
                .header("Authorization", "Bearer " + token)
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> mcpToolsCall(String token, String tool) throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"" + tool + "\",\"arguments\":{},"
                + "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\""
                + ProtocolDispatcher.MCP_PROTOCOL_VERSION
                + "\",\"io.modelcontextprotocol/clientCapabilities\":{}}}}";
        return client.send(HttpRequest.newBuilder(URI.create(mcpResource()))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .header("Content-Type", "application/json")
                .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                .header("Mcp-Method", "tools/call")
                .header("Mcp-Name", tool)
                .header("Authorization", "Bearer " + token)
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    /** The same answer, with members an authorization server may set to null. */
    private static String withNullMembers(String answer) {
        return answer.replace("{\"active\":true,", "{\"active\":true,\"username\":null,"
                + "\"client_id\":null,\"jti\":null,\"token_type\":null,\"nbf\":null,"
                + "\"iat\":null,\"tenant\":null,");
    }

    private static void respond(HttpExchange exchange, int status, String json)
            throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    private static String messages(Throwable error) {
        StringBuilder all = new StringBuilder();
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            all.append(cause.getMessage()).append('\n');
        }
        return all.toString();
    }
}
