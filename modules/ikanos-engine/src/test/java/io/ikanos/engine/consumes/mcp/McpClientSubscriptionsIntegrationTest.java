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
package io.ikanos.engine.consumes.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Component;
import org.restlet.Context;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.Server;
import org.restlet.data.MediaType;
import org.restlet.data.Status;
import org.restlet.data.Protocol;
import org.restlet.ext.mcp.McpBlocking;
import org.restlet.ext.mcp.McpResource;
import org.restlet.ext.mcp.McpServerAdapter;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.mcp.ProtocolDispatcher;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import io.ikanos.utils.TestUtils;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.feature.McpSyncResource;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import io.modelcontextprotocol.modern.server.feature.ServerChange;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Changes of an upstream MCP server relayed by Ikanos: a stub upstream (Restlet's MCP server
 * adapter) publishes resource updates and list changes, an Ikanos consumer subscribes to one of
 * its resources ({@code subscribe: true}), re-exposes it and one of its tools, and relays their
 * changes to its own {@code subscriptions/listen} streams.
 */
class McpClientSubscriptionsIntegrationTest {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final ObjectMapper YAML = IkanosMappers.lenientYaml();
    private static final String IKANOS = VersionHelper.getSchemaVersion();

    private final HttpClient http = HttpClient.newHttpClient();
    private final ScheduledExecutorService changes = Executors.newSingleThreadScheduledExecutor();
    private final AtomicInteger upstreamReads = new AtomicInteger();
    private Component upstream;
    private Server authorizationServer;
    private int authorizationServerPort;
    private McpServerAdapter stub;
    private Capability consumer;
    private int upstreamPort;
    private int consumerPort;

    @BeforeEach
    void setUp() throws Exception {
        int[] ports = TestUtils.freePorts(3);
        upstreamPort = ports[0];
        consumerPort = ports[1];
        McpJsonMapper mapper = McpJsonDefaults.getMapper();
        stub = new McpServerAdapter(new Context());
        stub.setResourceSubscriptions(true);
        // Public for a minute: the consumer keeps it, until an update drops it
        McpSchema.ReadResourceResult status = mapper.convertValue(Map.of("contents",
                List.of(Map.of("uri", "status://now", "mimeType", "text/plain",
                        "text", "green")), "ttlMs", 60000, "cacheScope", "public"),
                McpSchema.ReadResourceResult.class);
        stub.getResources().add(new McpResource(mapper.convertValue(Map.of("uri",
                "status://now", "name", "now", "mimeType", "text/plain"),
                McpSchema.Resource.class), McpBlocking.resource(McpSyncResource.of(
                        (ctx, request) -> {
                            upstreamReads.incrementAndGet();
                            return McpSyncResponse.result(status);
                        }))));
        McpSchema.CallToolResult pong = mapper.convertValue(Map.of("content",
                List.of(Map.of("type", "text", "text", "pong"))), McpSchema.CallToolResult.class);
        stub.getTools().add(McpBlocking.tool(McpSyncTool.of(mapper.convertValue(Map.of("name",
                "ping", "inputSchema", Map.of("type", "object")), McpSchema.Tool.class),
                (ctx, request) -> McpSyncResponse.result(pong))));
        stub.start();
        startUpstream();
        authorizationServer = new Server(Protocol.HTTP, "127.0.0.1", ports[2]);
        authorizationServer.setNext(new Restlet() {
            @Override
            public void handle(Request request, Response response) {
                String metadata = "{\"issuer\":\"http://127.0.0.1:" + ports[2] + "\","
                        + "\"jwks_uri\":\"http://127.0.0.1:" + ports[2] + "/jwks\"}";
                if ("/.well-known/oauth-authorization-server"
                        .equals(request.getResourceRef().getPath())) {
                    response.setEntity(metadata, MediaType.APPLICATION_JSON);
                } else if ("/jwks".equals(request.getResourceRef().getPath())) {
                    response.setEntity("{\"keys\":[]}", MediaType.APPLICATION_JSON);
                } else {
                    response.setStatus(Status.CLIENT_ERROR_NOT_FOUND);
                }
            }
        });
        authorizationServer.start();
        authorizationServerPort = ports[2];
    }

