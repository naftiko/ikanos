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
package io.ikanos.engine.consumes.oauth2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.ParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.ikanos.Capability;
import io.ikanos.engine.LogCapture;
import io.ikanos.engine.exposes.mcp.ProtocolDispatcher;
import io.ikanos.engine.observability.OtelTestFixtures;
import io.ikanos.engine.observability.TelemetryBootstrap;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import tools.jackson.databind.JsonNode;

/**
 * End to end, {@code propagation: exchange} (#1631): exposed REST and MCP adapters validate signed
 * tokens, and each consumed call must arrive with a token issued for the very caller token its
 * request came with. Each request names the {@code jti} of its token, which the API compares with
 * the one it received, so an access that reaches another caller, or another token of the same
 * caller, is seen whatever path it took.
 */
public class CallerTokenExchangeIntegrationTest {

    private static final String ACCEPT = "{\"inputResponses\":{\"steps/confirm\":"
            + "{\"action\":\"accept\",\"content\":{\"confirmed\":true}}}}";

    private static RSAKey signingKey;
    private static HttpServer issuerServer;
    private static String issuer;

    /** One authorized call an API received: the {@code jti} its request named, and its token's. */
    record Arrived(String path, String expected, String actual) {
    }

    @TempDir
    Path dir;

    private final HttpClient client = HttpClient.newHttpClient();
    private final List<Arrived> arrived = new CopyOnWriteArrayList<>();
    /** The {@code jti} whose first call the API answers with a 401, as for a revoked token. */
    private final Set<String> revokedOnce = ConcurrentHashMap.newKeySet();
    private ExchangeEndpoint authorizationServer;
    private HttpServer api;
    private Capability capability;
    private int restPort;
    private int mcpPort;

    @BeforeAll
    public static void startIssuer() throws Exception {
        signingKey = new RSAKeyGenerator(2048).keyID("exchange").generate();
        String jwks = new JWKSet(signingKey.toPublicJWK()).toString();
        issuerServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        issuer = "http://127.0.0.1:" + issuerServer.getAddress().getPort();
        issuerServer.createContext("/.well-known/oauth-authorization-server",
                exchange -> respond(exchange, 200, "{\"issuer\":\"" + issuer
                        + "\",\"jwks_uri\":\"" + issuer + "/jwks\"}"));
        issuerServer.createContext("/jwks", exchange -> respond(exchange, 200, jwks));
        issuerServer.start();
    }

    @AfterAll
    public static void stopIssuer() {
        issuerServer.stop(0);
    }

