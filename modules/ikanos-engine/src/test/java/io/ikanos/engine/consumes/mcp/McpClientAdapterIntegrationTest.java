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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Application;
import org.restlet.Component;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.MediaType;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import org.restlet.representation.StringRepresentation;
import org.restlet.routing.Router;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.mcp.McpServerAdapter;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.VersionHelper;
import io.modelcontextprotocol.spec.McpSchema;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.utils.TestUtils;

/**
 * Ikanos-to-Ikanos composition over MCP (design doc {@code mcp-client-adapter.md} §6).
 *
 * <p>A publisher capability exposes {@code get-invoice} over MCP Streamable HTTP, backed by a local
 * HTTP stub. A consumer capability declares {@code consumes: type: mcp} against the publisher,
 * composes the tool in an aggregate flow, and re-exposes it. Everything runs in-process on free
 * ports; no external network.</p>
 */
class McpClientAdapterIntegrationTest {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final ObjectMapper YAML = IkanosMappers.lenientYaml();
    private static final String IKANOS = VersionHelper.getSchemaVersion();

    private Component erp;
    private Capability publisher;
    private Capability consumer;
    private int mcpPort;

    @BeforeEach
    void setUp() throws Exception {
        int[] ports = TestUtils.freePorts(2);
        int erpPort = ports[0];
        mcpPort = ports[1];
        erp = erpStub(erpPort);
        erp.start();
        publisher = capability(publisherYaml(erpPort, mcpPort));
        publisher.start();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (consumer != null) {
            consumer.stop();
        }
        publisher.stop();
        erp.stop();
    }

    private static Capability capability(String yaml) throws Exception {
        return new Capability(YAML.readValue(yaml, IkanosSpec.class));
    }


    private Component erpStub(int port) {
        Component component = new Component();
        component.getServers().add(Protocol.HTTP, port);
        component.getDefaultHost().attach(new Application() {
            @Override
            public Restlet createInboundRoot() {
                Router router = new Router(getContext());
                router.attach("/invoices/{id}", new Restlet() {
                    @Override
                    public void handle(Request request, Response response) {
                        String id = (String) request.getAttributes().get("id");
                        if ("missing".equals(id)) {
                            response.setStatus(Status.CLIENT_ERROR_NOT_FOUND);
                            return;
                        }
                        response.setStatus(Status.SUCCESS_OK);
                        response.setEntity(new StringRepresentation("""
                                {"InvoiceID":"%s","Totals":{"Gross":"125.5","Currency":"EUR"},
                                 "State":"PAID"}""".formatted(id), MediaType.APPLICATION_JSON));
                    }
                });
                return router;
            }
        });
        return component;
    }

    private static String publisherYaml(int erpPort, int mcpPort) {
        return """
                ikanos: "%s"
                capability:
                  consumes:
                    - type: http
                      namespace: erp
                      baseUri: http://localhost:%d
                      resources:
                        invoice:
                          path: /invoices/{{invoice-id}}
                          operations:
                            get-invoice:
                              method: GET
                              inputParameters:
                                invoice-id:
                                  in: path
                  exposes:
                    - type: mcp
                      transport: http
                      address: localhost
                      port: %d
                      namespace: billing-mcp
                      tools:
                        get-invoice:
                          description: Retrieve one invoice
                          hints: { readOnly: true, idempotent: true }
                          inputParameters:
                            invoice-id: { type: string, description: Invoice identifier }
                          call: erp.get-invoice
                          with:
                            invoice-id: billing-mcp.invoice-id
                          outputParameters:
                            - type: object
                              properties:
                                id:     { type: string, mapping: $.InvoiceID }
                                amount:
                                  type: object
                                  properties:
                                    total:    { type: number, mapping: $.Totals.Gross }
                                    currency: { type: string, mapping: $.Totals.Currency }
                                status: { type: string, mapping: $.State }
                        plain-text:
                          description: Mock tool returning a plain JSON text block
                          outputParameters:
                            greeting:
                              type: string
                              value: hello
                """.formatted(IKANOS, erpPort, mcpPort);
    }

