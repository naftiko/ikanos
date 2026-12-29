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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Client;
import org.restlet.Component;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.data.Form;
import org.restlet.Restlet;
import org.restlet.data.MediaType;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import org.restlet.ext.mcp.McpProtocol;
import org.restlet.representation.StringRepresentation;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import io.ikanos.Capability;
import io.ikanos.durable.ExecutionId;
import io.ikanos.durable.core.JournaledRunner;
import io.ikanos.durable.store.memory.MemoryStoreProvider;
import io.ikanos.engine.execution.DurableScope;
import io.ikanos.engine.execution.JsonPayloadCodec;
import io.ikanos.engine.consumes.ConsumedOperationView;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.engine.consumes.oauth2.TokenUnavailableException;
import io.ikanos.validation.CallerRoot;
import io.ikanos.engine.util.Resolver;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.mcp.McpClientSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import io.ikanos.utils.TestUtils;

/**
 * Unit tests for {@link McpClientAdapter}: request arguments, response body selection, error
 * mapping, discovery and output validation, on Restlet's MCP client against an in-process scripted
 * upstream. The wire of the transport itself is checked in {@link RestletUpstreamTransportTest}.
 */
class McpClientAdapterTest {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final ObjectMapper YAML = IkanosMappers.yaml();
    private static final String LITERAL_ENDPOINT = "https://billing.example.com/mcp";
    private static final String COMPLETE = "\"resultType\":\"complete\"";

    /** One request the upstream received. */
    record Seen(String method, String authorization, JsonNode params, JsonNode id) {
    }

