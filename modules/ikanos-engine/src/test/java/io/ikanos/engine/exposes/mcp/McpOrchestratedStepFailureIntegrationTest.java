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
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.net.ServerSocket;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.restlet.Application;
import org.restlet.Component;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.MediaType;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import org.restlet.routing.Router;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import io.ikanos.Capability;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.VersionHelper;
import io.ikanos.spec.util.IkanosMappers;

/**
 * Regression tests for #739 through the MCP adapter: an orchestrated tool whose
 * {@code mappings} only read an earlier step must still report an error when any step fails.
 */
public class McpOrchestratedStepFailureIntegrationTest {

    private static final String UPSTREAM_MARKER = "UpstreamFailureDetail9c2e";

    private final String schemaVersion = VersionHelper.getSchemaVersion();

    @Test
    public void toolCallShouldBeErrorWhenLastStepFailsAndMappingsReadEarlierStep()
            throws Exception {
        int port = findFreePort();
        Component upstream = createUpstream(port, Status.SUCCESS_OK,
                Status.SERVER_ERROR_INTERNAL, new AtomicInteger());
        upstream.start();
        try {
            JsonNode result = callPay(port);

            assertTrue(result.path("isError").asBoolean(),
                    "#739: a failing 'charge' step must make the tool call an error, got: "
                            + result);
        } finally {
            upstream.stop();
        }
    }

    @Test
    public void toolCallShouldNotRunLaterStepsWhenFirstStepFails() throws Exception {
        int port = findFreePort();
        AtomicInteger chargeHits = new AtomicInteger();
        Component upstream = createUpstream(port, Status.CLIENT_ERROR_NOT_FOUND,
                Status.SUCCESS_OK, chargeHits);
        upstream.start();
        try {
            JsonNode result = callPay(port);

            assertTrue(result.path("isError").asBoolean(),
                    "#739: a failing 'read-part' step must make the tool call an error");
            assertEquals(0, chargeHits.get(),
                    "#739: 'charge' must not run after 'read-part' failed");
        } finally {
            upstream.stop();
        }
    }

    /**
     * #879: a tool with {@code steps:} answers an upstream error as a tool with {@code call:} does
     * (#925): an error result carrying the upstream body, so the agent can react to it. This test
     * used to expect the body hidden (#739), which made the two modes answer differently.
     */
    @Test
    public void toolCallShouldCarryTheUpstreamBodyWhenStepFails() throws Exception {
        int port = findFreePort();
        Component upstream = createUpstream(port, Status.SUCCESS_OK,
                Status.SERVER_ERROR_INTERNAL, new AtomicInteger());
        upstream.start();
        try {
            JsonNode result = callPay(port);
            String text = result.path("content").get(0).path("text").asString();

            assertTrue(result.path("isError").asBoolean(), result.toString());
            assertTrue(text.contains(UPSTREAM_MARKER), "the upstream body is returned: " + text);
        } finally {
            upstream.stop();
        }
    }

    @Test
    public void toolCallShouldSucceedWhenAllStepsSucceed() throws Exception {
        int port = findFreePort();
        AtomicInteger chargeHits = new AtomicInteger();
        Component upstream = createUpstream(port, Status.SUCCESS_OK, Status.SUCCESS_CREATED,
                chargeHits);
        upstream.start();
        try {
            JsonNode result = callPay(port);

            assertFalse(result.path("isError").asBoolean(), "expected success, got: " + result);
            assertEquals(1, chargeHits.get());
        } finally {
            upstream.stop();
        }
    }

    /**
     * {@code resources/read} has no {@code isError} field: a failed step surfaces as a JSON-RPC
     * internal error with a generic message and a reference id, without the upstream body.
     */
    @Test
    public void resourceReadShouldReturnJsonRpcErrorWhenStepFails() throws Exception {
        int port = findFreePort();
        AtomicInteger chargeHits = new AtomicInteger();
        Component upstream = createUpstream(port, Status.CLIENT_ERROR_NOT_FOUND,
                Status.SUCCESS_OK, chargeHits);
        upstream.start();
        try {
            JsonNode response = readPaymentResource(port);

            assertTrue(response.path("result").isMissingNode(),
                    "#739: a failing step must not produce resource contents: " + response);
            assertEquals(-32603, response.path("error").path("code").asInt(),
                    "expected a JSON-RPC internal error, got: " + response);
            assertFalse(response.toString().contains(UPSTREAM_MARKER),
                    "upstream body leaked: " + response);
            assertEquals(0, chargeHits.get(),
                    "#739: 'charge' must not run after 'read-part' failed");
        } finally {
            upstream.stop();
        }
    }

    @Test
    public void resourceReadShouldSucceedWhenAllStepsSucceed() throws Exception {
        int port = findFreePort();
        Component upstream = createUpstream(port, Status.SUCCESS_OK, Status.SUCCESS_CREATED,
                new AtomicInteger());
        upstream.start();
        try {
            JsonNode response = readPaymentResource(port);

            assertTrue(response.path("error").isMissingNode(), "expected success: " + response);
            assertEquals(1, response.path("result").path("contents").size());
        } finally {
            upstream.stop();
        }
    }

