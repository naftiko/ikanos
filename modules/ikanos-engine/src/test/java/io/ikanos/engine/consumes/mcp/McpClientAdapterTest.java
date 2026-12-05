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
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.restlet.Client;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.data.Form;
import org.restlet.data.MediaType;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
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
import io.ikanos.engine.util.CallerRoot;
import io.ikanos.engine.util.Resolver;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.mcp.McpClientSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * Unit tests for {@link McpClientAdapter}: request shape on the wire, response body selection,
 * error mapping, SSE handling, discovery and output validation. No network: the Restlet
 * {@link Client} is replaced by a capturing stub.
 */
class McpClientAdapterTest {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final ObjectMapper YAML = IkanosMappers.yaml();

    /** Restlet client stub: records requests, answers with a scripted response. */
    static final class StubClient extends Client {
        final List<Request> requests = new ArrayList<>();
        final List<String> bodies = new ArrayList<>();
        Function<JsonNode, Response> answer;

        StubClient() {
            super(Protocol.HTTP);
        }

        @Override
        public void handle(Request request, Response response) {
            requests.add(request);
            try {
                String body = request.getEntity().getText();
                bodies.add(body);
                Response scripted = answer.apply(JSON.readTree(body));
                response.setStatus(scripted.getStatus());
                response.setEntity(scripted.getEntity());
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public synchronized void start() {
            // no connector
        }

        @Override
        public synchronized void stop() {
            // no connector
        }
    }

    private static Response json(int status, String body) {
        Response r = new Response(new Request());
        r.setStatus(Status.valueOf(status));
        r.setEntity(body, MediaType.APPLICATION_JSON);
        return r;
    }

    private static String rpcResult(JsonNode request, String resultJson) {
        return "{\"jsonrpc\":\"2.0\",\"id\":" + request.path("id").asLong() + ",\"result\":"
                + resultJson + "}";
    }

    private static McpClientSpec spec(String extra) throws Exception {
        return spec("{{token}}", extra);
    }

    private static McpClientSpec spec(String token, String extra) throws Exception {
        return (McpClientSpec) YAML.readValue("""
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
                """.formatted(token, extra), ClientSpec.class);
    }

    private static McpClientAdapter adapter(StubClient client, String extra) throws Exception {
        return new McpClientAdapter(null, spec(extra), client);
    }

    /** tools/list has no call parameters, so its credential can only come from the spec. */
    private static McpClientAdapter adapterWithStaticToken(StubClient client) throws Exception {
        return new McpClientAdapter(null, spec("s3cret", ""), client);
    }

    @Test
    void listToolsShouldGoWithoutACredentialThatOnlyACallFills() throws Exception {
        StubClient client = new StubClient();
        client.answer = req -> listPage(req, null);

        adapter(client, "").listTools();

        assertNull(client.requests.get(0).getChallengeResponse(),
                "#843: no half-rendered credential on tools/list");
    }

    @Test
    void listToolsShouldSendAStaticCredential() throws Exception {
        StubClient client = new StubClient();
        client.answer = req -> listPage(req, null);

        adapterWithStaticToken(client).listTools();

        assertEquals("s3cret", client.requests.get(0).getChallengeResponse().getRawValue());
    }

    @Test
    void toolsCallShouldNotSendACredentialWhoseVariableHasNoValue() throws Exception {
        StubClient client = new StubClient();

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> adapter(client, "").prepare("get-invoice", Map.of("invoice-id", "1"))
                        .invoke());

        assertTrue(error.getMessage().contains("[token]"), error.getMessage());
        assertEquals(0, client.requests.size(), "nothing was sent upstream (#843)");
    }

    @Test
    void specShouldDeserializeAsMcpClientSpecWithToolKeyedByUpstreamName() throws Exception {
        McpClientSpec spec = spec("");

        assertEquals("https://billing.example.com/mcp", spec.getEndpoint());
        assertFalse(spec.isDiscoveryVerify());
        assertEquals("get-invoice", spec.getTools().get("get-invoice").getName());
        assertEquals(2, spec.getTools().get("get-invoice").getInputParameters().size());
    }

    @Test
    void prepareShouldReturnNullForUndeclaredTool() throws Exception {
        assertNull(adapter(new StubClient(), "").prepare("other", Map.of()));
    }

    @Test
    void prepareShouldFailWhenRequiredArgumentIsMissing() throws Exception {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> adapter(new StubClient(), "").prepare("get-invoice", Map.of()));

        assertTrue(error.getMessage().contains("'invoice-id'"), error.getMessage());
    }

    @Test
    void prepareShouldLeaveOutMissingArgumentWhenRequiredIsNotDeclared() throws Exception {
        // `locale` does not declare `required`: an MCP tool input is optional by default (#977).
        assertNotNull(adapter(new StubClient(), "").prepare("get-invoice",
                Map.of("invoice-id", "1")));
    }

