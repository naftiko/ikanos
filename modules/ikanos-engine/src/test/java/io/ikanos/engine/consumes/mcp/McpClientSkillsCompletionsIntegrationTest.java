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
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
 * Skills and completions of an upstream MCP server, consumed by Ikanos: an Ikanos publisher
 * exposes a versioned skill and completions, an Ikanos consumer pins the skill, fetches it in a
 * flow step, re-exposes it, and forwards the completions of the prompt and the resource template
 * it re-exposes. Everything runs in-process on free ports.
 */
class McpClientSkillsCompletionsIntegrationTest {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final ObjectMapper YAML = IkanosMappers.lenientYaml();
    private static final String IKANOS = VersionHelper.getSchemaVersion();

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
        publisher = capability(publisherYaml());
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

    private static Capability capability(String yaml) throws Exception {
        return new Capability(YAML.readValue(yaml, IkanosSpec.class));
    }

    private String publisherYaml() {
        return """
                ikanos: "%s"
                capability:
                  consumes:
                    - type: http
                      namespace: erp
                      baseUri: http://localhost:1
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
                          completions:
                            id:
                              values: [INV-1, INV-2, OTHER]
                      prompts:
                        summarize:
                          description: Summarize one invoice
                          arguments:
                            id:
                              description: The invoice id
                              required: true
                              completions:
                                values: [INV-1, INV-2, OTHER]
                          template:
                            - role: user
                              content: Summarize invoice {{id}}.
                      skills:
                        invoicing:
                          description: How to handle invoices upstream
                          metadata:
                            version: "2.1.0"
                """.formatted(IKANOS, publisherPort);
    }

    /**
     * @param pin       the pinned version of the consumed skill
     * @param discovery {@code verify} or {@code off}
     */
    private String consumerYaml(String pin, String discovery) {
        return """
                ikanos: "%s"
                capability:
                  consumes:
                    - type: mcp
                      namespace: billing
                      description: Vendor billing capability
                      endpoint: http://localhost:%d/
                      discovery: %s
                      resources:
                        invoice:
                          uri: invoices://{id}
                          description: One invoice
                      prompts:
                        summarize:
                          description: Summarize one invoice
                          arguments:
                            id:
                              description: The invoice id
                      skills:
                        invoicing:
                          description: How to handle invoices
                          pin: "%s"
                  aggregates:
                    - namespace: guides
                      flows:
                        skill-version:
                          description: The version of the invoicing skill
                          steps:
                            - name: guide
                              type: call
                              what: billing.invoicing
                          mappings:
                            - { target: name, value: $.guide.name }
                            - { target: version, value: $.guide.version }
                            - { target: markdown, value: $.guide.markdown }
                          outputParameters:
                            name: { type: string }
                            version: { type: string }
                            markdown: { type: string }
                  exposes:
                    - type: mcp
                      transport: http
                      address: localhost
                      port: %d
                      namespace: collections-mcp
                      tools:
                        skill-version:
                          description: The version of the invoicing skill
                          ref: guides.skill-version
                      resources:
                        my-invoice:
                          uri: mine://{key}
                          description: One of my invoices
                          call: billing.invoice
                          with:
                            id: '{{key}}'
                      prompts:
                        summary:
                          description: Summary of one invoice
                          call: billing.summarize
                      skills:
                        invoices:
                          description: Our way to handle invoices
                          call: billing.invoicing
                """.formatted(IKANOS, publisherPort, discovery, pin, consumerPort);
    }

    private void startConsumer(String yaml) throws Exception {
        consumer = capability(yaml);
        consumer.start();
    }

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

    private JsonNode complete(String ref, String argument, String value) throws Exception {
        ObjectNode params = (ObjectNode) JSON.readTree("{\"ref\":" + ref + "}");
        params.putObject("argument").put("name", argument).put("value", value);
        return send("completion/complete", null, params);
    }

    private static List<String> values(JsonNode answer) {
        List<String> values = new ArrayList<>();
        answer.path("result").path("completion").path("values")
                .forEach(value -> values.add(value.asString()));
        return values;
    }

