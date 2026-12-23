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
package io.ikanos.engine.exposes.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.net.ServerSocket;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import io.ikanos.Capability;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * Integration test for #1104 (YAML, then Capability, then MCP tools/call, then HTTP against a
 * local upstream): an output mapping keeps the one element whose field equals the caller's
 * input, through a tool's {@code call} and through a referenced aggregate flow.
 */
public class McpOutputSelectIntegrationTest {

    private static final ObjectMapper MAPPER = IkanosMappers.lenientJson();

    private static final String INVOICES = """
            {"invoices": [
              {"lago_id": "id-1", "number": "RAF-1"},
              {"lago_id": "id-12", "number": "RAF-12"},
              {"lago_id": "id-dup-a", "number": "RAF-DUP"},
              {"lago_id": "id-dup-b", "number": "RAF-DUP"}
            ]}""";

    private final String schemaVersion = VersionHelper.getSchemaVersion();

    private Component upstream;
    private Capability capability;

    @BeforeEach
    void start() throws Exception {
        int port = findFreePort();
        upstream = createUpstream(port);
        upstream.start();
        capability = new Capability(
                IkanosMappers.lenientYaml().readValue(capabilityYaml(port), IkanosSpec.class));
    }

    @AfterEach
    void stop() throws Exception {
        if (capability != null) {
            capability.stop();
        }
        upstream.stop();
    }

    @Test
    void handleToolCallShouldReturnTheInvoiceWhoseNumberIsTheInput() throws Exception {
        JsonNode result = callTool("find-invoice", "RAF-1");

        assertFalse(result.path("isError").asBoolean(), result::toString);
        assertEquals("id-1", text(result).path("lago_id").asString(),
                "Only the exact match, not RAF-12 which the search also returns");
    }

    @Test
    void handleToolCallShouldAnswerAnErrorWhenNoInvoiceMatches() throws Exception {
        JsonNode result = callTool("find-invoice", "RAF-9");

        assertTrue(result.path("isError").asBoolean(), result::toString);
        assertEquals("No result matches the request",
                result.path("content").get(0).path("text").asString());
    }

    @Test
    void handleToolCallShouldAnswerAnErrorWhenSeveralInvoicesMatch() throws Exception {
        JsonNode result = callTool("find-invoice", "RAF-DUP");

        assertTrue(result.path("isError").asBoolean(), result::toString);
        assertEquals("2 results match the request where one is expected",
                result.path("content").get(0).path("text").asString());
    }

    @Test
    void handleToolCallShouldNotLetAnInputChangeTheFilter() throws Exception {
        JsonNode result = callTool("find-invoice", "x' || @.number =~ /RAF.*/ || '");

        assertTrue(result.path("isError").asBoolean(), result::toString);
    }

    @Test
    void handleToolCallShouldAnswerNullNotTheRawResponseWhenAFirstSelectionKeepsNothing() {
        JsonNode result = callTool("first-invoice", "RAF-9");

        assertFalse(result.path("isError").asBoolean(), result::toString);
        assertEquals("null", result.path("content").get(0).path("text").asString(),
                "The other invoices the upstream returned never reach the caller");
    }

    @Test
    void handleToolCallShouldAnswerTheUpstreamErrorRatherThanSelectFromIt() {
        JsonNode result = callTool("find-invoice", "DENIED");

        assertTrue(result.path("isError").asBoolean(), result::toString);
        assertTrue(result.path("content").get(0).path("text").asString()
                .contains("invalid API key"), result::toString);
    }

    @Test
    void handleToolCallShouldSelectThroughAReferencedFlow() throws Exception {
        JsonNode result = callTool("find-invoice-flow", "RAF-12");

        assertFalse(result.path("isError").asBoolean(), result::toString);
        assertEquals("id-12", text(result).path("lago_id").asString());
    }

    @Test
    void handleToolCallShouldAnswerAnErrorWhenNoInvoiceMatchesThroughAFlow() throws Exception {
        JsonNode result = callTool("find-invoice-flow", "RAF-9");

        assertTrue(result.path("isError").asBoolean(), result::toString);
        assertEquals("No result matches the request",
                result.path("content").get(0).path("text").asString());
    }

    @Test
    void readResourceShouldReturnTheInvoiceWhoseNumberIsInTheUri() throws Exception {
        JsonNode response = readResource("lago://invoices/RAF-12");

        JsonNode contents = response.path("result").path("contents");
        assertEquals("id-12", MAPPER.readTree(contents.get(0).path("text").asString())
                .path("lago_id").asString(), response::toString);
    }

    @Test
    void readResourceShouldAnswerInvalidParamsWhenNoInvoiceMatches() {
        JsonNode response = readResource("lago://invoices/RAF-9");

        assertEquals(-32602, response.path("error").path("code").asInt(), response::toString);
        assertEquals("Invalid params: No result matches the request",
                response.path("error").path("message").asString());
    }

