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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.restlet.Application;
import org.restlet.Component;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.MediaType;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import org.restlet.routing.Router;

import io.ikanos.Capability;
import io.ikanos.engine.consumes.ClientAdapter;
import io.ikanos.engine.consumes.fake.FakeClientSpec;
import io.ikanos.engine.exposes.ServerAdapter;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * An {@code elicit} step's {@code requestKey} (#1306): the step is asked, and answered, under
 * that key as written, at any depth, in every round strategy, and the load refuses a key one
 * exposed entry could ask under twice. A step without one keeps its path key.
 */
class McpElicitRequestKeyIntegrationTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();
    /** A test key shared by both processes of the restart test, made here, not written out. */
    private static final String SEALING_KEY = Base64.getEncoder().encodeToString(new byte[16]);
    private static final String ACCEPT =
            "{\"action\":\"accept\",\"content\":{\"name\":\"Ada\"}}";

    private final ObjectMapper yamlMapper = IkanosMappers.yaml();
    private final ObjectMapper jsonMapper = IkanosMappers.json();
    private final AtomicInteger bookings = new AtomicInteger();

    @TempDir
    Path directory;

    private Component upstream;
    private int port;

    @BeforeEach
    void startUpstream() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        upstream = new Component();
        upstream.getServers().add(Protocol.HTTP, port);
        upstream.getDefaultHost().attach(new Application() {
            @Override
            public Restlet createInboundRoot() {
                Router router = new Router(getContext());
                router.attach("/slots", new Restlet() {
                    @Override
                    public void handle(Request request, Response response) {
                        int n = bookings.incrementAndGet();
                        response.setStatus(Status.SUCCESS_OK);
                        response.setEntity("{\"slotId\":\"slot-" + n + "\"}",
                                MediaType.APPLICATION_JSON);
                    }
                });
                return router;
            }
        });
        upstream.start();
    }

    @AfterEach
    void stopUpstream() throws Exception {
        upstream.stop();
    }

    private String capability(String durability) {
        return """
                ikanos: "%s"
                info:
                  title: "Crew greeting"
                  description: "Input requests keyed by the elicit step"
                capability:
                  consumes:
                  - type: http
                    namespace: port
                    baseUri: "http://localhost:%d"
                    resources:
                      slots:
                        path: /slots
                        operations:
                          book-slot:
                            method: POST
                  aggregates:
                  - namespace: crew
                    flows:
                      ask-name:
                        description: Ask the crew member's name.
                        steps:
                          - name: user-name
                            type: elicit
                            requestKey: user_name
                            message: What is your name?
                            fields:
                              name:
                                type: string
                        mappings:
                        - target: name
                          value: $.user-name.name
                        outputParameters:
                          name:
                            type: string
                  exposes:
                  - type: mcp
                    address: localhost
                    port: 0
                    namespace: crew-desk
                    description: Crew desk.
                    tools:
                      greet:
                        description: Ask for a name, under the key user_name.
                        steps:
                          - name: user-name
                            type: elicit
                            requestKey: user_name
                            message: What is your name?
                            fields:
                              name:
                                type: string
                        mappings:
                        - target: greeting
                          value: $.user-name.name
                        outputParameters:
                          greeting:
                            type: string
                      greet-by-path:
                        description: Ask for a name, under the step's path.
                        steps:
                          - name: user-name
                            type: elicit
                            message: What is your name?
                            fields:
                              name:
                                type: string
                        mappings:
                        - target: greeting
                          value: $.user-name.name
                        outputParameters:
                          greeting:
                            type: string
                      greet-through-a-flow:
                        description: Ask for a name through a called flow.
                        steps:
                          - name: ask
                            type: call
                            what: crew.ask-name
                        mappings:
                        - target: greeting
                          value: $.ask.name
                        outputParameters:
                          greeting:
                            type: string
                      book-then-greet:
                        description: Book a slot, then ask for a name.
                        steps:
                          - name: book-slot
                            type: call
                            what: port.book-slot
                          - name: user-name
                            type: elicit
                            requestKey: user_name
                            message: What is your name?
                            fields:
                              name:
                                type: string
                        mappings:
                        - target: greeting
                          value: $.user-name.name
                        outputParameters:
                          greeting:
                            type: string
                  - type: control
                    address: localhost
                    port: 0
                %s
                """.formatted(IKANOS, port, durability);
    }

    private static final String NONE = "";

    private String local() {
        String path = directory.resolve("durable").toString().replace('\\', '/');
        return "    durability:\n      mode: local\n      store:\n        path: \"" + path
                + "\"\n      sealingKey: \"" + SEALING_KEY + "\"\n";
    }

    private Capability load(String durability) throws Exception {
        return new Capability(yamlMapper.readValue(capability(durability), IkanosSpec.class));
    }

    private static McpServerAdapter mcp(Capability capability) {
        for (ServerAdapter adapter : capability.getServerAdapters()) {
            if (adapter instanceof McpServerAdapter mcp) {
                return mcp;
            }
        }
        throw new IllegalStateException("No MCP adapter");
    }

    private JsonNode call(McpServerAdapter adapter, String tool, String state, String key)
            throws Exception {
        ObjectNode params = jsonMapper.createObjectNode();
        params.put("name", tool);
        params.putObject("arguments");
        if (state != null) {
            params.put("requestState", state);
            params.putObject("inputResponses").set(key, jsonMapper.readTree(ACCEPT));
        }
        ObjectNode meta = params.putObject("_meta");
        meta.put("io.modelcontextprotocol/protocolVersion",
                ProtocolDispatcher.MCP_PROTOCOL_VERSION);
        meta.putObject("io.modelcontextprotocol/clientCapabilities").putObject("elicitation");
        ObjectNode request = jsonMapper.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", 1);
        request.put("method", "tools/call");
        request.set("params", params);
        return new ProtocolDispatcher(adapter).dispatch(request).responseBody().path("result");
    }

    private static List<String> keys(JsonNode result) {
        return result.path("inputRequests").propertyNames().stream().toList();
    }

    @Test
    void toolsCallShouldAskUnderTheStepPathWhenNoRequestKeyIsDeclared() throws Exception {
        JsonNode asked = call(mcp(load(NONE)), "greet-by-path", null, null);

        assertEquals(List.of("steps/user-name"), keys(asked), asked.toString());
    }

    @Test
    void toolsCallShouldAskUnderTheRequestKeyWhenOneIsDeclared() throws Exception {
        JsonNode asked = call(mcp(load(NONE)), "greet", null, null);

        assertEquals(List.of("user_name"), keys(asked), asked.toString());
        assertEquals("What is your name?", asked.path("inputRequests").path("user_name")
                .path("params").path("message").asString());
    }

    @Test
    void retryShouldCompleteWithTheAnswerUnderTheRequestKey() throws Exception {
        McpServerAdapter adapter = mcp(load(NONE));
        String state = call(adapter, "greet", null, null).path("requestState").asString();

        JsonNode done = call(adapter, "greet", state, "user_name");

        assertEquals("complete", done.path("resultType").asString(), done.toString());
        assertTrue(done.toString().contains("Ada"), done.toString());
    }

    @Test
    void retryShouldAskAgainWhenTheAnswerComesUnderTheStepPath() throws Exception {
        McpServerAdapter adapter = mcp(load(NONE));
        String state = call(adapter, "greet", null, null).path("requestState").asString();

        JsonNode again = call(adapter, "greet", state, "steps/user-name");

        assertEquals("input_required", again.path("resultType").asString(), again.toString());
        assertEquals(List.of("user_name"), keys(again));
    }

    @Test
    void aStepInACalledFlowShouldBeAskedUnderItsRequestKeyAsWritten() throws Exception {
        McpServerAdapter adapter = mcp(load(NONE));
        JsonNode asked = call(adapter, "greet-through-a-flow", null, null);
        assertEquals(List.of("user_name"), keys(asked), asked.toString());

        JsonNode done = call(adapter, "greet-through-a-flow",
                asked.path("requestState").asString(), "user_name");

        assertEquals("complete", done.path("resultType").asString(), done.toString());
        assertTrue(done.toString().contains("Ada"), done.toString());
    }

    @Test
    void aJournaledRetryShouldResumeUnderTheRequestKeyAfterARestart() throws Exception {
        Capability before = load(local());
        String state;
        try {
            JsonNode asked = call(mcp(before), "book-then-greet", null, null);
            assertEquals(List.of("user_name"), keys(asked), asked.toString());
            state = asked.path("requestState").asString();
        } finally {
            before.getDurability().close();
        }

        Capability after = load(local());
        try {
            JsonNode done = call(mcp(after), "book-then-greet", state, "user_name");

            assertEquals("complete", done.path("resultType").asString(), done.toString());
            assertTrue(done.toString().contains("Ada"), done.toString());
            assertEquals(1, bookings.get(), "The booking is restored from the journal");
        } finally {
            after.getDurability().close();
        }
    }

    @Test
    void loadShouldRefuseTwoStepsOfAToolWithTheSameRequestKey() {
        String yaml = capability(NONE).replace("""
                          greeting:
                            type: string
                      greet-by-path:
                """, """
                          greeting:
                            type: string
                      greet-twice:
                        description: Ask twice under one key.
                        steps:
                          - name: first
                            type: elicit
                            requestKey: user_name
                            fields:
                              name:
                                type: string
                          - name: second
                            type: elicit
                            requestKey: user_name
                            fields:
                              name:
                                type: string
                      greet-by-path:
                """);

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> new Capability(yamlMapper.readValue(yaml, IkanosSpec.class)));

        assertTrue(refused.getMessage().contains("'greet-twice'")
                && refused.getMessage().contains("'user_name'"), refused.getMessage());
    }

    @Test
    void loadShouldRefuseTwoBatchedStepsWithTheSameRequestKey() {
        // #1308: two elicit steps that read nothing of each other are asked in one round, where
        // one key must name one input request.
        String yaml = capability(NONE).replace("""
                          greeting:
                            type: string
                      greet-by-path:
                """, """
                          greeting:
                            type: string
                      greet-crew:
                        description: Ask two crew members at once.
                        steps:
                          - name: captain
                            type: elicit
                            requestKey: crew_name
                            message: Who is the captain?
                            fields:
                              name:
                                type: string
                          - name: pilot
                            type: elicit
                            requestKey: crew_name
                            message: Who is the pilot?
                            fields:
                              name:
                                type: string
                      greet-by-path:
                """);

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> new Capability(yamlMapper.readValue(yaml, IkanosSpec.class)));

        assertTrue(refused.getMessage().contains("'greet-crew'")
                && refused.getMessage().contains("steps/captain")
                && refused.getMessage().contains("steps/pilot"), refused.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"steps/confirm", "user_name@2", "2fa", "user name"})
    void loadShouldRefuseARequestKeyWithAnInvalidFormat(String requestKey) {
        // The load reads the YAML without the schema: a key with '/' could equal another step's
        // path key, and one with '@' a task's round-qualified key.
        String yaml = capability(NONE).replace("requestKey: user_name",
                "requestKey: \"" + requestKey + "\"");

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> new Capability(yamlMapper.readValue(yaml, IkanosSpec.class)));

        assertTrue(refused.getMessage().contains("'" + requestKey + "'")
                && refused.getMessage().contains("not a valid input request key"),
                refused.getMessage());
    }

    @Test
    void loadShouldRefuseARequestKeyOverTheLengthLimit() {
        String requestKey = "k".repeat(129);
        String yaml = capability(NONE).replace("requestKey: user_name",
                "requestKey: " + requestKey);

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> new Capability(yamlMapper.readValue(yaml, IkanosSpec.class)));

        assertTrue(refused.getMessage().contains("at most 128 characters"),
                refused.getMessage());
    }

    @Test
    void loadShouldAcceptARequestKeyAtTheLengthLimit() throws Exception {
        String requestKey = "k".repeat(128);
        String yaml = capability(NONE).replace("requestKey: user_name",
                "requestKey: " + requestKey);

        JsonNode asked = call(mcp(new Capability(yamlMapper.readValue(yaml, IkanosSpec.class))),
                "greet", null, null);

        assertEquals(List.of(requestKey), keys(asked), asked.toString());
    }

    @Test
    void loadShouldRefuseAToolThatCallsAFlowWithARequestKeyTwice() {
        String yaml = capability(NONE).replace("""
                          - name: ask
                            type: call
                            what: crew.ask-name
                """, """
                          - name: ask
                            type: call
                            what: crew.ask-name
                          - name: ask-again
                            type: call
                            what: crew.ask-name
                """);

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> new Capability(yamlMapper.readValue(yaml, IkanosSpec.class)));

        assertTrue(refused.getMessage().contains("steps/ask/steps/user-name")
                && refused.getMessage().contains("steps/ask-again/steps/user-name"),
                refused.getMessage());
    }

    private static final String PENDING = "{\"status\":\"pending\"}";
    private static final String DONE = "{\"status\":\"done\",\"paymentMethodId\":\"pm_123\"}";

    private static String urlCapability(String mode) {
        return """
                ikanos: "%s"
                info:
                  title: "Paid projects"
                  description: "A URL mode step asked again under its requestKey"
                capability:
                  consumes:
                    - type: fake
                      namespace: payments
                      operations:
                        get-setup-status:
                          outputParameters: []
                      responses:
                        get-setup-status: '{"status":"pending"}'
                  exposes:
                  - type: mcp
                    address: localhost
                    port: 0
                    namespace: billing-mcp
                    description: Billing operations.
                    tools:
                      add-payment-method:
                        description: Add a payment method on the payment page.
                        steps:
                          - name: payment
                            type: elicit
                            mode: url
                            requestKey: payment_method
                            message: Add a payment method.
                            url: "https://billing.example.com/setup?ref={{elicitation.id}}"
                            check:
                              type: call
                              what: payments.get-setup-status
                              with:
                                ref: "{{elicitation.id}}"
                            outputParameters:
                              paymentMethodId:
                                type: string
                        mappings:
                        - target: paymentMethodId
                          value: $.payment.paymentMethodId
                        outputParameters:
                          paymentMethodId:
                            type: string
                  - type: control
                    address: localhost
                    port: 0
                    durability:
                      mode: %s
                      sealingKey: "%s"
                """.formatted(IKANOS, mode, SEALING_KEY);
    }

    private JsonNode urlCall(McpServerAdapter adapter, JsonNode asked) throws Exception {
        ObjectNode params = jsonMapper.createObjectNode();
        params.put("name", "add-payment-method");
        params.putObject("arguments");
        if (asked != null) {
            params.put("requestState", asked.path("requestState").asString());
            params.putObject("inputResponses").set("payment_method",
                    jsonMapper.readTree("{\"action\":\"accept\"}"));
        }
        ObjectNode meta = params.putObject("_meta");
        meta.put("io.modelcontextprotocol/protocolVersion",
                ProtocolDispatcher.MCP_PROTOCOL_VERSION);
        meta.putObject("io.modelcontextprotocol/clientCapabilities").putObject("elicitation")
                .putObject("url");
        ObjectNode request = jsonMapper.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", 1);
        request.put("method", "tools/call");
        request.set("params", params);
        return new ProtocolDispatcher(adapter).dispatch(request).responseBody().path("result");
    }

    private static void setupStatus(Capability capability, String body) {
        for (ClientAdapter adapter : capability.getClientAdapters()) {
            if (adapter.getSpec() instanceof FakeClientSpec fake) {
                fake.getResponses().put("get-setup-status", body);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "memory"})
    void aUrlStepAskedAgainShouldBeAskedAndAnsweredUnderItsRequestKey(String mode)
            throws Exception {
        Capability capability = new Capability(
                yamlMapper.readValue(urlCapability(mode), IkanosSpec.class));
        try {
            McpServerAdapter adapter = mcp(capability);
            JsonNode first = urlCall(adapter, null);
            assertEquals(List.of("payment_method"), keys(first), first.toString());
            assertEquals("url", first.path("inputRequests").path("payment_method")
                    .path("params").path("mode").asString(), first.toString());

            // The page is not done yet: the check fails twice, and each visit is asked again
            // under the same key.
            JsonNode second = urlCall(adapter, first);
            assertEquals(List.of("payment_method"), keys(second), second.toString());
            JsonNode third = urlCall(adapter, second);
            assertEquals(List.of("payment_method"), keys(third), third.toString());

            setupStatus(capability, DONE);
            JsonNode done = urlCall(adapter, third);

            assertEquals("complete", done.path("resultType").asString(), done.toString());
            assertTrue(done.toString().contains("pm_123"), done.toString());
        } finally {
            capability.stop();
        }
    }
}
