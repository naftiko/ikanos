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
 * The Restlet MCP client of a consumed adapter (#1256) against an in-process upstream that records
 * what it receives, checked on the wire.
 */
class RestletUpstreamTransportTest {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final ObjectMapper YAML = IkanosMappers.yaml();

    /** The method and the {@code Authorization} header of each request the upstream received. */
    private final List<String> seen = new CopyOnWriteArrayList<>();

    private Component upstream;
    private int port;
    private McpClientAdapter adapter;
    /** When set, every request must carry this {@code Authorization}, or it gets a 401. */
    private volatile String requiredAuthorization;

    /** The {@code traceparent} header and {@code _meta} entry of each {@code tools/call}. */
    private final List<String> traceHeaders = new CopyOnWriteArrayList<>();
    private final List<String> traceMeta = new CopyOnWriteArrayList<>();

    /** Whether the upstream answers {@code tools/call} as an event stream. */
    private volatile boolean eventStream;

    /** When set, a {@code tools/call} waits here until the others have arrived. */
    private volatile CountDownLatch rendezvous;

    /** The {@code params} of the last {@code tools/call} the upstream received. */
    private volatile JsonNode lastCall;

    /** The {@code params} of the last {@code tasks/*} request the upstream received. */
    private volatile JsonNode lastTaskRequest;

    /** When set, how the upstream answers {@code tasks/get}, instead of a completed task. */
    private volatile String taskAnswer;

    private static final String TASK = """
            "taskId":"t1","status":"working","createdAt":"2026-01-01T00:00:00Z",\
            "lastUpdatedAt":"2026-01-01T00:00:00Z","ttlMs":60000,"pollIntervalMs":250""";

    /** When set, how the upstream answers {@code tools/list}, instead of its one tool. */
    private volatile String listAnswer;

    /**
     * When set, the {@code Mcp-Param-*} header a {@code tools/call} must carry, or it is refused
     * with {@code HeaderMismatch} ({@code -32020}), as a tool that mirrors an argument requires.
     */
    private volatile String requiredParamHeader;

    /** How the upstream answers {@code tools/call}: a {@code result} or an {@code error}. */
    private volatile String callAnswer = """
            "result":{"content":[],"structuredContent":{"total":42},"resultType":"complete"}""";

    @BeforeEach
    void startUpstream() throws Exception {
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
                    if ("tools/call".equals(method)) {
                        traceHeaders.add(String.valueOf(
                                request.getHeaders().getFirstValue("traceparent")));
                        traceMeta.add(rpc.path("params").path("_meta").path("traceparent")
                                .asString("null"));
                    }
                    if (requiredAuthorization != null
                            && !requiredAuthorization.equals(authorization)) {
                        response.setStatus(Status.CLIENT_ERROR_UNAUTHORIZED);
                        return;
                    }
                    if ("tools/call".equals(method)) {
                        lastCall = rpc.path("params");
                    } else if (method.startsWith("tasks/")) {
                        lastTaskRequest = rpc.path("params");
                    }
                    String paramHeader = requiredParamHeader;
                    if (paramHeader != null && "tools/call".equals(method)
                            && request.getHeaders().getFirstValue(paramHeader, true) == null) {
                        response.setStatus(Status.CLIENT_ERROR_BAD_REQUEST);
                        response.setEntity(new StringRepresentation("{\"jsonrpc\":\"2.0\",\"id\":"
                                + rpc.path("id") + ",\"error\":{\"code\":-32020,\"message\":"
                                + "\"Missing " + paramHeader + "\"}}", MediaType.APPLICATION_JSON));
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
                        case "tools/list" -> listAnswer != null ? listAnswer : """
                                "result":{"tools":[{"name":"get-invoice","inputSchema":\
                                {"type":"object","properties":{"invoice-id":{"type":"string"}},\
                                "required":["invoice-id"]}}],"resultType":"complete","ttlMs":0,\
                                "cacheScope":"private"}""";
                        case "tasks/get" -> taskAnswer != null ? taskAnswer : """
                                "result":{"taskId":"t1","status":"completed","createdAt":\
                                "2026-01-01T00:00:00Z","lastUpdatedAt":"2026-01-01T00:00:01Z",\
                                "ttlMs":60000,"result":{"content":[],"structuredContent":\
                                {"total":42},"resultType":"complete"},"resultType":"complete"}""";
                        case "tasks/update", "tasks/cancel" -> """
                                "result":{"resultType":"complete"}""";
                        default -> callAnswer;
                    };
                    String message = "{\"jsonrpc\":\"2.0\",\"id\":" + rpc.path("id") + ","
                            + body + "}";
                    if (eventStream && "tools/call".equals(method)) {
                        // A progress notification first, when the call asked for progress
                        JsonNode token = rpc.path("params").path("_meta").path("progressToken");
                        String progress = token.isMissingNode() ? "" : "event: message\ndata: "
                                + "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\","
                                + "\"params\":{\"progressToken\":" + token + ",\"progress\":1,"
                                + "\"total\":4,\"message\":\"quarter\"}}\n\n";
                        response.setEntity(new StringRepresentation(progress
                                + "event: message\ndata: " + message + "\n\n",
                                MediaType.TEXT_EVENT_STREAM));
                    } else {
                        response.setEntity(new StringRepresentation(message,
                                MediaType.APPLICATION_JSON));
                    }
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

    /**
     * The AWS Signature Version 4 signer hashes the body, so it needs one it can read again, as
     * the Restlet MCP client sends since restlet-framework-java#1777.
     */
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

    /** {@code tools/list} has no call parameters: a credential only a call fills is left out. */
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
                () -> transport.call("completion/complete", "r1", IkanosMappers.json().createObjectNode(),
                        Map.of()));

        assertTrue(error.getMessage().contains("not supported by the Restlet MCP client"),
                error.getMessage());
        assertEquals(0, calls().size());
    }

    /**
     * A round of a tool that may ask questions declares the {@code elicitation} capability, carries
     * the upstream's {@code requestState} and the answers, and gets the next question back as it
     * is: Ikanos drives the rounds.
     */
    @Test
    void callShouldDeclareElicitationAndCarryTheStateAndAnswersOfARound() {
        callAnswer = """
                "result":{"resultType":"input_required","requestState":"r2","inputRequests":                {"confirm":{"method":"elicitation/create","params":{"message":"Sure?",                "requestedSchema":{"type":"object","properties":{}}}}}}""";
        RestletUpstreamTransport transport = (RestletUpstreamTransport) adapter.transport();
        tools.jackson.databind.node.ObjectNode params = IkanosMappers.json().createObjectNode();
        params.put("name", "get-invoice");
        params.putObject("_meta").putObject(RestletUpstreamTransport.META_CLIENT_CAPABILITIES)
                .putObject("elicitation");
        params.put("requestState", "r1");
        params.putObject("inputResponses").putObject("first").put("action", "accept")
                .putObject("content");

        JsonNode result =
                transport.call("tools/call", "get-invoice", params, Map.of("token", "t"));

        assertEquals("input_required", result.path("resultType").asString());
        assertEquals("r2", result.path("requestState").asString());
        assertEquals("elicitation/create",
                result.path("inputRequests").path("confirm").path("method").asString());
        assertEquals("r1", lastCall.path("requestState").asString());
        assertEquals("accept",
                lastCall.path("inputResponses").path("first").path("action").asString());
        assertTrue(lastCall.path("_meta")
                .path(RestletUpstreamTransport.META_CLIENT_CAPABILITIES).has("elicitation"),
                lastCall.toString());
    }

    /** A tool that may not ask does not declare the capability to the upstream. */
    @Test
    void callShouldNotDeclareElicitationWhenTheToolMayNotAsk() throws Exception {
        adapter.prepare("get-invoice", Map.of("invoice-id", "1", "token", "t")).invoke();

        assertFalse(lastCall.path("_meta")
                .path(RestletUpstreamTransport.META_CLIENT_CAPABILITIES).has("elicitation"),
                lastCall.toString());
    }

    /** A journaled call declares the tasks extension and gets the task back for Ikanos to poll. */
    @Test
    void callShouldReturnTheTaskTheUpstreamStartsWhenItDeclaresTheTasksExtension() {
        callAnswer = "\"result\":{\"resultType\":\"task\"," + TASK + "}";
        RestletUpstreamTransport transport = (RestletUpstreamTransport) adapter.transport();
        tools.jackson.databind.node.ObjectNode params = IkanosMappers.json().createObjectNode();
        params.put("name", "get-invoice");
        params.putObject("_meta").putObject(RestletUpstreamTransport.META_CLIENT_CAPABILITIES)
                .putObject("extensions").putObject("io.modelcontextprotocol/tasks");

        JsonNode result =
                transport.call("tools/call", "get-invoice", params, Map.of("token", "t"));

        assertEquals("task", result.path("resultType").asString());
        assertEquals("t1", result.path("taskId").asString());
        assertEquals("working", result.path("status").asString());
        assertEquals(250, result.path("pollIntervalMs").asInt());
        JsonNode capabilities =
                lastCall.path("_meta").path(RestletUpstreamTransport.META_CLIENT_CAPABILITIES);
        assertTrue(capabilities.path("extensions").has("io.modelcontextprotocol/tasks"),
                lastCall.toString());
        assertFalse(capabilities.has("elicitation"), "no question was declared");
    }

    /** A journaled call that may ask declares the questions as well, and the upstream gets both. */
    @Test
    void callShouldDeclareBothWhenAJournaledToolMayAsk() {
        callAnswer = "\"result\":{\"resultType\":\"task\"," + TASK + "}";
        RestletUpstreamTransport transport = (RestletUpstreamTransport) adapter.transport();
        tools.jackson.databind.node.ObjectNode params = IkanosMappers.json().createObjectNode();
        params.put("name", "get-invoice");
        tools.jackson.databind.node.ObjectNode capabilities = params.putObject("_meta")
                .putObject(RestletUpstreamTransport.META_CLIENT_CAPABILITIES);
        capabilities.putObject("elicitation");
        capabilities.putObject("extensions").putObject("io.modelcontextprotocol/tasks");

        transport.call("tools/call", "get-invoice", params, Map.of("token", "t"));

        JsonNode declared =
                lastCall.path("_meta").path(RestletUpstreamTransport.META_CLIENT_CAPABILITIES);
        assertTrue(declared.has("elicitation"), lastCall.toString());
        assertTrue(declared.path("extensions").has("io.modelcontextprotocol/tasks"),
                lastCall.toString());
    }

    /**
     * A journaled call refused with {@code HeaderMismatch} lists the tools again and is sent once
     * more with the headers the new definition asks for: the definition kept from an earlier call
     * may predate an {@code x-mcp-header} annotation the upstream added since.
     */
    @Test
    void callShouldListAgainAndRetryWhenAJournaledCallGetsHeaderMismatch() {
        callAnswer = "\"result\":{\"resultType\":\"task\"," + TASK + "}";
        // A listing kept for a minute: the second call reads the definition kept
        listAnswer = """
                "result":{"tools":[{"name":"get-invoice","inputSchema":{"type":"object",\
                "properties":{"invoice-id":{"type":"string"}},"required":["invoice-id"]}}],\
                "resultType":"complete","ttlMs":60000,"cacheScope":"private"}""";
        RestletUpstreamTransport transport = (RestletUpstreamTransport) adapter.transport();
        tools.jackson.databind.node.ObjectNode params = IkanosMappers.json().createObjectNode();
        params.put("name", "get-invoice");
        params.putObject("arguments").put("invoice-id", "inv-7");
        params.putObject("_meta").putObject(RestletUpstreamTransport.META_CLIENT_CAPABILITIES)
                .putObject("extensions").putObject("io.modelcontextprotocol/tasks");
        transport.call("tools/call", "get-invoice", params, Map.of("token", "t"));
        listAnswer = """
                "result":{"tools":[{"name":"get-invoice","inputSchema":{"type":"object",\
                "properties":{"invoice-id":{"type":"string","x-mcp-header":"Invoice"}},\
                "required":["invoice-id"]}}],"resultType":"complete","ttlMs":0,\
                "cacheScope":"private"}""";
        requiredParamHeader = "Mcp-Param-Invoice";

        JsonNode result =
                transport.call("tools/call", "get-invoice", params, Map.of("token", "t"));

        assertEquals("task", result.path("resultType").asString());
        assertEquals(2, seen.stream().filter(line -> line.startsWith("tools/list")).count(),
                "the tools were listed again after the refusal: " + seen);
        assertEquals(3, calls().size(), "the refused call was sent once more: " + seen);
    }

    private JsonNode taskCall(RestletUpstreamTransport transport) {
        tools.jackson.databind.node.ObjectNode params = IkanosMappers.json().createObjectNode();
        params.put("name", "get-invoice");
        params.putObject("arguments").put("invoice-id", "inv-7");
        params.putObject("_meta").putObject(RestletUpstreamTransport.META_CLIENT_CAPABILITIES)
                .putObject("extensions").putObject("io.modelcontextprotocol/tasks");
        return transport.call("tools/call", "get-invoice", params, Map.of("token", "t"));
    }

    private long listings() {
        return seen.stream().filter(line -> line.startsWith("tools/list")).count();
    }

    /** A listing whose {@code ttlMs} is {@code 0} is not kept: each task call lists again. */
    @Test
    void callShouldListAgainWhenTheListingTtlIsZero() {
        callAnswer = "\"result\":{\"resultType\":\"task\"," + TASK + "}";
        RestletUpstreamTransport transport = (RestletUpstreamTransport) adapter.transport();

        taskCall(transport);
        taskCall(transport);

        assertEquals(2, listings(), seen.toString());
        assertFalse(transport.methods().keeps("get-invoice"));
    }

    /** A listing with a {@code ttlMs} is kept that long: the next task call reads it. */
    @Test
    void callShouldReadTheKeptDefinitionWithinTheListingTtl() {
        callAnswer = "\"result\":{\"resultType\":\"task\"," + TASK + "}";
        listAnswer = """
                "result":{"tools":[{"name":"get-invoice","inputSchema":{"type":"object"}}],\
                "resultType":"complete","ttlMs":60000,"cacheScope":"private"}""";
        RestletUpstreamTransport transport = (RestletUpstreamTransport) adapter.transport();

        taskCall(transport);
        taskCall(transport);

        assertEquals(1, listings(), seen.toString());
        assertTrue(transport.methods().keeps("get-invoice"));
    }

    /**
     * Under durability {@code local} or {@code distributed}, the definitions are kept in the store (#1506): another replica, or
     * the next start, reads them there instead of listing the tools again.
     */
    @Test
    void callShouldReadTheDefinitionAnotherReplicaKeptInTheStore() throws Exception {
        callAnswer = "\"result\":{\"resultType\":\"task\"," + TASK + "}";
        listAnswer = """
                "result":{"tools":[{"name":"get-invoice","inputSchema":{"type":"object"}}],\
                "resultType":"complete","ttlMs":60000,"cacheScope":"private"}""";
        io.ikanos.durable.store.Stores stores =
                io.ikanos.durable.store.memory.MemoryStoreProvider.openStores(
                        java.time.Clock.systemUTC());
        javax.crypto.SecretKey key = io.ikanos.engine.exposes.mcp.McpRequestState.randomKey();
        RestletUpstreamTransport podA = ((RestletUpstreamTransport) adapter.transport())
                .keepIn(io.ikanos.engine.execution.ClientState.over(stores.clients(), "billing",
                        key, "pod-a"));
        McpClientAdapter other = new McpClientAdapter(null, spec(port));
        other.start();
        try {
            RestletUpstreamTransport podB = ((RestletUpstreamTransport) other.transport())
                    .keepIn(io.ikanos.engine.execution.ClientState.over(stores.clients(),
                            "billing", key, "pod-b"));

            taskCall(podA);
            // The listing is written off the call path (#1512), as one entry
            awaitStored(stores, "billing", UpstreamMethods.LISTING_KEY);
            taskCall(podB);

            assertEquals(1, listings(), seen.toString());
            assertTrue(podB.methods().keeps("get-invoice"));
        } finally {
            other.stop();
        }
    }

    /**
     * A store that takes no background write, as a PostgreSQL pool of one connection, never holds
     * the listing nor the reads: they stay in memory, and no call waits on the store for them.
     */
    @Test
    void callShouldNotAskAStoreThatTakesNoBackgroundWrite() {
        List<String> asked = new CopyOnWriteArrayList<>();
        io.ikanos.durable.store.ClientStateStore memory =
                io.ikanos.durable.store.memory.MemoryStoreProvider.openStores(
                        java.time.Clock.systemUTC()).clients();
        io.ikanos.durable.store.ClientStateStore store =
                (io.ikanos.durable.store.ClientStateStore) java.lang.reflect.Proxy.newProxyInstance(
                        getClass().getClassLoader(),
                        new Class<?>[] {io.ikanos.durable.store.ClientStateStore.class},
                        (proxy, method, arguments) -> switch (method.getName()) {
                            case "backgroundWrites" -> 0;
                            case "hashCode" -> System.identityHashCode(proxy);
                            case "equals" -> proxy == arguments[0];
                            default -> {
                                asked.add(method.getName() + " " + arguments[1]);
                                yield method.invoke(memory, arguments);
                            }
                        });
        adapter.keepIn(io.ikanos.engine.execution.ClientState.over(store, "billing",
                io.ikanos.engine.exposes.mcp.McpRequestState.randomKey(), "pod-a"));
        listAnswer = """
                "result":{"tools":[{"name":"get-invoice","inputSchema":{"type":"object"}}],\
                "resultType":"complete","ttlMs":60000,"cacheScope":"private"}""";
        callAnswer = "\"result\":{\"resultType\":\"task\"," + TASK + "}";
        RestletUpstreamTransport transport = (RestletUpstreamTransport) adapter.transport();
        taskCall(transport);
        taskCall(transport);
        callAnswer = """
                "result":{"contents":[{"uri":"docs://terms","text":"Net 30"}],\
                "resultType":"complete","ttlMs":60000,"cacheScope":"public"}""";
        for (int i = 0; i < 2; i++) {
            adapter.readResource("terms", IkanosMappers.json().createObjectNode()
                    .put("uri", "docs://terms"), null, Map.of("token", "t"));
        }

        assertEquals(1, listings(), seen.toString());
        assertEquals(1, seen.stream().filter(line -> line.startsWith("resources/read")).count());
        assertTrue(asked.stream().noneMatch(call -> call.contains(UpstreamMethods.LISTING_KEY)
                || call.contains("mcp/resource-read/")), asked.toString());
    }

    /** Waits, up to 5 s, until the store holds the entry {@code key} of {@code namespace}. */
    @org.junit.jupiter.api.Test
    void upstreamStateShouldBeBoundToTheEndpoint() throws Exception {
        // Moved to another upstream under the same namespace: none of the old one's state applies
        String first = new McpClientAdapter(null, spec(18081)).upstreamNamespace();
        String second = new McpClientAdapter(null, spec(18082)).upstreamNamespace();

        assertTrue(first.startsWith("billing/upstream/"), first);
        assertFalse(first.equals(second));
        assertEquals(first, new McpClientAdapter(null, spec(18081)).upstreamNamespace());
        // A query, or a host java.net.URI cannot parse (an underscore), tells them apart too
        assertFalse(upstream("http://localhost:18081/mcp?tenant=a")
                .equals(upstream("http://localhost:18081/mcp?tenant=b")));
        assertFalse(upstream("http://svc_a:8080/mcp").equals(upstream("http://svc_b:9090/mcp")));
        // Another credential at the same endpoint: a rotated one, or another capability's
        assertFalse(new McpClientAdapter(null, spec(18081, "token-a")).upstreamNamespace()
                .equals(new McpClientAdapter(null, spec(18081, "token-b")).upstreamNamespace()));
        // A credential read from a bind namespace: its value counts, not only its name
        McpClientSpec vault = spec(18081, "{{vault.TOKEN}}");
        assertFalse(McpClientAdapter.credentialOf(vault, java.util.Map.of("vault",
                java.util.Map.of("TOKEN", "a"))).equals(McpClientAdapter.credentialOf(vault,
                        java.util.Map.of("vault", java.util.Map.of("TOKEN", "b")))));
    }

    private static String upstream(String endpoint) throws Exception {
        McpClientSpec spec = spec(18081);
        spec.setEndpoint(endpoint);
        return new McpClientAdapter(null, spec).upstreamNamespace();
    }

    static void awaitStored(io.ikanos.durable.store.Stores stores, String namespace, String key)
            throws InterruptedException {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (stores.clients().get(namespace, key).isEmpty()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("no entry " + key + " stored");
            }
            Thread.sleep(10);
        }
    }

    /** A journaled call still refused after the tools are listed again fails, with no loop. */
    @Test
    void callShouldFailWhenAJournaledCallGetsHeaderMismatchAgainAfterTheRetry() {
        callAnswer = "\"result\":{\"resultType\":\"task\"," + TASK + "}";
        requiredParamHeader = "Mcp-Param-Invoice";
        RestletUpstreamTransport transport = (RestletUpstreamTransport) adapter.transport();
        tools.jackson.databind.node.ObjectNode params = IkanosMappers.json().createObjectNode();
        params.put("name", "get-invoice");
        params.putObject("arguments").put("invoice-id", "inv-7");
        params.putObject("_meta").putObject(RestletUpstreamTransport.META_CLIENT_CAPABILITIES)
                .putObject("extensions").putObject("io.modelcontextprotocol/tasks");

        McpClientException error = assertThrows(McpClientException.class,
                () -> transport.call("tools/call", "get-invoice", params, Map.of("token", "t")));

        assertTrue(error.getMessage().contains("Missing Mcp-Param-Invoice"), error.getMessage());
        assertEquals(2, calls().size(), "one retry only: " + seen);
    }

    /** The state of a task is read, answered and cancelled with the credential of each call. */
    @Test
    void callShouldPollUpdateAndCancelAnUpstreamTaskWithItsOwnCredential() {
        RestletUpstreamTransport transport = (RestletUpstreamTransport) adapter.transport();
        tools.jackson.databind.node.ObjectNode params = IkanosMappers.json().createObjectNode();
        params.put("taskId", "t1");

        JsonNode state = transport.call("tasks/get", "t1", params, Map.of("token", "alice"));

        assertEquals("completed", state.path("status").asString());
        assertEquals(42, state.path("result").path("structuredContent").path("total").asInt());
        assertEquals("t1", lastTaskRequest.path("taskId").asString());

        params.putObject("inputResponses").putObject("q1").put("action", "accept");
        transport.call("tasks/update", "t1", params, Map.of("token", "bob"));
        assertEquals("accept",
                lastTaskRequest.path("inputResponses").path("q1").path("action").asString());

        transport.call("tasks/cancel", "t1", params, Map.of("token", "carol"));

        assertTrue(seen.contains("tasks/get Bearer alice"), seen.toString());
        assertTrue(seen.contains("tasks/update Bearer bob"), seen.toString());
        assertTrue(seen.contains("tasks/cancel Bearer carol"), seen.toString());
    }

    /** A failed task is read with its error, for Ikanos to fail the call with it. */
    @Test
    void callShouldReadAFailedTaskWithItsError() {
        taskAnswer = """
                "result":{"taskId":"t1","status":"failed","createdAt":"2026-01-01T00:00:00Z",\
                "lastUpdatedAt":"2026-01-01T00:00:01Z","ttlMs":60000,"error":{"code":-32603,\
                "message":"boom"},"resultType":"complete"}""";
        RestletUpstreamTransport transport = (RestletUpstreamTransport) adapter.transport();
        tools.jackson.databind.node.ObjectNode params = IkanosMappers.json().createObjectNode();
        params.put("taskId", "t1");

        JsonNode state = transport.call("tasks/get", "t1", params, Map.of("token", "t"));

        assertEquals("failed", state.path("status").asString());
        assertEquals("boom", state.path("error").path("message").asString());
    }

    /** A task without a field the extension defines is refused, as documented. */
    @Test
    void callShouldFailWhenTheTaskLacksAFieldTheExtensionDefines() {
        taskAnswer = """
                "result":{"taskId":"t1","status":"working","resultType":"complete"}""";
        RestletUpstreamTransport transport = (RestletUpstreamTransport) adapter.transport();
        tools.jackson.databind.node.ObjectNode params = IkanosMappers.json().createObjectNode();
        params.put("taskId", "t1");

        McpClientException error = assertThrows(McpClientException.class,
                () -> transport.call("tasks/get", "t1", params, Map.of("token", "t")));

        assertTrue(error.getMessage().contains("tasks/get failed"), error.getMessage());
    }

    /** The second client, started for a tool that may ask, stops with the transport. */
    @Test
    void stopShouldStopTheSecondClientAndRefuseToStartAnother() {
        callAnswer = "\"result\":{\"resultType\":\"task\"," + TASK + "}";
        RestletUpstreamTransport transport = (RestletUpstreamTransport) adapter.transport();
        tools.jackson.databind.node.ObjectNode params = IkanosMappers.json().createObjectNode();
        params.put("name", "get-invoice");
        tools.jackson.databind.node.ObjectNode capabilities = params.putObject("_meta")
                .putObject(RestletUpstreamTransport.META_CLIENT_CAPABILITIES);
        capabilities.putObject("elicitation");
        capabilities.putObject("extensions").putObject("io.modelcontextprotocol/tasks");
        transport.call("tools/call", "get-invoice", params, Map.of("token", "t"));
        int discoveries = (int) seen.stream().filter(line -> line.startsWith("server/discover"))
                .count();
        assertEquals(2, discoveries, "the first client and the second were each started");

        transport.stop();

        McpClientException error = assertThrows(McpClientException.class,
                () -> transport.call("tools/call", "get-invoice", params, Map.of("token", "t")));
        assertTrue(error.getMessage().contains("not started"), error.getMessage());
        assertEquals(discoveries, seen.stream()
                .filter(line -> line.startsWith("server/discover")).count(),
                "no client was started again");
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

    /** The probe, sent by the first call, carries a credential the bindings alone render. */
    @Test
    void firstCallShouldSendAStaticCredentialToTheDiscoveryProbe() throws Exception {
        requiredAuthorization = "Bearer s3cret";
        seen.clear();
        McpClientAdapter authenticated = new McpClientAdapter(null, spec(port, "s3cret"));

        authenticated.start();
        try {
            assertTrue(seen.isEmpty(), "discovery off: no request at start " + seen);
            authenticated.prepare("get-invoice", Map.of("invoice-id", "1")).invoke();
            assertTrue(seen.contains("server/discover Bearer s3cret"), seen.toString());
        } finally {
            authenticated.stop();
        }
    }

    /**
     * A credential only a call fills is not sent to the probe: the refusal fails that call, and
     * is not kept, so the next call tries again.
     */
    @Test
    void firstCallShouldFailWhenTheUpstreamRequiresACredentialOnlyACallFills()
            throws Exception {
        requiredAuthorization = "Bearer s3cret";
        McpClientAdapter unauthenticated = new McpClientAdapter(null, spec(port));
        unauthenticated.start();
        try {
            assertThrows(McpClientException.class, () -> unauthenticated
                    .prepare("get-invoice", Map.of("invoice-id", "1", "token", "s3cret"))
                    .invoke());
            assertTrue(seen.contains("server/discover -"), seen.toString());

            requiredAuthorization = null;
            unauthenticated.prepare("get-invoice", Map.of("invoice-id", "1", "token", "s3cret"))
                    .invoke();
            assertTrue(calls().contains("tools/call Bearer s3cret"), seen.toString());
        } finally {
            unauthenticated.stop();
        }
    }

    /**
     * With {@code discovery: off}, an upstream down when the capability starts does not keep it
     * from starting: the first call fails, and a later one succeeds once the upstream is up.
     */
    @Test
    void startShouldNotReachAnUpstreamThatIsDownWithDiscoveryOff() throws Exception {
        upstream.stop();
        McpClientAdapter early = new McpClientAdapter(null, spec(port));

        early.start();
        try {
            assertThrows(McpClientException.class, () -> early
                    .prepare("get-invoice", Map.of("invoice-id", "1", "token", "t")).invoke());

            upstream.start();
            early.prepare("get-invoice", Map.of("invoice-id", "1", "token", "t")).invoke();
            assertEquals(List.of("tools/call Bearer t"), calls());
        } finally {
            early.stop();
        }
    }

    /**
     * A call made while its caller listens for progress asks the upstream for it, and the
     * upstream's notification reaches the caller unscaled, its message prefixed with the
     * namespace.
     */
    @Test
    void callShouldRelayUpstreamProgressToTheCallersListener() throws Exception {
        eventStream = true;
        List<String> relayed = new CopyOnWriteArrayList<>();
        io.ikanos.engine.execution.Progress.Listener listener =
                new io.ikanos.engine.execution.Progress.Listener() {
                    @Override
                    public void progress(long progress, long total, String message) {
                        relayed.add("steps " + progress);
                    }

                    @Override
                    public void relayed(double progress, Double total, String message) {
                        relayed.add(progress + "/" + total + " " + message);
                    }
                };

        io.ikanos.engine.execution.Progress.reportingTo(listener, () -> {
            try {
                return adapter.prepare("get-invoice", Map.of("invoice-id", "1", "token", "t"))
                        .invoke();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });

        assertEquals(List.of("1.0/4.0 billing: quarter"), relayed);
    }

    /** Without a listener, a call asks for no progress. */
    @Test
    void callShouldAskForNoProgressWithoutAListener() throws Exception {
        adapter.prepare("get-invoice", Map.of("invoice-id", "1", "token", "t")).invoke();

        assertTrue(lastCall.path("_meta").path("progressToken").isMissingNode(),
                lastCall.toString());
    }

    /** A result up to the engine's 10 MiB cap passes, as JSON or as an event stream. */
    @Test
    void callShouldAcceptAResultJustUnderTheSizeCap() throws Exception {
        for (boolean stream : new boolean[] {false, true}) {
            eventStream = stream;
            callAnswer = answerOfSize(RestletUpstreamTransport.MAX_MESSAGE_BYTES - 1024);

            adapter.prepare("get-invoice", Map.of("invoice-id", "1", "token", "t")).invoke();
        }
    }

    /** A result past the engine's 10 MiB cap fails the call, as JSON or as an event stream. */
    @Test
    void callShouldFailPastTheSizeCap() throws Exception {
        for (boolean stream : new boolean[] {false, true}) {
            eventStream = stream;
            callAnswer = answerOfSize(RestletUpstreamTransport.MAX_MESSAGE_BYTES + 1024);

            assertThrows(McpClientException.class, () -> adapter
                    .prepare("get-invoice", Map.of("invoice-id", "1", "token", "t")).invoke(),
                    "event stream: " + stream);
        }
    }

    /** A {@code tools/call} result of about {@code bytes} bytes. */
    private static String answerOfSize(int bytes) {
        return "\"result\":{\"content\":[],\"structuredContent\":{\"total\":42,\"padding\":\""
                + "x".repeat(bytes) + "\"},\"resultType\":\"complete\"}";
    }

    /**
     * The caller's trace context reaches the upstream in the {@code traceparent} header and in
     * {@code params._meta}, though Restlet sends the request from its own worker.
     */
    @Test
    void callShouldCarryTheCallersTraceContextInTheHeaderAndTheMeta() throws Exception {
        io.ikanos.engine.observability.TelemetryBootstrap.init(
                io.opentelemetry.sdk.OpenTelemetrySdk.builder()
                        .setTracerProvider(io.ikanos.engine.observability.OtelTestFixtures
                                .tracerProvider(io.opentelemetry.sdk.testing.exporter
                                        .InMemorySpanExporter.create()))
                        .setPropagators(io.ikanos.engine.observability.OtelTestFixtures
                                .w3cPropagators())
                        .build());
        try {
            io.opentelemetry.api.trace.Span span = io.ikanos.engine.observability
                    .TelemetryBootstrap.get().getOpenTelemetry().getTracer("test")
                    .spanBuilder("caller").startSpan();
            String traceId = span.getSpanContext().getTraceId();
            try (io.opentelemetry.context.Scope ignored = span.makeCurrent()) {
                adapter.prepare("get-invoice", Map.of("invoice-id", "1", "token", "t")).invoke();
            } finally {
                span.end();
            }

            assertEquals(1, traceHeaders.size(), traceHeaders.toString());
            assertTrue(traceHeaders.get(0).contains(traceId), traceHeaders.toString());
            assertTrue(traceMeta.get(0).contains(traceId), traceMeta.toString());
        } finally {
            io.ikanos.engine.observability.TelemetryBootstrap.reset();
        }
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
                "http://localhost:" + port + "/mcp", null, Map.of(), null,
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

    /**
     * Calls that come while the first call starts the client share its start: against an upstream
     * that never answers, they fail with it, rather than each running a start of its own after it.
     */
    @Test
    void callsShouldShareTheStartInFlight() throws Exception {
        org.restlet.Context context = new org.restlet.Context();
        context.getParameters().set("followRedirects", "false");
        org.restlet.Client client = new org.restlet.Client(context, Protocol.HTTP);
        client.start();
        List<java.net.Socket> accepted = new CopyOnWriteArrayList<>();
        ExecutorService callers = Executors.newFixedThreadPool(2);
        try (java.net.ServerSocket blackHole = new java.net.ServerSocket(0)) {
            Thread acceptor = Thread.ofVirtual().start(() -> {
                try {
                    while (true) {
                        // Reads nothing and answers nothing
                        accepted.add(blackHole.accept());
                    }
                } catch (java.io.IOException closed) {
                    // the test is over
                }
            });
            RestletUpstreamTransport transport = new RestletUpstreamTransport(client,
                    "http://localhost:" + blackHole.getLocalPort() + "/mcp", null, Map.of(),
                    null, java.time.Duration.ofSeconds(2));
            transport.open();
            tools.jackson.databind.node.ObjectNode params = IkanosMappers.json().createObjectNode();
            params.put("name", "get-invoice");
            try {
                Future<?> first = callers.submit(
                        () -> transport.call("tools/call", "get-invoice", params, Map.of()));
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (accepted.isEmpty() && System.nanoTime() < deadline) {
                    Thread.onSpinWait();
                }
                assertEquals(1, accepted.size(), "the first call's start reached no upstream");
                Future<?> second = callers.submit(
                        () -> transport.call("tools/call", "get-invoice", params, Map.of()));

                for (Future<?> call : List.of(first, second)) {
                    java.util.concurrent.ExecutionException failure = assertThrows(
                            java.util.concurrent.ExecutionException.class,
                            () -> call.get(20, TimeUnit.SECONDS));
                    assertTrue(failure.getCause() instanceof McpClientException,
                            String.valueOf(failure.getCause()));
                }

                assertEquals(1, accepted.size(), "the second call ran a start of its own");
            } finally {
                transport.stop();
                blackHole.close();
                acceptor.join(5000);
                for (java.net.Socket socket : accepted) {
                    socket.close();
                }
            }
        } finally {
            callers.shutdownNow();
            client.stop();
        }
    }
}