    @Test
    void readResourceShouldAnswerAnInternalErrorWhenSeveralInvoicesMatch() {
        JsonNode response = readResource("lago://invoices/RAF-DUP");

        assertEquals(-32603, response.path("error").path("code").asInt(), response::toString);
        assertFalse(response.toString().contains("id-dup"), response::toString);
    }

    @Test
    void getPromptShouldAnswerInvalidParamsAsResourcesReadWhenNoEmbeddedInvoiceMatches() {
        JsonNode response = getPrompt("RAF-9");

        assertEquals(-32602, response.path("error").path("code").asInt(), response::toString);
        assertEquals("Invalid params: No result matches the request",
                response.path("error").path("message").asString());
    }

    @Test
    void getPromptShouldAnswerAnInternalErrorWhenSeveralEmbeddedInvoicesMatch() {
        JsonNode response = getPrompt("RAF-DUP");

        assertEquals(-32603, response.path("error").path("code").asInt(), response::toString);
        assertFalse(response.toString().contains("id-dup"), response::toString);
    }

    private JsonNode getPrompt(String number) {
        ProtocolDispatcher dispatcher = new ProtocolDispatcher(
                (McpServerAdapter) capability.getServerAdapters().get(0));
        ObjectNode request = MAPPER.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", 1);
        request.put("method", "prompts/get");
        ObjectNode params = request.putObject("params");
        params.put("name", "review-invoice");
        params.putObject("arguments").put("number", number);
        ObjectNode meta = params.putObject("_meta");
        meta.put("io.modelcontextprotocol/protocolVersion",
                ProtocolDispatcher.MCP_PROTOCOL_VERSION);
        meta.putObject("io.modelcontextprotocol/clientCapabilities");
        return dispatcher.dispatch(request).responseBody();
    }

    private JsonNode readResource(String uri) {
        ProtocolDispatcher dispatcher = new ProtocolDispatcher(
                (McpServerAdapter) capability.getServerAdapters().get(0));
        ObjectNode request = MAPPER.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", 1);
        request.put("method", "resources/read");
        ObjectNode params = request.putObject("params");
        params.put("uri", uri);
        params.putObject("_meta").put("io.modelcontextprotocol/protocolVersion",
                ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                .putObject("io.modelcontextprotocol/clientCapabilities");
        return dispatcher.dispatch(request).responseBody();
    }

    @Test
    void handleToolCallShouldAnswerAnErrorResultWhenAMappingReturnsTooManyValues() {
        // The upstream answers 100,001 invoices: one more value than a mapping may return (#1462)
        JsonNode result = callTool("all-numbers", "MANY");

        assertTrue(result.path("isError").asBoolean(), result::toString);
        assertTrue(result.path("content").get(0).path("text").asString()
                .contains("returns more than"), result::toString);
    }

    @Test
    void handleToolCallShouldAnswerAnErrorResultWhenTheOperationMappingReturnsTooManyValues() {
        // Without its own outputParameters the tool returns the operation's: same limit (#1462)
        JsonNode result = callTool("operation-numbers", "MANY");

        assertTrue(result.path("isError").asBoolean(), result::toString);
        assertTrue(result.path("content").get(0).path("text").asString()
                .contains("returns more than"), result::toString);
    }

    @Test
    void handleToolCallShouldAnswerTheLimitWhenAFlowMappingReturnsTooManyValues() {
        // A ref tool answers the limit with its message, as a call-mode tool does (#1462)
        JsonNode result = callTool("all-numbers-flow", "MANY");

        assertTrue(result.path("isError").asBoolean(), result::toString);
        assertTrue(result.path("content").get(0).path("text").asString()
                .contains("returns more than"), result::toString);
    }

    @Test
    void capabilityShouldRefuseAPlaceholderOutsideAFilter() {
        String yaml = capabilityYaml(1).replace("$.invoices[?(@.number == {{invoice_number}})]",
                "$.invoices.{{invoice_number}}");

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> new Capability(IkanosMappers.lenientYaml().readValue(yaml,
                        IkanosSpec.class)));

        assertTrue(e.getMessage().contains("is outside a filter"), e::getMessage);
    }