    private JsonNode callPay(int upstreamPort) throws Exception {
        Capability capability = capabilityFromYaml(capabilityYaml(upstreamPort));
        ProtocolDispatcher dispatcher = new ProtocolDispatcher(
                (McpServerAdapter) capability.getServerAdapters().get(0));
        ObjectMapper mapper = IkanosMappers.lenientJson();

        ObjectNode request = mapper.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", 1);
        request.put("method", "tools/call");
        ObjectNode params = request.putObject("params");
        params.put("name", "pay");
        params.putObject("arguments").put("part_id", "p-1");
        ((ObjectNode) params.putObject("_meta").set("io.modelcontextprotocol/clientCapabilities", params.objectNode())).put("io.modelcontextprotocol/protocolVersion",
                ProtocolDispatcher.MCP_PROTOCOL_VERSION);

        return dispatcher.dispatch(request).responseBody().path("result");
    }

    private JsonNode readPaymentResource(int upstreamPort) throws Exception {
        Capability capability = capabilityFromYaml(capabilityYaml(upstreamPort));
        ProtocolDispatcher dispatcher = new ProtocolDispatcher(
                (McpServerAdapter) capability.getServerAdapters().get(0));
        ObjectMapper mapper = IkanosMappers.lenientJson();

        ObjectNode request = mapper.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", 2);
        request.put("method", "resources/read");
        ObjectNode params = request.putObject("params");
        params.put("uri", "shop://payments/p-1");
        ((ObjectNode) params.putObject("_meta").set("io.modelcontextprotocol/clientCapabilities", params.objectNode())).put("io.modelcontextprotocol/protocolVersion",
                ProtocolDispatcher.MCP_PROTOCOL_VERSION);

        return dispatcher.dispatch(request).responseBody();
    }

    /** read-part, then charge; mappings only read read-part (the #739 shape). */
    private String capabilityYaml(int port) {
        return """
                ikanos: "%s"
                capability:
                  consumes:
                    - namespace: shop
                      type: http
                      baseUri: "http://localhost:%d"
                      resources:
                        parts:
                          path: "/parts/{{part_id}}"
                          operations:
                            get-part:
                              method: GET
                        charges:
                          path: "/charges"
                          operations:
                            create-charge:
                              method: POST
                              body: |
                                {"amount": "{{amount}}"}
                  exposes:
                    - type: mcp
                      port: 0
                      namespace: shop-tools
                      tools:
                        pay:
                          description: "Read a part, then charge its amount"
                          inputParameters:
                            part_id:
                              type: string
                              required: true
                              description: "Part identifier"
                          steps:
                            - name: read-part
                              type: call
                              what: shop.get-part
                              with:
                                part_id: "{{part_id}}"
                            - name: charge
                              type: call
                              what: shop.create-charge
                              with:
                                amount: "{{read-part.amount}}"
                          mappings:
                            - target: amount
                              value: "$.read-part.amount"
                          outputParameters:
                            amount:
                              type: number
                      resources:
                        payment:
                          uri: "shop://payments/{part_id}"
                          description: "Read a part, then charge its amount"
                          mimeType: application/json
                          steps:
                            - name: read-part
                              type: call
                              what: shop.get-part
                              with:
                                part_id: "{{part_id}}"
                            - name: charge
                              type: call
                              what: shop.create-charge
                              with:
                                amount: "{{read-part.amount}}"
                          outputParameters:
                            amount:
                              type: number
                """.formatted(schemaVersion, port);
    }

    private static Component createUpstream(int port, Status partStatus, Status chargeStatus,
            AtomicInteger chargeHits) {
        Component component = new Component();
        component.getServers().add(Protocol.HTTP, port);
        component.getDefaultHost().attach(new Application() {
            @Override
            public Restlet createInboundRoot() {
                Router router = new Router(getContext());
                router.attach("/parts/p-1", new Restlet() {
                    @Override
                    public void handle(Request request, Response response) {
                        response.setStatus(partStatus);
                        response.setEntity(partStatus.isSuccess()
                                ? "{\"amount\":500000}"
                                : "{\"message\":\"" + UPSTREAM_MARKER + "\"}",
                                MediaType.APPLICATION_JSON);
                    }
                });
                router.attach("/charges", new Restlet() {
                    @Override
                    public void handle(Request request, Response response) {
                        chargeHits.incrementAndGet();
                        response.setStatus(chargeStatus);
                        response.setEntity(chargeStatus.isSuccess()
                                ? "{\"ok\":true}"
                                : "{\"message\":\"" + UPSTREAM_MARKER + "\"}",
                                MediaType.APPLICATION_JSON);
                    }
                });
                return router;
            }
        });
        return component;
    }

    private static Capability capabilityFromYaml(String yaml) throws Exception {
        ObjectMapper mapper = IkanosMappers.lenientYaml();
        IkanosSpec spec = mapper.readValue(yaml, IkanosSpec.class);
        return new Capability(spec);
    }

    private static int findFreePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
