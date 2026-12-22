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

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
 * Sampling and roots relays: an Ikanos publisher exposes a tool with a {@code sample} step and one
 * with a {@code roots} step; an Ikanos consumer consumes them with {@code maySample} and
 * {@code mayListRoots}, and re-exposes them. The upstream's {@code sampling/createMessage} and
 * {@code roots/list} requests reach the consumer's caller, whose answers go back to the upstream,
 * under each durability mode. Everything runs in-process on free ports.
 */
class McpClientSamplingRootsIntegrationTest {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final ObjectMapper YAML = IkanosMappers.lenientYaml();
    private static final String IKANOS = VersionHelper.getSchemaVersion();
    private static final String COMPLETION = """
            {"role":"assistant","content":{"type":"text","text":"We are sorry for the delay."},
             "model":"test-model","stopReason":"endTurn"}""";
    private static final String ROOTS = """
            {"roots":[{"uri":"file:///work/repo","name":"Repository"}]}""";

    private final HttpClient http = HttpClient.newHttpClient();
    private Capability publisher;
    private Capability consumer;
    private int publisherPort;
    private int consumerPort;
    private int nextId = 1;

    @BeforeEach
    void setUp() throws Exception {
        int[] ports = TestUtils.freePorts(2);
        publisherPort = ports[0];
        consumerPort = ports[1];
        publisher = new Capability(YAML.readValue("""
                ikanos: "%s"
                capability:
                  exposes:
                    - type: mcp
                      transport: http
                      address: localhost
                      port: %d
                      namespace: support-desk
                      tools:
                        draft-reply:
                          description: Ask the client's model to draft a reply to a ticket.
                          inputParameters:
                            ticket:
                              type: string
                              description: The ticket text
                              required: true
                          steps:
                            - name: draft
                              type: sample
                              requestKey: reply
                              messages:
                                - role: user
                                  text: "Draft a polite reply to: {{ticket}}"
                              maxTokens: 400
                          mappings:
                            - target: reply
                              value: $.draft.text
                          outputParameters:
                            reply:
                              type: string
                        list-roots:
                          description: Ask for the client's roots.
                          steps:
                            - name: workspace
                              type: roots
                              requestKey: client_roots
                          mappings:
                            - target: first
                              value: $.workspace.roots[0].uri
                          outputParameters:
                            first:
                              type: string
                """.formatted(IKANOS, publisherPort), IkanosSpec.class));
        publisher.start();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (consumer != null) {
            consumer.stop();
        }
        publisher.stop();
        http.close();
    }

    /** @param durability {@code none} or {@code memory} */
    private void startConsumer(String durability) throws Exception {
        String control = "none".equals(durability) ? "" : """
                    - type: control
                      address: localhost
                      port: 0
                      durability:
                        mode: %s
                """.formatted(durability);
        consumer = new Capability(YAML.readValue("""
                ikanos: "%s"
                capability:
                  consumes:
                    - type: mcp
                      namespace: desk
                      endpoint: http://localhost:%d/
                      tools:
                        draft-reply:
                          description: Drafts a reply with the caller's model
                          maySample: true
                          inputParameters:
                            ticket: { type: string, description: The ticket text }
                        list-roots:
                          description: Reads the caller's roots
                          mayListRoots: true
                  exposes:
                    - type: mcp
                      transport: http
                      address: localhost
                      port: %d
                      namespace: front-desk
                      tools:
                        draft:
                          description: Draft a reply to a ticket
                          inputParameters:
                            ticket: { type: string, description: The ticket text, required: true }
                          call: desk.draft-reply
                          with:
                            ticket: "{{ticket}}"
                        workspace:
                          description: The caller's first root
                          call: desk.list-roots
                %s""".formatted(IKANOS, publisherPort, consumerPort, control),
                IkanosSpec.class));
        consumer.start();
    }

    /** Sends one 2026-07-28 request to the consumer, declaring {@code declared}. */
    private JsonNode send(String method, ObjectNode params, List<String> declared)
            throws Exception {
        ObjectNode meta = params.putObject("_meta");
        meta.put("io.modelcontextprotocol/protocolVersion",
                ProtocolDispatcher.MCP_PROTOCOL_VERSION);
        ObjectNode capabilities = meta.putObject("io.modelcontextprotocol/clientCapabilities");
        declared.forEach(capabilities::putObject);
        ObjectNode body = JSON.createObjectNode();
        body.put("jsonrpc", "2.0");
        body.put("id", nextId++);
        body.put("method", method);
        body.set("params", params);
        HttpRequest request = HttpRequest.newBuilder(
                URI.create("http://localhost:" + consumerPort + "/"))
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                .header("Mcp-Method", method)
                .header("Mcp-Name", params.path("name").asString())
                .build();
        return JSON.readTree(http.send(request, HttpResponse.BodyHandlers.ofString()).body());
    }