    private JsonNode callTool(String tool, String number) {
        ProtocolDispatcher dispatcher = new ProtocolDispatcher(
                (McpServerAdapter) capability.getServerAdapters().get(0));

        ObjectNode request = MAPPER.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", 1);
        request.put("method", "tools/call");
        ObjectNode params = request.putObject("params");
        params.put("name", tool);
        params.putObject("arguments").put("invoice_number", number);
        params.putObject("_meta").put("io.modelcontextprotocol/protocolVersion",
                ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                .putObject("io.modelcontextprotocol/clientCapabilities");

        return dispatcher.dispatch(request).responseBody().path("result");
    }

    private static JsonNode text(JsonNode result) throws Exception {
        return MAPPER.readTree(result.path("content").get(0).path("text").asString());
    }

    private String capabilityYaml(int port) {
        return """
                ikanos: "%s"
                capability:
                  consumes:
                    - namespace: lago
                      type: http
                      baseUri: "http://localhost:%d"
                      resources:
                        invoices:
                          path: "/invoices"
                          operations:
                            list-invoices:
                              method: GET
                              queryParameters: [search_term]
                            list-numbers:
                              method: GET
                              queryParameters: [search_term]
                              outputParameters:
                                numbers: { type: array, value: "$.invoices[*].number" }
                  aggregates:
                    - namespace: billing
                      flows:
                        find-invoice:
                          description: "Find an invoice by its number."
                          inputParameters:
                            invoice_number: { type: string, description: "Invoice number." }
                          call: lago.list-invoices
                          with:
                            search_term: "{{invoice_number}}"
                          outputParameters:
                            - type: object
                              mapping: "$.invoices[?(@.number == {{invoice_number}})]"
                              select: single
                        all-numbers:
                          description: "Return the number of every invoice found."
                          inputParameters:
                            invoice_number: { type: string, description: "Invoice number." }
                          call: lago.list-invoices
                          with:
                            search_term: "{{invoice_number}}"
                          outputParameters:
                            - type: object
                              mapping: "$.invoices[*].number"
                  exposes:
                    - type: mcp
                      port: 0
                      namespace: lago-mcp
                      tools:
                        find-invoice:
                          description: "Find an invoice by its number and return it."
                          inputParameters:
                            invoice_number: { type: string, required: true, description: "Invoice number." }
                          call: lago.list-invoices
                          with:
                            search_term: "{{invoice_number}}"
                          outputParameters:
                            - type: object
                              mapping: "$.invoices[?(@.number == {{invoice_number}})]"
                              select: single
                        first-invoice:
                          description: "Return the first invoice with a number, or null."
                          inputParameters:
                            invoice_number: { type: string, required: true, description: "Invoice number." }
                          call: lago.list-invoices
                          outputParameters:
                            - type: object
                              mapping: "$.invoices[?(@.number == {{invoice_number}})]"
                              select: first
                        all-numbers:
                          description: "Return the number of every invoice found."
                          inputParameters:
                            invoice_number: { type: string, required: true, description: "Invoice number." }
                          call: lago.list-invoices
                          with:
                            search_term: "{{invoice_number}}"
                          outputParameters:
                            - type: object
                              mapping: "$.invoices[*].number"
                        operation-numbers:
                          description: "Return the numbers, as the operation maps them."
                          inputParameters:
                            invoice_number: { type: string, required: true, description: "Invoice number." }
                          call: lago.list-numbers
                          with:
                            search_term: "{{invoice_number}}"
                        find-invoice-flow:
                          description: "Find an invoice by its number, through the billing flow."
                          ref: billing.find-invoice
                        all-numbers-flow:
                          description: "Return the number of every invoice, through the billing flow."
                          ref: billing.all-numbers
                      resources:
                        invoice:
                          uri: "lago://invoices/{number}"
                          description: "The invoice with a number"
                          call: lago.list-invoices
                          with:
                            search_term: "{{number}}"
                          outputParameters:
                            - type: object
                              mapping: "$.invoices[?(@.number == {{number}})]"
                              select: single
                      prompts:
                        review-invoice:
                          description: "Review the invoice with a number."
                          arguments:
                            number: { description: "Invoice number." }
                          template:
                            - role: user
                              resource: "lago://invoices/{{number}}"
                """.formatted(schemaVersion, port);
    }

    private static Component createUpstream(int port) {
        Component component = new Component();
        component.getServers().add(Protocol.HTTP, port);
        component.getDefaultHost().attach(new Application() {
            @Override
            public Restlet createInboundRoot() {
                return new Restlet() {
                    @Override
                    public void handle(Request request, Response response) {
                        if ("DENIED".equals(request.getResourceRef().getQueryAsForm()
                                .getFirstValue("search_term"))) {
                            response.setStatus(Status.CLIENT_ERROR_UNAUTHORIZED);
                            response.setEntity("{\"error\": \"invalid API key\"}",
                                    MediaType.APPLICATION_JSON);
                            return;
                        }
                        response.setStatus(Status.SUCCESS_OK);
                        response.setEntity("MANY".equals(request.getResourceRef()
                                .getQueryAsForm().getFirstValue("search_term"))
                                        ? manyInvoices(100_001) : INVOICES,
                                MediaType.APPLICATION_JSON);
                    }
                };
            }
        });
        return component;
    }

    private static String manyInvoices(int count) {
        StringBuilder json = new StringBuilder("{\"invoices\": [");
        for (int i = 0; i < count; i++) {
            json.append(i == 0 ? "" : ",").append("{\"number\": \"RAF-").append(i)
                    .append("\"}");
        }
        return json.append("]}").toString();
    }

    private static int findFreePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
