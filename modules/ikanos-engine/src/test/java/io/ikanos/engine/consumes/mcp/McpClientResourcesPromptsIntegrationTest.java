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

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.atomic.AtomicInteger;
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
import tools.jackson.databind.node.ObjectNode;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.mcp.ProtocolDispatcher;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import io.ikanos.utils.TestUtils;

/**
 * Resources and prompts of an upstream MCP server, consumed by Ikanos ({@code consumes: type:
 * mcp}): an Ikanos publisher exposes them, an Ikanos consumer declares them, checks them with
 * {@code discovery: verify}, re-exposes them through {@code call}, and reads them in flow steps.
 * Everything runs in-process on free ports.
 */
class McpClientResourcesPromptsIntegrationTest {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final ObjectMapper YAML = IkanosMappers.lenientYaml();
    private static final String IKANOS = VersionHelper.getSchemaVersion();

    private final HttpClient http = HttpClient.newHttpClient();
    private final AtomicInteger erpCalls = new AtomicInteger();
    private Component erp;
    private Capability publisher;
    private Capability consumer;
    private int publisherPort;
    private int consumerPort;
    private int nextId = 1;

    @BeforeEach
    void setUp() throws Exception {
        int[] ports = TestUtils.freePorts(3);
        publisherPort = ports[1];
        consumerPort = ports[2];
        erp = erpStub(ports[0]);
        erp.start();
        publisher = capability(publisherYaml(ports[0], publisherPort));
        publisher.start();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (consumer != null) {
            consumer.stop();
        }
        publisher.stop();
        erp.stop();
        http.close();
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
                        erpCalls.incrementAndGet();
                        String id = (String) request.getAttributes().get("id");
                        response.setStatus(Status.SUCCESS_OK);
                        response.setEntity(new StringRepresentation("""
                                {"InvoiceID":"%s","State":"PAID"}""".formatted(id),
                                MediaType.APPLICATION_JSON));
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
                      ttlMs: 60000
                      cacheScope: public
                      tools:
                        ping:
                          description: Answers pong
                          outputParameters:
                            answer: { type: string, value: pong }
                      resources:
                        invoice:
                          title: Invoice
                          uri: invoices://{id}
                          description: One invoice
                          mimeType: application/json
                          call: erp.get-invoice
                          with:
                            invoice-id: '{{id}}'
                      prompts:
                        summarize:
                          description: Summarize one invoice
                          arguments:
                            id:
                              description: The invoice id
                              required: true
                            tone:
                              description: The tone
                              required: false
                          template:
                            - role: user
                              content: Summarize invoice {{id}}.
                """.formatted(IKANOS, erpPort, mcpPort);
    }

    private String consumerYaml(String discovery) {
        return consumerYaml(discovery, "", "");
    }

    /**
     * @param discovery      {@code verify} or {@code off}
     * @param extraResources more consumed resources, at the indent of a resource name
     * @param extraBlocks    more blocks of the consumed adapter, at the indent of a block
     */
    private String consumerYaml(String discovery, String extraResources, String extraBlocks) {
        return """
                ikanos: "%s"
                capability:
                  consumes:
                    - type: mcp
                      namespace: billing
                      description: Vendor billing capability
                      endpoint: http://localhost:%d/
                      protocolVersion: auto
                      discovery: %s
                      resources:
                        invoice:
                          uri: invoices://{id}
                          description: One invoice
                          mimeType: application/json
                        first-invoice:
                          uri: invoices://INV-1
                          description: The first invoice
                %s
                      prompts:
                        summarize:
                          description: Summarize one invoice
                          arguments:
                            id:
                              description: The invoice id
                              required: true
                %s
                  aggregates:
                    - namespace: collections
                      flows:
                        invoice-state:
                          description: The state of one invoice
                          inputParameters:
                            invoice-id: { type: string, description: Invoice identifier }
                          steps:
                            - name: inv
                              type: call
                              what: billing.invoice
                              with:
                                id: collections.invoice-id
                          mappings:
                            - { target: state, value: $.inv.State }
                          outputParameters:
                            state: { type: string }
                  exposes:
                    - type: mcp
                      transport: http
                      address: localhost
                      port: %d
                      namespace: collections-mcp
                      tools:
                        invoice-state:
                          description: The state of one invoice
                          ref: collections.invoice-state
                      resources:
                        my-invoice:
                          uri: mine://{id}
                          description: One of my invoices
                          ttlFromUpstream: true
                          ttlMs: 1000
                          call: billing.invoice
                          with:
                            id: '{{id}}'
                      prompts:
                        summary:
                          description: Summary of one invoice
                          call: billing.summarize
                """.formatted(IKANOS, publisherPort, discovery,
                extraResources.indent(8).stripTrailing(), extraBlocks.indent(6).stripTrailing(),
                consumerPort);
    }

    private void startConsumer(String yaml) throws Exception {
        consumer = capability(yaml);
        consumer.start();
    }

    private static final String GHOST = """
            ghost:
              uri: ghosts://{id}
              description: Not there
            """;

    /** Sends one 2026-07-28 request to the consumer, and returns its JSON-RPC answer. */
    private JsonNode send(String method, String name, ObjectNode params) throws Exception {
        ObjectNode meta = params.putObject("_meta");
        meta.put("io.modelcontextprotocol/protocolVersion",
                ProtocolDispatcher.MCP_PROTOCOL_VERSION);
        meta.putObject("io.modelcontextprotocol/clientCapabilities");
        ObjectNode body = JSON.createObjectNode();
        body.put("jsonrpc", "2.0");
        body.put("id", nextId++);
        body.put("method", method);
        body.set("params", params);
        HttpRequest.Builder request = HttpRequest.newBuilder(
                URI.create("http://localhost:" + consumerPort + "/"))
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                .header("Mcp-Method", method);
        if (name != null) {
            request.header("Mcp-Name", name);
        }
        HttpResponse<String> response =
                http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        return JSON.readTree(response.body());
    }

    private JsonNode read(String uri) throws Exception {
        ObjectNode params = JSON.createObjectNode();
        params.put("uri", uri);
        return send("resources/read", uri, params);
    }

    private JsonNode getPrompt(String name, ObjectNode arguments) throws Exception {
        ObjectNode params = JSON.createObjectNode();
        params.put("name", name);
        params.set("arguments", arguments);
        return send("prompts/get", name, params);
    }

    private JsonNode callTool(String name, ObjectNode arguments) throws Exception {
        ObjectNode params = JSON.createObjectNode();
        params.put("name", name);
        params.set("arguments", arguments);
        return send("tools/call", name, params);
    }

    @Test
    void startShouldAcceptDeclaredResourcesAndPromptsWhenTheUpstreamHasThem() throws Exception {
        startConsumer(consumerYaml("verify"));

        McpClientAdapter billing = (McpClientAdapter) consumer.getClientAdapters().get(0);
        assertTrue(billing.declaresResource("first-invoice"));
        assertTrue(billing.declaresPrompt("summarize"));
    }

    @Test
    void startShouldFailWhenADeclaredResourceIsMissingUpstream() {
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> startConsumer(consumerYaml("verify", GHOST, "")));

        assertTrue(error.getMessage().contains("resource 'ghost'"), error.getMessage());
    }

    @Test
    void startShouldFailWhenAPromptLacksAnArgumentTheUpstreamRequires() {
        consumerYamlShouldFailVerify(consumerYaml("verify").replace("""
                          arguments:
                            id:
                              description: The invoice id
                              required: true
                """, ""),
                "does not declare required upstream argument 'id'");
    }

    @Test
    void startShouldFailWhenAPromptDeclaresAnArgumentUnknownUpstream() {
        consumerYamlShouldFailVerify(consumerYaml("verify").replace(
                "            id:\n              description: The invoice id\n",
                "            id:\n              description: The invoice id\n"
                        + "            colour:\n              description: Unknown\n"),
                "declares argument 'colour' unknown upstream");
    }

    private void consumerYamlShouldFailVerify(String yaml, String expected) {
        Exception error = assertThrows(Exception.class, () -> {
            consumer = capability(yaml);
            consumer.start();
        });
        assertTrue(String.valueOf(error.getMessage()).contains(expected), error.getMessage());
    }

    @Test
    void readShouldPassTheUpstreamContentsUnderTheExposedUri() throws Exception {
        startConsumer(consumerYaml("verify"));

        JsonNode result = read("mine://INV-7").path("result");

        JsonNode content = result.path("contents").path(0);
        assertEquals("mine://INV-7", content.path("uri").asString(), result.toString());
        assertEquals("application/json", content.path("mimeType").asString());
        assertTrue(content.path("text").asString().contains("INV-7"), result.toString());
        // The upstream says 60000 ms, public; the exposed resource caps it at its own 1000 ms
        assertEquals(1000, result.path("ttlMs").asInt(), result.toString());
    }

    @Test
    void readShouldCapTheUpstreamTtlWhenTheExposedResourceMapsTheContents() throws Exception {
        startConsumer(consumerYaml("verify").replace(
                "call: billing.invoice\n",
                "call: billing.invoice\n          outputParameters:\n"
                        + "            state: { type: string, mapping: $.State }\n"));

        JsonNode result = read("mine://INV-7").path("result");

        assertTrue(result.path("contents").path(0).path("text").asString().contains("PAID"),
                result.toString());
        // Mapped contents keep the cap of the exposed resource: 1000 ms, not the upstream's 60000
        assertEquals(1000, result.path("ttlMs").asInt(), result.toString());
    }

    @Test
    void readShouldKeepAPublicUpstreamReadForItsTtl() throws Exception {
        startConsumer(consumerYaml("off"));

        read("mine://INV-8");
        read("mine://INV-8");

        assertEquals(1, erpCalls.get(), "the second read is answered from what was kept");
    }

    /**
     * Under {@code local}, the public read is kept in the H2 store, so the next start answers
     * from it instead of reading the upstream again.
     */
    @Test
    void readShouldBeAnsweredFromTheStoreAfterARestart(@org.junit.jupiter.api.io.TempDir
            java.nio.file.Path store) throws Exception {
        String yaml = consumerYaml("off") + """
                    - type: control
                      address: localhost
                      port: 0
                      durability:
                        mode: local
                        store:
                          path: "%s"
                        sealingKey: "%s"
                """.formatted(store.resolve("durable").toString().replace('\\', '/'),
                java.util.Base64.getEncoder().encodeToString(new byte[16]));
        startConsumer(yaml);
        read("mine://INV-8");
        // Written off the call path: wait until the store has it before the restart
        long deadline = System.nanoTime() + 5_000_000_000L;
        String upstream = ((McpClientAdapter) consumer.getClientAdapters().get(0))
                .upstreamNamespace();
        while (consumer.getDurability().clients()
                .get(upstream, McpClientAdapter.readKey(io.ikanos.engine.execution.ClientState
                        .of(consumer, upstream), "invoices://INV-8")).isEmpty()) {
            assertTrue(System.nanoTime() < deadline, "the read is never stored");
            Thread.sleep(10);
        }
        consumer.stop();

        startConsumer(yaml);
        JsonNode again = read("mine://INV-8");

        assertTrue(again.has("result"), again.toString());
        assertEquals(1, erpCalls.get(), "the read after the restart is answered from the store");
    }

    @Test
    void readShouldBeNotFoundWhenTheUpstreamHasNoSuchResource() throws Exception {
        startConsumer(consumerYaml("off", GHOST, "")
                .replace("call: billing.invoice", "call: billing.ghost"));

        JsonNode answer = read("mine://nope");

        assertEquals(-32602, answer.path("error").path("code").asInt(), answer.toString());
        assertEquals("mine://nope", answer.path("error").path("data").path("uri").asString(),
                answer.toString());
    }

    @Test
    void getShouldReturnTheUpstreamMessages() throws Exception {
        startConsumer(consumerYaml("verify"));
        ObjectNode arguments = JSON.createObjectNode();
        arguments.put("id", "INV-9");

        JsonNode result = getPrompt("summary", arguments).path("result");

        JsonNode message = result.path("messages").path(0);
        assertEquals("user", message.path("role").asString(), result.toString());
        assertEquals("Summarize invoice INV-9.", message.path("content").path("text").asString());
    }

    @Test
    void listShouldAdvertiseTheArgumentsOfTheConsumedPrompt() throws Exception {
        startConsumer(consumerYaml("verify"));

        JsonNode prompts = send("prompts/list", null, JSON.createObjectNode())
                .path("result").path("prompts");

        JsonNode argument = prompts.path(0).path("arguments").path(0);
        assertEquals("id", argument.path("name").asString(), prompts.toString());
        assertTrue(argument.path("required").asBoolean());
    }

    @Test
    void flowStepShouldReadAResourceAsAJsonDocument() throws Exception {
        startConsumer(consumerYaml("verify"));
        ObjectNode arguments = JSON.createObjectNode();
        arguments.put("invoice-id", "INV-3");

        JsonNode result = callTool("invoice-state", arguments).path("result");

        assertFalse(result.path("isError").asBoolean(false), result.toString());
        assertEquals("PAID", result.path("structuredContent").path("state").asString(),
                result.toString());
    }

    @Test
    void loadShouldFailWhenANameIsDeclaredTwice() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> capability(consumerYaml("off", "", """
                        tools:
                          invoice:
                            description: Same name as the resource
                            hints: { readOnly: true }
                        """)));

        assertTrue(error.getMessage().contains("unique across tools, resources and prompts"),
                error.getMessage());
    }

    @Test
    void loadShouldFailWhenAPromptCallsSomethingThatIsNotAConsumedPrompt() {
        Exception error = assertThrows(Exception.class, () -> capability(
                consumerYaml("off").replace("call: billing.summarize",
                        "call: billing.invoice")));

        assertTrue(String.valueOf(error.getMessage()).contains("not a prompt"),
                error.getMessage());
    }

    @Test
    void loadShouldFailWhenAnExposedResourceGivesNoValueForAConsumedTemplateVariable() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> capability(consumerYaml("off").replace(
                        "call: billing.invoice\n          with:\n            id: '{{id}}'\n",
                        "call: billing.invoice\n")
                        .replace("uri: mine://{id}", "uri: mine://{other}")));

        assertTrue(error.getMessage().contains("needs 'id'"), error.getMessage());
    }

    @Test
    void loadShouldFailWhenAnExposedPromptDoesNotDeclareARequiredConsumedArgument() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> capability(consumerYaml("off").replace(
                        "call: billing.summarize\n",
                        "arguments:\n            topic:\n"
                                + "              description: The topic\n"
                                + "          call: billing.summarize\n")));

        assertTrue(error.getMessage().contains("requires argument 'id'"), error.getMessage());
    }

    @Test
    void loadShouldFailWhenAnExposedPromptDeclaresARequiredConsumedArgumentOptional() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> capability(consumerYaml("off").replace(
                        "call: billing.summarize\n",
                        "arguments:\n            id:\n"
                                + "              description: The invoice id\n"
                                + "              required: false\n"
                                + "          call: billing.summarize\n")));

        assertTrue(error.getMessage().contains("does not declare as required"),
                error.getMessage());
    }

    @Test
    void loadShouldTakeAConsumedPromptArgumentAsRequiredWhenItDoesNotSay() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> capability(consumerYaml("off")
                        .replace("              required: true\n",
                                "              required: true\n"
                                        + "            tone:\n"
                                        + "              description: The tone\n")
                        .replace("call: billing.summarize\n",
                                "arguments:\n            id:\n"
                                        + "              description: The invoice id\n"
                                        + "          call: billing.summarize\n")));

        assertTrue(error.getMessage().contains("requires argument 'tone'"), error.getMessage());
    }
}