    private JsonNode call(String tool, String arguments, JsonNode asked, String answer,
            List<String> declared) throws Exception {
        ObjectNode params = JSON.createObjectNode();
        params.put("name", tool);
        params.set("arguments", JSON.readTree(arguments));
        if (asked != null) {
            params.put("requestState", asked.path("result").path("requestState").asString());
            String key = asked.path("result").path("inputRequests").propertyNames().iterator()
                    .next();
            params.putObject("inputResponses").set(key, JSON.readTree(answer));
        }
        return send("tools/call", params, declared);
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "memory"})
    void anUpstreamSamplingRequestShouldReachTheCallerAndItsCompletionTheUpstream(
            String durability) throws Exception {
        startConsumer(durability);
        List<String> declared = List.of("sampling");

        JsonNode asked = call("draft", "{\"ticket\":\"Where is my order?\"}", null, null,
                declared);

        assertEquals("input_required", asked.path("result").path("resultType").asString(),
                asked.toString());
        JsonNode request = asked.path("result").path("inputRequests").values().iterator().next();
        assertEquals("sampling/createMessage", request.path("method").asString(),
                "The upstream's request passes through as it is: " + asked);
        assertTrue(request.toString().contains("Where is my order?"), request.toString());

        JsonNode done = call("draft", "{\"ticket\":\"Where is my order?\"}", asked, COMPLETION,
                declared);

        assertEquals("complete", done.path("result").path("resultType").asString(),
                done.toString());
        assertTrue(done.path("result").toString().contains("We are sorry for the delay."),
                "The upstream got the caller's completion: " + done);
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "memory"})
    void anUpstreamRootsRequestShouldReachTheCallerAndItsRootsTheUpstream(String durability)
            throws Exception {
        startConsumer(durability);
        List<String> declared = List.of("roots");

        JsonNode asked = call("workspace", "{}", null, null, declared);

        assertEquals("input_required", asked.path("result").path("resultType").asString(),
                asked.toString());
        JsonNode request = asked.path("result").path("inputRequests").values().iterator().next();
        assertEquals("roots/list", request.path("method").asString(), asked.toString());

        JsonNode done = call("workspace", "{}", asked, ROOTS, declared);

        assertEquals("complete", done.path("result").path("resultType").asString(),
                done.toString());
        assertTrue(done.path("result").toString().contains("file:///work/repo"),
                "The upstream got the caller's roots: " + done);
    }

    @Test
    void aCallerThatDoesNotDeclareSamplingShouldBeRefusedBeforeTheUpstreamIsAsked()
            throws Exception {
        startConsumer("none");

        JsonNode refused = call("draft", "{\"ticket\":\"Where is my order?\"}", null, null,
                List.of("roots"));

        assertEquals(-32021, refused.path("error").path("code").asInt(), refused.toString());
        assertTrue(refused.path("error").path("data").path("requiredCapabilities")
                .has("sampling"), refused.toString());
    }

    @Test
    void aCallerThatDoesNotDeclareRootsShouldBeRefusedBeforeTheUpstreamIsAsked()
            throws Exception {
        startConsumer("none");

        JsonNode refused = call("workspace", "{}", null, null, List.of("sampling"));

        assertEquals(-32021, refused.path("error").path("code").asInt(), refused.toString());
        assertTrue(refused.path("error").path("data").path("requiredCapabilities")
                .has("roots"), refused.toString());
    }

    /** A capability whose REST operation {@code draft} runs {@code operation}. */
    private String restOperation(String operation) {
        return """
                ikanos: "%s"
                capability:
                  consumes:
                    - type: mcp
                      namespace: desk
                      endpoint: http://localhost:%d/
                      tools:
                        draft-reply:
                          description: Drafts a reply with the caller's model
                          maySample: true
                        list-roots:
                          description: Reads the caller's roots
                          mayListRoots: true
                  aggregates:
                    - namespace: support
                      flows:
                        workspace:
                          description: Reads the roots through the upstream
                          steps:
                            - name: roots
                              type: call
                              what: desk.list-roots
                  exposes:
                    - type: rest
                      address: localhost
                      port: 0
                      namespace: desk-api
                      resources:
                        replies:
                          path: /replies
                          operations:
                            draft:
                              method: POST
                %s
                """.formatted(IKANOS, publisherPort, operation.indent(14).stripTrailing());
    }

    @Test
    void loadShouldRefuseARestOperationThatCallsAConsumedToolThatMaySample() {
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> new Capability(YAML.readValue(restOperation("call: desk.draft-reply"),
                        IkanosSpec.class)));

        assertEquals("REST operation 'draft' reaches the consumed MCP tool 'desk.draft-reply'"
                + " at call (it declares maySample), which only an MCP client can answer:"
                + " sampling and roots requests are MCP only. Expose it through an MCP tool, or"
                + " remove the call from what the REST operation runs.", refused.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "steps:\n  - name: roots\n    type: call\n    what: desk.list-roots",
        "ref: support.workspace",
        "steps:\n  - name: each\n    type: forEach\n    items: \"[1, 2]\"\n"
                + "    do: { name: roots, type: call, what: desk.list-roots }"})
    void loadShouldRefuseARestOperationThatReachesAConsumedToolThatMayListRoots(
            String operation) {
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> new Capability(YAML.readValue(restOperation(operation),
                        IkanosSpec.class)));

        assertTrue(refused.getMessage().contains("reaches the consumed MCP tool"
                + " 'desk.list-roots' at steps/"), refused.getMessage());
        assertTrue(refused.getMessage().contains("(it declares mayListRoots)"),
                refused.getMessage());
    }

    @Test
    void loadShouldAcceptARestOperationThatCallsAConsumedToolThatAsksNothing() throws Exception {
        String yaml = restOperation("call: desk.lookup").replace("""
                        list-roots:
                          description: Reads the caller's roots
                          mayListRoots: true
                """, """
                        list-roots:
                          description: Reads the caller's roots
                          mayListRoots: true
                        lookup:
                          description: Looks a ticket up
                """);

        new Capability(YAML.readValue(yaml, IkanosSpec.class));
    }
}
