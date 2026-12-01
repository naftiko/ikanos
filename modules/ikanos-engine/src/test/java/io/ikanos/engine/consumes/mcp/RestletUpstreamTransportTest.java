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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Component;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.MediaType;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import org.restlet.representation.StringRepresentation;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.mcp.McpClientSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.utils.TestUtils;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The Restlet MCP client of a consumed adapter ({@code -Dikanos.mcp.client=restlet}, #1256) against
 * an in-process upstream that records what it receives: what the default transport tests check on a
 * stub connector, checked here on the wire.
 */
class RestletUpstreamTransportTest {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final ObjectMapper YAML = IkanosMappers.yaml();

    /** The method and the {@code Authorization} header of each request the upstream received. */
    private final List<String> seen = new CopyOnWriteArrayList<>();

    private Component upstream;
    private int port;
    private McpClientAdapter adapter;
    private String previous;
    /** When set, every request must carry this {@code Authorization}, or it gets a 401. */
    private volatile String requiredAuthorization;

    /** When set, a {@code tools/call} waits here until the others have arrived. */
    private volatile CountDownLatch rendezvous;

    /** How the upstream answers {@code tools/call}: a {@code result} or an {@code error}. */
    private volatile String callAnswer = """
            "result":{"content":[],"structuredContent":{"total":42},"resultType":"complete"}""";

    @BeforeEach
    void startUpstream() throws Exception {
        previous = System.getProperty(McpClientAdapter.CLIENT_PROPERTY);
        System.setProperty(McpClientAdapter.CLIENT_PROPERTY, McpClientAdapter.RESTLET_CLIENT);
        port = TestUtils.freePorts(1)[0];
        upstream = new Component();
        upstream.getServers().add(Protocol.HTTP, port);
        upstream.getDefaultHost().attachDefault(new Restlet() {
            @Override
            public void handle(Request request, Response response) {
                try {
                    JsonNode rpc = JSON.readTree(request.getEntity().getText());
                    String method = rpc.path("method").asString();
                    String authorization = request.getHeaders().getFirstValue("Authorization");
                    seen.add(method + " " + (authorization == null ? "-" : authorization));
                    if (requiredAuthorization != null
                            && !requiredAuthorization.equals(authorization)) {
                        response.setStatus(Status.CLIENT_ERROR_UNAUTHORIZED);
                        return;
                    }
                    CountDownLatch waiting = rendezvous;
                    if (waiting != null && "tools/call".equals(method)) {
                        waiting.countDown();
                        waiting.await(5, TimeUnit.SECONDS);
                    }
                    String body = switch (method) {
                        case "server/discover" -> """
                                "result":{"supportedVersions":["2026-07-28"],"capabilities":\
                                {"tools":{}},"serverInfo":{"name":"up","version":"1"},\
                                "resultType":"complete","ttlMs":0,"cacheScope":"private"}""";
                        case "tools/list" -> """
                                "result":{"tools":[{"name":"get-invoice","inputSchema":\
                                {"type":"object","properties":{"invoice-id":{"type":"string"}},\
                                "required":["invoice-id"]}}],"resultType":"complete","ttlMs":0,\
                                "cacheScope":"private"}""";
                        default -> callAnswer;
                    };
                    response.setEntity(new StringRepresentation("{\"jsonrpc\":\"2.0\",\"id\":"
                            + rpc.path("id") + "," + body + "}", MediaType.APPLICATION_JSON));
                } catch (Exception e) {
                    response.setStatus(Status.SERVER_ERROR_INTERNAL, e);
                }
            }
        });
        upstream.start();
        adapter = new McpClientAdapter(null, spec(port));
        adapter.start();
    }

    @AfterEach
    void stopUpstream() throws Exception {
        adapter.stop();
        upstream.stop();
        if (previous == null) {
            System.clearProperty(McpClientAdapter.CLIENT_PROPERTY);
        } else {
            System.setProperty(McpClientAdapter.CLIENT_PROPERTY, previous);
        }
    }

    private static McpClientSpec spec(int port) throws Exception {
        return spec(port, "{{token}}");
    }

    private static McpClientSpec spec(int port, String token) throws Exception {
        return (McpClientSpec) YAML.readValue("""
                type: mcp
                namespace: billing
                endpoint: http://localhost:%d/mcp
                authentication:
                  type: bearer
                  token: "%s"
                discovery: off
                tools:
                  get-invoice:
                    description: Retrieve one invoice
                    hints: { readOnly: true }
                    inputParameters:
                      invoice-id: { type: string, description: Invoice, required: true }
                      token: { type: string, description: Token }
                    outputParameters:
                      total: { type: number, value: $.total }
                """.formatted(port, token), ClientSpec.class);
    }

    private List<String> calls() {
        return seen.stream().filter(line -> line.startsWith("tools/call")).toList();
    }

    /** Each call carries the credential rendered from its own parameters, whichever thread sends. */
    @Test
    void callShouldCarryTheCredentialRenderedFromItsOwnParameters() throws Exception {
        adapter.prepare("get-invoice", Map.of("invoice-id", "1", "token", "alice")).invoke();
        adapter.prepare("get-invoice", Map.of("invoice-id", "2", "token", "bob")).invoke();

        assertEquals(List.of("tools/call Bearer alice", "tools/call Bearer bob"), calls());
    }

    /** {@code tools/list} has no call parameters: a credential only a call fills is left out. */
    /** TODO(Restlet M4, #1269): holds without {@code repeatable} once Restlet sends #1777's entity. */
    @Test
    void callShouldBeSignedWithAwsSigV4WhichHashesTheBody() throws Exception {
        adapter.stop();
        adapter = new McpClientAdapter(null, (McpClientSpec) YAML.readValue("""
                type: mcp
                namespace: billing
                endpoint: http://localhost:%d/mcp
                authentication:
                  type: awsSigV4
                  accessKeyId: AKIDEXAMPLE
                  secretAccessKey: wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY
                  region: us-east-1
                  service: execute-api
                discovery: off
                tools:
                  get-invoice:
                    description: Retrieve one invoice
                    hints: { readOnly: true }
                    inputParameters:
                      invoice-id: { type: string, description: Invoice, required: true }
                    outputParameters:
                      total: { type: number, value: $.total }
                """.formatted(port), ClientSpec.class));
        adapter.start();

        adapter.prepare("get-invoice", Map.of("invoice-id", "1")).invoke();

        assertEquals(1, calls().size(), seen.toString());
        assertTrue(calls().getFirst().contains("AWS4-HMAC-SHA256"), calls().getFirst());
    }

    @Test
    void repeatableShouldMakeATransientEntityReadableAgain() throws Exception {
        Request request = new Request(org.restlet.data.Method.POST, "http://localhost/mcp",
                new org.restlet.representation.ByteArrayRepresentation(
                        "{\"a\":1}".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        MediaType.APPLICATION_JSON));

        RestletUpstreamTransport.repeatable(request);

        assertTrue(!request.getEntity().isTransient());
        assertEquals("{\"a\":1}", request.getEntity().getText());
        assertEquals("{\"a\":1}", request.getEntity().getText());
        assertEquals(MediaType.APPLICATION_JSON, request.getEntity().getMediaType());
    }

    @Test
    void listToolsShouldGoWithoutACredentialThatOnlyACallFills() throws Exception {
        List<JsonNode> tools = adapter.listTools();

        assertEquals(1, tools.size());
        assertEquals("get-invoice", tools.getFirst().path("name").asString());
        assertTrue(seen.contains("tools/list -"), seen.toString());
    }

    /** A JSON-RPC error of the upstream fails the call with the adapter's own exception. */
    @Test
    void callShouldFailWhenTheUpstreamAnswersWithAnError() throws Exception {
        callAnswer = """
                "error":{"code":-32602,"message":"Invalid params: nope"}""";

        McpClientException error = assertThrows(McpClientException.class,
                () -> adapter.prepare("get-invoice", Map.of("invoice-id", "1", "token", "t"))
                        .invoke());

        assertTrue(error.getMessage().contains("nope"), error.getMessage());
    }

    /** What the Restlet client does not serve yet fails at once, naming the limit. */
    @Test
    void callShouldFailNamingTheLimitWhenTheMethodIsNotSupportedYet() {
        RestletUpstreamTransport transport = (RestletUpstreamTransport) adapter.transport();

        McpClientException error = assertThrows(McpClientException.class,
                () -> transport.call("tasks/get", "t1", IkanosMappers.json().createObjectNode(),
                        Map.of()));

        assertTrue(error.getMessage().contains("not supported by the Restlet MCP client"),
                error.getMessage());
        assertEquals(0, calls().size());
    }

    /** A tool that may ask questions is refused before anything is sent: not served yet. */
    @Test
    void callShouldFailBeforeSendingWhenTheToolMayElicit() {
        RestletUpstreamTransport transport = (RestletUpstreamTransport) adapter.transport();
        tools.jackson.databind.node.ObjectNode params = IkanosMappers.json().createObjectNode();
        params.put("name", "get-invoice");
        params.putObject("_meta").putObject(McpStreamableHttpTransport.META_CLIENT_CAPABILITIES)
                .putObject("elicitation");

        McpClientException error = assertThrows(McpClientException.class,
                () -> transport.call("tools/call", "get-invoice", params, Map.of()));

        assertTrue(error.getMessage().contains("mayElicit"), error.getMessage());
        assertEquals(0, calls().size());
    }

    /** Calls in flight together each keep the credential of their own parameters. */
    @Test
    void callsShouldKeepTheirOwnCredentialWhenTheyRunTogether() throws Exception {
        rendezvous = new CountDownLatch(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> alice = pool.submit(() -> adapter
                    .prepare("get-invoice", Map.of("invoice-id", "1", "token", "alice")).invoke());
            Future<?> bob = pool.submit(() -> adapter
                    .prepare("get-invoice", Map.of("invoice-id", "2", "token", "bob")).invoke());
            alice.get(10, TimeUnit.SECONDS);
            bob.get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertEquals(List.of("tools/call Bearer alice", "tools/call Bearer bob"),
                calls().stream().sorted().toList());
        assertEquals(0, rendezvous.getCount(), "both calls were in flight at once");
    }

    /** The probe of the start carries a credential the bindings alone can render. */
    @Test
    void startShouldSendAStaticCredentialToTheDiscoveryProbe() throws Exception {
        requiredAuthorization = "Bearer s3cret";
        seen.clear();
        McpClientAdapter authenticated = new McpClientAdapter(null, spec(port, "s3cret"));

        authenticated.start();
        try {
            assertTrue(seen.contains("server/discover Bearer s3cret"), seen.toString());
        } finally {
            authenticated.stop();
        }
    }

    /** A credential only a call fills is not sent to the probe, and the refusal fails the start. */
    @Test
    void startShouldFailWhenTheUpstreamRequiresACredentialOnlyACallFills() throws Exception {
        requiredAuthorization = "Bearer s3cret";
        McpClientAdapter unauthenticated = new McpClientAdapter(null, spec(port));

        assertThrows(RuntimeException.class, unauthenticated::start);
        assertTrue(seen.contains("server/discover -"), seen.toString());
        unauthenticated.stop();
    }

    /** A stopped client refuses calls instead of sending them. */
    @Test
    void callShouldFailWhenTheAdapterIsStopped() throws Exception {
        adapter.stop();

        McpClientException error = assertThrows(McpClientException.class,
                () -> adapter.prepare("get-invoice", Map.of("invoice-id", "1", "token", "t"))
                        .invoke());

        assertTrue(error.getMessage().contains("not started"), error.getMessage());
        assertEquals(0, calls().size());
    }

    /** A call the upstream never answers fails within the time limit of the transport. */
    @Test
    void callShouldFailWhenTheUpstreamAnswersAfterTheTimeLimit() throws Exception {
        org.restlet.Context context = new org.restlet.Context();
        context.getParameters().set("followRedirects", "false");
        org.restlet.Client client = new org.restlet.Client(context, Protocol.HTTP);
        client.start();
        RestletUpstreamTransport transport = new RestletUpstreamTransport(client,
                "http://localhost:" + port + "/mcp", null, Map.of(),
                java.time.Duration.ofMillis(500));
        transport.start();
        rendezvous = new CountDownLatch(2); // never reached by one call: the handler holds it
        try {
            tools.jackson.databind.node.ObjectNode params = IkanosMappers.json().createObjectNode();
            params.put("name", "get-invoice");

            McpClientException error = assertThrows(McpClientException.class,
                    () -> transport.call("tools/call", "get-invoice", params, Map.of()));

            assertTrue(error.getMessage().contains("tools/call failed"), error.getMessage());
        } finally {
            rendezvous.countDown();
            rendezvous.countDown();
            transport.stop();
            client.stop();
        }
    }
}