    @Test
    void startShouldAcceptAPinnedSkillWhenTheUpstreamServesThatVersion() throws Exception {
        startConsumer(consumerYaml("2.1.0", "verify"));

        McpClientAdapter billing = (McpClientAdapter) consumer.getClientAdapters().get(0);
        assertTrue(billing.declaresSkill("invoicing"));
    }

    @Test
    void startShouldFailWhenTheUpstreamSkillIsNotOfThePinnedVersion() {
        Exception error = assertThrows(Exception.class,
                () -> startConsumer(consumerYaml("3.0.0", "verify")));

        assertTrue(String.valueOf(error.getMessage()).contains("not the pinned '3.0.0'"),
                error.getMessage());
    }

    @Test
    void startShouldFailWhenTheUpstreamHasNoSuchSkill() {
        Exception error = assertThrows(Exception.class, () -> startConsumer(
                consumerYaml("2.1.0", "verify").replace("        invoicing:\n          "
                        + "description: How to handle invoices\n",
                        "        invoicing:\n          description: How to handle invoices\n"
                                + "          uri: skill://ghost/SKILL.md\n")));

        assertTrue(String.valueOf(error.getMessage()).contains("invoicing"), error.getMessage());
    }

    @Test
    void flowStepShouldFetchTheSkillAsANameVersionMarkdownDocument() throws Exception {
        startConsumer(consumerYaml("2.1.0", "verify"));
        ObjectNode params = JSON.createObjectNode();
        params.put("name", "skill-version");
        params.putObject("arguments");

        JsonNode result = send("tools/call", "skill-version", params).path("result");

        assertFalse(result.path("isError").asBoolean(false), result.toString());
        JsonNode document = result.path("structuredContent");
        assertEquals("invoicing", document.path("name").asString(), result.toString());
        assertEquals("2.1.0", document.path("version").asString(), result.toString());
        assertTrue(document.path("markdown").asString().startsWith("---"), result.toString());
    }

    @Test
    void flowStepShouldFailWhenTheSkillIsNoLongerOfThePinnedVersion() throws Exception {
        startConsumer(consumerYaml("9.9.9", "off"));
        ObjectNode params = JSON.createObjectNode();
        params.put("name", "skill-version");
        params.putObject("arguments");

        JsonNode answer = send("tools/call", "skill-version", params);

        assertTrue(answer.path("result").path("isError").asBoolean(false)
                || answer.has("error"), answer.toString());
    }

    @Test
    void readShouldServeTheReExposedSkillUnderItsOwnFrontmatter() throws Exception {
        startConsumer(consumerYaml("2.1.0", "verify"));
        ObjectNode params = JSON.createObjectNode();
        params.put("uri", "skill://invoices/SKILL.md");

        JsonNode result = send("resources/read", "skill://invoices/SKILL.md", params)
                .path("result");

        JsonNode content = result.path("contents").path(0);
        String markdown = content.path("text").asString();
        assertEquals("skill://invoices/SKILL.md", content.path("uri").asString(),
                result.toString());
        // The local frontmatter, over the body the upstream serves
        String[] parts = markdown.split("---\n", 3);
        assertTrue(parts[1].contains("name: \"invoices\""), markdown);
        assertTrue(parts[1].contains("Our way to handle invoices"), markdown);
        assertFalse(parts[1].contains("upstream"), markdown);
        assertTrue(parts[2].contains("# invoicing"), markdown);
    }

    @Test
    void listShouldAdvertiseTheReExposedSkillAsDynamic() throws Exception {
        startConsumer(consumerYaml("2.1.0", "verify"));

        JsonNode skills = send("skills/list", null, JSON.createObjectNode())
                .path("result").path("skills");

        assertEquals(1, skills.size(), skills.toString());
        assertEquals("dynamic", skills.path(0).path("resources").asString(), skills.toString());
    }

