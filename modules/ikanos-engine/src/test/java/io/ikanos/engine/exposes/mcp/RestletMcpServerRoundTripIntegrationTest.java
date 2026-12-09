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

import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import java.net.ServerSocket;
import java.util.Base64;
import java.util.Map;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Multi round-trip requests (MCP {@code 2026-07-28}) on the Restlet MCP server ({@link
 * RestletMcpServer}, #838): an {@code elicit} step under the {@code none} durability mode asks for
 * input with an {@code input_required} result and a sealed {@code requestState}, and the retry
 * carries the answer.
 */
class RestletMcpServerRoundTripIntegrationTest {

    private static final ObjectMapper JSON = IkanosMappers.lenientJson();
    private static final String VERSION = ProtocolDispatcher.MCP_PROTOCOL_VERSION;
    private static final String KEY = "steps/confirm";
    private static final String ACCEPT =
            "{\"action\":\"accept\",\"content\":{\"confirmed\":true}}";
    private static final String READ = "shipyard://departures/note";
    private static final String PROMPT = "departure_briefing";
    private static final HttpClient CLIENT = HttpClient.newHttpClient();
    /** The field a test adds to an error: the HTTP status it came with. */
    private static final String HTTP_STATUS = "httpStatus";

    private static final String CAPABILITY = """
            ikanos: "%s"
            info:
              title: "Departure confirmation"
              description: "Multi round-trip test"
            capability:
              aggregates:
              - namespace: departure
                flows:
                  confirm-departure:
                    description: Ask the duty officer to confirm a departure.
                    inputParameters:
                      voyageId:
                        type: string
                        description: Voyage to confirm
                    steps:
                      - name: confirm
                        type: elicit
                        message: Confirm the departure?
                        fields:
                          confirmed:
                            type: boolean
                            description: Whether the departure is confirmed
                    mappings:
                    - target: confirmed
                      value: $.confirm.confirmed
                    outputParameters:
                      confirmed:
                        type: boolean
                  confirm-twice:
                    description: Ask twice, the second question after the first answer.
                    steps:
                      - name: first
                        type: elicit
                        message: First, confirm the departure?
                        fields:
                          confirmed:
                            type: boolean
                            description: Whether the departure is confirmed
                      - name: second
                        type: elicit
                        message: Then, confirm the crew?
                        fields:
                          crew:
                            type: boolean
                            description: Whether the crew is confirmed
                    mappings:
                    - target: confirmed
                      value: $.first.confirmed
                    - target: crew
                      value: $.second.crew
                    outputParameters:
                      confirmed:
                        type: boolean
                      crew:
                        type: boolean
              exposes:
              - type: mcp
                address: localhost
                port: 0
                namespace: shipyard-ops
                description: Shipyard operations.
                tools:
                  confirm-departure:
                    description: Confirm a departure.
                    ref: departure.confirm-departure
                  confirm-twice:
                    description: Confirm a departure and its crew.
                    ref: departure.confirm-twice
                resources:
                  departure-note:
                    uri: shipyard://departures/note
                    description: A departure note, confirmed by the duty officer.
                    steps:
                      - name: confirm
                        type: elicit
                        message: Publish the departure note?
                        fields:
                          confirmed:
                            type: boolean
                            description: Whether the note is published
                prompts:
                  departure_briefing:
                    title: Departure briefing
                    description: Brief the crew once the duty officer confirms the departure.
                    arguments:
                      voyageId:
                        description: Voyage to brief the crew on
                    steps:
                      - name: confirm
                        type: elicit
                        message: Brief the crew on the departure?
                        fields:
                          confirmed:
                            type: boolean
                            description: Whether the briefing goes ahead
                    template:
                      - role: user
                        content: "Brief the crew on {{voyageId}}: confirmed {{confirm.confirmed}}."
            %s""";

    private static final String SEALING_KEY = Base64.getEncoder().encodeToString(new byte[16]);

    /** The control adapter that gives the capability its sealing key, under {@code none}. */
    private static final String KEYED = """
              - type: control
                address: localhost
                port: 0
                durability:
                  mode: none
                  sealingKey: "%s"
            """.formatted(SEALING_KEY);

    static String capability(String control) {
        return CAPABILITY.formatted(VersionHelper.getSchemaVersion(), control);
    }

    private static ObjectNode arguments(String voyage) {
        return JSON.createObjectNode().put("voyageId", voyage);
    }

    @Test
    void anInteractiveCallShouldAskForInput() throws Exception {
        try (Server server = new Server(capability(""))) {
            JsonNode asked = server.call(arguments("VOY-1"), null, null, true);

            assertEquals("input_required", asked.path("resultType").asString(),
                    asked.toString());
            assertFalse(asked.path("requestState").asString().isEmpty());
            assertEquals("Confirm the departure?", asked.path("inputRequests").path(KEY)
                    .path("params").path("message").asString());
        }
    }

    @Test
    void aRetryWithTheAcceptedAnswerShouldComplete() throws Exception {
        try (Server server = new Server(capability(""))) {
            JsonNode completed = server.retry(arguments("VOY-1"), ACCEPT, true);

            assertEquals("complete", completed.path("resultType").asString(),
                    completed.toString());
            assertTrue(completed.path("structuredContent").path("confirmed").asBoolean(),
                    completed.toString());
        }
    }

    @Test
    void aStateShouldNotApplyToOtherArgumentsOrToAnotherMethod() throws Exception {
        try (Server server = new Server(capability(""))) {
            String state = server.call(arguments("VOY-1"), null, null, true)
                    .path("requestState").asString();

            JsonNode otherArguments = server.call(arguments("VOY-2"), state, ACCEPT, true);
            JsonNode otherMethod = server.read(state, ACCEPT, true);

            assertInvalidState(otherArguments);
            assertInvalidState(otherMethod);
        }
    }

    @Test
    void aTamperedStateShouldBeRejected() throws Exception {
        try (Server server = new Server(capability(""))) {
            String state = server.call(arguments("VOY-1"), null, null, true)
                    .path("requestState").asString();
            String tampered = state.substring(0, state.length() - 2)
                    + (state.endsWith("AA") ? "BB" : "AA");

            assertInvalidState(server.call(arguments("VOY-1"), tampered, ACCEPT, true));
        }
    }

    @Test
    void anAnswerSentBeforeItsRequestShouldBeTaken() throws Exception {
        try (Server server = new Server(capability(""))) {
            JsonNode answered = server.call(arguments("VOY-1"), null, ACCEPT, true);

            assertEquals("complete", answered.path("resultType").asString(),
                    answered.toString());
        }
    }

    /**
     * An early response that is no InputResponse object breaks the request's schema: Restlet's
     * server refuses it with -32602 naming its key, as MCP 2026-07-28 asks (Multi Round-Trip
     * Requests, Error Handling), instead of asking for it (e2e early-input-responses).
     */
    @Test
    void anEarlyResponseThatIsNotAnObjectShouldBeInvalidParams() throws Exception {
        try (Server server = new Server(capability(""))) {
            for (String response : new String[] {"12345", "null"}) {
                JsonNode refused = server.call(arguments("VOY-1"), null, response, true);

                assertEquals(-32602, refused.path("code").asInt(), refused.toString());
                assertEquals(400, refused.path(HTTP_STATUS).asInt(), refused.toString());
                assertTrue(refused.path("message").asString().contains(KEY),
                        refused.toString());
            }
        }
    }

    @Test
    void aClientWithoutElicitationShouldGetTheRequirementError() throws Exception {
        try (Server server = new Server(capability(""))) {
            JsonNode onCall = server.call(arguments("VOY-1"), null, null, false);
            JsonNode onRead = server.read(null, null, false);

            assertEquals(-32021, onCall.path("code").asInt(), onCall.toString());
            // MCP 2026-07-28: a -32021 MUST be answered with 400 over HTTP
            assertEquals(400, onCall.path(HTTP_STATUS).asInt(), onCall.toString());
            assertEquals(-32021, onRead.path("code").asInt(), onRead.toString());
            assertTrue(onRead.path("data").path("requiredCapabilities").has("elicitation"),
                    onRead.toString());
        }
    }

    @Test
    void aResourcesReadShouldAskAndComplete() throws Exception {
        try (Server server = new Server(capability(""))) {
            JsonNode asked = server.read(null, null, true);

            assertEquals("input_required", asked.path("resultType").asString(),
                    asked.toString());

            JsonNode completed = server.read(asked.path("requestState").asString(), ACCEPT, true);
            assertEquals("complete", completed.path("resultType").asString(),
                    completed.toString());
        }
    }

    /** The error of a state the server does not accept: invalid params, naming the state, 400. */
    private static void assertInvalidState(JsonNode error) {
        assertEquals(-32602, error.path("code").asInt(), error.toString());
        assertEquals(400, error.path(HTTP_STATUS).asInt(), error.toString());
        assertTrue(error.path("message").asString().contains("requestState"), error.toString());
    }

    @Test
    void aSecondRoundShouldCarryTheFirstAnswer() throws Exception {
        try (Server server = new Server(capability(""))) {
            JsonNode first = server.callTool("confirm-twice", JSON.createObjectNode(), null,
                    null);
            assertEquals("input_required", first.path("resultType").asString(),
                    first.toString());
            assertTrue(first.path("inputRequests").has("steps/first"), first.toString());

            JsonNode second = server.callTool("confirm-twice", JSON.createObjectNode(),
                    first.path("requestState").asString(), Map.of("steps/first", ACCEPT));
            assertEquals("input_required", second.path("resultType").asString(),
                    second.toString());
            assertTrue(second.path("inputRequests").has("steps/second"), second.toString());

            JsonNode done = server.callTool("confirm-twice", JSON.createObjectNode(),
                    second.path("requestState").asString(),
                    Map.of("steps/first", ACCEPT,
                            "steps/second", "{\"action\":\"accept\",\"content\":"
                                    + "{\"crew\":true}}"));

            assertEquals("complete", done.path("resultType").asString(), done.toString());
            assertTrue(done.path("structuredContent").path("crew").asBoolean(), done.toString());
        }
    }

    @Test
    void aStateShouldBeOpenedByAReplicaSharingTheSealingKey() throws Exception {
        String yaml = capability(KEYED);
        String state;
        int port;
        // the state is scoped to the capability's spec, which names its port: a replica of the
        // same capability is the same spec, so it takes the port of the one that sealed the state
        try (Server first = new Server(yaml)) {
            port = first.port;
            state = first.call(arguments("VOY-1"), null, null, true)
                    .path("requestState").asString();
        }
        try (Server replica = new Server(yaml, port)) {
            JsonNode opened = replica.call(arguments("VOY-1"), state, ACCEPT, true);

            assertEquals("complete", opened.path("resultType").asString(), opened.toString());
        }
    }

    /**
     * A replica whose capability changed, with the same sealing key, must not resume an old
     * round: the SDK's outer codec opens the state, and only Ikanos's inner seal checks the
     * capability digest.
     */
    @Test
    void aStateShouldNotBeOpenedByAReplicaWhoseCapabilityChanged() throws Exception {
        String yaml = capability(KEYED);
        String state;
        int port;
        try (Server first = new Server(yaml)) {
            port = first.port;
            state = first.call(arguments("VOY-1"), null, null, true)
                    .path("requestState").asString();
        }
        String changed = yaml.replace("message: Confirm the departure?",
                "message: Confirm the departure now?");

        try (Server replica = new Server(changed, port)) {
            assertInvalidState(replica.call(arguments("VOY-1"), state, ACCEPT, true));
        }
    }

    /** A started adapter and the requests of the round trips. */
    private static final class Server implements AutoCloseable {
        final McpServerAdapter adapter;
        final int port;

        Server(String yaml) throws Exception {
            this(yaml, 0);
        }

        /** On the given port, the same spec as another replica, or on a free one when 0. */
        Server(String yaml, int fixedPort) throws Exception {
            IkanosSpec spec = IkanosMappers.lenientYaml().readValue(yaml, IkanosSpec.class);
            McpServerSpec serverSpec =
                    (McpServerSpec) spec.getCapability().getExposes().getFirst();
            if (fixedPort > 0) {
                port = fixedPort;
            } else {
                try (ServerSocket socket = new ServerSocket(0)) {
                    port = socket.getLocalPort();
                }
            }
            serverSpec.setPort(port);
            serverSpec.setAddress("127.0.0.1");
            adapter = RestletMcpServerIntegrationTest.build(spec);
            adapter.start();
        }

        @Override
        public void close() throws Exception {
            adapter.stop();
        }

        /** The result, or the error, of a {@code tools/call}; {@code _meta} left out. */
        JsonNode call(ObjectNode arguments, String state, String answer, boolean elicitation)
                throws Exception {
            ObjectNode params = JSON.createObjectNode().put("name", "confirm-departure");
            params.set("arguments", arguments);
            return send("tools/call", "confirm-departure", params, state, answer, elicitation);
        }

        /** A {@code tools/call} of any tool, with the answers by input key. */
        JsonNode callTool(String tool, ObjectNode arguments, String state,
                Map<String, String> answers) throws Exception {
            ObjectNode params = JSON.createObjectNode().put("name", tool);
            params.set("arguments", arguments);
            if (state != null) {
                params.put("requestState", state);
            }
            if (answers != null) {
                ObjectNode responses = params.putObject("inputResponses");
                for (Map.Entry<String, String> answer : answers.entrySet()) {
                    responses.set(answer.getKey(), JSON.readTree(answer.getValue()));
                }
            }
            return send("tools/call", tool, params, null, null, true);
        }

        /** A retry of {@code call} with the state the first call gave and the answer. */
        JsonNode retry(ObjectNode arguments, String answer, boolean elicitation)
                throws Exception {
            String state = call(arguments.deepCopy(), null, null, elicitation)
                    .path("requestState").asString();
            return call(arguments, state, answer, elicitation);
        }

        JsonNode read(String state, String answer, boolean elicitation) throws Exception {
            ObjectNode params = JSON.createObjectNode().put("uri", READ);
            return send("resources/read", READ, params, state, answer, elicitation);
        }

        /** The result, or the error, of a {@code prompts/get} of the briefing for VOY-1. */
        JsonNode prompt(String state, String answer, boolean elicitation) throws Exception {
            ObjectNode params = JSON.createObjectNode().put("name", PROMPT);
            params.putObject("arguments").put("voyageId", "VOY-1");
            return send("prompts/get", PROMPT, params, state, answer, elicitation);
        }

        private JsonNode send(String method, String name, ObjectNode params, String state,
                String answer, boolean elicitation) throws Exception {
            if (state != null) {
                params.put("requestState", state);
            }
            if (answer != null) {
                params.putObject("inputResponses").set(KEY, JSON.readTree(answer));
            }
            ObjectNode meta = params.putObject("_meta");
            meta.put("io.modelcontextprotocol/protocolVersion", VERSION);
            ObjectNode capabilities = meta.putObject("io.modelcontextprotocol/clientCapabilities");
            if (elicitation) {
                capabilities.putObject("elicitation");
            }
            ObjectNode request = JSON.createObjectNode().put("jsonrpc", "2.0").put("id", 1)
                    .put("method", method);
            request.set("params", params);
            HttpRequest http = HttpRequest
                    .newBuilder(URI.create("http://127.0.0.1:" + port + "/"))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json, text/event-stream")
                    .header("MCP-Protocol-Version", VERSION).header("Mcp-Method", method)
                    .header("Mcp-Name", name)
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(request)))
                    .build();
            HttpResponse<String> reply = CLIENT.send(http, HttpResponse.BodyHandlers.ofString());
            JsonNode response = JSON.readTree(reply.body());
            if (response.has("error")) {
                // The HTTP status goes with the error, which the assertions check
                ObjectNode error = (ObjectNode) response.path("error");
                error.put(HTTP_STATUS, reply.statusCode());
                return error;
            }
            ObjectNode result = (ObjectNode) response.path("result");
            result.remove("_meta");
            return result;
        }
    }
}