    @Test
    void toolsCallShouldCarryStatelessEnvelopeHeadersMetaAuthAndDeclaredArgumentsOnly()
            throws Exception {
        StubClient client = new StubClient();
        client.answer = req -> json(200, rpcResult(req,
                "{\"content\":[],\"structuredContent\":{\"amount\":{\"total\":3}},"
                        + "\"resultType\":\"complete\"}"));

        adapter(client, "").prepare("get-invoice",
                Map.of("invoice-id", "INV-1", "token", "s3cret", "undeclared", "x")).invoke();

        Request request = client.requests.get(0);
        JsonNode body = JSON.readTree(client.bodies.get(0));
        assertEquals("tools/call", body.path("method").asString());
        assertEquals("get-invoice", body.path("params").path("name").asString());
        assertEquals("INV-1", body.path("params").path("arguments").path("invoice-id").asString());
        assertFalse(body.path("params").path("arguments").has("undeclared"));
        assertFalse(body.path("params").path("arguments").has("locale"));
        assertEquals(McpStreamableHttpTransport.PROTOCOL_VERSION, body.path("params")
                .path("_meta").path(McpStreamableHttpTransport.META_PROTOCOL_VERSION).asString());
        assertEquals("tools/call", request.getHeaders().getFirstValue("Mcp-Method", true));
        assertEquals("get-invoice", request.getHeaders().getFirstValue("Mcp-Name", true));
        assertEquals(McpStreamableHttpTransport.PROTOCOL_VERSION,
                request.getHeaders().getFirstValue("MCP-Protocol-Version", true));
        assertEquals("s3cret", request.getChallengeResponse().getRawValue());
        assertNull(request.getHeaders().getFirstValue("Mcp-Session-Id", true));
    }

    /** #979: a consumed tool's input default is sent when the calling step leaves it out. */
    @Test
    void toolsCallShouldSendInputDefaultWhenArgumentIsAbsent() throws Exception {
        McpClientSpec spec = (McpClientSpec) YAML.readValue("""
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
                """, ClientSpec.class);
        StubClient client = new StubClient();
        client.answer = req -> json(200, rpcResult(req,
                "{\"content\":[],\"structuredContent\":{},\"resultType\":\"complete\"}"));

        new McpClientAdapter(null, spec, client)
                .prepare("list-invoices", Map.of("status", "paid")).invoke();

        JsonNode arguments = JSON.readTree(client.bodies.get(0)).path("params").path("arguments");
        assertEquals(JSON.readTree("{\"size\":50,\"status\":\"paid\"}"), arguments);
    }

    /** #979: a credential template reads the same defaulted value as the arguments. */
    @Test
    void toolsCallShouldRenderCredentialFromInputDefault() throws Exception {
        McpClientSpec spec = (McpClientSpec) YAML.readValue("""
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
                """, ClientSpec.class);
        StubClient client = new StubClient();
        client.answer = req -> json(200, rpcResult(req,
                "{\"content\":[],\"structuredContent\":{},\"resultType\":\"complete\"}"));

        new McpClientAdapter(null, spec, client).prepare("list-invoices", Map.of()).invoke();

        assertEquals("guest", client.requests.get(0).getChallengeResponse().getRawValue());
        assertEquals("guest", JSON.readTree(client.bodies.get(0)).path("params")
                .path("arguments").path("tenant").asString());
    }

    /** #998: an argument named like the caller root never gets the root, with every claim. */
    @Test
    void toolsCallShouldNotSendTheCallerRootAsAnArgumentOfTheSameName() throws Exception {
        McpClientSpec spec = (McpClientSpec) YAML.readValue("""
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
                """, ClientSpec.class);
        StubClient client = new StubClient();
        client.answer = req -> json(200, rpcResult(req,
                "{\"content\":[],\"structuredContent\":{},\"resultType\":\"complete\"}"));
        Map<String, Object> parameters = new java.util.HashMap<>();
        parameters.put("status", "paid");
        parameters.put(Resolver.CALLER_ROOT, new CallerRoot(
                Map.of("claims", Map.of("sub", "alice", "email", "alice@example.com"))));

        new McpClientAdapter(null, spec, client).prepare("list-invoices", parameters).invoke();

        JsonNode arguments = JSON.readTree(client.bodies.get(0)).path("params").path("arguments");
        assertEquals(JSON.readTree("{\"status\":\"paid\"}"), arguments);
    }