    @BeforeEach
    public void start() throws Exception {
        authorizationServer = new ExchangeEndpoint();
        // A backlog that holds every call of a test at once
        api = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 1000);
        api.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        api.createContext("/", this::answer);
        api.start();
        Files.writeString(dir.resolve("records.yaml"), """
                openapi: 3.0.3
                info: { title: Records, version: 1.0.0 }
                servers:
                  - url: https://api.example.com
                paths:
                  /oas/{expected}:
                    get:
                      operationId: getRecord
                      parameters:
                        - { name: expected, in: path, required: true, schema: { type: string } }
                      responses: { '200': { description: ok } }
                """);
        restPort = freePort();
        mcpPort = freePort();
        capability = new Capability(IkanosMappers.lenientYaml().readValue(yaml(),
                IkanosSpec.class), dir.toString());
        capability.start();
    }

    @AfterEach
    public void stop() throws Exception {
        if (capability != null) {
            capability.stop();
        }
        api.stop(0);
        authorizationServer.close();
    }

    private String yaml() {
        String exchange = """
                      authentication:
                        type: oauth2
                        propagation: exchange
                        tokenEndpoint: "%s"
                        clientId: gateway
                        clientSecret: gateway-secret
                """.formatted(authorizationServer.uri());
        String validated = """
                      authentication:
                        type: oauth2
                        authorizationServerUri: "%s"
                        resource: "http://127.0.0.1/api"
                """.formatted(issuer);
        return """
                ikanos: "%1$s"
                capability:
                  consumes:
                    - type: http
                      namespace: crm
                      baseUri: "http://127.0.0.1:%2$d"
                %3$s      resources:
                        record:
                          path: "/http/{{expected}}"
                          operations:
                            get-record:
                              method: GET
                    - type: http
                      namespace: files
                      baseUri: "http://127.0.0.1:%2$d/files"
                %3$s    - type: oas
                      namespace: contract
                      baseUri: "http://127.0.0.1:%2$d"
                      spec: ./records.yaml
                %3$s      operations:
                        getRecord: {}
                    - type: mcp
                      namespace: tools
                      endpoint: "http://127.0.0.1:%2$d/mcp"
                      protocolVersion: modern
                      discovery: "off"
                %3$s      tools:
                        whoami:
                          description: Names the caller
                          hints: { readOnly: true }
                          inputParameters:
                            expected: { type: string, description: The caller, required: true }
                  exposes:
                    - type: rest
                      address: 127.0.0.1
                      port: %4$d
                      namespace: records-api
                %6$s      resources:
                        http:
                          path: "/http/{{expected}}"
                          inputParameters:
                            expected: { in: path, type: string, description: The caller }
                          operations:
                            get-http:
                              method: GET
                              call: crm.get-record
                              with: { expected: "{{expected}}" }
                        oas:
                          path: "/oas/{{expected}}"
                          inputParameters:
                            expected: { in: path, type: string, description: The caller }
                          operations:
                            get-oas:
                              method: GET
                              call: contract.getRecord
                              with: { expected: "{{expected}}" }
                        mcp:
                          path: "/mcp/{{expected}}"
                          inputParameters:
                            expected: { in: path, type: string, description: The caller }
                          operations:
                            get-mcp:
                              method: GET
                              call: tools.whoami
                              with: { expected: "{{expected}}" }
                        parallel:
                          path: "/parallel/{{expected}}"
                          inputParameters:
                            expected: { in: path, type: string, description: The caller }
                          operations:
                            get-parallel:
                              method: GET
                              steps:
                                - name: all
                                  type: parallel
                                  tracks:
                                    - name: http
                                      type: call
                                      what: crm.get-record
                                      with: { expected: "{{expected}}" }
                                    - name: oas
                                      type: call
                                      what: contract.getRecord
                                      with: { expected: "{{expected}}" }
                                    - name: mcp
                                      type: call
                                      what: tools.whoami
                                      with: { expected: "{{expected}}" }
                        forwarded:
                          path: "/files/{{path}}"
                          forward:
                            targetNamespace: files
                            trustedHeaders: ["Authorization"]
                        later:
                          path: "/later"
                          operations:
                            get-later:
                              method: POST
                              steps:
                                - name: confirm
                                  type: elicit
                                  message: Read the record?
                                  fields:
                                    confirmed: { type: boolean, description: Whether it is read }
                                - name: fetch
                                  type: call
                                  what: crm.get-record
                                  with: { expected: later }
                    - type: mcp
                      address: 127.0.0.1
                      port: %5$d
                      namespace: records-mcp
                      description: Records
                %6$s        required: false
                      tools:
                        http:
                          description: Over HTTP
                          call: crm.get-record
                          with: { expected: "{{expected}}" }
                          inputParameters:
                            expected: { type: string, description: The caller, required: true }
                        mcp:
                          description: Over MCP
                          call: tools.whoami
                          with: { expected: "{{expected}}" }
                          inputParameters:
                            expected: { type: string, description: The caller, required: true }
                        open:
                          description: Open to anonymous callers
                          authorization: { access: anonymous }
                          call: crm.get-record
                          with: { expected: "{{expected}}" }
                          inputParameters:
                            expected: { type: string, description: The caller, required: true }
                    - type: control
                      address: 127.0.0.1
                      port: 0
                      durability:
                        mode: memory
                        sealingKey: "%7$s"
                """.formatted(VersionHelper.getSchemaVersion(), api.getAddress().getPort(),
                exchange, restPort, mcpPort, validated,
                Base64.getEncoder().encodeToString(new byte[16]));
    }

    /** Alice with two tokens and Bob, each with calls of their own on every path, all at once. */
    @Test
    public void everyPathShouldSendTheTokenOfItsOwnCallerWhenCallersCallAtOnce()
            throws Exception {
        Map<String, String> callers = callers();
        // Few enough for the connections the engine's client opens to one host
        int rounds = 3;
        List<Future<HttpResponse<String>>> responses = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < rounds; i++) {
                callers.forEach((jti, token) -> {
                    for (String path : List.of("http", "oas", "mcp", "parallel", "files")) {
                        responses.add(pool.submit(() -> rest("/" + path + "/" + jti, token)));
                    }
                    responses.add(pool.submit(() -> tool("http", jti, token)));
                    responses.add(pool.submit(() -> tool("mcp", jti, token)));
                });
            }
        }

        for (Future<HttpResponse<String>> response : responses) {
            assertEquals(200, response.get().statusCode(), response.get().body());
            assertFalse(response.get().body().contains("\"isError\":true"),
                    response.get().body());
        }
        for (Arrived call : arrived) {
            assertEquals(call.expected(), call.actual(), "an access reached another caller: "
                    + call);
        }
        // http, oas, mcp, the three tracks, files, and the two tools
        assertEquals(rounds * callers.size() * 9, arrived.size());
        assertTrue(Set.of("/http", "/oas", "/mcp", "/files")
                .equals(Set.copyOf(arrived.stream().map(Arrived::path).toList())),
                arrived.toString());
        // One exchange per caller token and consumed adapter: the others wait for it, or reuse it
        assertEquals(callers.size() * 4, authorizationServer.requests.size());
    }

    @Test
    public void aCallerTheAuthorizationServerRefusesShouldGet403AndNotBlockAnother()
            throws Exception {
        String bob = token("bob", "bob-1");
        authorizationServer.refusals.put(bob, "invalid_grant");

        HttpResponse<String> refused = rest("/http/bob-1", bob);
        HttpResponse<String> refusedTool = tool("http", "bob-1", bob);
        HttpResponse<String> refusedForward = rest("/files/bob-1", bob);
        HttpResponse<String> alice = rest("/http/alice-1", token("alice", "alice-1"));

        assertEquals(403, refused.statusCode(), refused.body());
        assertEquals(403, refusedForward.statusCode(), refusedForward.body());
        assertTrue(refused.headers().firstValue("Retry-After").isEmpty(),
                "waiting does not help this caller");
        assertTrue(refusedTool.body().contains("invalid_grant"), refusedTool.body());
        assertEquals(200, alice.statusCode(), alice.body());
        assertEquals(List.of(new Arrived("/http", "alice-1", "alice-1")), arrived);
    }

    @Test
    public void anAnonymousCallerShouldFailWithoutAnyTokenRequest() throws Exception {
        HttpResponse<String> response = tool("open", "nobody", null);

        assertTrue(response.statusCode() == 401 || response.body().contains("\"isError\":true"),
                response.statusCode() + " " + response.body());
        assertTrue(arrived.isEmpty(), "never the identity of the service: " + arrived);
        assertTrue(authorizationServer.requests.isEmpty());
    }

    @Test
    public void aRefusedTokenShouldBeExchangedAgainForItsOwnCaller() throws Exception {
        rest("/http/bob-1", token("bob", "bob-1"));
        revokedOnce.add("alice-1");

        HttpResponse<String> response = rest("/http/alice-1", token("alice", "alice-1"));

        assertEquals(200, response.statusCode(), response.body());
        assertEquals(List.of("bob-1", "alice-1", "alice-1"),
                arrived.stream().map(Arrived::actual).toList());
        assertEquals(3, authorizationServer.requests.size());
    }

    @Test
    public void anAnswerShouldRunWithTheTokenItCameWith() throws Exception {
        HttpResponse<String> asked = post("/later", "{}", token("alice", "alice-1"));
        assertEquals(202, asked.statusCode(), asked.body());
        String location = URI.create(asked.headers().firstValue("Location").orElseThrow())
                .getPath();

        HttpResponse<String> stranger = post(location, ACCEPT, token("bob", "bob-1"));
        assertTrue(stranger.statusCode() >= 400, stranger.statusCode() + stranger.body());
        assertTrue(arrived.isEmpty(), arrived.toString());

        HttpResponse<String> answered = post(location, ACCEPT, token("alice", "alice-2"));
        assertEquals(200, answered.statusCode(), answered.body());
        assertEquals(List.of("alice-2"), arrived.stream().map(Arrived::actual).toList());
    }

    /** The authorization server echoes the caller's token in its error description. */
    @Test
    public void tokensShouldNotAppearInLogsSpansOrAnswers() throws Exception {
        InMemorySpanExporter spans = InMemorySpanExporter.create();
        TelemetryBootstrap.init(OpenTelemetrySdk.builder()
                .setTracerProvider(OtelTestFixtures.tracerProvider(spans)).build());
        String alice = token("alice", "alice-1");
        String bob = token("bob", "bob-1");
        authorizationServer.refusals.put(bob, "invalid_grant");
        StringBuilder seen = new StringBuilder();
        try (LogCapture logs = new LogCapture()) {
            HttpResponse<String> served = rest("/parallel/alice-1", alice);
            assertEquals(200, served.statusCode(), served.body());
            seen.append(served.body());
            seen.append(tool("mcp", "alice-1", alice).body());
            seen.append(rest("/parallel/bob-1", bob).body());
            seen.append(tool("mcp", "bob-1", bob).body());
            seen.append(rest("/files/bob-1", bob).body());
            seen.append(logs.messages());
        } finally {
            TelemetryBootstrap.reset();
        }
        assertFalse(spans.getFinishedSpanItems().isEmpty());
        spans.getFinishedSpanItems().forEach(
                span -> seen.append(span.getAttributes()).append(span.getEvents())
                        .append(span.getStatus().getDescription()));

        for (String secret : List.of(alice, bob, "api-1", "gateway-secret")) {
            assertFalse(seen.indexOf(secret) >= 0, "a token is in: " + seen);
        }
    }

    private static Map<String, String> callers() throws Exception {
        Map<String, String> callers = new LinkedHashMap<>();
        callers.put("alice-1", token("alice", "alice-1"));
        callers.put("alice-2", token("alice", "alice-2"));
        callers.put("bob-1", token("bob", "bob-1"));
        return callers;
    }

    private static String token(String subject, String jti) throws Exception {
        SignedJWT jwt = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(signingKey.getKeyID()).build(),
                new JWTClaimsSet.Builder().issuer(issuer).subject(subject).jwtID(jti)
                        .audience("http://127.0.0.1/api")
                        .expirationTime(new Date(System.currentTimeMillis() + 300_000)).build());
        jwt.sign(new RSASSASigner(signingKey));
        return jwt.serialize();
    }

    /** The API: REST records, files, and a modern MCP server at {@code /mcp}. */
    private void answer(HttpExchange exchange) throws IOException {
        String body = new String(exchange.getRequestBody().readAllBytes(),
                StandardCharsets.UTF_8);
        String actual = jti(authorizationServer.subjectOfHeader(
                exchange.getRequestHeaders().getFirst("Authorization")));
        if (actual == null) {
            respond(exchange, 401, "{}");
            return;
        }
        String path = exchange.getRequestURI().getPath();
        if (!path.startsWith("/mcp")) {
            int slash = path.lastIndexOf('/');
            arrived.add(new Arrived(path.substring(0, slash), path.substring(slash + 1), actual));
            boolean revoked = revokedOnce.remove(actual);
            respond(exchange, revoked ? 401 : 200, "{\"caller\":\"" + actual + "\"}");
            return;
        }
        JsonNode rpc = IkanosMappers.json().readTree(body);
        String complete = "\"resultType\":\"complete\"";
        String result = switch (rpc.path("method").asString()) {
            case "server/discover" -> "{\"supportedVersions\":[\"2026-07-28\"],\"capabilities\":"
                    + "{\"tools\":{}},\"serverInfo\":{\"name\":\"up\",\"version\":\"1\"},"
                    + complete + ",\"ttlMs\":0,\"cacheScope\":\"private\"}";
            case "tools/list" -> "{\"tools\":[{\"name\":\"whoami\",\"inputSchema\":"
                    + "{\"type\":\"object\"}}]," + complete
                    + ",\"ttlMs\":0,\"cacheScope\":\"private\"}";
            default -> {
                arrived.add(new Arrived("/mcp", rpc.path("params").path("arguments")
                        .path("expected").asString(), actual));
                yield "{\"content\":[],\"structuredContent\":{\"caller\":\"" + actual + "\"},"
                        + complete + "}";
            }
        };
        respond(exchange, 200, "{\"jsonrpc\":\"2.0\",\"id\":" + rpc.path("id") + ",\"result\":"
                + result + "}");
    }

    private static String jti(String token) {
        try {
            return token == null ? null : SignedJWT.parse(token).getJWTClaimsSet().getJWTID();
        } catch (ParseException e) {
            return null;
        }
    }

    private HttpResponse<String> rest(String path, String token) throws Exception {
        return client.send(HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + restPort + path))
                .header("Authorization", "Bearer " + token).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, String body, String token) throws Exception {
        return client.send(HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + restPort + path))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> tool(String name, String expected, String token)
            throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":"
                + "{\"name\":\"" + name + "\",\"arguments\":{\"expected\":\"" + expected
                + "\"},\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\""
                + ProtocolDispatcher.MCP_PROTOCOL_VERSION
                + "\",\"io.modelcontextprotocol/clientCapabilities\":{}}}}";
        HttpRequest.Builder request = HttpRequest
                .newBuilder(URI.create("http://127.0.0.1:" + mcpPort + "/"))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                .header("Mcp-Method", "tools/call").header("Mcp-Name", name);
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static void respond(HttpExchange exchange, int status, String json)
            throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
