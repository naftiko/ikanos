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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.ServerSocket;
import java.util.List;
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
import org.restlet.routing.Router;

import io.ikanos.Capability;
import io.ikanos.engine.exposes.ServerAdapter;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * A prompt whose steps ask for input (#1307): {@code prompts/get} answers an
 * {@code InputRequiredResult} with a sealed {@code requestState}, then renders the answer into
 * its template once the retry carries it, with the same guarantees as {@code tools/call}.
 */
class McpPromptInputRequestsIntegrationTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();
    private static final String ACCEPT =
            "{\"action\":\"accept\",\"content\":{\"context\":\"Apollo\"}}";
    private static final String DECLINE = "{\"action\":\"decline\"}";

    private final ObjectMapper yamlMapper = IkanosMappers.yaml();
    private final ObjectMapper jsonMapper = IkanosMappers.json();
    private final AtomicInteger lookups = new AtomicInteger();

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
                router.attach("/empty", new Restlet() {
                    @Override
                    public void handle(Request request, Response response) {
                        response.setStatus(Status.SUCCESS_NO_CONTENT);
                    }
                });
                router.attach("/blank", new Restlet() {
                    @Override
                    public void handle(Request request, Response response) {
                        response.setStatus(Status.SUCCESS_OK);
                        response.setEntity("{\"context\":null}", MediaType.APPLICATION_JSON);
                    }
                });
                router.attach("/team", new Restlet() {
                    @Override
                    public void handle(Request request, Response response) {
                        lookups.incrementAndGet();
                        response.setStatus(Status.SUCCESS_OK);
                        response.setEntity("{\"team\":\"flight\"}", MediaType.APPLICATION_JSON);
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
                  title: "Mission briefing"
                  description: "Prompts that ask for input before they render"
                capability:
                  consumes:
                  - type: http
                    namespace: crew
                    baseUri: "http://localhost:%d"
                    resources:
                      team:
                        path: /team
                        operations:
                          get-team:
                            method: GET
                      empty:
                        path: /empty
                        operations:
                          get-empty:
                            method: GET
                      blank:
                        path: /blank
                        operations:
                          get-blank:
                            method: GET
                  - type: http
                    namespace: vault
                    baseUri: "http://localhost:%d"
                    authentication:
                      type: oauth2
                      grant: clientCredentials
                      tokenEndpoint: "http://localhost:%d/oauth2/token"
                      clientId: vault-client
                      clientSecret: vault-secret
                    resources:
                      team:
                        path: /team
                        operations:
                          get-team:
                            method: GET
                  exposes:
                  - type: mcp
                    address: localhost
                    port: 0
                    namespace: briefing
                    description: Mission briefing.
                    prompts:
                      ask_context:
                        title: Ask context
                        description: Ask for the context, then render it.
                        arguments:
                          tone:
                            description: Tone of the briefing
                            required: false
                        steps:
                          - name: user-context
                            type: elicit
                            requestKey: user_context
                            message: What context should the prompt use?
                            fields:
                              context:
                                type: string
                        template:
                        - role: user
                          content: "Brief {{tone}} on {{user-context.context}}."
                      look_up_then_ask:
                        title: Look up then ask
                        description: Read the team, ask for the context, render both.
                        steps:
                          - name: lookup
                            type: call
                            what: crew.get-team
                          - name: user-context
                            type: elicit
                            message: What context should the prompt use?
                            fields:
                              context:
                                type: string
                        template:
                        - role: user
                          content: "Team {{lookup.team}} on {{user-context.context}}."
                      with_token:
                        title: With token
                        description: Reads the team through an adapter that cannot get a token.
                        steps:
                          - name: lookup
                            type: call
                            what: vault.get-team
                        template:
                        - role: user
                          content: "Team {{lookup.team}}."
                      bare_step:
                        title: Bare step
                        description: Renders a step that stores no output.
                        steps:
                          - name: lookup
                            type: call
                            what: crew.get-empty
                        template:
                        - role: user
                          content: "Raw {{lookup}}."
                      missing_field:
                        title: Missing field
                        description: Renders a field the step did not produce.
                        steps:
                          - name: lookup
                            type: call
                            what: crew.get-empty
                        template:
                        - role: user
                          content: "Brief on {{lookup.context}}."
                      null_field:
                        title: Null field
                        description: Renders a field the step produced as null.
                        steps:
                          - name: lookup
                            type: call
                            what: crew.get-blank
                        template:
                        - role: user
                          content: "Brief on {{lookup.context}}."
                      plain:
                        title: Plain
                        description: A prompt without steps.
                        arguments:
                          topic:
                            description: Topic
                        template:
                        - role: user
                          content: "About {{topic}}."
                  - type: control
                    address: localhost
                    port: 0
                %s
                """.formatted(IKANOS, port, port, port, durability);
    }

    private static final String NONE = "";
    private static final String MEMORY = "    durability:\n      mode: memory\n";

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

    /** The JSON-RPC response to a prompts/get, from a client that declares elicitation. */
    private JsonNode get(McpServerAdapter adapter, String prompt, ObjectNode arguments,
            String state, String key, String answer, boolean elicitation) throws Exception {
        ObjectNode params = jsonMapper.createObjectNode();
        params.put("name", prompt);
        if (arguments != null) {
            params.set("arguments", arguments);
        }
        if (state != null) {
            params.put("requestState", state);
        }
        if (key != null) {
            params.putObject("inputResponses").set(key, jsonMapper.readTree(answer));
        }
        ObjectNode meta = params.putObject("_meta");
        meta.put("io.modelcontextprotocol/protocolVersion",
                ProtocolDispatcher.MCP_PROTOCOL_VERSION);
        ObjectNode capabilities = meta.putObject("io.modelcontextprotocol/clientCapabilities");
        if (elicitation) {
            capabilities.putObject("elicitation");
        }
        ObjectNode request = jsonMapper.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", 1);
        request.put("method", "prompts/get");
        request.set("params", params);
        return new ProtocolDispatcher(adapter).dispatch(request).responseBody();
    }

    private JsonNode get(McpServerAdapter adapter, String prompt, String state, String key)
            throws Exception {
        return get(adapter, prompt, null, state, key, ACCEPT, true).path("result");
    }

    private static List<String> keys(JsonNode result) {
        return result.path("inputRequests").propertyNames().stream().toList();
    }

    private static String text(JsonNode result) {
        return result.path("messages").path(0).path("content").path("text").asString();
    }

    @Test
    void promptsGetShouldAskForInputWhenAStepElicits() throws Exception {
        JsonNode asked = get(mcp(load(NONE)), "ask_context", null, null);

        assertEquals("input_required", asked.path("resultType").asString(), asked.toString());
        assertEquals(List.of("user_context"), keys(asked));
        assertEquals("elicitation/create",
                asked.path("inputRequests").path("user_context").path("method").asString());
        assertFalse(asked.path("requestState").asString("").isEmpty(), asked.toString());
    }

    @Test
    void retryShouldRenderTheAnswerIntoTheTemplate() throws Exception {
        McpServerAdapter adapter = mcp(load(NONE));
        ObjectNode arguments = jsonMapper.createObjectNode().put("tone", "briefly");
        String state = get(adapter, "ask_context", arguments, null, null, null, true)
                .path("result").path("requestState").asString();

        JsonNode done = get(adapter, "ask_context", arguments, state, "user_context", ACCEPT,
                true).path("result");

        assertEquals("complete", done.path("resultType").asString(), done.toString());
        assertEquals("Brief briefly on Apollo.", text(done));
    }

    @Test
    void retryShouldAskAgainWhenTheAnswerComesUnderAnotherKey() throws Exception {
        McpServerAdapter adapter = mcp(load(NONE));
        String state = get(adapter, "ask_context", null, null).path("requestState").asString();

        JsonNode again = get(adapter, "ask_context", state, "steps/user-context");

        assertEquals("input_required", again.path("resultType").asString(), again.toString());
        assertEquals(List.of("user_context"), keys(again));
    }

    @Test
    void retryShouldBeRejectedWhenTheStateIsTampered() throws Exception {
        McpServerAdapter adapter = mcp(load(NONE));
        String state = get(adapter, "ask_context", null, null).path("requestState").asString();
        String tampered = state.substring(0, state.length() - 4) + "AAAA";

        JsonNode response = get(adapter, "ask_context", null, tampered, "user_context", ACCEPT,
                true);

        assertEquals(-32602, response.path("error").path("code").asInt(), response.toString());
    }

    @Test
    void retryShouldBeRejectedWhenTheStateBelongsToOtherArguments() throws Exception {
        McpServerAdapter adapter = mcp(load(NONE));
        String state = get(adapter, "ask_context",
                jsonMapper.createObjectNode().put("tone", "briefly"), null, null, null, true)
                .path("result").path("requestState").asString();

        JsonNode response = get(adapter, "ask_context",
                jsonMapper.createObjectNode().put("tone", "at length"), state, "user_context",
                ACCEPT, true);

        assertEquals(-32602, response.path("error").path("code").asInt(), response.toString());
    }

    @Test
    void promptsGetShouldNeedTheElicitationCapabilityToAsk() throws Exception {
        JsonNode response = get(mcp(load(NONE)), "ask_context", null, null, null, null, false);

        assertEquals(-32021, response.path("error").path("code").asInt(), response.toString());
    }

    @Test
    void retryShouldFailWithInvalidParamsWhenTheCallerDeclines() throws Exception {
        McpServerAdapter adapter = mcp(load(NONE));
        String state = get(adapter, "ask_context", null, null).path("requestState").asString();

        JsonNode response = get(adapter, "ask_context", null, state, "user_context", DECLINE,
                true);

        assertEquals(-32602, response.path("error").path("code").asInt(), response.toString());
        assertTrue(response.path("error").path("message").asString().contains("decline"),
                response.toString());
    }

    @Test
    void anArgumentShouldNotOverrideWhatAStepProduced() throws Exception {
        McpServerAdapter adapter = mcp(load(NONE));
        ObjectNode forged = jsonMapper.createObjectNode().put("user-context.context", "forged");
        String state = get(adapter, "ask_context", forged, null, null, null, true)
                .path("result").path("requestState").asString();

        JsonNode done = get(adapter, "ask_context", forged, state, "user_context", ACCEPT, true)
                .path("result");

        assertEquals("Brief {{tone}} on Apollo.", text(done));
    }

    @Test
    void aMissingStepValueShouldNotBeFilledByADottedArgument() throws Exception {
        ObjectNode forged = jsonMapper.createObjectNode().put("lookup.context", "forged");

        JsonNode done = get(mcp(load(NONE)), "missing_field", forged, null, null, null, false)
                .path("result");

        assertEquals("Brief on {{lookup.context}}.", text(done), done.toString());
    }

    @Test
    void aNullStepValueShouldNotBeFilledByADottedArgument() throws Exception {
        ObjectNode forged = jsonMapper.createObjectNode().put("lookup.context", "forged");

        JsonNode done = get(mcp(load(NONE)), "null_field", forged, null, null, null, false)
                .path("result");

        assertEquals("Brief on {{lookup.context}}.", text(done), done.toString());
    }

    @Test
    void aStepThatCannotGetATokenShouldAnswerTheTokenError() throws Exception {
        JsonNode response = get(mcp(load(NONE)), "with_token", null, null, null, null, false);

        assertEquals(-32603, response.path("error").path("code").asInt(), response.toString());
        assertTrue(response.path("error").path("message").asString().contains("retry in"),
                response.toString());
    }

    @Test
    void aStepWithoutOutputShouldNotBeFilledByAnUndeclaredArgument() throws Exception {
        JsonNode done = get(mcp(load(NONE)), "bare_step",
                jsonMapper.createObjectNode().put("lookup", "forged"), null, null, null, false)
                .path("result");

        assertEquals("Raw {{lookup}}.", text(done), done.toString());
    }

    @Test
    void anUndeclaredArgumentShouldNotBeRendered() throws Exception {
        JsonNode done = get(mcp(load(NONE)), "plain", jsonMapper.createObjectNode()
                .put("topic", "orbits").put("extra", "x"), null, null, null, false)
                .path("result");

        assertEquals("About orbits.", text(done), done.toString());
    }

    @Test
    void loadShouldRefuseAnArgumentNamedLikeAStepOfThePrompt() {
        String yaml = capability(NONE).replace("""
                          tone:
                            description: Tone of the briefing
                """, """
                          user-context:
                            description: Clashes with the step
                """);

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> new Capability(yamlMapper.readValue(yaml, IkanosSpec.class)));

        assertTrue(refused.getMessage().contains("'ask_context'")
                && refused.getMessage().contains("'user-context'"), refused.getMessage());
    }

    @Test
    void promptsGetShouldRenderAPromptWithoutStepsAtOnce() throws Exception {
        JsonNode done = get(mcp(load(NONE)), "plain",
                jsonMapper.createObjectNode().put("topic", "orbits"), null, null, null, false)
                .path("result");

        assertEquals("complete", done.path("resultType").asString(), done.toString());
        assertEquals("About orbits.", text(done));
    }

    @Test
    void aReplayedRoundShouldRunTheLookupAgainWithoutDurability() throws Exception {
        McpServerAdapter adapter = mcp(load(NONE));
        String state = get(adapter, "look_up_then_ask", null, null).path("requestState")
                .asString();

        JsonNode done = get(adapter, "look_up_then_ask", state, "steps/user-context");

        assertEquals("Team flight on Apollo.", text(done), done.toString());
        assertEquals(2, lookups.get(), "Under none, each round replays the steps");
    }

    @Test
    void aJournaledRoundShouldRestoreTheLookupInsteadOfRunningItAgain() throws Exception {
        Capability capability = load(MEMORY);
        try {
            McpServerAdapter adapter = mcp(capability);
            JsonNode asked = get(adapter, "look_up_then_ask", null, null);
            assertEquals(List.of("steps/user-context"), keys(asked), asked.toString());

            JsonNode done = get(adapter, "look_up_then_ask",
                    asked.path("requestState").asString(), "steps/user-context");

            assertEquals("Team flight on Apollo.", text(done), done.toString());
            assertEquals(1, lookups.get(), "The lookup is restored from the journal");
        } finally {
            capability.getDurability().close();
        }
    }

    @Test
    void loadShouldRefuseTwoStepsOfAPromptWithTheSameRequestKey() {
        String plain = capability(NONE);
        String yaml = plain.replace("""
                          - name: user-context
                            type: elicit
                            message: What context should the prompt use?
                            fields:
                              context:
                                type: string
                """, """
                          - name: user-context
                            type: elicit
                            requestKey: user_context
                            message: What context should the prompt use?
                            fields:
                              context:
                                type: string
                          - name: again
                            type: elicit
                            requestKey: user_context
                            message: Again?
                            fields:
                              context:
                                type: string
                """);
        assertNotEquals(plain, yaml, "The test must add the second step");

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> new Capability(yamlMapper.readValue(yaml, IkanosSpec.class)));

        assertTrue(refused.getMessage().contains("'look_up_then_ask'")
                && refused.getMessage().contains("'user_context'"), refused.getMessage());
    }
}