    private String consumerYaml(String discovery, String extraTool) {
        return """
                ikanos: "%s"
                capability:
                  consumes:
                    - type: mcp
                      namespace: billing
                      description: Vendor billing capability
                      endpoint: http://localhost:%d/
                      authentication:
                        type: bearer
                        token: vendor-secret-token
                      discovery: %s
                      tools:
                        get-invoice:
                          description: Retrieve one invoice
                          hints: { readOnly: true, idempotent: true }
                          inputParameters:
                            invoice-id: { type: string, description: Invoice identifier }
                          outputParameters:
                            total:  { type: number, value: $.amount.total }
                            status: { type: string, value: $.status }
                        plain-text:
                          description: Mock tool
                          hints: { readOnly: true }
                %s
                  aggregates:
                    - namespace: collections
                      flows:
                        invoice-status:
                          description: Invoice total and status
                          inputParameters:
                            invoice-id: { type: string, description: Invoice identifier }
                          steps:
                            - name: inv
                              type: call
                              what: billing.get-invoice
                              with:
                                invoice-id: collections.invoice-id
                          mappings:
                            - { target: total,  value: $.inv.total }
                            - { target: status, value: $.inv.status }
                          outputParameters:
                            total:  { type: number }
                            status: { type: string }
                  exposes:
                    - type: mcp
                      transport: http
                      address: localhost
                      port: 0
                      namespace: collections-mcp
                      tools:
                        invoice-status:
                          description: Invoice total and status
                          ref: collections.invoice-status
                        greeting:
                          description: Pass-through of a text-only upstream tool
                          call: billing.plain-text
                """.formatted(IKANOS, mcpPort, discovery, extraTool);
    }

    private Capability startConsumer(String discovery, String extraTool) throws Exception {
        consumer = capability(consumerYaml(discovery, extraTool));
        consumer.start();
        return consumer;
    }

    private McpSchema.CallToolResult callConsumer(String tool, Map<String, Object> args)
            throws Exception {
        McpServerAdapter mcp = (McpServerAdapter) consumer.getServerAdapters().get(0);
        return mcp.getToolHandler().handleToolCall(tool, args);
    }

    private static JsonNode textPayload(McpSchema.CallToolResult result) throws Exception {
        return JSON.readTree(((McpSchema.TextContent) result.content().get(0)).text());
    }

    /**
     * #843: a token that only a call parameter fills cannot be rendered for {@code tools/list}
     * at startup, which has no call. Discovery lists the tools without a credential, rather than
     * failing the capability or sending a half-rendered one.
     */
    @Test
    void discoveryShouldListToolsWithoutACredentialThatOnlyACallFills() throws Exception {
        consumer = capability(consumerYaml("verify", "")
                .replace("token: vendor-secret-token", "token: \"{{token}}\""));

        consumer.start();

        assertInstanceOf(McpClientAdapter.class, consumer.getClientAdapters().get(0));
    }

    @Test
    void consumerShouldInstantiateMcpClientAdapter() throws Exception {
        startConsumer("verify", "");

        assertInstanceOf(McpClientAdapter.class, consumer.getClientAdapters().get(0));
    }

    @Test
    void endpointShouldBeResolvedFromBindingsAtLoadTime() throws Exception {
        Path bindings = Files.createTempFile("billing-binds", ".yaml");
        try {
            Files.writeString(bindings,
                    "billing-mcp-url: \"http://localhost:" + mcpPort + "/\"\n");
            String binds = """
                    binds:
                      - namespace: "deploy"
                        location: "%s"
                        keys:
                          BILLING_MCP_URL: "billing-mcp-url"
                    """.formatted(bindings.toUri());
            String yaml = consumerYaml("verify", "")
                    .replace("endpoint: http://localhost:" + mcpPort + "/",
                            "endpoint: \"{{BILLING_MCP_URL}}\"")
                    .replace("capability:\n", "capability:\n" + binds.indent(2));
            consumer = capability(yaml);
            consumer.start();

            McpClientAdapter billing = (McpClientAdapter) consumer.getClientAdapters().get(0);
            assertEquals("http://localhost:" + mcpPort + "/", billing.getEndpoint());
            McpSchema.CallToolResult result =
                    callConsumer("invoice-status", Map.of("invoice-id", "INV-42"));
            assertFalse(Boolean.TRUE.equals(result.isError()), String.valueOf(result.content()));
            assertEquals(125.5, textPayload(result).path("total").asDouble());
        } finally {
            Files.deleteIfExists(bindings);
        }
    }

    @Test
    void flowShouldComposeUpstreamToolThroughStructuredContent() throws Exception {
        startConsumer("verify", "");

        McpSchema.CallToolResult result =
                callConsumer("invoice-status", Map.of("invoice-id", "INV-42"));

        assertFalse(Boolean.TRUE.equals(result.isError()), String.valueOf(result.content()));
        JsonNode payload = textPayload(result);
        assertEquals(125.5, payload.path("total").asDouble());
        assertEquals("PAID", payload.path("status").asString());
    }

    @Test
    void composedToolShouldStayTypedOneHopFurther() throws Exception {
        startConsumer("verify", "");

        McpSchema.CallToolResult result =
                callConsumer("invoice-status", Map.of("invoice-id", "INV-42"));

        @SuppressWarnings("unchecked")
        Map<String, Object> structured = (Map<String, Object>) result.structuredContent();
        assertNotNull(structured, "consumer's own steps tool should publish structuredContent");
        assertEquals("PAID", structured.get("status"));
    }

