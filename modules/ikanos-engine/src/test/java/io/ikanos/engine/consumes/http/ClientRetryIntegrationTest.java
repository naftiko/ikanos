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
package io.ikanos.engine.consumes.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.restlet.Component;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.MediaType;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.ServerAdapter;
import io.ikanos.engine.exposes.mcp.McpServerAdapter;
import io.ikanos.engine.exposes.mcp.ProtocolDispatcher;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * {@code resiliency.retry} (#384) from a capability's YAML to its REST and MCP callers. The delays
 * are the real ones: at most 600 ms for three attempts.
 */
class ClientRetryIntegrationTest {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final String RETRY = "resiliency: { retry: { maxAttempts: 3 } }";

    /** What the upstream answers to each request in turn; {@code 200} once it is empty. */
    private final List<Integer> answers = new CopyOnWriteArrayList<>();
    private final List<String> received = new CopyOnWriteArrayList<>();
    /** The Authorization and the body of each request that has a body. */
    private final List<String> sent = new CopyOnWriteArrayList<>();
    private final AtomicInteger tokens = new AtomicInteger();
    private volatile boolean comeBackInAnHour;

    @TempDir
    Path directory;

    private Component upstream;
    private int upstreamPort;
    private int restPort;
    private Capability capability;

    @BeforeEach
    void startUpstream() throws Exception {
        upstreamPort = freePort();
        upstream = new Component();
        upstream.getServers().add(Protocol.HTTP, upstreamPort);
        upstream.getDefaultHost().attach(new Restlet() {
            @Override
            public void handle(Request request, Response response) {
                String path = request.getResourceRef().getPath();
                if (path.equals("/token")) {
                    response.setEntity("{\"access_token\":\"tok-" + tokens.incrementAndGet()
                            + "\",\"token_type\":\"Bearer\",\"expires_in\":3600}",
                            MediaType.APPLICATION_JSON);
                    return;
                }
                received.add(request.getMethod() + " " + path);
                recordBody(request);
                int status = answers.isEmpty() ? 200 : answers.remove(0);
                response.setStatus(Status.valueOf(status));
                if (status == 429 && comeBackInAnHour) {
                    response.setRetryAfter(Date.from(Instant.now().plusSeconds(3600)));
                }
                response.setEntity("{\"answer\":" + received.size() + "}",
                        MediaType.APPLICATION_JSON);
            }
        });
        upstream.start();
    }

    private void recordBody(Request request) {
        if (request.getEntity() == null || !request.getEntity().isAvailable()) {
            return;
        }
        String body;
        try {
            body = request.getEntity().getText();
        } catch (IOException e) {
            body = "unreadable";
        }
        sent.add(request.getHeaders().getFirstValue("Authorization", true) + " " + body);
    }

    @AfterEach
    void stop() throws Exception {
        if (capability != null) {
            capability.stop();
        }
        upstream.stop();
    }

    private void startHttp(String extra) throws Exception {
        start("""
                    - type: http
                      namespace: aria
                      baseUri: "http://localhost:%d"
                      %s
                      resources:
                        slots:
                          path: /slots
                          operations:
                            find: { method: GET }
                            book: { method: POST }
                            book-once:
                              method: POST
                              idempotent: true
                              body: { type: json, data: { note: "sent every time" } }
                            cancel: { method: DELETE, idempotent: false }
                """.formatted(upstreamPort, extra));
    }

    private void start(String consumes) throws Exception {
        restPort = freePort();
        String yaml = """
                ikanos: "%s"
                capability:
                  consumes:
                %s
                  exposes:
                    - type: rest
                      address: localhost
                      port: %d
                      namespace: api
                      resources:
                        - path: /slots
                          operations:
                            - { method: GET, name: find, call: aria.find }
                            - { method: POST, name: book, call: aria.book }
                            - { method: PUT, name: book-once, call: aria.book-once }
                            - { method: DELETE, name: cancel, call: aria.cancel }
                        - path: "/raw/{{path}}"
                          forward: { targetNamespace: aria }
                    - type: mcp
                      address: localhost
                      port: 0
                      namespace: tools
                      tools:
                        find: { description: Find slots., call: aria.find }
                        find-in-steps:
                          description: Find slots.
                          steps:
                            - { name: find, type: call, what: aria.find }
                """.formatted(VersionHelper.getSchemaVersion(), consumes.stripTrailing(),
                restPort);
        capability = new Capability(
                IkanosMappers.yaml().readValue(yaml, IkanosSpec.class), directory.toString());
        capability.start();
    }

    private HttpResponse<String> rest(String method, String path) throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(HttpRequest.newBuilder(
                    URI.create("http://localhost:" + restPort + path))
                    .method(method, HttpRequest.BodyPublishers.noBody()).build(),
                    HttpResponse.BodyHandlers.ofString());
        }
    }

    private JsonNode tool(String name) throws Exception {
        for (ServerAdapter adapter : capability.getServerAdapters()) {
            if (adapter instanceof McpServerAdapter mcp) {
                ObjectNode request = (ObjectNode) JSON.readTree("""
                        {"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"%s",
                         "arguments":{},"_meta":{
                          "io.modelcontextprotocol/protocolVersion":"%s",
                          "io.modelcontextprotocol/clientCapabilities":{}}}}
                        """.formatted(name, ProtocolDispatcher.MCP_PROTOCOL_VERSION));
                return new ProtocolDispatcher(mcp).dispatch(request).responseBody()
                        .path("result");
            }
        }
        throw new IllegalStateException("No MCP adapter");
    }

    @Test
    void aRestCallerShouldGetTheAnswerOfTheAttemptThatSucceeds() throws Exception {
        answers.addAll(List.of(503, 429));
        startHttp(RETRY);

        HttpResponse<String> response = rest("GET", "/slots");

        assertEquals(200, response.statusCode(), response.body());
        assertEquals("{\"answer\":3}", response.body());
    }

    @Test
    void aRestCallerShouldGetTodaysErrorOnceAttemptsRunOut() throws Exception {
        answers.addAll(List.of(503, 502, 504, 200));
        startHttp(RETRY);

        assertEquals(502, rest("GET", "/slots").statusCode());
        assertEquals(3, received.size());
    }

    @Test
    void anMcpCallerShouldGetTheLastAnswer() throws Exception {
        answers.addAll(List.of(503, 502, 504));
        startHttp(RETRY);

        JsonNode result = tool("find");

        assertTrue(result.path("isError").asBoolean(false), result.toString());
        assertEquals("{\"answer\":3}",
                result.path("content").path(0).path("text").asString());
    }

    @Test
    void aCallStepShouldBeRetried() throws Exception {
        answers.add(503);
        startHttp(RETRY);

        JsonNode result = tool("find-in-steps");

        assertFalse(result.path("isError").asBoolean(false), result.toString());
        assertEquals(2, received.size());
    }

    @Test
    void aPostShouldNeverBeSentTwice() throws Exception {
        answers.add(503);
        startHttp(RETRY);

        assertEquals(502, rest("POST", "/slots").statusCode());
        assertEquals(List.of("POST /slots"), received);
    }

    @Test
    void aPostDeclaredIdempotentShouldBeRetried() throws Exception {
        answers.add(503);
        startHttp(RETRY);

        assertEquals(200, rest("PUT", "/slots").statusCode());
        assertEquals(List.of("POST /slots", "POST /slots"), received);
    }

    @Test
    void aDeleteDeclaredNotIdempotentShouldNotBeRetried() throws Exception {
        answers.add(503);
        startHttp(RETRY);

        assertEquals(502, rest("DELETE", "/slots").statusCode());
        assertEquals(1, received.size());
    }

    @Test
    void aRetryAfterPastTheLimitShouldAnswerAtOnce() throws Exception {
        answers.add(429);
        comeBackInAnHour = true;
        startHttp(RETRY);

        assertEquals(502, rest("GET", "/slots").statusCode());
        assertEquals(1, received.size());
    }

    @Test
    void anAdapterWithoutRetryShouldSendOnce() throws Exception {
        answers.add(503);
        startHttp("inputParameters: {}");

        assertEquals(502, rest("GET", "/slots").statusCode());
        assertEquals(1, received.size());
    }

    @Test
    void forwardModeShouldNotRetry() throws Exception {
        answers.add(503);
        startHttp(RETRY);

        assertEquals(503, rest("GET", "/raw/slots").statusCode());
        assertEquals(1, received.size());
    }

    @Test
    void aTokenRenewalShouldNotCountAsAnAttempt() throws Exception {
        answers.addAll(List.of(503, 401, 503, 200));
        startHttp(retryWithOAuth2());

        // Attempt 1: 503. Attempt 2: 401, renewed, 503. Attempt 3: 200.
        assertEquals(200, rest("GET", "/slots").statusCode());
        assertEquals(4, received.size());
        assertEquals(2, tokens.get());
    }

    @Test
    void anOAuth2CallShouldSendItsBodyOnEveryAttempt() throws Exception {
        answers.addAll(List.of(503, 200));
        startHttp(retryWithOAuth2());

        assertEquals(200, rest("PUT", "/slots").statusCode());

        String body = " {\"note\":\"sent every time\"}";
        assertEquals(List.of("Bearer tok-1" + body, "Bearer tok-1" + body), sent);
        assertEquals(List.of("POST /slots", "POST /slots"), received);
        assertEquals(1, tokens.get());
    }

    @Test
    void aTokenRenewalInsideARetriedAttemptShouldSendTheBodyAgain() throws Exception {
        answers.addAll(List.of(503, 401, 503, 200));
        startHttp(retryWithOAuth2());

        // Attempt 1: 503. Attempt 2: 401, renewed, 503. Attempt 3: 200.
        assertEquals(200, rest("PUT", "/slots").statusCode());

        String body = " {\"note\":\"sent every time\"}";
        assertEquals(List.of("Bearer tok-1" + body, "Bearer tok-1" + body,
                "Bearer tok-2" + body, "Bearer tok-2" + body), sent);
        assertEquals(4, received.size(), received.toString());
        assertEquals(2, tokens.get());
    }

    private String retryWithOAuth2() {
        return RETRY + "\n" + """
                authentication:
                  type: oauth2
                  grant: clientCredentials
                  tokenEndpoint: "http://localhost:%d/token"
                  clientId: aria-client
                  clientSecret: aria-secret""".formatted(upstreamPort).indent(6)
                .stripTrailing();
    }

    @Test
    void anOasAdapterShouldRetryByTheMethodOfItsDocument() throws Exception {
        startOas();
        answers.addAll(List.of(503, 200, 503));

        assertEquals(200, rest("GET", "/slots").statusCode());
        assertEquals(502, rest("POST", "/slots").statusCode());
        assertEquals(List.of("GET /slots", "GET /slots", "POST /slots"), received);
    }

    @Test
    void anOasOperationShouldSayWhetherItIsIdempotent() throws Exception {
        startOas();
        answers.addAll(List.of(503, 200, 503));

        assertEquals(200, rest("PUT", "/slots").statusCode());
        assertEquals(502, rest("DELETE", "/slots").statusCode());
        assertEquals(List.of("POST /slots", "POST /slots", "DELETE /slots"), received);
    }

    private void startOas() throws Exception {
        Files.writeString(directory.resolve("aria.yaml"), """
                openapi: 3.0.3
                info: { title: Aria, version: "1" }
                paths:
                  /slots:
                    get: { operationId: find, responses: { "200": { description: ok } } }
                    post: { operationId: book, responses: { "200": { description: ok } } }
                    delete: { operationId: cancel, responses: { "200": { description: ok } } }
                """);
        start("""
                    - type: oas
                      namespace: aria
                      baseUri: "http://localhost:%d"
                      spec: ./aria.yaml
                      %s
                      operations:
                        find: {}
                        book: {}
                        book-once: { operationId: book, idempotent: true }
                        cancel: { idempotent: false }
                """.formatted(upstreamPort, RETRY));
    }

    @Test
    void aCapabilityShouldNotLoadWithAttemptsOutOfBounds() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> startHttp("resiliency: { retry: { maxAttempts: 50 } }"));

        assertTrue(error.getMessage().contains("maxAttempts"), error.getMessage());
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
