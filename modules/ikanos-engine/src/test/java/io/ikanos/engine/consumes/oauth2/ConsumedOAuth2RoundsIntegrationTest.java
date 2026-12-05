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
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Application;
import org.restlet.Component;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import org.restlet.routing.Router;
import org.restlet.routing.Template;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.ServerAdapter;
import io.ikanos.engine.exposes.mcp.McpServerAdapter;
import io.ikanos.engine.exposes.mcp.ProtocolDispatcher;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * A missing consumed {@code oauth2} token (#260) inside a durable capability whose exposed
 * resource or operation asks a question, so it runs in rounds: MCP {@code resources/read} still
 * reports the missing token, not invalid params, and REST keeps its {@code 503} and
 * {@code Retry-After}.
 */
class ConsumedOAuth2RoundsIntegrationTest {

    private static final String SEALING_KEY = Base64.getEncoder().encodeToString(new byte[16]);

    private final AtomicInteger apiCalls = new AtomicInteger();

    private Component upstream;
    private int upstreamPort;
    private int restPort;
    private Capability capability;
    private String yaml;

    @BeforeEach
    void start() throws Exception {
        upstreamPort = freePort();
        upstream = new Component();
        upstream.getServers().add(Protocol.HTTP, upstreamPort);
        upstream.getDefaultHost().attach(new Application() {
            @Override
            public Restlet createInboundRoot() {
                Router router = new Router(getContext());
                router.setDefaultMatchingMode(Template.MODE_STARTS_WITH);
                router.attach("/oauth2/token", new Restlet() {
                    @Override
                    public void handle(Request request, Response response) {
                        response.setStatus(Status.SERVER_ERROR_SERVICE_UNAVAILABLE);
                    }
                });
                router.attach("/api", new Restlet() {
                    @Override
                    public void handle(Request request, Response response) {
                        apiCalls.incrementAndGet();
                        response.setStatus(Status.SUCCESS_OK);
                    }
                });
                return router;
            }
        });
        upstream.start();

        restPort = freePort();
        String yaml = """
                ikanos: "%s"
                capability:
                  consumes:
                    - type: http
                      namespace: crm
                      baseUri: "http://localhost:%d/api"
                      authentication:
                        type: oauth2
                        grant: clientCredentials
                        tokenEndpoint: "http://localhost:%d/oauth2/token"
                        clientId: crm-client
                        clientSecret: crm-secret
                      resources:
                        notes:
                          path: /notes
                          operations:
                            publish-note:
                              method: POST
                    - type: mcp
                      namespace: billing
                      endpoint: "http://localhost:%d/mcp"
                      discovery: "off"
                      authentication:
                        type: oauth2
                        grant: clientCredentials
                        tokenEndpoint: "http://localhost:%d/oauth2/token"
                        clientId: billing-client
                        clientSecret: billing-secret
                      tools:
                        get-invoice:
                          description: Retrieve one invoice
                          hints: { readOnly: true }
                  exposes:
                    - type: mcp
                      address: localhost
                      port: 0
                      namespace: crm-mcp
                      description: CRM notes.
                      resources:
                        note:
                          uri: crm://notes/latest
                          description: Publish a note, then confirm it.
                          steps:
                            - name: publish
                              type: call
                              what: crm.publish-note
                            - name: confirm
                              type: elicit
                              message: Keep the note?
                              fields:
                                confirmed:
                                  type: boolean
                                  description: Whether the note is kept
                        later:
                          uri: crm://notes/later
                          description: Confirm, then publish a note.
                          steps:
                            - name: confirm
                              type: elicit
                              message: Publish the note?
                              fields:
                                confirmed:
                                  type: boolean
                                  description: Whether the note is published
                            - name: publish
                              type: call
                              what: crm.publish-note
                        invoice-later:
                          uri: billing://invoices/later
                          description: Confirm, then read an invoice from the billing MCP server.
                          steps:
                            - name: confirm
                              type: elicit
                              message: Read the invoice?
                              fields:
                                confirmed:
                                  type: boolean
                                  description: Whether the invoice is read
                            - name: fetch
                              type: call
                              what: billing.get-invoice
                    - type: rest
                      address: localhost
                      port: %d
                      namespace: crm-rest
                      resources:
                        - path: /notes
                          operations:
                            - method: POST
                              name: publish-note
                              steps:
                                - name: publish
                                  type: call
                                  what: crm.publish-note
                                - name: confirm
                                  type: elicit
                                  message: Keep the note?
                                  fields:
                                    confirmed:
                                      type: boolean
                                      description: Whether the note is kept
                        - path: /notes/later
                          operations:
                            - method: POST
                              name: publish-later
                              steps:
                                - name: confirm
                                  type: elicit
                                  message: Publish the note?
                                  fields:
                                    confirmed:
                                      type: boolean
                                      description: Whether the note is published
                                - name: publish
                                  type: call
                                  what: crm.publish-note
                    - type: control
                      address: localhost
                      port: 0
                      durability:
                        mode: memory
                        sealingKey: "%s"
                """.formatted(VersionHelper.getSchemaVersion(), upstreamPort, upstreamPort,
                upstreamPort, upstreamPort, restPort, SEALING_KEY);
        this.yaml = yaml;
        capability = new Capability(IkanosMappers.yaml().readValue(yaml, IkanosSpec.class));
        capability.start();
    }

    /** The capability of {@link #start()}, but no durability: answers replay from the start. */
    private void restartWithoutDurability() throws Exception {
        capability.stop();
        int control = yaml.lastIndexOf('\n', yaml.indexOf("- type: control"));
        String none = yaml.substring(0, control + 1);
        restPort = freePort();
        none = none.replaceFirst("port: [0-9]+(\\s+namespace: crm-rest)",
                "port: " + restPort + "$1");
        capability = new Capability(IkanosMappers.yaml().readValue(none, IkanosSpec.class));
        capability.start();
    }

    @AfterEach
    void stop() throws Exception {
        if (capability != null) {
            capability.stop();
        }
        upstream.stop();
    }

    @Test
    void mcpResourceInRoundsShouldReportTheMissingToken() {
        McpServerAdapter mcp = null;
        for (ServerAdapter adapter : capability.getServerAdapters()) {
            if (adapter instanceof McpServerAdapter found) {
                mcp = found;
            }
        }
        ObjectNode request = IkanosMappers.json().createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", 1);
        request.put("method", "resources/read");
        ObjectNode params = request.putObject("params");
        params.put("uri", "crm://notes/latest");
        ObjectNode meta = params.putObject("_meta");
        meta.putIfAbsent("io.modelcontextprotocol/clientCapabilities", meta.objectNode());
        meta.put("io.modelcontextprotocol/protocolVersion",
                ProtocolDispatcher.MCP_PROTOCOL_VERSION);
        meta.putObject("io.modelcontextprotocol/clientCapabilities").putObject("elicitation");

        JsonNode response = new ProtocolDispatcher(mcp).dispatch(request).responseBody();

        assertEquals(-32603, response.path("error").path("code").asInt(), response.toString());
        String message = response.path("error").path("message").asString();
        assertTrue(message.contains("Could not get an access token for 'crm'"), message);
        assertEquals(0, apiCalls.get());
    }

    @Test
    void restOperationInRoundsShouldKeepItsRetryAfter() throws Exception {
        HttpResponse<String> response = HttpClient.newHttpClient().send(HttpRequest
                .newBuilder(URI.create("http://localhost:" + restPort + "/notes"))
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .header("Content-Type", "application/json").build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(503, response.statusCode(), response.body());
        assertTrue(response.headers().firstValue("Retry-After").isPresent(),
                response.headers().map().toString());
        assertEquals(0, apiCalls.get());
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static final String ACCEPT = "{\"steps/confirm\":{\"action\":\"accept\","
            + "\"content\":{\"confirmed\":true}}}";

    private McpServerAdapter mcp() {
        for (ServerAdapter adapter : capability.getServerAdapters()) {
            if (adapter instanceof McpServerAdapter found) {
                return found;
            }
        }
        throw new IllegalStateException("No MCP adapter");
    }

    private JsonNode read(String uri, String requestState) throws Exception {
        ObjectNode request = IkanosMappers.json().createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", 1);
        request.put("method", "resources/read");
        ObjectNode params = request.putObject("params");
        params.put("uri", uri);
        if (requestState != null) {
            params.put("requestState", requestState);
            params.set("inputResponses", IkanosMappers.json().readTree(ACCEPT));
        }
        ObjectNode meta = params.putObject("_meta");
        meta.putIfAbsent("io.modelcontextprotocol/clientCapabilities", meta.objectNode());
        meta.put("io.modelcontextprotocol/protocolVersion",
                ProtocolDispatcher.MCP_PROTOCOL_VERSION);
        meta.putObject("io.modelcontextprotocol/clientCapabilities").putObject("elicitation");
        return new ProtocolDispatcher(mcp()).dispatch(request).responseBody();
    }

    @Test
    void mcpResourceShouldReportTheMissingTokenInALaterRoundAndOnItsRetry() throws Exception {
        JsonNode asked = read("crm://notes/later", null).path("result");
        assertEquals("input_required", asked.path("resultType").asString(), asked.toString());
        String state = asked.path("requestState").asString();

        for (int attempt = 0; attempt < 2; attempt++) {
            JsonNode response = read("crm://notes/later", state);
            assertEquals(-32603, response.path("error").path("code").asInt(),
                    "attempt " + attempt + ": " + response);
            String message = response.path("error").path("message").asString();
            assertTrue(message.contains("Could not get an access token for 'crm'"), message);
        }
        assertEquals(0, apiCalls.get());
    }

    private HttpResponse<String> post(String path, String body) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest
                .newBuilder(URI.create("http://localhost:" + restPort + path))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .header("Content-Type", "application/json").build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void restOperationShouldAnswer503InALaterRoundThenGoneOnItsRetry() throws Exception {
        HttpResponse<String> asked = post("/notes/later", "{}");
        assertEquals(202, asked.statusCode(), asked.body());
        String location = URI.create(asked.headers().firstValue("Location").orElseThrow())
                .getPath();
        String answer = "{\"inputResponses\":" + ACCEPT + "}";

        HttpResponse<String> failed = post(location, answer);
        assertEquals(503, failed.statusCode(), failed.body());
        assertTrue(failed.headers().firstValue("Retry-After").isPresent(),
                failed.headers().map().toString());

        HttpResponse<String> retried = post(location, answer);
        assertEquals(410, retried.statusCode(), "A failed round is not replayed as a 503: "
                + retried.body());
        assertEquals(0, apiCalls.get());
    }

    @Test
    void restOperationWithoutDurabilityShouldAnswer503InALaterRoundAndOnItsRetry()
            throws Exception {
        restartWithoutDurability();
        HttpResponse<String> asked = post("/notes/later", "{}");
        assertEquals(202, asked.statusCode(), asked.body());
        String location = URI.create(asked.headers().firstValue("Location").orElseThrow())
                .getPath();
        String answer = "{\"inputResponses\":" + ACCEPT + "}";

        for (int attempt = 0; attempt < 2; attempt++) {
            HttpResponse<String> failed = post(location, answer);
            assertEquals(503, failed.statusCode(), "attempt " + attempt + ": " + failed.body());
            assertTrue(failed.headers().firstValue("Retry-After").isPresent(),
                    failed.headers().map().toString());
        }
        assertEquals(0, apiCalls.get());
    }

    @Test
    void mcpResourceCallingAConsumedMcpAdapterShouldReportTheMissingTokenOnARetriedRound()
            throws Exception {
        JsonNode asked = read("billing://invoices/later", null).path("result");
        assertEquals("input_required", asked.path("resultType").asString(), asked.toString());
        String state = asked.path("requestState").asString();

        for (int attempt = 0; attempt < 2; attempt++) {
            JsonNode response = read("billing://invoices/later", state);
            assertEquals(-32603, response.path("error").path("code").asInt(),
                    "attempt " + attempt + ": " + response);
            String message = response.path("error").path("message").asString();
            assertTrue(message.contains("Could not get an access token for 'billing'"),
                    "attempt " + attempt + ": " + message);
        }
    }
}