    @Test
    void singleTextBlockShouldBeParsedAsJsonWhenNoStructuredContent() throws Exception {
        startConsumer("verify", "");

        McpSchema.CallToolResult result = callConsumer("greeting", Map.of());

        assertFalse(Boolean.TRUE.equals(result.isError()), String.valueOf(result.content()));
        assertEquals("hello", textPayload(result).path("greeting").asString());
    }

    @Test
    void discoveryShouldCacheUpstreamOutputSchema() throws Exception {
        startConsumer("verify", "");

        McpClientAdapter adapter = (McpClientAdapter) consumer.getClientAdapters().get(0);
        assertNotNull(adapter.outputSchema("get-invoice"));
    }

    @Test
    void discoveryShouldFailStartWhenDeclaredToolIsMissingUpstream() throws Exception {
        consumer = capability(consumerYaml("verify", """
                        no-such-tool:
                          description: Missing upstream
                          hints: { readOnly: true }
                """));

        Exception error = assertThrows(Exception.class, consumer::start);

        assertTrue(error.getMessage().contains("tool 'no-such-tool' not found upstream"),
                error.getMessage());
        consumer.stop();
        consumer = null;
    }

    @Test
    void discoveryOffShouldSkipStartupListing() throws Exception {
        startConsumer("off", """
                        no-such-tool:
                          description: Missing upstream, not checked
                          hints: { readOnly: true }
                """);

        McpClientAdapter adapter = (McpClientAdapter) consumer.getClientAdapters().get(0);
        assertEquals(null, adapter.outputSchema("get-invoice"));
    }

    @Test
    void callToUndeclaredUpstreamToolShouldFailWithMcpError() throws Exception {
        startConsumer("off", """
                        no-such-tool:
                          description: Missing upstream, not checked
                          hints: { readOnly: true }
                """);
        McpClientAdapter adapter = (McpClientAdapter) consumer.getClientAdapters().get(0);

        McpClientException error = assertThrows(McpClientException.class,
                () -> adapter.prepare("no-such-tool", Map.of()).invoke());

        assertTrue(error.getMessage().contains("Upstream MCP tools/call failed"),
                error.getMessage());
    }

    /**
     * #949: an upstream built on an MCP SDK refuses a 2026-07-28 request whose {@code _meta}
     * declares no client capabilities. The consumer must declare them, so that its startup
     * {@code tools/list} and its calls reach such an upstream.
     */
    @Test
    void consumerShouldReachAnUpstreamThatRequiresClientCapabilities() throws Exception {
        int strictPort = TestUtils.freePorts(1)[0];
        Component strict = strictUpstream(strictPort);
        strict.start();
        try {
            consumer = capability("""
                    ikanos: "%s"
                    capability:
                      consumes:
                        - type: mcp
                          namespace: strict
                          description: Upstream requiring client capabilities
                          endpoint: http://localhost:%d/
                          discovery: verify
                          tools:
                            echo:
                              description: Echoes text
                              hints: { readOnly: true }
                              inputParameters:
                                text: { type: string, description: Text to echo }
                      exposes:
                        - type: mcp
                          transport: http
                          address: localhost
                          port: 0
                          namespace: relay-mcp
                          tools:
                            relay:
                              description: Relays to the strict upstream
                              inputParameters:
                                text: { type: string, description: Text to echo }
                              call: strict.echo
                              with:
                                text: relay-mcp.text
                    """.formatted(IKANOS, strictPort));
            assertDoesNotThrow(consumer::start, "#949: the startup tools/list must declare"
                    + " client capabilities to reach an SDK-based upstream");

            McpSchema.CallToolResult result = callConsumer("relay", Map.of("text", "hi"));

            assertFalse(Boolean.TRUE.equals(result.isError()), String.valueOf(result));
            assertEquals("hi", textPayload(result).path("echo").asString(),
                    "#949: the call must reach the upstream with client capabilities");
        } finally {
            strict.stop();
        }
    }

