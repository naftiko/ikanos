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
 * RestletMcpServer}, #838) against the default one: an {@code elicit} step under the {@code none}
 * durability mode asks for input with an {@code input_required} result and a sealed {@code
 * requestState}, and the retry carries the answer, for {@code tools/call}, {@code resources/read}
 * and {@code prompts/get} (#1307). Each server seals its own state, so a state is only replayed
 * to the server that issued it.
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
              description: "Multi round-trip parity test"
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
    void anInteractiveCallShouldAskForTheSameInput() throws Exception {
        try (Servers servers = new Servers(capability(""))) {
            JsonNode onRestlet = servers.restlet.call(arguments("VOY-1"), null, null, true);
            JsonNode onDefault = servers.standard.call(arguments("VOY-1"), null, null, true);

            assertEquals("input_required", onRestlet.path("resultType").asString(),
                    onRestlet.toString());
            assertFalse(onRestlet.path("requestState").asString().isEmpty());
            assertEquals("Confirm the departure?", onRestlet.path("inputRequests").path(KEY)
                    .path("params").path("message").asString());
            assertEquals(withoutState(onDefault), withoutState(onRestlet));
        }
    }

    @Test
    void aRetryShouldCompleteLikeTheDefaultServerWhateverTheAnswer() throws Exception {
        try (Servers servers = new Servers(capability(""))) {
            for (String answer : new String[] {ACCEPT, "{\"action\":\"decline\"}",
                    "{\"action\":\"cancel\"}", null}) {
                JsonNode restlet = servers.restlet.retry(arguments("VOY-1"), answer, true);
                JsonNode standard = servers.standard.retry(arguments("VOY-1"), answer, true);

                assertEquals(withoutState(standard), withoutState(restlet), String.valueOf(answer));
            }
            JsonNode completed = servers.restlet.retry(arguments("VOY-1"), ACCEPT, true);
            assertEquals("complete", completed.path("resultType").asString(),
                    completed.toString());
            assertTrue(completed.path("structuredContent").path("confirmed").asBoolean(),
                    completed.toString());
        }
    }

    @Test
    void aStateShouldNotApplyToOtherArgumentsOrToAnotherMethod() throws Exception {
        try (Servers servers = new Servers(capability(""))) {
            for (Server server : new Server[] {servers.restlet, servers.standard}) {
                String state = server.call(arguments("VOY-1"), null, null, true)
                        .path("requestState").asString();

                JsonNode otherArguments = server.call(arguments("VOY-2"), state, ACCEPT, true);
                JsonNode otherMethod = server.read(state, ACCEPT, true);

                assertInvalidState(otherArguments);
                assertInvalidState(otherMethod);
            }
        }
    }

    @Test
    void aTamperedStateShouldBeRejectedAsOnTheDefaultServer() throws Exception {
        try (Servers servers = new Servers(capability(""))) {
            JsonNode[] errors = new JsonNode[2];
            Server[] both = {servers.restlet, servers.standard};
            for (int i = 0; i < 2; i++) {
                String state = both[i].call(arguments("VOY-1"), null, null, true)
                        .path("requestState").asString();
                String tampered = state.substring(0, state.length() - 2)
                        + (state.endsWith("AA") ? "BB" : "AA");
                errors[i] = both[i].call(arguments("VOY-1"), tampered, ACCEPT, true);
            }

            // Restlet words its own message: the code is the same
            assertInvalidState(errors[0]);
            assertInvalidState(errors[1]);
        }
    }

    @Test
    void anAnswerSentBeforeItsRequestShouldBeTakenAsOnTheDefaultServer() throws Exception {
        try (Servers servers = new Servers(capability(""))) {
            JsonNode onRestlet = servers.restlet.call(arguments("VOY-1"), null, ACCEPT, true);
            JsonNode onDefault = servers.standard.call(arguments("VOY-1"), null, ACCEPT, true);

            assertEquals("complete", onRestlet.path("resultType").asString(),
                    onRestlet.toString());
            assertEquals(withoutState(onDefault), withoutState(onRestlet));
        }
    }

    @Test
    void aClientWithoutElicitationShouldGetTheSameRequirement() throws Exception {
        try (Servers servers = new Servers(capability(""))) {
            JsonNode onRestlet = servers.restlet.call(arguments("VOY-1"), null, null, false);
            JsonNode onDefault = servers.standard.call(arguments("VOY-1"), null, null, false);

            assertEquals(-32021, onRestlet.path("code").asInt(), onRestlet.toString());
            // MCP 2026-07-28: a -32021 MUST be answered with 400 over HTTP
            assertEquals(400, onRestlet.path(HTTP_STATUS).asInt(), onRestlet.toString());
            assertEquals(onDefault, onRestlet);
            assertEquals(servers.standard.read(null, null, false),
                    servers.restlet.read(null, null, false));
        }
    }

    @Test
    void aResourcesReadShouldAskAndCompleteLikeTheDefaultServer() throws Exception {
        try (Servers servers = new Servers(capability(""))) {
            JsonNode onRestlet = servers.restlet.read(null, null, true);
            JsonNode onDefault = servers.standard.read(null, null, true);

            assertEquals("input_required", onRestlet.path("resultType").asString(),
                    onRestlet.toString());
            // the SDK's input_required result has no cache fields: the default server's
            // ttlMs 0 and cacheScope private on the ask are not sent
            assertEquals(withoutHints(withoutState(onDefault)), withoutState(onRestlet));
            assertEquals(0, onDefault.path("ttlMs").asInt(-1));

            JsonNode completed = servers.restlet.read(
                    onRestlet.path("requestState").asString(), ACCEPT, true);
            JsonNode expected = servers.standard.read(
                    onDefault.path("requestState").asString(), ACCEPT, true);
            assertEquals("complete", completed.path("resultType").asString(),
                    completed.toString());
            assertEquals(expected, completed);
        }
    }

    @Test
    void aPromptsGetShouldAskAndCompleteLikeTheDefaultServer() throws Exception {
        try (Servers servers = new Servers(capability(""))) {
            JsonNode onRestlet = servers.restlet.prompt(null, null, true);
            JsonNode onDefault = servers.standard.prompt(null, null, true);

            assertEquals("input_required", onRestlet.path("resultType").asString(),
                    onRestlet.toString());
            assertFalse(onRestlet.path("requestState").asString().isEmpty());
            assertEquals("Brief the crew on the departure?", onRestlet.path("inputRequests")
                    .path(KEY).path("params").path("message").asString(), onRestlet.toString());
            assertEquals(withoutState(onDefault), withoutState(onRestlet));

            JsonNode completed = servers.restlet.prompt(
                    onRestlet.path("requestState").asString(), ACCEPT, true);
            JsonNode expected = servers.standard.prompt(
                    onDefault.path("requestState").asString(), ACCEPT, true);
            assertEquals("complete", completed.path("resultType").asString(),
                    completed.toString());
            assertEquals("Brief the crew on VOY-1: confirmed true.", completed.path("messages")
                    .path(0).path("content").path("text").asString(), completed.toString());
            assertEquals(expected, completed);
        }
    }

    @Test
    void aPromptsGetWithoutElicitationShouldGetTheSameRequirement() throws Exception {
        try (Servers servers = new Servers(capability(""))) {
            JsonNode onRestlet = servers.restlet.prompt(null, null, false);
            JsonNode onDefault = servers.standard.prompt(null, null, false);

            assertEquals(-32021, onRestlet.path("code").asInt(), onRestlet.toString());
            assertEquals(400, onRestlet.path(HTTP_STATUS).asInt(), onRestlet.toString());
            assertEquals(onDefault, onRestlet);
        }
    }

    /**
     * The error of a state the server does not accept: invalid params, naming the state, with
     * 400, as the default server answers -32602.
     */
    private static void assertInvalidState(JsonNode error) {
        assertEquals(-32602, error.path("code").asInt(), error.toString());
        assertEquals(400, error.path(HTTP_STATUS).asInt(), error.toString());
        assertTrue(error.path("message").asString().contains("requestState"), error.toString());
    }

    @Test
    void aSecondRoundShouldCarryTheFirstAnswerLikeTheDefaultServer() throws Exception {
        try (Servers servers = new Servers(capability(""))) {
            JsonNode[] done = new JsonNode[2];
            Server[] both = {servers.restlet, servers.standard};
            for (int i = 0; i < 2; i++) {
                JsonNode first = both[i].callTool("confirm-twice", JSON.createObjectNode(), null,
                        null);
                assertEquals("input_required", first.path("resultType").asString(),
                        first.toString());
                assertTrue(first.path("inputRequests").has("steps/first"), first.toString());

                JsonNode second = both[i].callTool("confirm-twice", JSON.createObjectNode(),
                        first.path("requestState").asString(), Map.of("steps/first", ACCEPT));
                assertEquals("input_required", second.path("resultType").asString(),
                        second.toString());
                assertTrue(second.path("inputRequests").has("steps/second"), second.toString());

                done[i] = both[i].callTool("confirm-twice", JSON.createObjectNode(),
                        second.path("requestState").asString(),
                        Map.of("steps/first", ACCEPT,
                                "steps/second", "{\"action\":\"accept\",\"content\":"
                                        + "{\"crew\":true}}"));
            }

            assertEquals("complete", done[0].path("resultType").asString(), done[0].toString());
            assertTrue(done[0].path("structuredContent").path("crew").asBoolean(),
                    done[0].toString());
            assertEquals(done[1], done[0]);
        }
    }

    @Test
    void aStateShouldBeOpenedByAReplicaSharingTheSealingKeyAndByNoOtherServer()
            throws Exception {
        String yaml = capability(KEYED);
        String fromRestlet;
        String fromDefault;
        int port;
        int standardPort;
        // the state is scoped to the capability's spec, which names its port: a replica of the
        // same capability is the same spec, so it takes the port of the one that sealed the state
        try (Servers first = new Servers(yaml)) {
            port = first.restlet.port;
            standardPort = first.standard.port;
            fromRestlet = first.restlet.call(arguments("VOY-1"), null, null, true)
                    .path("requestState").asString();
            fromDefault = first.standard.call(arguments("VOY-1"), null, null, true)
                    .path("requestState").asString();
        }
        // a replica of each server, on the port that sealed the state it is given: the spec is
        // the same, so only the kind of server differs
        JsonNode sameKind = replicaOpens(yaml, true, port, fromRestlet);
        assertEquals("complete", sameKind.path("resultType").asString(), sameKind.toString());
        sameKind = replicaOpens(yaml, false, standardPort, fromDefault);
        assertEquals("complete", sameKind.path("resultType").asString(), sameKind.toString());
        // each server seals its own form: neither opens the other's
        assertInvalidState(replicaOpens(yaml, true, standardPort, fromDefault));
        assertInvalidState(replicaOpens(yaml, false, port, fromRestlet));
    }

    /**
     * A replica whose capability changed, with the same sealing key, must not resume an old
     * round: on the Restlet server the SDK's outer codec opens the state, and only Ikanos's inner
     * seal checks the capability digest.
     */
    @Test
    void aStateShouldNotBeOpenedByAReplicaWhoseCapabilityChanged() throws Exception {
        String yaml = capability(KEYED);
        String state;
        int port;
        try (Servers first = new Servers(yaml)) {
            port = first.restlet.port;
            state = first.restlet.call(arguments("VOY-1"), null, null, true)
                    .path("requestState").asString();
        }
        String changed = yaml.replace("message: Confirm the departure?",
                "message: Confirm the departure now?");

        assertInvalidState(replicaOpens(changed, true, port, state));
    }

    /** What a replica started on the port answers when it is given the state to continue. */
    private static JsonNode replicaOpens(String yaml, boolean onRestlet, int port, String state)
            throws Exception {
        Server replica = new Server(yaml, onRestlet, port);
        try {
            return replica.call(arguments("VOY-1"), state, ACCEPT, true);
        } finally {
            replica.adapter.stop();
        }
    }

    private static JsonNode withoutHints(JsonNode result) {
        ObjectNode copy = (ObjectNode) result.deepCopy();
        copy.remove("ttlMs");
        copy.remove("cacheScope");
        return copy;
    }

    private static JsonNode withoutState(JsonNode result) {
        // the reference of an error is random, so it is masked
        String masked = result.toString().replaceAll("\\(reference: [0-9a-f-]+\\)", "(reference)");
        ObjectNode copy = (ObjectNode) JSON.readTree(masked);
        copy.remove("requestState");
        return copy;
    }

    /** Both servers on the same capability. */
    private static final class Servers implements AutoCloseable {
        final Server restlet;
        final Server standard;

        Servers(String yaml) throws Exception {
            restlet = new Server(yaml, true);
            try {
                standard = new Server(yaml, false);
            } catch (Exception | Error e) {
                restlet.adapter.stop();
                throw e;
            }
        }

        @Override
        public void close() throws Exception {
            try {
                restlet.adapter.stop();
            } finally {
                standard.adapter.stop();
            }
        }
    }

    /** A started adapter and the requests of the round trips. */
    private static final class Server {
        final McpServerAdapter adapter;
        final int port;

        Server(String yaml, boolean onRestlet) throws Exception {
            this(yaml, onRestlet, 0);
        }

        /** On the given port, the same spec as another replica, or on a free one when 0. */
        Server(String yaml, boolean onRestlet, int fixedPort) throws Exception {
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
            adapter = RestletMcpServerIntegrationTest.build(spec, onRestlet);
            adapter.start();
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
                // The HTTP status goes with the error, so the comparisons of two servers cover it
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