    private final List<Seen> seen = new CopyOnWriteArrayList<>();
    private final List<McpClientAdapter> started = new ArrayList<>();
    private Component upstream;
    private int port;
    /** The {@code result} JSON of a {@code tools/call}, from its params. */
    private volatile Function<JsonNode, String> toolsCall;
    /** The {@code result} JSON of a {@code tools/list}: the tools a call is made to must be listed. */
    private volatile Function<JsonNode, String> toolsList = params -> "{\"tools\":["
            + "{\"name\":\"get-invoice\",\"inputSchema\":{\"type\":\"object\"}},"
            + "{\"name\":\"list-invoices\",\"inputSchema\":{\"type\":\"object\"}}],"
            + COMPLETE + ",\"ttlMs\":0,\"cacheScope\":\"private\"}";
    /** When set, a {@code tools/call} gets this HTTP status and no body. */
    private volatile Integer callStatus;
    /** When set and answering, the {@code error} JSON of a {@code tools/call}, sent with a 400. */
    private volatile Function<JsonNode, String> toolsCallError;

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
                    seen.add(new Seen(method, request.getHeaders().getFirstValue("Authorization"),
                            rpc.path("params"), rpc.path("id")));
                    if ("tools/call".equals(method) && callStatus != null) {
                        response.setStatus(Status.valueOf(callStatus));
                        return;
                    }
                    String error = "tools/call".equals(method) && toolsCallError != null
                            ? toolsCallError.apply(rpc.path("params")) : null;
                    if (error != null) {
                        response.setStatus(Status.CLIENT_ERROR_BAD_REQUEST);
                        response.setEntity(new StringRepresentation("{\"jsonrpc\":\"2.0\",\"id\":"
                                + rpc.path("id") + ",\"error\":" + error + "}",
                                MediaType.APPLICATION_JSON));
                        return;
                    }
                    String result = switch (method) {
                        case "server/discover" -> "{\"supportedVersions\":[\"2026-07-28\"],"
                                + "\"capabilities\":{\"tools\":{}},\"serverInfo\":{\"name\":\"up\","
                                + "\"version\":\"1\"}," + COMPLETE
                                + ",\"ttlMs\":0,\"cacheScope\":\"private\"}";
                        case "tools/list" -> toolsList.apply(rpc.path("params"));
                        case "tools/call" -> toolsCall.apply(rpc.path("params"));
                        default -> "{" + COMPLETE + "}";
                    };
                    response.setEntity(new StringRepresentation("{\"jsonrpc\":\"2.0\",\"id\":"
                            + rpc.path("id") + ",\"result\":" + result + "}",
                            MediaType.APPLICATION_JSON));
                } catch (Exception e) {
                    response.setStatus(Status.SERVER_ERROR_INTERNAL, e);
                }
            }
        });
        upstream.start();
    }

    @AfterEach
    void stopUpstream() throws Exception {
        for (McpClientAdapter adapter : started) {
            adapter.stop();
        }
        upstream.stop();
    }

    private String endpoint() {
        return "http://localhost:" + port + "/mcp";
    }

    /** What the upstream received of one method. */
    private List<Seen> received(String method) {
        return seen.stream().filter(request -> method.equals(request.method())).toList();
    }

    private McpClientAdapter start(McpClientAdapter adapter) throws Exception {
        adapter.start();
        started.add(adapter);
        return adapter;
    }

    /** A {@code tools/call} result that completes with {@code structuredContent}. */
    private static String complete(String structured) {
        return "{\"content\":[],\"structuredContent\":" + structured + "," + COMPLETE + "}";
    }

    /** A {@code tools/list} result with no tools, and a next page when given a cursor. */
    private static String listPage(String nextCursor) {
        String next = nextCursor == null ? "" : ",\"nextCursor\":\"" + nextCursor + "\"";
        return "{\"tools\":[]" + next + "," + COMPLETE + ",\"ttlMs\":0,\"cacheScope\":\"private\"}";
    }

    /** The literal endpoint of a spec text is the upstream's, as the capability would bind it. */
    private McpClientSpec readSpec(String yaml) throws Exception {
        return (McpClientSpec) YAML.readValue(yaml.replace(LITERAL_ENDPOINT, endpoint()),
                ClientSpec.class);
    }

    private McpClientSpec spec(String extra) throws Exception {
        return spec("{{token}}", extra);
    }

    private McpClientSpec spec(String token, String extra) throws Exception {
        return readSpec("""
                type: mcp
                namespace: billing
                endpoint: https://billing.example.com/mcp
                authentication:
                  type: bearer
                  token: "%s"
                discovery: off
                tools:
                  get-invoice:
                    description: Retrieve one invoice
                    hints: { readOnly: true }
                    inputParameters:
                      invoice-id: { type: string, description: Invoice identifier, required: true }
                      locale: { type: string, description: Locale }
                    outputParameters:
                      total: { type: number, value: $.amount.total }
                %s
                """.formatted(token, extra));
    }

    private McpClientAdapter adapter(String extra) throws Exception {
        return new McpClientAdapter(null, spec(extra));
    }

    private McpClientAdapter startedAdapter(String extra) throws Exception {
        return start(adapter(extra));
    }

    /** tools/list has no call parameters, so its credential can only come from the spec. */
    private McpClientAdapter adapterWithStaticToken() throws Exception {
        return start(new McpClientAdapter(null, spec("s3cret", "")));
    }

    private static ConsumedResult invoke(McpClientAdapter adapter) throws Exception {
        return adapter.prepare("get-invoice", Map.of("invoice-id", "1", "token", "s3cret"))
                .invoke();
    }

    @Test
    void listToolsShouldGoWithoutACredentialThatOnlyACallFills() throws Exception {
        startedAdapter("").listTools();

        assertNull(received("tools/list").get(0).authorization(),
                "#843: no half-rendered credential on tools/list");
    }

    @Test
    void listToolsShouldSendAStaticCredential() throws Exception {
        adapterWithStaticToken().listTools();

        assertEquals("Bearer s3cret", received("tools/list").get(0).authorization());
    }

    @Test
    void toolsCallShouldNotSendACredentialWhoseVariableHasNoValue() throws Exception {
        McpClientAdapter adapter = startedAdapter("");

        // Restlet's call customizer fails inside the request, so the transport wraps the refusal
        McpClientException error = assertThrows(McpClientException.class,
                () -> adapter.prepare("get-invoice", Map.of("invoice-id", "1")).invoke());

        assertTrue(error.getMessage().contains("[token]"), error.getMessage());
        assertEquals(0, received("tools/call").size(), "nothing was sent upstream (#843)");
    }

    @Test
    void specShouldDeserializeAsMcpClientSpecWithToolKeyedByUpstreamName() throws Exception {
        McpClientSpec spec = spec("");

        assertEquals(endpoint(), spec.getEndpoint());
        assertFalse(spec.isDiscoveryVerify());
        assertEquals("get-invoice", spec.getTools().get("get-invoice").getName());
        assertEquals(2, spec.getTools().get("get-invoice").getInputParameters().size());
    }

    @Test
    void prepareShouldReturnNullForUndeclaredTool() throws Exception {
        assertNull(adapter("").prepare("other", Map.of()));
    }

    @Test
    void prepareShouldFailWhenRequiredArgumentIsMissing() throws Exception {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> adapter("").prepare("get-invoice", Map.of()));

        assertTrue(error.getMessage().contains("'invoice-id'"), error.getMessage());
    }

    @Test
    void prepareShouldLeaveOutMissingArgumentWhenRequiredIsNotDeclared() throws Exception {
        // `locale` does not declare `required`: an MCP tool input is optional by default (#977).
        assertNotNull(adapter("").prepare("get-invoice", Map.of("invoice-id", "1")));
    }

    /**
     * A call sends the tool's declared arguments only: a parameter the tool does not declare, and
     * the one the credential is rendered from, stay with Ikanos, so neither reaches the upstream.
     */
    @Test
    void toolsCallShouldSendTheDeclaredArgumentsOnly() throws Exception {
        toolsCall = params -> complete("{\"amount\":{\"total\":3}}");

        startedAdapter("").prepare("get-invoice",
                Map.of("invoice-id", "INV-1", "token", "s3cret", "undeclared", "x")).invoke();

        Seen call = received("tools/call").get(0);
        JsonNode arguments = call.params().path("arguments");
        assertEquals("INV-1", arguments.path("invoice-id").asString(), arguments.toString());
        assertFalse(arguments.has("undeclared"), arguments.toString());
        assertFalse(arguments.has("token"), "the credential parameter: " + arguments);
        assertFalse(arguments.has("locale"), "an optional argument left out: " + arguments);
        assertEquals("Bearer s3cret", call.authorization(), "the credential went as a header");
    }

    /** #979: a consumed tool's input default is sent when the calling step leaves it out. */
    @Test
    void toolsCallShouldSendInputDefaultWhenArgumentIsAbsent() throws Exception {
        McpClientSpec spec = readSpec("""
                type: mcp
                namespace: billing
                endpoint: https://billing.example.com/mcp
                discovery: off
                tools:
                  list-invoices:
                    description: List invoices
                    hints: { readOnly: true }
                    inputParameters:
                      size: { type: integer, description: Page size, required: false, default: 50 }
                      status: { type: string, description: Status, required: false, default: open }
                """);
        toolsCall = params -> complete("{}");

        start(new McpClientAdapter(null, spec))
                .prepare("list-invoices", Map.of("status", "paid")).invoke();

        JsonNode arguments = received("tools/call").get(0).params().path("arguments");
        assertEquals(JSON.readTree("{\"size\":50,\"status\":\"paid\"}"), arguments);
    }

    /** #979: a credential template reads the same defaulted value as the arguments. */
    @Test
    void toolsCallShouldRenderCredentialFromInputDefault() throws Exception {
        McpClientSpec spec = readSpec("""
                type: mcp
                namespace: billing
                endpoint: https://billing.example.com/mcp
                authentication:
                  type: bearer
                  token: "{{tenant}}"
                discovery: off
                tools:
                  list-invoices:
                    description: List invoices
                    hints: { readOnly: true }
                    inputParameters:
                      tenant: { type: string, description: Tenant, required: false, default: guest }
                """);
        toolsCall = params -> complete("{}");

        start(new McpClientAdapter(null, spec)).prepare("list-invoices", Map.of()).invoke();

        Seen call = received("tools/call").get(0);
        assertEquals("Bearer guest", call.authorization());
        assertEquals("guest", call.params().path("arguments").path("tenant").asString());
    }

    /** #998: an argument named like the caller root never gets the root, with every claim. */
    @Test
    void toolsCallShouldNotSendTheCallerRootAsAnArgumentOfTheSameName() throws Exception {
        McpClientSpec spec = readSpec("""
                type: mcp
                namespace: billing
                endpoint: https://billing.example.com/mcp
                discovery: off
                tools:
                  list-invoices:
                    description: List invoices
                    hints: { readOnly: true }
                    inputParameters:
                      auth: { type: string, description: Anything, required: false }
                      status: { type: string, description: Status, required: false }
                """);
        toolsCall = params -> complete("{}");
        Map<String, Object> parameters = new java.util.HashMap<>();
        parameters.put("status", "paid");
        parameters.put(Resolver.CALLER_ROOT, new CallerRoot(
                Map.of("claims", Map.of("sub", "alice", "email", "alice@example.com"))));

        start(new McpClientAdapter(null, spec)).prepare("list-invoices", parameters).invoke();

        JsonNode arguments = received("tools/call").get(0).params().path("arguments");
        assertEquals(JSON.readTree("{\"status\":\"paid\"}"), arguments);
    }

    /** #998: a required argument named like the caller root is missing, not the root. */
    @Test
    void prepareShouldFailWhenARequiredArgumentNamedLikeTheCallerRootHasOnlyTheRoot()
            throws Exception {
        McpClientSpec spec = readSpec("""
                type: mcp
                namespace: billing
                endpoint: https://billing.example.com/mcp
                discovery: off
                tools:
                  list-invoices:
                    description: List invoices
                    inputParameters:
                      auth: { type: string, description: Anything, required: true }
                """);
        Map<String, Object> parameters = Map.of(Resolver.CALLER_ROOT,
                new CallerRoot(Map.of("claims", Map.of("sub", "alice"))));

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> new McpClientAdapter(null, spec).prepare("list-invoices", parameters));

        assertTrue(error.getMessage().contains("'auth'"), error.getMessage());
        assertFalse(error.getMessage().contains("alice"), error.getMessage());
    }

    @Test
    void structuredContentShouldBeTheResponseDocument() throws Exception {
        toolsCall = params -> "{\"content\":[{\"type\":\"text\",\"text\":\"ignored\"}],"
                + "\"structuredContent\":{\"amount\":{\"total\":7}}," + COMPLETE + "}";

        ConsumedResult result = invoke(startedAdapter(""));

        assertEquals(7, result.document().path("amount").path("total").asInt());
        assertEquals(200, result.status());
    }

    @Test
    void singleJsonTextBlockShouldBeParsed() throws Exception {
        JsonNode result = JSON.readTree(
                "{\"content\":[{\"type\":\"text\",\"text\":\"{\\\"a\\\":1}\"}]}");

        ConsumedResult body = McpClientAdapter.selectBody(result, ConsumedOperationView.NONE);

        assertEquals(1, body.document().path("a").asInt());
    }

    @Test
    void singleNonJsonTextBlockShouldBeRawString() throws Exception {
        JsonNode result = JSON.readTree(
                "{\"content\":[{\"type\":\"text\",\"text\":\"plain words\"}]}");

        ConsumedResult body = McpClientAdapter.selectBody(result, ConsumedOperationView.NONE);

        assertEquals("plain words", body.document().asString());
        assertEquals("plain words", body.text());
    }

    @Test
    void textBlockStartingWithJsonTokenShouldStayRawString() throws Exception {
        for (String text : List.of("3 results found", "42 apples", "true story",
                "null and void")) {
            JsonNode result = JSON.createObjectNode().set("content", JSON.createArrayNode()
                    .add(JSON.createObjectNode().put("type", "text").put("text", text)));

            ConsumedResult body = McpClientAdapter.selectBody(result, ConsumedOperationView.NONE);

            assertTrue(body.document().isString(), text);
            assertEquals(text, body.document().asString());
        }
    }

    @Test
    void multipleOrBinaryContentBlocksShouldFailNamingTheTypes() throws Exception {
        JsonNode result = JSON.readTree("{\"content\":[{\"type\":\"image\",\"data\":\"x\"},"
                + "{\"type\":\"text\",\"text\":\"t\"}]}");

        McpClientException error = assertThrows(McpClientException.class,
                () -> McpClientAdapter.selectBody(result, ConsumedOperationView.NONE));

        assertTrue(error.getMessage().contains("[image, text]"), error.getMessage());
    }

    @Test
    void isErrorResultShouldFailWithUpstreamText() throws Exception {
        toolsCall = params -> "{\"isError\":true,\"content\":[{\"type\":\"text\","
                + "\"text\":\"boom\"}],\"structuredContent\":{\"x\":1}," + COMPLETE + "}";
        McpClientAdapter adapter = startedAdapter("");

        McpClientException error =
                assertThrows(McpClientException.class, () -> invoke(adapter));

        assertTrue(error.getMessage().contains("boom"), error.getMessage());
    }

    @Test
    void inputRequiredFromAToolThatMayNotAskShouldFailNamingTheDeclaration() throws Exception {
        toolsCall = params -> "{\"resultType\":\"input_required\",\"requestState\":\"r1\"}";
        McpClientAdapter adapter = startedAdapter("");

        McpClientException error =
                assertThrows(McpClientException.class, () -> invoke(adapter));

        assertTrue(error.getMessage().contains("mayElicit: true"), error.getMessage());
    }

    /** An HTTP failure of the upstream fails the call with the adapter's own exception. */
    @Test
    void httpErrorOfTheUpstreamShouldFailTheCallWithAnMcpClientException() throws Exception {
        callStatus = 503;
        McpClientAdapter adapter = startedAdapter("");

        McpClientException error =
                assertThrows(McpClientException.class, () -> invoke(adapter));

        assertTrue(error.getMessage().contains("tools/call failed"), error.getMessage());
    }

    /** The error an upstream answers when it refuses the version, listing the ones it supports. */
    private static String unsupportedVersion(String supported) {
        return "{\"code\":-32022,\"message\":\"Unsupported protocol version\","
                + "\"data\":{\"supported\":[" + supported + "],\"requested\":\""
                + McpProtocol.MODERN_VERSION + "\"}}";
    }

    @Test
    void anUnsupportedVersionErrorListingOurVersionShouldBeRetriedOnceUnderANewId()
            throws Exception {
        AtomicInteger calls = new AtomicInteger();
        toolsCallError = params -> calls.incrementAndGet() == 1
                ? unsupportedVersion("\"" + McpProtocol.MODERN_VERSION + "\"") : null;
        toolsCall = params -> complete("{\"amount\":{\"total\":3}}");

        ConsumedResult result = invoke(startedAdapter(""));

        List<Seen> sent = received("tools/call");
        assertEquals(2, sent.size(), "The refused request is sent once more");
        assertFalse(sent.get(0).id().equals(sent.get(1).id()), "The retry has an id of its own");
        assertEquals(McpProtocol.MODERN_VERSION, sent.get(1).params().path("_meta")
                .path("io.modelcontextprotocol/protocolVersion").asString());
        assertNotNull(result);
    }

    @Test
    void anUnsupportedVersionErrorShouldNotBeRetriedMoreThanOnce() throws Exception {
        toolsCallError = params -> unsupportedVersion("\"" + McpProtocol.MODERN_VERSION + "\"");
        McpClientAdapter adapter = startedAdapter("");

        McpClientException error = assertThrows(McpClientException.class, () -> invoke(adapter));

        assertTrue(error.getMessage().contains("does not support protocol"), error.getMessage());
        assertEquals(2, received("tools/call").size(), "A second refusal stands");
    }

    @Test
    void anUnsupportedVersionErrorListingOnlyOtherVersionsShouldNotBeRetried() throws Exception {
        toolsCallError = params -> unsupportedVersion("\"2025-11-25\"");
        McpClientAdapter adapter = startedAdapter("");

        McpClientException error = assertThrows(McpClientException.class, () -> invoke(adapter));

        assertTrue(error.getMessage().contains("Only stateless upstreams are supported"),
                error.getMessage());
        assertEquals(1, received("tools/call").size(),
                "No version both sides support: no retry");
    }

    @Test
    void everyRequestShouldNameTheClientInMeta() throws Exception {
        toolsCall = params -> complete("{}");

        invoke(startedAdapter(""));

        assertFalse(seen.isEmpty());
        for (Seen request : seen) {
            JsonNode clientInfo = request.params().path("_meta")
                    .path("io.modelcontextprotocol/clientInfo");
            assertEquals("ikanos", clientInfo.path("name").asString(),
                    request.method() + ": " + request.params());
            assertEquals(VersionHelper.getEngineVersion(), clientInfo.path("version").asString(),
                    request.method() + ": " + request.params());
        }
    }

    private static JsonNode upstreamTool(String json) throws Exception {
        return JSON.readTree(json);
    }

    @Test
    void verifyShouldReportMissingToolUnknownArgumentAndUndeclaredRequiredArgument()
            throws Exception {
        McpClientAdapter adapter = adapter("");

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> adapter.verify(List.of(upstreamTool("""
                        {"name":"get-invoice","inputSchema":{"type":"object",
                         "properties":{"invoice-id":{"type":"string"},"tenant":{"type":"string"}},
                         "required":["invoice-id","tenant"]}}"""))));

        assertTrue(error.getMessage().contains("argument 'locale' unknown upstream"),
                error.getMessage());
        assertTrue(error.getMessage().contains("required upstream argument 'tenant'"),
                error.getMessage());
    }

    @Test
    void verifyShouldFailWhenToolIsAbsentUpstream() throws Exception {
        McpClientAdapter adapter = adapter("");

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> adapter.verify(List.of()));

        assertTrue(error.getMessage().contains("tool 'get-invoice' not found upstream"));
    }

    @Test
    void verifyShouldRefuseRemoteRefInUpstreamOutputSchema() throws Exception {
        McpClientAdapter adapter = new McpClientAdapter(null, readSpec("""
                type: mcp
                namespace: billing
                endpoint: https://billing.example.com/mcp
                tools:
                  get-invoice:
                    description: Retrieve one invoice
                """));

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> adapter.verify(List.of(upstreamTool("""
                        {"name":"get-invoice","inputSchema":{"type":"object"},
                         "outputSchema":{"$ref":"http://127.0.0.1:9/x.json"}}"""))));

        assertTrue(error.getMessage().contains("failed discovery"), error.getMessage());
        assertTrue(error.getMessage().contains("tool 'get-invoice' has an unusable outputSchema"),
                error.getMessage());
        assertTrue(error.getMessage().contains("not allowed"), error.getMessage());
        assertNull(adapter.outputSchema("get-invoice"));
    }

    @Test
    void verifyShouldResolveLocalRefInUpstreamOutputSchema() throws Exception {
        McpClientAdapter adapter = new McpClientAdapter(null, readSpec("""
                type: mcp
                namespace: billing
                endpoint: https://billing.example.com/mcp
                tools:
                  get-invoice:
                    description: Retrieve one invoice
                """));

        adapter.verify(List.of(upstreamTool("""
                {"name":"get-invoice","inputSchema":{"type":"object"},
                 "outputSchema":{"type":"object","properties":{"total":{"$ref":"#/$defs/n"}},
                 "required":["total"],"$defs":{"n":{"type":"number"}}}}""")));

        assertThrows(McpClientException.class, () -> adapter.validate("get-invoice",
                JSON.createObjectNode().put("total", "not-a-number")));
    }

    /** A started adapter with {@code readOnly: true} and {@code discovery: off}. */
    private McpClientAdapter readOnlyAdapter() throws Exception {
        McpClientSpec spec = spec("");
        spec.setReadOnly(true);
        return start(new McpClientAdapter(null, spec));
    }

    /** The upstream lists {@code get-invoice} with these annotations. */
    private void upstreamAnnotates(String annotations) {
        toolsList = params -> "{\"tools\":[{\"name\":\"get-invoice\",\"inputSchema\":"
                + "{\"type\":\"object\"},\"annotations\":" + annotations + "}]," + COMPLETE
                + ",\"ttlMs\":0,\"cacheScope\":\"private\"}";
    }

    @Test
    void aReadOnlyAdapterShouldNotCallAToolThatTheUpstreamSaysWrites() throws Exception {
        for (String annotations : List.of("{\"readOnlyHint\":false}",
                "{\"destructiveHint\":true}")) {
            upstreamAnnotates(annotations);
            McpClientAdapter adapter = readOnlyAdapter();

            McpClientException error =
                    assertThrows(McpClientException.class, () -> invoke(adapter));

            assertTrue(error.getMessage().contains("annotations say that it writes"),
                    error.getMessage());
            assertEquals(List.of(), received("tools/call"), annotations);
        }
    }

    @Test
    void aReadOnlyAdapterShouldNotCallAToolThatTheUpstreamDoesNotList() throws Exception {
        toolsList = params -> listPage(null);
        McpClientAdapter adapter = readOnlyAdapter();

        assertThrows(McpClientException.class, () -> invoke(adapter));

        assertEquals(List.of(), received("tools/call"));
    }

    @Test
    void aReadOnlyAdapterShouldListTheToolsOnceWithTheCredentialOfTheCall() throws Exception {
        upstreamAnnotates("{\"readOnlyHint\":true}");
        toolsCall = params -> complete("{\"amount\":{\"total\":1}}");
        McpClientAdapter adapter = readOnlyAdapter();

        invoke(adapter);
        int listed = received("tools/list").size();
        invoke(adapter);

        assertEquals(2, received("tools/call").size());
        assertEquals(listed, received("tools/list").size(), "checked once");
        assertEquals("Bearer s3cret", received("tools/list").get(0).authorization());
    }

    @Test
    void verifyShouldRefuseAToolThatTheUpstreamSaysWritesOnAReadOnlyAdapter() throws Exception {
        McpClientSpec spec = spec("");
        McpClientAdapter adapter = new McpClientAdapter(null, spec);
        List<JsonNode> upstreamTools = List.of(upstreamTool("""
                {"name":"get-invoice","annotations":{"readOnlyHint":false},
                 "inputSchema":{"type":"object","properties":{"invoice-id":{},"locale":{}}}}
                """));
        adapter.verify(upstreamTools);
        spec.setReadOnly(true);

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> adapter.verify(upstreamTools));

        assertTrue(error.getMessage().contains("tool 'get-invoice' is on an adapter with"
                + " readOnly: true"), error.getMessage());
    }

    @Test
    void saysItWritesShouldTrustTheLocalHintOnlyWhenTheUpstreamDoesNotContradictIt()
            throws Exception {
        assertFalse(McpClientAdapter.saysItWrites(JSON.readTree("{}").path("annotations")));
        assertFalse(McpClientAdapter.saysItWrites(JSON.readTree("{\"title\":\"Invoice\"}")));
        assertFalse(McpClientAdapter.saysItWrites(
                JSON.readTree("{\"readOnlyHint\":true,\"destructiveHint\":true}")),
                "destructiveHint means nothing beside readOnlyHint: true");
        assertTrue(McpClientAdapter.saysItWrites(JSON.readTree("{\"readOnlyHint\":\"yes\"}")),
                "a value that is not a boolean says nothing safe");
    }

    @Test
    void listToolsShouldFailWhenCursorRepeats() throws Exception {
        toolsList = params -> listPage("same");
        McpClientAdapter adapter = adapterWithStaticToken();

        McpClientException error = assertThrows(McpClientException.class, adapter::listTools);

        assertTrue(error.getMessage().contains("repeated tools/list cursor 'same'"),
                error.getMessage());
        assertEquals(2, received("tools/list").size());
    }

    @Test
    void listToolsShouldFailPastThePageCap() throws Exception {
        AtomicInteger page = new AtomicInteger();
        toolsList = params -> listPage("c" + page.incrementAndGet());
        McpClientAdapter adapter = adapterWithStaticToken();

        McpClientException error = assertThrows(McpClientException.class, adapter::listTools);

        assertTrue(error.getMessage().contains("more than " + McpClientAdapter.MAX_LIST_PAGES),
                error.getMessage());
        assertEquals(McpClientAdapter.MAX_LIST_PAGES, received("tools/list").size());
    }

    @Test
    void listToolsShouldFollowDistinctCursorsToTheEnd() throws Exception {
        AtomicInteger page = new AtomicInteger();
        toolsList = params -> {
            int number = page.incrementAndGet();
            return listPage(number < 3 ? "c" + number : null);
        };

        adapterWithStaticToken().listTools();

        assertEquals(3, received("tools/list").size());
    }

    private McpClientAdapter adapterWithSchema(String validateOutput) throws Exception {
        String yaml = """
                type: mcp
                namespace: billing
                endpoint: https://billing.example.com/mcp
                tools:
                  get-invoice:
                    description: Retrieve one invoice
                """;
        if (validateOutput != null) {
            yaml += "    validateOutput: " + validateOutput + "\n";
        }
        McpClientAdapter adapter = new McpClientAdapter(null, readSpec(yaml));
        adapter.verify(List.of(upstreamTool("""
                {"name":"get-invoice","inputSchema":{"type":"object"},
                 "outputSchema":{"type":"object","properties":{"total":{"type":"number"}},
                 "required":["total"]}}""")));
        return adapter;
    }

    @Test
    void invalidStructuredContentShouldFailByDefault() throws Exception {
        McpClientAdapter adapter = adapterWithSchema(null);
        ObjectNode bad = JSON.createObjectNode().put("total", "not-a-number");

        McpClientException error = assertThrows(McpClientException.class,
                () -> adapter.validate("get-invoice", bad));

        assertTrue(error.getMessage().contains("violating its outputSchema"));
    }

    @Test
    void invalidStructuredContentShouldPassWhenValidationIsWarnOrOff() throws Exception {
        ObjectNode bad = JSON.createObjectNode().put("total", "not-a-number");

        adapterWithSchema("warn").validate("get-invoice", bad);
        adapterWithSchema("off").validate("get-invoice", bad);
    }

    @Test
    void validStructuredContentShouldPass() throws Exception {
        adapterWithSchema(null).validate("get-invoice",
                JSON.createObjectNode().put("total", 1.5));
    }

    @Test
    void missingEndpointShouldBeRejected() {
        McpClientSpec spec = new McpClientSpec("billing", null);

        assertThrows(IllegalArgumentException.class, () -> new McpClientAdapter(null, spec));
    }

    @Test
    void resolveEndpointShouldSubstituteBindings() {
        assertEquals("https://billing.example.com/mcp",
                McpClientAdapter.resolveEndpoint("billing", "{{BILLING_MCP_URL}}",
                        Map.of("BILLING_MCP_URL", "https://billing.example.com/mcp")));
    }

    @Test
    void resolveEndpointShouldKeepLiteralEndpointAsWritten() {
        // No path composition: a trailing slash is part of the endpoint and is kept.
        assertEquals("https://billing.example.com/mcp/",
                McpClientAdapter.resolveEndpoint("billing", "https://billing.example.com/mcp/",
                        Map.of()));
    }

    @Test
    void resolveEndpointShouldRejectBoundPlainHttpToRemoteHost() {
        // The ikanos-mcp-consumes-endpoint-https lint rule only sees {{BILLING_MCP_URL}}, so the
        // engine applies the same rule to a bound value.
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> McpClientAdapter.resolveEndpoint("billing", "{{BILLING_MCP_URL}}",
                        Map.of("BILLING_MCP_URL", "http://billing.example.com/mcp")));
        assertTrue(error.getMessage().contains("https"), error.getMessage());
        assertFalse(error.getMessage().contains("billing.example.com"),
                "the resolved value may be secret and must not be echoed: " + error.getMessage());
    }

    @Test
    void resolveEndpointShouldAcceptBoundPlainHttpToLoopback() {
        for (String url : List.of("http://localhost:8080/mcp", "http://127.0.0.1/mcp",
                "http://[::1]:9000/mcp")) {
            assertEquals(url, McpClientAdapter.resolveEndpoint("billing", "{{URL}}",
                    Map.of("URL", url)));
        }
    }

    @Test
    void resolveEndpointShouldLeaveLiteralPlainHttpToTheLintRule() {
        assertEquals("http://billing.example.com/mcp",
                McpClientAdapter.resolveEndpoint("billing", "http://billing.example.com/mcp",
                        Map.of()));
    }

    @Test
    void resolveEndpointShouldFailWhenPlaceholderIsNotBound() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> McpClientAdapter.resolveEndpoint("billing", "https://{{HOST}}/mcp",
                        Map.of("OTHER", "x")));
        assertTrue(error.getMessage().contains("billing"), error.getMessage());
        assertTrue(error.getMessage().contains("endpoint"), error.getMessage());
        assertTrue(error.getMessage().contains("HOST"), error.getMessage());
    }

    private static Capability capabilityWithBearerToken() throws Exception {
        return new Capability(IkanosMappers.lenientYaml().readValue("""
                ikanos: "%s"
                capability:
                  consumes:
                    - type: mcp
                      namespace: billing
                      endpoint: https://billing.example.com/mcp
                      authentication: { type: bearer, token: "{{token}}" }
                      discovery: off
                      tools:
                        get-invoice: { description: Retrieve one invoice }
                  exposes:
                    - type: mcp
                      transport: http
                      address: localhost
                      port: 0
                      namespace: billing-mcp
                      tools:
                        invoice: { description: Invoice, call: billing.get-invoice }
                """.formatted(VersionHelper.getSchemaVersion()), IkanosSpec.class));
    }

    @Test
    void aCancelWithNoWorkerLeftShouldAuthenticateWithTheTokenOfTheInvocation()
            throws Exception {
        McpClientAdapter adapter =
                start(new McpClientAdapter(capabilityWithBearerToken(), spec("")));

        String sealed = adapter.sealCredentials(
                Map.of("token", "t-123", "invoice-id", "INV-1"));
        assertFalse(sealed.contains("t-123"), "The journal never holds the token in clear");
        adapter.cancelTask("task-1", sealed);

        assertEquals(1, received("tasks/cancel").size());
        assertEquals("Bearer t-123", received("tasks/cancel").get(0).authorization());
    }

    @Test
    void aCancelShouldAuthenticateWithTheCallerClaimsOfTheInvocation() throws Exception {
        // #998 after #958: the sealed caller root opens as a plain map, which a claim read
        // refuses; the sealed mark makes it the caller root again
        McpClientAdapter adapter = start(new McpClientAdapter(capabilityWithBearerToken(),
                spec("{{auth.claims.sub}}", "")));

        String sealed = adapter.sealCredentials(Map.of("auth",
                new io.ikanos.validation.CallerRoot(Map.of("claims", Map.of("sub", "alice"))),
                "invoice-id", "INV-1"));
        adapter.cancelTask("task-1", sealed);

        assertEquals(1, received("tasks/cancel").size(), "The cancel reaches the upstream");
        assertEquals("Bearer alice", received("tasks/cancel").get(0).authorization());
    }

    @Test
    void aCancelShouldNotReadClaimsFromAnInputNamedAuth() throws Exception {
        McpClientAdapter adapter = start(new McpClientAdapter(capabilityWithBearerToken(),
                spec("{{auth.claims.sub}}", "")));

        String sealed = adapter.sealCredentials(
                Map.of("auth", Map.of("claims", Map.of("sub", "mallory"))));
        adapter.cancelTask("task-1", sealed);

        assertTrue(received("tasks/cancel").isEmpty(),
                "Only the engine's caller root is read as claims, never an input named auth");
    }

    @Test
    void onlyTheParametersTheCredentialsUseShouldBeSealed() throws Exception {
        Capability capability = capabilityWithBearerToken();
        McpClientAdapter adapter = new McpClientAdapter(capability, spec(""));

        String sealed = adapter.sealCredentials(Map.of("token", "t-123", "invoice-id", "INV-1"));

        assertEquals(Map.of("token", "t-123"), SealedCredentials.open(
                capability.getSealingKey(), "billing", sealed));
        assertNull(adapter.sealCredentials(Map.of("invoice-id", "INV-1")),
                "Nothing to seal when the credentials use no parameter of the invocation");
    }

    @Test
    void aParameterReadInsideASectionOfTheCredentialsShouldBeSealed() throws Exception {
        Capability capability = capabilityWithBearerToken();
        McpClientAdapter adapter = new McpClientAdapter(capability,
                spec("{{#auth}}{{token}}{{/auth}}", ""));

        String sealed = adapter.sealCredentials(
                Map.of("auth", Map.of("token", "t-123"), "invoice-id", "INV-1"));

        assertEquals(Map.of("auth", Map.of("token", "t-123")), SealedCredentials.open(
                capability.getSealingKey(), "billing", sealed),
                "The section's value is sealed, so a cancel can render the token");
    }

    @Test
    void sealedCredentialsShouldOpenOnlyUnderTheirKeyAndNamespace() {
        javax.crypto.SecretKey key = io.ikanos.engine.exposes.mcp.McpRequestState.randomKey();
        String sealed = SealedCredentials.seal(key, "billing", Map.of("token", "t-123"));

        assertEquals(Map.of("token", "t-123"), SealedCredentials.open(key, "billing", sealed));
        assertTrue(SealedCredentials.open(key, "shipping", sealed).isEmpty());
        assertTrue(SealedCredentials.open(
                io.ikanos.engine.exposes.mcp.McpRequestState.randomKey(), "billing", sealed)
                .isEmpty(), "Sealed by an earlier process with a random key");
        assertTrue(SealedCredentials.open(key, "billing", "not-sealed").isEmpty());
    }

    @Test
    void canonicalResourceShouldLowercaseSchemeAndHostAndDropTrailingSlashAndFragment() {
        assertEquals("https://mcp.example.com/mcp",
                McpClientAdapter.canonicalResource("HTTPS://MCP.Example.com/mcp/#top"));
        assertEquals("https://mcp.example.com:8443/Tools",
                McpClientAdapter.canonicalResource("https://mcp.example.com:8443/Tools"));
        assertEquals("https://mcp.example.com",
                McpClientAdapter.canonicalResource("https://mcp.example.com/"));
    }

    @Test
    void canonicalResourceShouldDropTheQuery() {
        // RFC 8707 §2: a resource indicator SHOULD NOT include a query component
        assertEquals("https://mcp.example.com/mcp",
                McpClientAdapter.canonicalResource("https://mcp.example.com/mcp?toolSearch=deferred"));
        assertEquals("https://mcp.example.com/mcp",
                McpClientAdapter.canonicalResource("https://mcp.example.com/mcp/?a=1&b=2#top"));
    }

    /** An MCP server behind an oauth2 token endpoint, both answered in process (#260). */
    static final class OAuth2StubClient extends Client {
        final List<Request> requests = new ArrayList<>();
        final List<String> bodies = new ArrayList<>();
        volatile int tokenStatus = 200;
        /** A token the MCP server refuses with 401, such as a revoked one; null for none. */
        volatile String revoked;
        int tokens;

        OAuth2StubClient() {
            super(noRedirects(), Protocol.HTTP);
        }

        /** Restlet's MCP client takes only a connector that does not follow redirects. */
        private static org.restlet.Context noRedirects() {
            org.restlet.Context context = new org.restlet.Context();
            context.getParameters().set("followRedirects", "false");
            return context;
        }

        @Override
        public void handle(Request request, Response response) {
            requests.add(request);
            try {
                bodies.add(request.getEntity().getText());
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
            if (request.getResourceRef().getPath().endsWith("/token")) {
                response.setStatus(Status.valueOf(tokenStatus));
                if (tokenStatus == 200) {
                    tokens++;
                    String token = tokens == 1 ? "mcp-token" : "mcp-token-" + tokens;
                    response.setEntity("{\"access_token\":\"" + token + "\",\"token_type\":"
                            + "\"Bearer\",\"expires_in\":3600}", MediaType.APPLICATION_JSON);
                }
                return;
            }
            if (revoked != null && request.getChallengeResponse() != null
                    && revoked.equals(request.getChallengeResponse().getRawValue())) {
                response.setStatus(Status.CLIENT_ERROR_UNAUTHORIZED);
                return;
            }
            JsonNode rpc = JSON.readTree(bodies.getLast());
            String result = rpc.path("method").asString().equals("server/discover")
                    // The probe Restlet's client sends when it starts
                    ? "{\"supportedVersions\":[\"2026-07-28\"],\"capabilities\":{\"tools\":{}},"
                            + "\"serverInfo\":{\"name\":\"billing\",\"version\":\"1\"},"
                            + "\"resultType\":\"complete\"}"
                    : "{\"tools\":[{\"name\":\"get-invoice\","
                            + "\"inputSchema\":{\"type\":\"object\"}}]}";
            response.setStatus(Status.SUCCESS_OK);
            response.setEntity("{\"jsonrpc\":\"2.0\",\"id\":" + rpc.path("id") + ",\"result\":"
                    + result + "}", MediaType.APPLICATION_JSON);
        }

        @Override
        public synchronized void start() {
            // no connector
        }

        @Override
        public boolean isStarted() {
            // Restlet's MCP client takes only a started connector, and this one answers at once
            return true;
        }

        /** The MCP method of each request sent past the token endpoint. */
        List<String> methods() {
            List<String> methods = new ArrayList<>();
            for (int i = 0; i < requests.size(); i++) {
                if (!requests.get(i).getResourceRef().getPath().endsWith("/token")) {
                    methods.add(JSON.readTree(bodies.get(i)).path("method").asString());
                }
            }
            return methods;
        }
    }

    private static McpClientAdapter oauth2Adapter(OAuth2StubClient client, String discovery)
            throws Exception {
        McpClientSpec spec = (McpClientSpec) YAML.readValue("""
                type: mcp
                namespace: billing
                endpoint: "https://Billing.Example.com/mcp/"
                authentication:
                  type: oauth2
                  grant: clientCredentials
                  tokenEndpoint: "https://idp.example.com/token"
                  clientId: billing-client
                  clientSecret: billing-secret
                discovery: %s
                tools:
                  get-invoice:
                    description: Retrieve one invoice
                    hints: { readOnly: true }
                """.formatted(discovery), ClientSpec.class);
        return new McpClientAdapter(null, spec, client);
    }

    @Test
    void discoveryShouldSendTheFetchedTokenAndTheCanonicalResource() throws Exception {
        OAuth2StubClient client = new OAuth2StubClient();

        oauth2Adapter(client, "verify").start();

        // token, then server/discover and tools/list, both with it
        assertEquals(3, client.requests.size());
        assertEquals(List.of("server/discover", "tools/list"), client.methods());
        Form token = new Form(client.bodies.get(0));
        assertEquals("https://billing.example.com/mcp", token.getFirstValue("resource"));
        assertEquals("mcp-token", client.requests.get(1).getChallengeResponse().getRawValue());
        assertEquals("mcp-token", client.requests.get(2).getChallengeResponse().getRawValue());
    }

    @Test
    void startShouldFailWhenDiscoveryVerifyCannotGetAToken() throws Exception {
        OAuth2StubClient client = new OAuth2StubClient();
        client.tokenStatus = 503;
        McpClientAdapter adapter = oauth2Adapter(client, "verify");

        Exception e = assertThrows(Exception.class, adapter::start);

        assertNotNull(TokenUnavailableException.find(e),
                e.toString());
        assertEquals(1, client.requests.size(), "tools/list is never sent without its token");
    }

    @Test
    void startShouldNotFetchATokenWhenDiscoveryIsOff() throws Exception {
        OAuth2StubClient client = new OAuth2StubClient();
        client.tokenStatus = 503;

        oauth2Adapter(client, "off").start();

        assertTrue(client.requests.isEmpty(), "The token is fetched on first use");
    }

    @Test
    void journaledCallShouldKeepATokenFailureApartFromUpstreamFailures() throws Exception {
        OAuth2StubClient client = new OAuth2StubClient();
        client.tokenStatus = 503;
        McpClientAdapter adapter = oauth2Adapter(client, "off");
        // With discovery off, the start sends nothing: the token is fetched by the call
        adapter.start();
        JournaledRunner runner = new JournaledRunner(
                MemoryStoreProvider.openStores(Clock.systemUTC()), new JsonPayloadCodec(),
                Clock.systemUTC(), "test");

        Exception e = assertThrows(Exception.class, () -> DurableScope.with(runner,
                new ExecutionId("task-1"), () -> adapter.prepare("get-invoice", Map.of())
                        .invoke()));

        TokenUnavailableException unavailable = TokenUnavailableException.find(e);
        assertNotNull(unavailable, e.toString());
        assertEquals("billing", unavailable.getNamespace());
    }

    @Test
    void mcpRequestShouldRenewARefusedTokenAndRetryOnce() throws Exception {
        OAuth2StubClient client = new OAuth2StubClient();
        client.revoked = "mcp-token";

        oauth2Adapter(client, "verify").start();

        // token, server/discover refused, token renewed, server/discover again, tools/list
        assertEquals(5, client.requests.size());
        assertEquals(List.of("server/discover", "server/discover", "tools/list"),
                client.methods());
        assertEquals(2, client.tokens);
        assertEquals("mcp-token-2", client.requests.get(4).getChallengeResponse().getRawValue());
    }

    @Test
    void anMcpClientExceptionShouldReportFailureUnlessToldOtherwise() {
        assertEquals("failure", new McpClientException("tool error").stepOutcome());
        assertEquals("throttled",
                new McpClientException("HTTP 429", "throttled").stepOutcome());
    }
}
