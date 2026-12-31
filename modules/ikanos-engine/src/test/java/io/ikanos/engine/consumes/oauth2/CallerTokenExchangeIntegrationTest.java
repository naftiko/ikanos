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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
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

    private static final String ACCEPT_LAST = ACCEPT.replace("steps/confirm",
            "steps/confirm-last");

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
    /** Runs with the {@code jti} of each call of the API, before it is answered. */
    private volatile Consumer<String> onCall = jti -> {
    };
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
        load("memory");
    }

    /** Loads the capability with this durability mode, or {@code none} for no durability. */
    private void load(String durability) throws Exception {
        if (capability != null) {
            capability.stop();
        }
        String key = Base64.getEncoder().encodeToString(new byte[16]);
        String store = "local".equals(durability) ? "    store: { path: \"%s\" }\n"
                .formatted(dir.resolve("state").toString().replace('\\', '/')) : "";
        String control = "none".equals(durability) ? "" : ("""
                - type: control
                  address: 127.0.0.1
                  port: 0
                  durability:
                    mode: %s
                """.formatted(durability) + "    sealingKey: \"" + key + "\"\n").indent(4)
                + store.indent(4);
        capability = new Capability(IkanosMappers.lenientYaml().readValue(yaml() + control,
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
                  aggregates:
                    - label: Documents
                      namespace: documents
                      flows:
                        store:
                          description: Stores a report
                          inputParameters:
                            report:
                              type: file
                              maxSize: 64KiB
                              required: true
                              description: The report
                          call: files.store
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
                %3$s      resources:
                        stored:
                          path: "/stored"
                          operations:
                            download:
                              method: GET
                              outputRawFormat: binary
                              outputMediaType: image/png
                            store:
                              method: PUT
                              body:
                                type: binary
                                data: "{{report.data}}"
                                contentType: "{{report.mimeType}}"
                    - type: http
                      namespace: public
                      baseUri: "http://127.0.0.1:%2$d/public"
                      resources:
                        page:
                          path: "/page"
                          operations:
                            get-page:
                              method: GET
                    - type: oas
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
                        again:
                          path: "/again"
                          operations:
                            get-again:
                              method: POST
                %7$s        public:
                          path: "/public"
                          operations:
                            get-public:
                              method: POST
                %8$s        twice:
                          path: "/twice"
                          operations:
                            get-twice:
                              method: POST
                %12$s    - type: mcp
                      address: 127.0.0.1
                      port: %5$d
                      namespace: records-mcp
                      description: Records
                %6$s        required: false
                      files:
                        downloads: { inlineThreshold: 1B }
                        uploads: { maxInlineBytes: 1B, hosted: true, quota: 16KiB, ttl: PT5M }
                      tools:
                        again:
                          description: Reads, asks, then reads again
                %9$s        public:
                          description: Asks between two reads of another API
                %10$s        twice:
                          description: Asks between three reads
                %13$s        photo:
                          description: The bytes of a photo
                          call: files.download
                        store:
                          description: Stores a report
                          ref: documents.store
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
                      resources:
                        again:
                          uri: "records://again"
                          description: Reads, asks, then reads again
                %9$s        plain:
                          uri: "records://plain"
                          description: Reads once
                          call: crm.get-record
                          with: { expected: plain }
                      prompts:
                        again:
                          description: Reads, asks, then reads again
                %11$s          template:
                            - { role: user, content: "From {{before.caller}} to {{after.caller}}" }
                        embedding:
                          description: Asks, then embeds what a resource reads
                          steps:
                            - name: confirm
                              type: elicit
                              message: Read it?
                              fields:
                                confirmed: { type: boolean, description: Whether it is read }
                          template:
                            - { role: user, resource: "records://plain" }
                """.formatted(VersionHelper.getSchemaVersion(), api.getAddress().getPort(),
                exchange, restPort, mcpPort, validated,
                rounds("crm.get-record", "with: { expected: again }", 14),
                rounds("public.get-page", "", 14),
                rounds("crm.get-record", "with: { expected: again }", 10),
                rounds("public.get-page", "", 10),
                steps("crm.get-record", "with: { expected: again }", 10),
                twice(14), twice(10));
    }

    /** Steps that read, ask, then read again, and answer with what both reads gave. */
    private static String rounds(String operation, String with, int indent) {
        return steps(operation, with, indent) + """
                mappings:
                  - { target: before, value: "$.before.caller" }
                  - { target: after, value: "$.after.caller" }
                outputParameters:
                  - { name: before, type: string }
                  - { name: after, type: string }
                """.indent(indent);
    }

    /** Steps that ask twice, and answer with what the three reads gave. */
    private static String twice(int indent) {
        return steps("crm.get-record", "with: { expected: twice }", indent) + """
                  - name: confirm-last
                    type: elicit
                    message: Read a last time?
                    fields:
                      confirmed: { type: boolean, description: Whether it is read }
                  - name: last
                    type: call
                    what: crm.get-record
                    with: { expected: twice }
                mappings:
                  - { target: before, value: "$.before.caller" }
                  - { target: after, value: "$.after.caller" }
                  - { target: last, value: "$.last.caller" }
                outputParameters:
                  - { name: before, type: string }
                  - { name: after, type: string }
                  - { name: last, type: string }
                """.indent(indent);
    }

    private static String steps(String operation, String with, int indent) {
        return """
                steps:
                  - name: before
                    type: call
                    what: %1$s
                    %2$s
                  - name: confirm
                    type: elicit
                    message: Read again?
                    fields:
                      confirmed: { type: boolean, description: Whether it is read }
                  - name: after
                    type: call
                    what: %1$s
                    %2$s
                """.formatted(operation, with).indent(indent);
    }

    /** Alice with two tokens and Bob, each with calls of their own on every path, all at once. */
    @Test
    public void everyPathShouldSendTheTokenOfItsOwnCallerWhenCallersCallAtOnce()
            throws Exception {
        Map<String, String> callers = callers();
        // Few enough for the connections the engine's client opens to one host
        int rounds = 3;
        List<Future<HttpResponse<String>>> responses = new ArrayList<>();
        List<String> expected = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < rounds; i++) {
                callers.forEach((jti, token) -> {
                    for (String path : List.of("http", "oas", "mcp", "parallel", "files")) {
                        responses.add(pool.submit(() -> rest("/" + path + "/" + jti, token)));
                        expected.add(jti);
                    }
                    responses.add(pool.submit(() -> tool("http", jti, token)));
                    responses.add(pool.submit(() -> tool("mcp", jti, token)));
                    expected.addAll(List.of(jti, jti));
                });
            }
        }

        for (int i = 0; i < responses.size(); i++) {
            HttpResponse<String> response = responses.get(i).get();
            assertEquals(200, response.statusCode(), response.body());
            assertFalse(response.body().contains("\"isError\":true"), response.body());
            for (String jti : callers.keySet()) {
                assertEquals(jti.equals(expected.get(i)), response.body().contains(jti),
                        "the answer for " + expected.get(i) + ": " + response.body());
            }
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

    /**
     * What a waiting run obtained before it asked is given back to the client and the scopes it
     * was obtained with only, however the run is kept.
     */
    @ParameterizedTest
    @ValueSource(strings = {"none", "memory", "local"})
    public void aWaitingOperationShouldBeAnsweredOnlyWithTheClientAndScopesItStartedWith(
            String durability) throws Exception {
        load(durability);
        HttpResponse<String> asked = post("/again", "{}",
                token("alice", "alice-1", "app", "read write"));
        assertEquals(202, asked.statusCode(), asked.body());
        String handle = URI.create(asked.headers().firstValue("Location").orElseThrow())
                .getPath();
        assertEquals(1, arrived.size(), arrived.toString());

        for (String other : others()) {
            for (HttpResponse<String> refused : List.of(post(handle, ACCEPT, other),
                    rest(handle, other), delete(handle, other))) {
                assertTrue(refused.statusCode() >= 400, refused.statusCode() + refused.body());
                assertFalse(refused.body().contains("alice-1"), refused.body());
            }
        }
        assertEquals(1, arrived.size(), "a refused answer calls nothing: " + arrived);

        HttpResponse<String> answered = post(handle, ACCEPT,
                token("alice", "alice-2", "app", "write read more"));
        assertEquals(200, answered.statusCode(), answered.body());
        assertTrue(answered.body().contains("\"after\":\"alice-2\""), answered.body());
        assertEquals("alice-2", arrived.getLast().actual());
    }

    /** The last prompt reads the API only through the resource it embeds. */
    @ParameterizedTest
    @CsvSource({
        "none, tools/call, again", "memory, tools/call, again", "local, tools/call, again",
        "none, resources/read, records://again", "local, resources/read, records://again",
        "none, prompts/get, again", "local, prompts/get, again",
        "none, prompts/get, embedding", "local, prompts/get, embedding"})
    public void aWaitingMcpCallShouldBeAnsweredOnlyWithTheClientAndScopesItStartedWith(
            String durability, String method, String name) throws Exception {
        load(durability);
        JsonNode asked = result(call(method, name, "{}", "",
                token("alice", "alice-1", "app", "read write")));
        assertEquals("input_required", asked.path("resultType").asString(), asked.toString());
        String answer = ",\"requestState\":" + asked.path("requestState") + ","
                + ACCEPT.substring(1, ACCEPT.length() - 1);
        int before = arrived.size();

        for (String other : others()) {
            HttpResponse<String> refused = call(method, name, "{}", answer, other);
            assertTrue(IkanosMappers.json().readTree(refused.body()).has("error"),
                    refused.body());
            assertFalse(refused.body().contains("alice-1"), refused.body());
        }
        assertEquals(before, arrived.size(), "a refused answer calls nothing: " + arrived);

        JsonNode answered = result(call(method, name, "{}", answer,
                token("alice", "alice-2", "app", "write read more")));
        assertEquals("complete", answered.path("resultType").asString(), answered.toString());
        assertTrue(answered.toString().contains("alice-2"), answered.toString());
        assertEquals("alice-2", arrived.getLast().actual());
    }

    /**
     * An answer with more scopes raises what the run is bound to: a token like the first neither
     * reads, answers nor cancels it any more, with the first handle or the next one.
     */
    @ParameterizedTest
    @ValueSource(strings = {"none", "memory", "local"})
    public void aWiderAnswerShouldRaiseWhatAnOperationIsBoundTo(String durability)
            throws Exception {
        load(durability);
        String narrow = token("alice", "narrow", "app", "read");
        String wide = token("alice", "wide", "app", "read write");
        String first = handle(post("/twice", "{}", narrow));

        String second = handle(post(first, ACCEPT, wide));

        for (HttpResponse<String> refused : List.of(post(second, ACCEPT_LAST, narrow),
                rest(second, narrow), delete(second, narrow))) {
            assertEquals(410, refused.statusCode(), refused.body());
        }
        assertHidden(first, narrow, durability);
        HttpResponse<String> answered = post(second, ACCEPT_LAST,
                token("alice", "wide-2", "app", "write read"));
        assertEquals(200, answered.statusCode(), answered.body());
        assertTrue(answered.body().contains("\"last\":\"wide-2\""), answered.body());

        assertHidden(first, narrow, durability);
        assertEquals(410, rest(second, narrow).statusCode());
        assertEquals(410, post(second, ACCEPT_LAST, narrow).statusCode());
        if (!"none".equals(durability)) {
            for (String handle : List.of(first, second)) {
                assertEquals(answered.body(), rest(handle, wide).body());
            }
        }
    }

    /**
     * What a token like the first gets with the first handle. With no durability nothing is kept:
     * an answer runs the steps again, with that token.
     */
    private void assertHidden(String handle, String narrow, String durability) throws Exception {
        HttpResponse<String> read = rest(handle, narrow);
        HttpResponse<String> answer = post(handle, ACCEPT, narrow);
        if ("none".equals(durability)) {
            assertEquals(405, read.statusCode(), read.body());
            assertFalse(answer.body().contains("wide"), answer.body());
            return;
        }
        assertEquals(410, read.statusCode(), read.body());
        assertEquals(410, answer.statusCode(), answer.body());
        assertEquals(410, delete(handle, narrow).statusCode());
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "memory", "local"})
    public void aWiderAnswerShouldRaiseWhatAToolCallIsBoundTo(String durability)
            throws Exception {
        load(durability);
        String narrow = token("alice", "narrow", "app", "read");
        String wide = token("alice", "wide", "app", "read write");
        String first = answer(result(call("twice", "{}", "", narrow)), ACCEPT);

        String second = answer(result(call("twice", "{}", first, wide)), ACCEPT_LAST);

        assertRefused(call("twice", "{}", second, narrow));
        HttpResponse<String> replayed = call("twice", "{}", first, narrow);
        if ("none".equals(durability)) {
            assertFalse(replayed.body().contains("wide"), replayed.body());
        } else {
            assertRefused(replayed);
        }
        JsonNode answered = result(call("twice", "{}", second,
                token("alice", "wide-2", "app", "write read")));
        assertEquals("wide-2", answered.path("structuredContent").path("last").asString(),
                answered.toString());

        assertRefused(call("twice", "{}", second, narrow));
        if (!"none".equals(durability)) {
            assertRefused(call("twice", "{}", first, narrow));
            assertEquals(answered.path("structuredContent"),
                    result(call("twice", "{}", first, wide)).path("structuredContent"));
        }
    }

    /** The binding is raised before the API is called with the wider token, not after. */
    @ParameterizedTest
    @ValueSource(strings = {"memory", "local"})
    public void aNarrowReaderShouldBeRefusedWhileTheStepsOfAWiderAnswerRun(String durability)
            throws Exception {
        load(durability);
        String narrow = token("alice", "narrow", "app", "read");
        String wide = token("alice", "wide", "app", "read write");
        String handle = handle(post("/again", "{}", narrow));
        String state = answer(result(call("again", "{}", "", narrow)), ACCEPT);
        CountDownLatch reached = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        onCall = jti -> {
            if ("wide".equals(jti)) {
                reached.countDown();
                await(release);
            }
        };
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<HttpResponse<String>> operation =
                    pool.submit(() -> post(handle, ACCEPT, wide));
            Future<HttpResponse<String>> tool =
                    pool.submit(() -> call("again", "{}", state, wide));
            try {
                await(reached);
                assertEquals(410, rest(handle, narrow).statusCode());
                assertEquals(410, delete(handle, narrow).statusCode());
                assertEquals(410, post(handle, ACCEPT, narrow).statusCode());
                assertRefused(call("again", "{}", state, narrow));
            } finally {
                release.countDown();
            }
            assertEquals(200, operation.get().statusCode(), operation.get().body());
            assertTrue(result(tool.get()).toString().contains("wide"), tool.get().body());
        }
        assertEquals(410, rest(handle, narrow).statusCode());
        assertRefused(call("again", "{}", state, narrow));
    }

    /** Whoever wins, what the wider token obtained is given to that token only. */
    @ParameterizedTest
    @ValueSource(strings = {"memory", "local"})
    public void aNarrowAndAWideAnswerAtOnceShouldNotShareWhatTheWideOneObtained(
            String durability) throws Exception {
        load(durability);
        String narrow = token("alice", "narrow", "app", "read");
        String wide = token("alice", "wide", "app", "read write");
        for (int i = 0; i < 10; i++) {
            String handle = handle(post("/again", "{}", narrow));
            String state = answer(result(call("again", "{}", "", narrow)), ACCEPT);
            List<Future<HttpResponse<String>>> narrows = new ArrayList<>();
            try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
                pool.submit(() -> post(handle, ACCEPT, wide));
                narrows.add(pool.submit(() -> post(handle, ACCEPT, narrow)));
                narrows.add(pool.submit(() -> rest(handle, narrow)));
                pool.submit(() -> call("again", "{}", state, wide));
                narrows.add(pool.submit(() -> call("again", "{}", state, narrow)));
            }
            narrows.add(CompletableFuture.completedFuture(rest(handle, narrow)));
            narrows.add(CompletableFuture.completedFuture(call("again", "{}", state, narrow)));
            for (Future<HttpResponse<String>> response : narrows) {
                assertFalse(response.get().body().contains("wide"), response.get().body());
            }
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(30, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The handle of an operation that asks. */
    private static String handle(HttpResponse<String> asked) {
        assertEquals(202, asked.statusCode(), asked.body());
        return URI.create(asked.headers().firstValue("Location").orElseThrow()).getPath();
    }

    /** The params that answer a call that asks. */
    private static String answer(JsonNode asked, String responses) {
        assertEquals("input_required", asked.path("resultType").asString(), asked.toString());
        return ",\"requestState\":" + asked.path("requestState") + ","
                + responses.substring(1, responses.length() - 1);
    }

    private static void assertRefused(HttpResponse<String> response) {
        assertTrue(IkanosMappers.json().readTree(response.body()).has("error"),
                response.body());
        assertFalse(response.body().contains("wide"), response.body());
    }

    /** An entry that exchanges no token keeps the binding to the owner alone. */
    @ParameterizedTest
    @ValueSource(strings = {"none", "local"})
    public void aRunThatReachesNoExchangeShouldBeAnsweredWithAnyTokenOfItsOwner(
            String durability) throws Exception {
        load(durability);
        String first = token("alice", "alice-1", "app", "read write");
        String other = token("alice", "alice-2", "another-app", "read");

        HttpResponse<String> asked = post("/public", "{}", first);
        String handle = URI.create(asked.headers().firstValue("Location").orElseThrow())
                .getPath();
        JsonNode askedTool = result(call("public", "{}", "", first));

        assertEquals(200, post(handle, ACCEPT, other).statusCode());
        JsonNode answered = result(call("public", "{}", ",\"requestState\":"
                + askedTool.path("requestState") + "," + ACCEPT.substring(1,
                        ACCEPT.length() - 1), other));
        assertEquals("complete", answered.path("resultType").asString(), answered.toString());
    }

    @Test
    public void aHostedDownloadShouldBeReadOnlyWithTheClientAndScopesItWasMadeWith()
            throws Exception {
        JsonNode result = result(call("photo", "{}", "",
                token("alice", "alice-1", "app", "read write")));
        String link = result.path("_meta").path("io.modelcontextprotocol/files")
                .path("downloads").path(0).path("path").asString();
        assertFalse(link.isEmpty(), result.toString());

        for (String other : others()) {
            assertEquals(404, file(link, "GET", null, other).statusCode());
        }
        assertEquals(200, file(link, "GET", null,
                token("alice", "alice-2", "app", "read write")).statusCode());
    }

    @Test
    public void aHostedUploadShouldBeSentAndUsedOnlyWithTheClientAndScopesItWasAskedWith()
            throws Exception {
        String arguments = "{\"report\":{\"id\":\"r1\",\"name\":\"r.txt\","
                + "\"mimeType\":\"text/plain\",\"size\":6}}";
        JsonNode asked = result(call("store", arguments, "",
                token("alice", "alice-1", "app", "read write")));
        assertEquals("upload_required", asked.path("resultType").asString(), asked.toString());
        String link = asked.path("uploads").path(0).path("path").asString();
        String retry = ",\"requestState\":" + asked.path("requestState");
        String refreshed = token("alice", "alice-2", "app", "read write");

        for (String other : others()) {
            assertEquals(404, file(link, "PUT", "report", other).statusCode());
        }
        assertEquals(204, file(link, "PUT", "report", refreshed).statusCode());
        for (String other : others()) {
            HttpResponse<String> refused = call("store", arguments, retry, other);
            assertTrue(IkanosMappers.json().readTree(refused.body()).has("error"),
                    refused.body());
        }
        assertTrue(arrived.isEmpty(), arrived.toString());

        JsonNode stored = result(call("store", arguments, retry, refreshed));
        assertFalse(stored.path("isError").asBoolean(), stored.toString());
        assertEquals(List.of("alice-2"), arrived.stream().map(Arrived::actual).toList());
    }

    /** Tokens of Alice that a run started with {@code app} and {@code read write} refuses. */
    private static List<String> others() throws Exception {
        return List.of(token("alice", "narrower", "app", "read"),
                token("alice", "other-client", "another-app", "read write"),
                token("alice", "no-client", null, "read write"),
                token("bob", "bob-1", "app", "read write"));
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
        return token(subject, jti, null, null);
    }

    private static String token(String subject, String jti, String party, String scope)
            throws Exception {
        SignedJWT jwt = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(signingKey.getKeyID()).build(),
                new JWTClaimsSet.Builder().issuer(issuer).subject(subject).jwtID(jti)
                        .audience("http://127.0.0.1/api").claim("azp", party)
                        .claim("scope", scope)
                        .expirationTime(new Date(System.currentTimeMillis() + 300_000)).build());
        jwt.sign(new RSASSASigner(signingKey));
        return jwt.serialize();
    }

    /** The API: REST records, files, and a modern MCP server at {@code /mcp}. */
    private void answer(HttpExchange exchange) throws IOException {
        String body = new String(exchange.getRequestBody().readAllBytes(),
                StandardCharsets.UTF_8);
        if (exchange.getRequestURI().getPath().startsWith("/public")) {
            respond(exchange, 200, "{\"caller\":\"anyone\"}");
            return;
        }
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
            onCall.accept(actual);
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

    private HttpResponse<String> delete(String path, String token) throws Exception {
        return client.send(HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + restPort + path))
                .header("Authorization", "Bearer " + token).DELETE().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    /** A request for a hosted file; HTTP/1.1, see restlet-framework-java#1782. */
    private HttpResponse<String> file(String path, String method, String body, String token)
            throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + mcpPort + path))
                .version(HttpClient.Version.HTTP_1_1)
                .header("Authorization", "Bearer " + token)
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body));
        if (body != null) {
            request.header("Content-Type", "text/plain");
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static JsonNode result(HttpResponse<String> response) {
        JsonNode result = IkanosMappers.json().readTree(response.body()).path("result");
        assertTrue(result.isObject(), response.statusCode() + " " + response.body());
        return result;
    }

    private HttpResponse<String> tool(String name, String expected, String token)
            throws Exception {
        return call(name, "{\"expected\":\"" + expected + "\"}", "", token);
    }

    /** Calls a tool; {@code more} are further members of its params, such as an answer. */
    private HttpResponse<String> call(String name, String arguments, String more, String token)
            throws Exception {
        return call("tools/call", name, arguments, more, token);
    }

    private HttpResponse<String> call(String method, String name, String arguments, String more,
            String token) throws Exception {
        String named = "resources/read".equals(method) ? "\"uri\":\"" + name + "\""
                : "\"name\":\"" + name + "\",\"arguments\":" + arguments;
        String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"" + method
                + "\",\"params\":{" + named + more
                + ",\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\""
                + ProtocolDispatcher.MCP_PROTOCOL_VERSION
                + "\",\"io.modelcontextprotocol/clientCapabilities\":"
                + "{\"elicitation\":{\"form\":{}},\"extensions\":{"
                + "\"io.modelcontextprotocol/files\":{\"download\":{},\"upload\":{}}}}}}}";
        HttpRequest.Builder request = HttpRequest
                .newBuilder(URI.create("http://127.0.0.1:" + mcpPort + "/"))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                .header("Mcp-Method", method).header("Mcp-Name", name);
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