    /** #998: a required argument named like the caller root is missing, not the root. */
    @Test
    void prepareShouldFailWhenARequiredArgumentNamedLikeTheCallerRootHasOnlyTheRoot()
            throws Exception {
        McpClientSpec spec = (McpClientSpec) YAML.readValue("""
                type: mcp
                namespace: billing
                endpoint: https://billing.example.com/mcp
                discovery: off
                tools:
                  list-invoices:
                    description: List invoices
                    inputParameters:
                      auth: { type: string, description: Anything, required: true }
                """, ClientSpec.class);
        Map<String, Object> parameters = Map.of(Resolver.CALLER_ROOT,
                new CallerRoot(Map.of("claims", Map.of("sub", "alice"))));

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> new McpClientAdapter(null, spec, new StubClient())
                        .prepare("list-invoices", parameters));

        assertTrue(error.getMessage().contains("'auth'"), error.getMessage());
        assertFalse(error.getMessage().contains("alice"), error.getMessage());
    }

    @Test
    void toolsCallShouldDeclareEmptyClientCapabilitiesInMeta() throws Exception {
        StubClient client = new StubClient();
        client.answer = req -> json(200, rpcResult(req,
                "{\"content\":[],\"structuredContent\":{\"amount\":{\"total\":3}},"
                        + "\"resultType\":\"complete\"}"));

        adapter(client, "").prepare("get-invoice",
                Map.of("invoice-id", "INV-1", "token", "s3cret")).invoke();

        JsonNode capabilities = JSON.readTree(client.bodies.get(0)).path("params").path("_meta")
                .path(McpStreamableHttpTransport.META_CLIENT_CAPABILITIES);
        assertTrue(capabilities.isObject(), "#949: MCP 2026-07-28 requires every request to"
                + " declare its client capabilities in _meta, but none were sent");
        assertTrue(capabilities.isEmpty(), "#949: the client handles no input_required result,"
                + " so it must declare no capability, but got " + capabilities);
    }

    @Test
    void structuredContentShouldBeTheResponseDocument() throws Exception {
        StubClient client = new StubClient();
        client.answer = req -> json(200, rpcResult(req,
                "{\"content\":[{\"type\":\"text\",\"text\":\"ignored\"}],"
                        + "\"structuredContent\":{\"amount\":{\"total\":7}}}"));

        ConsumedResult result = adapter(client, "")
                .prepare("get-invoice", Map.of("invoice-id", "1", "token", "s3cret")).invoke();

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
        StubClient client = new StubClient();
        client.answer = req -> json(200, rpcResult(req,
                "{\"isError\":true,\"content\":[{\"type\":\"text\",\"text\":\"boom\"}],"
                        + "\"structuredContent\":{\"x\":1}}"));

        McpClientException error = assertThrows(McpClientException.class, () -> adapter(client,
                "").prepare("get-invoice", Map.of("invoice-id", "1", "token", "s3cret")).invoke());

        assertTrue(error.getMessage().contains("boom"));
    }

    @Test
    void inputRequiredFromAToolThatMayNotAskShouldFailNamingTheDeclaration() throws Exception {
        StubClient client = new StubClient();
        client.answer = req -> json(200, rpcResult(req,
                "{\"resultType\":\"input_required\",\"content\":[]}"));

        McpClientException error = assertThrows(McpClientException.class, () -> adapter(client,
                "").prepare("get-invoice", Map.of("invoice-id", "1", "token", "s3cret")).invoke());

        assertTrue(error.getMessage().contains("mayElicit: true"), error.getMessage());
    }

    @Test
    void unsupportedProtocolVersionShouldFailWithDedicatedMessage() throws Exception {
        StubClient client = new StubClient();
        client.answer = req -> json(400, "{\"jsonrpc\":\"2.0\",\"id\":" + req.path("id")
                + ",\"error\":{\"code\":-32022,\"message\":\"Unsupported protocol version\"}}");

        McpClientException error = assertThrows(McpClientException.class, () -> adapter(client,
                "").prepare("get-invoice", Map.of("invoice-id", "1", "token", "s3cret")).invoke());

        assertTrue(error.getMessage().contains("Only stateless upstreams are supported"),
                error.getMessage());
        assertEquals(1, client.requests.size(),
                "An upstream that lists no version it supports is not asked again");
    }

    /** The error an upstream answers when it refuses the version, listing the ones it supports. */
    private static Response unsupportedVersion(JsonNode request, String supported) {
        return json(400, "{\"jsonrpc\":\"2.0\",\"id\":" + request.path("id")
                + ",\"error\":{\"code\":-32022,\"message\":\"Unsupported protocol version\","
                + "\"data\":{\"supported\":[" + supported + "],\"requested\":\"2026-07-28\"}}}");
    }

    @Test
    void anUnsupportedVersionErrorListingOurVersionShouldBeRetriedOnceUnderANewId()
            throws Exception {
        StubClient client = new StubClient();
        client.answer = req -> client.bodies.size() == 1
                ? unsupportedVersion(req, "\"" + McpStreamableHttpTransport.PROTOCOL_VERSION + "\"")
                : json(200, rpcResult(req, "{\"content\":[],\"structuredContent\":"
                        + "{\"amount\":{\"total\":3}},\"resultType\":\"complete\"}"));

        adapter(client, "").prepare("get-invoice",
                Map.of("invoice-id", "INV-1", "token", "s3cret")).invoke();

        assertEquals(2, client.bodies.size(), "The refused request is sent once more");
        JsonNode first = JSON.readTree(client.bodies.get(0));
        JsonNode retry = JSON.readTree(client.bodies.get(1));
        assertFalse(first.path("id").equals(retry.path("id")), "The retry has an id of its own");
        assertEquals(McpStreamableHttpTransport.PROTOCOL_VERSION, retry.path("params")
                .path("_meta").path(McpStreamableHttpTransport.META_PROTOCOL_VERSION).asString());
        assertEquals(McpStreamableHttpTransport.PROTOCOL_VERSION,
                client.requests.get(1).getHeaders().getFirstValue("MCP-Protocol-Version"));
    }

    @Test
    void anUnsupportedVersionErrorShouldNotBeRetriedMoreThanOnce() throws Exception {
        StubClient client = new StubClient();
        client.answer = req -> unsupportedVersion(req,
                "\"" + McpStreamableHttpTransport.PROTOCOL_VERSION + "\"");

        McpClientException error = assertThrows(McpClientException.class, () -> adapter(client,
                "").prepare("get-invoice", Map.of("invoice-id", "1", "token", "s3cret")).invoke());

        assertTrue(error.getMessage().contains("does not support protocol"), error.getMessage());
        assertEquals(2, client.requests.size(), "A second refusal stands");
    }

    @Test
    void anUnsupportedVersionErrorListingOnlyOtherVersionsShouldNotBeRetried() throws Exception {
        StubClient client = new StubClient();
        client.answer = req -> unsupportedVersion(req, "\"2025-11-25\"");

        assertThrows(McpClientException.class, () -> adapter(client, "")
                .prepare("get-invoice", Map.of("invoice-id", "1", "token", "s3cret")).invoke());

        assertEquals(1, client.requests.size(), "No version both sides support: no retry");
    }

    @Test
    void everyRequestShouldNameTheClientInMeta() throws Exception {
        StubClient client = new StubClient();
        client.answer = req -> json(200, rpcResult(req,
                "{\"content\":[],\"structuredContent\":{},\"resultType\":\"complete\"}"));

        adapter(client, "").prepare("get-invoice",
                Map.of("invoice-id", "INV-1", "token", "s3cret")).invoke();

        JsonNode clientInfo = JSON.readTree(client.bodies.get(0)).path("params").path("_meta")
                .path(McpStreamableHttpTransport.META_CLIENT_INFO);
        assertEquals("ikanos", clientInfo.path("name").asString(), clientInfo.toString());
        assertEquals(VersionHelper.getEngineVersion(), clientInfo.path("version").asString(),
                clientInfo.toString());
    }

    @Test
    void httpErrorWithoutJsonRpcBodyShouldReportHttpStatus() throws Exception {
        StubClient client = new StubClient();
        client.answer = req -> json(503, "");

        McpClientException error = assertThrows(McpClientException.class, () -> adapter(client,
                "").prepare("get-invoice", Map.of("invoice-id", "1", "token", "s3cret")).invoke());

        assertTrue(error.getMessage().contains("HTTP 503"), error.getMessage());
    }

    @Test
    void httpErrorWithHtmlBodyShouldReportHttpStatusNotJsonFailure() throws Exception {
        StubClient client = new StubClient();
        client.answer = req -> {
            Response r = new Response(new Request());
            r.setStatus(Status.CLIENT_ERROR_UNAUTHORIZED);
            r.setEntity("<html><body><h1>401 Authorization Required</h1>"
                    + "x".repeat(500) + "</body></html>", MediaType.TEXT_HTML);
            return r;
        };

        McpClientException error = assertThrows(McpClientException.class, () -> adapter(client,
                "").prepare("get-invoice", Map.of("invoice-id", "1", "token", "s3cret")).invoke());

        assertTrue(error.getMessage().contains("HTTP 401"), error.getMessage());
        assertTrue(error.getMessage().contains("401 Authorization Required"), error.getMessage());
        assertFalse(error.getMessage().contains("not JSON"), error.getMessage());
        assertTrue(error.getMessage().length() < 400, "excerpt must be bounded");
    }

    @Test
    void httpErrorWithNonJsonRpcJsonBodyShouldReportHttpStatus() throws Exception {
        for (String body : List.of("{\"error\":\"invalid_token\"}",
                "{\"error\":\"unauthorized\",\"error_description\":\"Token expired\"}")) {
            StubClient client = new StubClient();
            client.answer = req -> json(401, body);

            McpClientException error = assertThrows(McpClientException.class,
                    () -> adapter(client, "").prepare("get-invoice", Map.of("invoice-id", "1", "token", "s3cret"))
                            .invoke());

            assertTrue(error.getMessage().contains("HTTP 401"), error.getMessage());
            assertTrue(error.getMessage().contains(body), error.getMessage());
            assertFalse(error.getMessage().contains("failed: 0"), error.getMessage());
        }
    }

    @Test
    void eventStreamShouldYieldTheResponseMatchingTheRequestId() {
        String sse = """
                event: message
                data: {"jsonrpc":"2.0","method":"notifications/progress","params":{}}

                event: message
                data: {"jsonrpc":"2.0","id":9,"result":{"ok":true}}

                """;

        JsonNode message = McpStreamableHttpTransport.fromEventStream(sse, 9);

        assertTrue(message.path("result").path("ok").asBoolean());
    }

    @Test
    void eventStreamResponseShouldBeUnwrapped() throws Exception {
        StubClient client = new StubClient();
        client.answer = req -> {
            Response r = new Response(new Request());
            r.setStatus(Status.SUCCESS_OK);
            r.setEntity("data: " + rpcResult(req, "{\"structuredContent\":{\"amount\":"
                    + "{\"total\":5}}}") + "\n\n", MediaType.valueOf("text/event-stream"));
            return r;
        };

        ConsumedResult result = adapter(client, "")
                .prepare("get-invoice", Map.of("invoice-id", "1", "token", "s3cret")).invoke();

        assertEquals(5, result.document().path("amount").path("total").asInt());
    }

    /** Serves {@code content} once, then fails the test if anything reads past it. */
    private static Reader openStream(String content) {
        return new Reader() {
            private boolean served;

            @Override
            public int read(char[] buffer, int offset, int length) throws IOException {
                if (served) {
                    throw new AssertionError("read past the matching event: stream kept open");
                }
                served = true;
                int n = Math.min(length, content.length());
                content.getChars(0, n, buffer, offset);
                return n;
            }

            @Override
            public void close() {
                // nothing to release
            }
        };
    }

    @Test
    void eventStreamShouldStopReadingAtTheMatchingResponse() {
        String sse = "data: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\"}\n\n"
                + "data: {\"jsonrpc\":\"2.0\",\"id\":4,\"result\":{\"ok\":true}}\n\n";

        JsonNode message = McpStreamableHttpTransport.fromEventStream(openStream(sse), 4,
                McpStreamableHttpTransport.MAX_RESPONSE_CHARS);

        assertTrue(message.path("result").path("ok").asBoolean());
    }

    @Test
    void eventStreamShouldFailPastTheSizeCap() {
        String sse = "data: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\"}\n\n"
                .repeat(10);

        McpClientException error = assertThrows(McpClientException.class,
                () -> McpStreamableHttpTransport.fromEventStream(new StringReader(sse), 4,
                        100));

        assertTrue(error.getMessage().contains("exceeds 100 characters"), error.getMessage());
    }

    private static JsonNode upstreamTool(String json) throws Exception {
        return JSON.readTree(json);
    }

    @Test
    void verifyShouldReportMissingToolUnknownArgumentAndUndeclaredRequiredArgument()
            throws Exception {
        McpClientAdapter adapter = adapter(new StubClient(), "");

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
        McpClientAdapter adapter = adapter(new StubClient(), "");

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> adapter.verify(List.of()));

        assertTrue(error.getMessage().contains("tool 'get-invoice' not found upstream"));
    }

    @Test
    void verifyShouldRefuseRemoteRefInUpstreamOutputSchema() throws Exception {
        McpClientAdapter adapter = new McpClientAdapter(null, (McpClientSpec) YAML.readValue("""
                type: mcp
                namespace: billing
                endpoint: https://billing.example.com/mcp
                tools:
                  get-invoice:
                    description: Retrieve one invoice
                """, ClientSpec.class), new StubClient());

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
        McpClientAdapter adapter = new McpClientAdapter(null, (McpClientSpec) YAML.readValue("""
                type: mcp
                namespace: billing
                endpoint: https://billing.example.com/mcp
                tools:
                  get-invoice:
                    description: Retrieve one invoice
                """, ClientSpec.class), new StubClient());

        adapter.verify(List.of(upstreamTool("""
                {"name":"get-invoice","inputSchema":{"type":"object"},
                 "outputSchema":{"type":"object","properties":{"total":{"$ref":"#/$defs/n"}},
                 "required":["total"],"$defs":{"n":{"type":"number"}}}}""")));

        assertThrows(McpClientException.class, () -> adapter.validate("get-invoice",
                JSON.createObjectNode().put("total", "not-a-number")));
    }

    // --- SEP-2243: x-mcp-header annotations -------------------------------------------------

    /** get-invoice as an upstream lists it, with the given annotations on its two arguments. */
    private static String annotatedTool(String invoiceAnnotation, String localeAnnotation) {
        return """
                {"name":"get-invoice","inputSchema":{"type":"object","properties":{
                  "invoice-id":{"type":"string"%s},
                  "locale":{"type":"string"%s}},
                 "required":["invoice-id"]}}""".formatted(
                invoiceAnnotation == null ? "" : ",\"x-mcp-header\":\"" + invoiceAnnotation + "\"",
                localeAnnotation == null ? "" : ",\"x-mcp-header\":\"" + localeAnnotation + "\"");
    }

    private static Response completeResult(JsonNode request) {
        return json(200, rpcResult(request, "{\"content\":[],\"structuredContent\":"
                + "{\"amount\":{\"total\":3}},\"resultType\":\"complete\"}"));
    }

    private static Response headerMismatch(JsonNode request) {
        return json(400, "{\"jsonrpc\":\"2.0\",\"id\":" + request.path("id")
                + ",\"error\":{\"code\":-32020,\"message\":\"Header mismatch: missing"
                + " Mcp-Param-Invoice\"}}");
    }

    @Test
    void toolsCallShouldMirrorAnnotatedArgumentsIntoMcpParamHeaders() throws Exception {
        StubClient client = new StubClient();
        client.answer = McpClientAdapterTest::completeResult;
        McpClientAdapter adapter = adapter(client, "");
        adapter.verify(List.of(upstreamTool(annotatedTool("Invoice", "Locale"))));

        adapter.prepare("get-invoice", Map.of("invoice-id", "INV 1", "token", "s3cret")).invoke();

        Request request = client.requests.get(0);
        assertEquals("INV 1", request.getHeaders().getFirstValue("Mcp-Param-Invoice", true));
        assertNull(request.getHeaders().getFirstValue("Mcp-Param-Locale", true),
                "An absent argument sends no header");
    }

    @Test
    void toolsCallShouldBase64AnAnnotatedValueThatIsNotHeaderSafe() throws Exception {
        StubClient client = new StubClient();
        client.answer = McpClientAdapterTest::completeResult;
        McpClientAdapter adapter = adapter(client, "");
        adapter.verify(List.of(upstreamTool(annotatedTool("Invoice", null))));

        adapter.prepare("get-invoice", Map.of("invoice-id", "line1\nline2", "token", "s3cret"))
                .invoke();

        assertEquals("=?base64?bGluZTEKbGluZTI=?=",
                client.requests.get(0).getHeaders().getFirstValue("Mcp-Param-Invoice", true));
    }

    @Test
    void toolsCallShouldSendNoMcpParamHeaderForAToolWithoutAnnotations() throws Exception {
        StubClient client = new StubClient();
        client.answer = McpClientAdapterTest::completeResult;
        McpClientAdapter adapter = adapter(client, "");
        adapter.verify(List.of(upstreamTool(annotatedTool(null, null))));

        adapter.prepare("get-invoice", Map.of("invoice-id", "INV-1", "token", "s3cret")).invoke();

        assertTrue(client.requests.get(0).getHeaders().stream()
                .noneMatch(header -> header.getName().startsWith("Mcp-Param-")));
    }

    @Test
    void verifyShouldExcludeAToolWithAnInvalidAnnotationWithoutFailingDiscovery()
            throws Exception {
        StubClient client = new StubClient();
        McpClientAdapter adapter = adapter(client, "");

        adapter.verify(List.of(upstreamTool(annotatedTool("Region", "region"))));

        McpClientException error = assertThrows(McpClientException.class, () -> adapter
                .prepare("get-invoice", Map.of("invoice-id", "1", "token", "s3cret")).invoke());
        assertTrue(error.getMessage().contains("is excluded"), error.getMessage());
        assertTrue(error.getMessage().contains("repeats another annotation"), error.getMessage());
        assertEquals(0, client.requests.size(), "An excluded tool is never called");
    }

    @Test
    void verifyShouldStillReportOtherMismatchesOfAValidTool() throws Exception {
        McpClientAdapter adapter = adapter(new StubClient(), "");

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> adapter.verify(List.of(upstreamTool("""
                        {"name":"get-invoice","inputSchema":{"type":"object","properties":{
                          "invoice-id":{"type":"string","x-mcp-header":"Invoice"},
                          "tenant":{"type":"string"}},"required":["tenant"]}}"""))));

        assertTrue(error.getMessage().contains("argument 'locale' unknown upstream"),
                error.getMessage());
    }

    @Test
    void headerMismatchShouldListToolsAgainAndRetryWithTheNewHeaders() throws Exception {
        StubClient client = new StubClient();
        client.answer = req -> {
            if ("tools/list".equals(req.path("method").asString())) {
                return json(200, rpcResult(req,
                        "{\"tools\":[" + annotatedTool("Invoice", null) + "]}"));
            }
            Request sent = client.requests.get(client.requests.size() - 1);
            return sent.getHeaders().getFirstValue("Mcp-Param-Invoice", true) == null
                    ? headerMismatch(req) : completeResult(req);
        };

        adapter(client, "").prepare("get-invoice",
                Map.of("invoice-id", "INV-1", "token", "s3cret")).invoke();

        assertEquals(3, client.requests.size(), "refused call, tools/list, retried call");
        assertEquals("tools/list", JSON.readTree(client.bodies.get(1)).path("method").asString());
        assertEquals("INV-1",
                client.requests.get(2).getHeaders().getFirstValue("Mcp-Param-Invoice", true));
    }

    @Test
    void relearnParamHeadersShouldCompareWithTheHeadersTheRefusedCallUsed() throws Exception {
        StubClient client = new StubClient();
        client.answer = req -> json(200, rpcResult(req,
                "{\"tools\":[" + annotatedTool("Invoice", null) + "]}"));
        McpClientAdapter adapter = adapter(client, "");
        // A concurrent refused call already relisted the tool and stored its new annotations
        adapter.verify(List.of(upstreamTool(annotatedTool("Invoice", null))));

        assertTrue(adapter.relearnParamHeaders("get-invoice", McpParamHeaders.NONE),
                "This call went without the header: a retry with it may succeed");
        assertFalse(adapter.relearnParamHeaders("get-invoice",
                adapter.paramHeaders("get-invoice")), "Sent with the listed headers already");
    }

    @Test
    void headerMismatchShouldNotBeRetriedWhenTheAnnotationsDidNotChange() throws Exception {
        StubClient client = new StubClient();
        client.answer = req -> "tools/list".equals(req.path("method").asString())
                ? json(200, rpcResult(req, "{\"tools\":[" + annotatedTool(null, null) + "]}"))
                : headerMismatch(req);

        McpClientException error = assertThrows(McpClientException.class, () -> adapter(client,
                "").prepare("get-invoice", Map.of("invoice-id", "1", "token", "s3cret")).invoke());

        assertTrue(error.getMessage().contains("refused the request headers"), error.getMessage());
        assertEquals(2, client.requests.size(), "refused call and tools/list, no retry");
    }

    @Test
    void headerMismatchShouldExcludeAToolWhoseRelistedAnnotationIsInvalid() throws Exception {
        StubClient client = new StubClient();
        client.answer = req -> "tools/list".equals(req.path("method").asString())
                ? json(200, rpcResult(req, "{\"tools\":[" + annotatedTool("Bad Name", null)
                        + "]}"))
                : headerMismatch(req);
        McpClientAdapter adapter = adapter(client, "");

        assertThrows(McpClientException.class, () -> adapter
                .prepare("get-invoice", Map.of("invoice-id", "1", "token", "s3cret")).invoke());
        McpClientException error = assertThrows(McpClientException.class, () -> adapter
                .prepare("get-invoice", Map.of("invoice-id", "1", "token", "s3cret")).invoke());

        assertTrue(error.getMessage().contains("is excluded"), error.getMessage());
        assertEquals(2, client.requests.size(), "The excluded tool is not called again");
    }

    @Test
    void mcpNameShouldBeBase64WhenTheNameIsNotHeaderSafe() throws Exception {
        StubClient client = new StubClient();
        client.answer = req -> json(200, rpcResult(req, "{}"));
        McpStreamableHttpTransport transport =
                new McpStreamableHttpTransport(client, "https://billing.example.com/mcp", null);

        transport.call("tools/call", "caf\u00e9", JSON.createObjectNode(), Map.of());

        assertEquals("=?base64?Y2Fmw6k=?=",
                client.requests.get(0).getHeaders().getFirstValue("Mcp-Name", true));
    }

    private static Response listPage(JsonNode request, String nextCursor) {
        String next = nextCursor == null ? "" : ",\"nextCursor\":\"" + nextCursor + "\"";
        return json(200, rpcResult(request, "{\"tools\":[]" + next + "}"));
    }

    @Test
    void listToolsShouldFailWhenCursorRepeats() throws Exception {
        StubClient client = new StubClient();
        client.answer = req -> listPage(req, "same");

        McpClientException error = assertThrows(McpClientException.class,
                () -> adapterWithStaticToken(client).listTools());

        assertTrue(error.getMessage().contains("repeated tools/list cursor 'same'"),
                error.getMessage());
        assertEquals(2, client.requests.size());
    }

    @Test
    void listToolsShouldFailPastThePageCap() throws Exception {
        StubClient client = new StubClient();
        client.answer = req -> listPage(req, "c" + req.path("id").asLong());

        McpClientException error = assertThrows(McpClientException.class,
                () -> adapterWithStaticToken(client).listTools());

        assertTrue(error.getMessage().contains("more than " + McpClientAdapter.MAX_LIST_PAGES),
                error.getMessage());
        assertEquals(McpClientAdapter.MAX_LIST_PAGES, client.requests.size());
    }

    @Test
    void listToolsShouldFollowDistinctCursorsToTheEnd() throws Exception {
        StubClient client = new StubClient();
        client.answer = req -> listPage(req, req.path("id").asLong() < 3 ? "c"
                + req.path("id").asLong() : null);

        adapterWithStaticToken(client).listTools();

        assertEquals(3, client.requests.size());
    }

    private static McpClientAdapter adapterWithSchema(String validateOutput) throws Exception {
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
        McpClientAdapter adapter = new McpClientAdapter(null,
                (McpClientSpec) YAML.readValue(yaml, ClientSpec.class), new StubClient());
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

        assertThrows(IllegalArgumentException.class,
                () -> new McpClientAdapter(null, spec, new StubClient()));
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
        StubClient client = new StubClient();
        client.answer = req -> json(200, rpcResult(req, "{}"));
        McpClientAdapter adapter =
                new McpClientAdapter(capabilityWithBearerToken(), spec(""), client);

        String sealed = adapter.sealCredentials(
                Map.of("token", "t-123", "invoice-id", "INV-1"));
        assertFalse(sealed.contains("t-123"), "The journal never holds the token in clear");
        adapter.cancelTask("task-1", sealed);

        assertEquals("tasks/cancel", JSON.readTree(client.bodies.get(0)).path("method")
                .asString());
        assertEquals("t-123", client.requests.get(0).getChallengeResponse().getRawValue());
    }

    @Test
    void aCancelShouldAuthenticateWithTheCallerClaimsOfTheInvocation() throws Exception {
        // #998 after #958: the sealed caller root opens as a plain map, which a claim read
        // refuses; the sealed mark makes it the caller root again
        StubClient client = new StubClient();
        client.answer = req -> json(200, rpcResult(req, "{}"));
        McpClientAdapter adapter = new McpClientAdapter(capabilityWithBearerToken(),
                spec("{{auth.claims.sub}}", ""), client);

        String sealed = adapter.sealCredentials(Map.of("auth",
                new io.ikanos.engine.util.CallerRoot(Map.of("claims", Map.of("sub", "alice"))),
                "invoice-id", "INV-1"));
        adapter.cancelTask("task-1", sealed);

        assertEquals(1, client.requests.size(), "The cancel reaches the upstream");
        assertEquals("alice", client.requests.get(0).getChallengeResponse().getRawValue());
    }

    @Test
    void aCancelShouldNotReadClaimsFromAnInputNamedAuth() throws Exception {
        StubClient client = new StubClient();
        client.answer = req -> json(200, rpcResult(req, "{}"));
        McpClientAdapter adapter = new McpClientAdapter(capabilityWithBearerToken(),
                spec("{{auth.claims.sub}}", ""), client);

        String sealed = adapter.sealCredentials(
                Map.of("auth", Map.of("claims", Map.of("sub", "mallory"))));
        adapter.cancelTask("task-1", sealed);

        assertTrue(client.requests.isEmpty(),
                "Only the engine's caller root is read as claims, never an input named auth");
    }

    @Test
    void onlyTheParametersTheCredentialsUseShouldBeSealed() throws Exception {
        Capability capability = capabilityWithBearerToken();
        McpClientAdapter adapter = new McpClientAdapter(capability, spec(""), new StubClient());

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
                spec("{{#auth}}{{token}}{{/auth}}", ""), new StubClient());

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
            super(Protocol.HTTP);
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
            response.setStatus(Status.SUCCESS_OK);
            response.setEntity("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"tools\":"
                    + "[{\"name\":\"get-invoice\",\"inputSchema\":{\"type\":\"object\"}}]}}",
                    MediaType.APPLICATION_JSON);
        }

        @Override
        public synchronized void start() {
            // no connector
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

        assertEquals(2, client.requests.size());
        Form token = new Form(client.bodies.get(0));
        assertEquals("https://billing.example.com/mcp", token.getFirstValue("resource"));
        assertEquals("mcp-token", client.requests.get(1).getChallengeResponse().getRawValue());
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

        // token, tools/list refused, token renewed, tools/list again
        assertEquals(4, client.requests.size());
        assertEquals("mcp-token-2", client.requests.get(3).getChallengeResponse().getRawValue());
    }
}