    @Test
    void completeShouldForwardThePromptArgumentToTheUpstream() throws Exception {
        startConsumer(consumerYaml("2.1.0", "verify"));

        JsonNode answer = complete("{\"type\":\"ref/prompt\",\"name\":\"summary\"}", "id",
                "INV");

        assertEquals(List.of("INV-1", "INV-2"), values(answer), answer.toString());
    }

    @Test
    void completeShouldForwardTheTemplateVariableUnderItsUpstreamName() throws Exception {
        startConsumer(consumerYaml("2.1.0", "verify"));

        JsonNode answer = complete("{\"type\":\"ref/resource\",\"uri\":\"mine://{key}\"}", "key",
                "OT");

        assertEquals(List.of("OTHER"), values(answer), answer.toString());
    }

    @Test
    void discoverShouldAdvertiseCompletionsWhenTheyAreForwarded() throws Exception {
        startConsumer(consumerYaml("2.1.0", "verify"));

        JsonNode capabilities = send("server/discover", null, JSON.createObjectNode())
                .path("result").path("capabilities");

        assertTrue(capabilities.has("completions"), capabilities.toString());
    }

    @Test
    void loadShouldFailWhenAnExposedSkillCallsSomethingThatIsNotAConsumedSkill() {
        Exception error = assertThrows(Exception.class, () -> capability(
                consumerYaml("2.1.0", "off").replace("call: billing.invoicing",
                        "call: billing.invoice")));

        assertTrue(String.valueOf(error.getMessage()).contains("not a skill"),
                error.getMessage());
    }

    @Test
    void loadShouldFailWhenAResourceTemplateSubscribes() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> capability(consumerYaml("2.1.0", "off").replace(
                        "          description: One invoice\n      prompts:",
                        "          description: One invoice\n          subscribe: true\n"
                                + "      prompts:")));

        assertTrue(error.getMessage().contains("only a fixed URI can subscribe"),
                error.getMessage());
    }

    @Test
    void completeShouldBeEmptyForAnArgumentTheConsumedPromptDoesNotDeclare() throws Exception {
        startConsumer(consumerYaml("2.1.0", "verify").replace(
                "          call: billing.summarize\n",
                "          arguments:\n            id:\n              description: The invoice\n"
                        + "            tone:\n              description: The tone\n"
                        + "              required: false\n"
                        + "          call: billing.summarize\n"));

        JsonNode answer = complete("{\"type\":\"ref/prompt\",\"name\":\"summary\"}", "tone",
                "f");

        assertEquals(List.of(), values(answer), answer.toString());
        assertFalse(answer.has("error"), answer.toString());
    }

    @Test
    void completeShouldBeRefusedForANameThatIsNoVariableOfTheTemplate() throws Exception {
        startConsumer(consumerYaml("2.1.0", "verify"));

        JsonNode answer = complete("{\"type\":\"ref/resource\",\"uri\":\"mine://{key}\"}", "id",
                "INV");

        assertEquals(List.of(), values(answer), answer.toString());
    }

    @Test
    void readShouldBeNotFoundWhenTheReExposedSkillIsMissingUpstream() throws Exception {
        startConsumer(consumerYaml("2.1.0", "off").replace(
                "          pin: \"2.1.0\"\n",
                "          pin: \"2.1.0\"\n          uri: skill://ghost/SKILL.md\n"));
        ObjectNode params = JSON.createObjectNode();
        params.put("uri", "skill://invoices/SKILL.md");

        JsonNode error = send("resources/read", "skill://invoices/SKILL.md", params)
                .path("error");

        assertEquals(-32602, error.path("code").asInt(), error.toString());
    }

    @Test
    void readShouldFailWhenTheReExposedSkillIsNoLongerOfThePinnedVersion() throws Exception {
        startConsumer(consumerYaml("9.9.9", "off"));
        ObjectNode params = JSON.createObjectNode();
        params.put("uri", "skill://invoices/SKILL.md");

        JsonNode answer = send("resources/read", "skill://invoices/SKILL.md", params);

        assertTrue(answer.has("error"), answer.toString());
        assertFalse(answer.toString().contains("# invoicing"), answer.toString());
    }
}