    /**
     * An upstream answering as an SDK-based 2026-07-28 server does: a request without client
     * capabilities in {@code _meta} gets 400 with -32602; otherwise {@code tools/list} lists
     * {@code echo} and {@code tools/call} echoes its {@code text} argument.
     */
    private static Component strictUpstream(int port) {
        Component component = new Component();
        component.getServers().add(Protocol.HTTP, port);
        component.getDefaultHost().attachDefault(new Restlet() {
            @Override
            public void handle(Request request, Response response) {
                try {
                    JsonNode rpc = JSON.readTree(request.getEntity().getText());
                    JsonNode id = rpc.path("id");
                    JsonNode meta = rpc.path("params").path("_meta");
                    if (!meta.path("io.modelcontextprotocol/clientCapabilities").isObject()) {
                        response.setStatus(Status.CLIENT_ERROR_BAD_REQUEST);
                        response.setEntity(new StringRepresentation("""
                                {"jsonrpc":"2.0","id":%s,"error":{"code":-32602,"message":\
                                "_meta['io.modelcontextprotocol/clientCapabilities'] is required"}}\
                                """.formatted(id), MediaType.APPLICATION_JSON));
                        return;
                    }
                    String method = rpc.path("method").asString();
                    String result = "server/discover".equals(method)
                            // The Restlet client probes it at start, as the specification has it
                            ? """
                              {"supportedVersions":["2026-07-28"],"capabilities":{"tools":{}},                              "serverInfo":{"name":"strict","version":"1"},                              "resultType":"complete","ttlMs":0,"cacheScope":"private"}"""
                            : "tools/list".equals(method)
                            ? """
                              {"tools":[{"name":"echo","inputSchema":{"type":"object",\
                              "properties":{"text":{"type":"string"}},"required":["text"]}}],\
                              "resultType":"complete","ttlMs":0,"cacheScope":"private"}"""
                            : """
                              {"content":[],"structuredContent":{"echo":%s},\
                              "resultType":"complete"}""".formatted(
                                      rpc.path("params").path("arguments").path("text"));
                    response.setEntity(new StringRepresentation(
                            "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":" + result + "}",
                            MediaType.APPLICATION_JSON));
                } catch (Exception e) {
                    response.setStatus(Status.SERVER_ERROR_INTERNAL, e);
                }
            }
        });
        return component;
    }

    /** The consumer, whose {@code inv} step accepts a tool error with a success criterion. */
    private Capability startConsumerAcceptingToolErrors() throws Exception {
        consumer = capability(consumerYaml("off", "").replace(
                "              what: billing.get-invoice\n",
                "              what: billing.get-invoice\n"
                        + "              successCriteria:\n"
                        + "                - \"outcome.inv == 'success'\"\n"
                        + "                - \"outcome.inv == 'failure'\"\n"));
        consumer.start();
        return consumer;
    }

    /**
     * #1168: an upstream MCP tool that reports an error gives its step the outcome
     * {@code failure}, which a success criterion can accept, instead of failing the step before
     * any criterion is read.
     */
    @Test
    void aStepWhoseCriterionAcceptsFailureShouldAcceptAToolThatReportsAnError()
            throws Exception {
        startConsumerAcceptingToolErrors();

        McpSchema.CallToolResult result =
                callConsumer("invoice-status", Map.of("invoice-id", "missing"));

        // The accepted step leaves no body, so no mapping resolves: the tool still answers its
        // declared output shape, every parameter null, as a normal result (#1167)
        assertFalse(Boolean.TRUE.equals(result.isError()), String.valueOf(result));
        Map<String, Object> nulls = new LinkedHashMap<>();
        nulls.put("total", null);
        nulls.put("status", null);
        assertEquals(nulls, result.structuredContent(), String.valueOf(result));
        assertEquals(JSON.valueToTree(nulls), textPayload(result), String.valueOf(result));
    }

    /**
     * #1168: a step that calls a flow whose MCP step failed fails, whatever its criteria
     * accept: the failed flow has no result, so no outcome, and the {@code failure} the inner
     * tool reported is that of the inner step, not of the flow.
     */
    @Test
    void aStepCallingAFlowShouldNotTakeTheOutcomeOfAToolThatFailedInsideIt() throws Exception {
        consumer = capability(consumerYaml("off", "")
                .replace("\n  exposes:\n", """

                                wrapped-status:
                                  description: Invoice status through the flow
                                  inputParameters:
                                    invoice-id: { type: string, description: Invoice identifier }
                                  steps:
                                    - name: sub
                                      type: call
                                      what: collections.invoice-status
                                      with:
                                        invoice-id: collections.invoice-id
                                      successCriteria:
                                        - "outcome.sub == 'success'"
                                        - "outcome.sub == 'failure'"
                          exposes:
                        """)
                .replace("\n        greeting:\n", """

                                wrapped-status:
                                  description: Invoice status through the flow
                                  ref: collections.wrapped-status
                                greeting:
                        """));
        consumer.start();

        McpSchema.CallToolResult result =
                callConsumer("wrapped-status", Map.of("invoice-id", "missing"));

        assertTrue(Boolean.TRUE.equals(result.isError()), String.valueOf(result.content()));
    }

    @Test
    void aStepWithoutCriteriaShouldStillFailOnAToolThatReportsAnError() throws Exception {
        startConsumer("off", "");

        McpSchema.CallToolResult result =
                callConsumer("invoice-status", Map.of("invoice-id", "missing"));

        String content = String.valueOf(result.content());
        assertTrue(Boolean.TRUE.equals(result.isError()), content);
        // The step fails on the upstream error, before any output check
        assertFalse(content.contains("declares an outputSchema"), content);
    }
}