    /** Serves the stub upstream on its port. */
    private void startUpstream() throws Exception {
        upstream = new Component();
        upstream.getServers().add(Protocol.HTTP, upstreamPort);
        upstream.getDefaultHost().attachDefault(stub);
        upstream.start();
    }

    @AfterEach
    void tearDown() throws Exception {
        changes.shutdownNow();
        if (consumer != null) {
            consumer.stop();
        }
        upstream.stop();
        stub.stop();
        authorizationServer.stop();
        http.close();
    }

    /**
     * Waits until the listen stream of the consumed adapter was acknowledged, whose first
     * acknowledgement drops the reads kept before it.
     */
    private void awaitSubscribed() throws InterruptedException {
        McpClientAdapter adapter = (McpClientAdapter) consumer.getClientAdapters().get(0);
        long deadline = System.currentTimeMillis() + 10_000;
        while (!adapter.subscribedOnce() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertTrue(adapter.subscribedOnce(), "the listen stream was not acknowledged");
    }

    private void startConsumer(String discovery) throws Exception {
        startConsumer(discovery, "", "");
    }

    /**
     * @param security the authentication and authorization of the exposed adapter, at the
     *                 indent of its keys
     * @param more     more exposed resources, at the indent of a resource name
     */
    private void startConsumer(String discovery, String security, String more) throws Exception {
        consumer = new Capability(YAML.readValue("""
                ikanos: "%s"
                capability:
                  consumes:
                    - type: mcp
                      namespace: status
                      description: Status of the vendor
                      endpoint: http://localhost:%d/
                      discovery: %s
                      tools:
                        ping:
                          description: Answers pong
                          hints: { readOnly: true }
                      resources:
                        now:
                          uri: status://now
                          description: The status now
                          subscribe: true
                  exposes:
                    - type: mcp
                      transport: http
                      address: localhost
                      port: %d
                      namespace: watch-mcp
                %s
                      tools:
                        ping:
                          description: Answers pong
                          call: status.ping
                      resources:
                        my-status:
                          title: My status
                          uri: mine://status
                          description: The status, as I see it
                          call: status.now
                %s
                """.formatted(IKANOS, upstreamPort, discovery, consumerPort,
                security.indent(6).stripTrailing(), more.indent(8).stripTrailing()),
                IkanosSpec.class));
        consumer.start();
    }

    /**
     * Opens a {@code subscriptions/listen} stream on the consumer, then has the upstream publish
     * {@code change} every 200 ms until the stream carries a notification {@code method}.
     *
     * @return the acknowledgment, and the first notification {@code method}
     */
    private JsonNode[] listen(ObjectNode notifications, Supplier<ServerChange> change,
            String method) throws Exception {
        return listen(notifications, () -> changes.scheduleAtFixedRate(
                () -> stub.getChanges().broadcast(change.get()), 0, 200, TimeUnit.MILLISECONDS),
                method);
    }

    /**
     * Opens a {@code subscriptions/listen} stream on the consumer, runs {@code trigger} once it is
     * acknowledged, and reads the stream until a notification {@code method}.
     *
     * @return the acknowledgment, and the first notification {@code method}
     */
    private JsonNode[] listen(ObjectNode notifications, Runnable trigger, String method)
            throws Exception {
        ObjectNode params = JSON.createObjectNode();
        params.set("notifications", notifications);
        ObjectNode meta = params.putObject("_meta");
        meta.put("io.modelcontextprotocol/protocolVersion",
                ProtocolDispatcher.MCP_PROTOCOL_VERSION);
        meta.putObject("io.modelcontextprotocol/clientCapabilities");
        ObjectNode body = JSON.createObjectNode().put("jsonrpc", "2.0").put("id", 1)
                .put("method", "subscriptions/listen");
        body.set("params", params);
        HttpRequest request = HttpRequest
                .newBuilder(URI.create("http://localhost:" + consumerPort + "/"))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                .header("Mcp-Method", "subscriptions/listen")
                .timeout(Duration.ofSeconds(30))
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)))
                .build();
        HttpResponse<Stream<String>> response =
                http.send(request, HttpResponse.BodyHandlers.ofLines());
        JsonNode[] seen = new JsonNode[2];
        try (Stream<String> lines = response.body()) {
            Iterator<JsonNode> messages = lines.filter(line -> line.startsWith("data:"))
                    .map(line -> JSON.readTree(line.substring("data:".length()).trim()))
                    .iterator();
            while (messages.hasNext()) {
                JsonNode message = messages.next();
                String received = message.path("method").asString();
                if ("notifications/subscriptions/acknowledged".equals(received)) {
                    seen[0] = message;
                    if (method == null) {
                        return seen;
                    }
                    trigger.run();
                } else if (received.equals(method)) {
                    seen[1] = message;
                    return seen;
                }
            }
        }
        throw new AssertionError("the stream ended before " + method + ": "
                + List.of(seen));
    }

    @Test
    void listenShouldRelayAnUpdateOfTheSubscribedResourceUnderTheExposedUri() throws Exception {
        startConsumer("verify");
        ObjectNode notifications = JSON.createObjectNode();
        notifications.putArray("resourceSubscriptions").add("mine://status");

        JsonNode[] seen = listen(notifications,
                () -> new ServerChange.ResourceUpdated("status://now"),
                "notifications/resources/updated");

        assertEquals("mine://status",
                seen[0].path("params").path("notifications").path("resourceSubscriptions")
                        .path(0).asString(), seen[0].toString());
        assertEquals("mine://status", seen[1].path("params").path("uri").asString(),
                seen[1].toString());
    }

    @Test
    void listenShouldRelayAChangeOfTheToolsListWhenAToolIsReExposed() throws Exception {
        startConsumer("verify");
        ObjectNode notifications = JSON.createObjectNode();
        notifications.put("toolsListChanged", true);

        JsonNode[] seen = listen(notifications, ServerChange.ToolsListChanged::new,
                "notifications/tools/list_changed");

        assertTrue(seen[0].path("params").path("notifications").path("toolsListChanged")
                .asBoolean(), seen[0].toString());
    }

    @Test
    void listenShouldNotHonourWhatIsNotRelayed() throws Exception {
        startConsumer("off");
        ObjectNode notifications = JSON.createObjectNode();
        notifications.putArray("resourceSubscriptions").add("mine://other");
        notifications.put("promptsListChanged", true);

        JsonNode honoured = listen(notifications, () -> { }, null)[0].path("params")
                .path("notifications");

        assertFalse(honoured.has("promptsListChanged"), honoured.toString());
        assertEquals(0, honoured.path("resourceSubscriptions").size(), honoured.toString());
    }

    @Test
    void startShouldOpenTheListenStreamOfTheConsumedServer() throws Exception {
        startConsumer("verify");

        McpClientAdapter status = (McpClientAdapter) consumer.getClientAdapters().get(0);
        UpstreamListener listener = status.listener();

        assertTrue(listener != null && listener.isListening(), "no listener");
        assertTrue(listener.filter().uris().contains("status://now"),
                listener.filter().toString());
        assertTrue(listener.filter().tools(), listener.filter().toString());
        assertFalse(listener.filter().prompts(), listener.filter().toString());

        consumer.stop();
        consumer = null;

        assertFalse(listener.isListening(), "the stop closes the stream");
        assertTrue(status.listener() == null, "the stop forgets the stream");
    }

    private JsonNode read(String uri) throws Exception {
        ObjectNode params = JSON.createObjectNode();
        params.put("uri", uri);
        ObjectNode meta = params.putObject("_meta");
        meta.put("io.modelcontextprotocol/protocolVersion",
                ProtocolDispatcher.MCP_PROTOCOL_VERSION);
        meta.putObject("io.modelcontextprotocol/clientCapabilities");
        ObjectNode body = JSON.createObjectNode().put("jsonrpc", "2.0").put("id", 2)
                .put("method", "resources/read");
        body.set("params", params);
        HttpRequest request = HttpRequest
                .newBuilder(URI.create("http://localhost:" + consumerPort + "/"))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                .header("Mcp-Method", "resources/read")
                .header("Mcp-Name", uri)
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)))
                .build();
        return JSON.readTree(http.send(request, HttpResponse.BodyHandlers.ofString()).body());
    }

    @Test
    void updateShouldDropTheReadKeptOfTheSubscribedResource() throws Exception {
        startConsumer("off");
        awaitSubscribed();
        read("mine://status");
        read("mine://status");
        assertEquals(1, upstreamReads.get(), "the second read is answered from what was kept");
        ObjectNode notifications = JSON.createObjectNode();
        notifications.putArray("resourceSubscriptions").add("mine://status");

        listen(notifications, () -> new ServerChange.ResourceUpdated("status://now"),
                "notifications/resources/updated");
        JsonNode result = read("mine://status").path("result");

        assertEquals("green", result.path("contents").path(0).path("text").asString(),
                result.toString());
        assertEquals(2, upstreamReads.get(), "the update dropped the read kept");
    }

    @Test
    void reconnectShouldRelayAnUpdateOfEverySubscribedResource() throws Exception {
        startConsumer("verify");
        ObjectNode notifications = JSON.createObjectNode();
        notifications.putArray("resourceSubscriptions").add("mine://status");

        // The upstream goes away, ending the stream, and comes back: what changed meanwhile is
        // not known, so the subscribed resource counts as updated
        JsonNode[] seen = listen(notifications, () -> {
            try {
                upstream.getServers().get(0).stop();
                upstream.getServers().get(0).start();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }, "notifications/resources/updated");

        assertEquals("mine://status", seen[1].path("params").path("uri").asString(),
                seen[1].toString());
    }

    @Test
    void listenShouldNotHonourTheUpdatesOfAResourceTheCallerMayNotRead() throws Exception {
        // Anyone may listen and read my-status; secret-status requires a scope
        startConsumer("off", """
                authentication:
                  type: oauth2
                  authorizationServerUri: "http://127.0.0.1:%d"
                  resource: "http://localhost:%d/"
                  scopes: ["status.read"]
                  required: false
                authorization:
                  access: anonymous
                """.formatted(authorizationServerPort, consumerPort), """
                secret-status:
                  title: Secret status
                  uri: mine://secret
                  description: The status, for the holders of a scope
                  call: status.now
                  authorization:
                    scopes: ["status.read"]
                """);
        ObjectNode notifications = JSON.createObjectNode();
        notifications.putArray("resourceSubscriptions").add("mine://status")
                .add("mine://secret");

        JsonNode honoured = listen(notifications, () -> { }, null)[0].path("params")
                .path("notifications").path("resourceSubscriptions");

        assertEquals(1, honoured.size(), honoured.toString());
        assertEquals("mine://status", honoured.path(0).asString(), honoured.toString());
    }

    @Test
    void startShouldNotListenWhenTheCredentialNeedsACall() throws Exception {
        consumer = new Capability(YAML.readValue("""
                ikanos: "%s"
                capability:
                  consumes:
                    - type: mcp
                      namespace: status
                      description: Status of the vendor
                      endpoint: http://localhost:%d/
                      discovery: "off"
                      authentication:
                        type: bearer
                        token: "{{token}}"
                      resources:
                        now:
                          uri: status://now
                          description: The status now
                          subscribe: true
                  exposes:
                    - type: mcp
                      transport: http
                      address: localhost
                      port: %d
                      namespace: watch-mcp
                      resources:
                        my-status:
                          title: My status
                          uri: mine://status
                          description: The status, as I see it
                          call: status.now
                """.formatted(IKANOS, upstreamPort, consumerPort), IkanosSpec.class));
        consumer.start();

        McpClientAdapter status = (McpClientAdapter) consumer.getClientAdapters().get(0);

        assertTrue(status.listener() == null, "a stream without its credential is not opened");
    }
}
