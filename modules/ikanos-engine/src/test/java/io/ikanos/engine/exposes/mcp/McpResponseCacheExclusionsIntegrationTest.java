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

import static org.assertj.core.api.Assertions.assertThat;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Component;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.MediaType;
import org.restlet.data.Protocol;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.ServerAdapter;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * What the response cache leaves out although {@code cache.ttl} is declared: each of these calls
 * and reads is answered fresh, and its answer is never kept. A unit test: a local in-process
 * Restlet upstream numbers its answers, so a cached one repeats a number.
 *
 * <p>An exclusion of one kind of call (a {@code requestState}, a task) is tested on an entry whose
 * plain calls are cached: the plain call is kept as answer 1, the excluded one gets answer 2, and
 * the next plain one still gets answer 1. An exclusion of a whole tool or resource is tested with
 * two equal calls that both reach the upstream. The tests share one adapter, so each uses its own
 * item, which has its own entries.</p>
 */
class McpResponseCacheExclusionsIntegrationTest {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final String SKILL = "skill://install-ikanos/SKILL.md";
    /** The capabilities of a client that declares none. */
    private static final ObjectNode NOTHING = JSON.createObjectNode();
    private static final String CAPABILITIES = "io.modelcontextprotocol/clientCapabilities";

    private static final AtomicInteger HITS = new AtomicInteger();
    private static Component upstream;
    private static int upstreamPort;

    private static Capability capability;
    private static McpServerAdapter adapter;

    @BeforeAll
    static void start() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            upstreamPort = socket.getLocalPort();
        }
        upstream = new Component();
        upstream.getServers().add(Protocol.HTTP, upstreamPort);
        upstream.getDefaultHost().attachDefault(new Restlet() {
            @Override
            public void handle(Request request, Response response) {
                int n = HITS.incrementAndGet();
                response.setEntity("{\"n\":" + n + ",\"url\":\"https://storage.example.com/" + n
                        + "\"}", MediaType.APPLICATION_JSON);
            }
        });
        upstream.start();
        capability = new Capability(IkanosMappers.lenientYaml().readValue(yaml(),
                IkanosSpec.class));
        for (ServerAdapter candidate : capability.getServerAdapters()) {
            if (candidate instanceof McpServerAdapter mcp) {
                adapter = mcp;
            }
        }
    }

    @AfterAll
    static void stop() throws Exception {
        try {
            if (capability != null) {
                capability.stop();
            }
        } finally {
            upstream.stop();
        }
    }

    @BeforeEach
    void resetHits() {
        HITS.set(0);
    }

    @Test
    void callShouldRunEachTimeWhenTheToolMayElicit() {
        ObjectNode capabilities = JSON.createObjectNode();
        capabilities.putObject("elicitation");

        assertThat(answerOf(call("may-elicit", "bolt", capabilities))).isEqualTo(1);
        assertThat(answerOf(call("may-elicit", "bolt", capabilities))).isEqualTo(2);
    }

    @Test
    void callShouldRunEachTimeWhenTheToolMaySample() {
        ObjectNode capabilities = JSON.createObjectNode();
        capabilities.putObject("sampling");

        assertThat(answerOf(call("may-sample", "bolt", capabilities))).isEqualTo(1);
        assertThat(answerOf(call("may-sample", "bolt", capabilities))).isEqualTo(2);
    }

    @Test
    void callShouldRunEachTimeWhenTheToolTakesAFile() {
        ObjectNode params = JSON.createObjectNode().put("name", "takes-file");
        params.putObject("arguments").putObject("report").put("id", "report")
                .put("name", "q3.txt").put("mimeType", "text/plain").put("size", 2)
                .put("data", "cTM=");

        assertThat(answerOf(send("tools/call", params, NOTHING))).isEqualTo(1);
        assertThat(answerOf(send("tools/call", params, NOTHING))).isEqualTo(2);
    }

    @Test
    void callShouldRunEachTimeWhenTheToolDeclaresDownload() {
        call("exports", "bolt", NOTHING);
        call("exports", "bolt", NOTHING);

        assertThat(HITS.get()).isEqualTo(2);
    }

    @Test
    void callShouldBypassTheCacheWhenItAcceptsDownloadLinksOnAnAdapterWithFiles() {
        assertThat(answerOf(call("counted", "download", NOTHING))).isEqualTo(1);

        JsonNode accepting = call("counted", "download",
                extension("io.modelcontextprotocol/files", "download"));

        assertThat(answerOf(accepting)).isEqualTo(2);
        assertThat(answerOf(call("counted", "download", NOTHING))).isEqualTo(1);
    }

    @Test
    void callShouldBypassTheCacheWhenItRunsAsATask() throws Exception {
        assertThat(answerOf(call("counted-task", "bolt", NOTHING))).isEqualTo(1);

        ObjectNode tasks = extension("io.modelcontextprotocol/tasks", null);
        JsonNode created = call("counted-task", "bolt", tasks);

        assertThat(created.path("resultType").asString()).isEqualTo("task");
        JsonNode task = awaitCompleted(created.path("taskId").asString(), tasks);
        assertThat(answerOf(task.path("result"))).isEqualTo(2);
        assertThat(answerOf(call("counted-task", "bolt", NOTHING))).isEqualTo(1);
    }

    @Test
    void callShouldBypassTheCacheWhenItCarriesARequestState() {
        assertThat(answerOf(call("counted", "state", NOTHING))).isEqualTo(1);

        ObjectNode params = callParams("counted", "state");
        params.put("requestState", state("tools/call", "counted", params.get("arguments")));
        JsonNode retry = send("tools/call", params, NOTHING);

        assertThat(answerOf(retry)).isEqualTo(2);
        assertThat(answerOf(call("counted", "state", NOTHING))).isEqualTo(1);
    }

    @Test
    void callShouldBypassTheCacheWhenItCarriesInputResponses() {
        assertThat(answerOf(call("counted", "responses", NOTHING))).isEqualTo(1);

        ObjectNode params = callParams("counted", "responses");
        params.putObject("inputResponses");
        JsonNode answering = send("tools/call", params, NOTHING);

        assertThat(answerOf(answering)).isEqualTo(2);
        assertThat(answerOf(call("counted", "responses", NOTHING))).isEqualTo(1);
    }

    @Test
    void readShouldRunEachTimeWhenTheResourceMayElicit() {
        ObjectNode capabilities = JSON.createObjectNode();
        capabilities.putObject("elicitation");
        ObjectNode params = JSON.createObjectNode().put("uri", "form://no");

        send("resources/read", params, capabilities);
        send("resources/read", params, capabilities);

        assertThat(HITS.get()).isEqualTo(2);
    }

    @Test
    void readShouldBypassTheCacheWhenItCarriesARequestState() {
        String uri = "docs://guides/state";
        assertThat(contentOf(read(uri))).contains("\"n\":1,");

        ObjectNode params = JSON.createObjectNode().put("uri", uri);
        params.put("requestState", state("resources/read", uri, null));
        JsonNode retry = send("resources/read", params, NOTHING);

        assertThat(contentOf(retry)).contains("\"n\":2,");
        assertThat(contentOf(read(uri))).contains("\"n\":1,");
    }

    @Test
    void readShouldBypassTheCacheWhenItCarriesInputResponses() {
        String uri = "docs://guides/responses";
        assertThat(contentOf(read(uri))).contains("\"n\":1,");

        ObjectNode params = JSON.createObjectNode().put("uri", uri);
        params.putObject("inputResponses");
        JsonNode answering = send("resources/read", params, NOTHING);

        assertThat(contentOf(answering)).contains("\"n\":2,");
        assertThat(contentOf(read(uri))).contains("\"n\":1,");
    }

    /**
     * The template {@code any-document} also matches the skill's URI and declares {@code cache},
     * the only way a skill read could find a {@code ttl}. A skill has no upstream to count, so the
     * cache itself is looked at, then given an answer that must not be served.
     */
    @Test
    void readShouldBypassTheCacheWhenItServesASkill() {
        read("docs://guides/start");
        assertThat(kept("docs://guides/start")).as("another URI of the template").isPresent();

        String skill = contentOf(read(SKILL));
        assertThat(kept(SKILL)).isEmpty();

        ObjectNode planted = JSON.createObjectNode().put("resultType", "complete");
        planted.putArray("contents").addObject().put("uri", SKILL).put("text", "planted");
        adapter.getResponseCache().put(readKey(SKILL), planted, Duration.ofMinutes(5));
        assertThat(contentOf(read(SKILL))).isEqualTo(skill).doesNotContain("planted");
    }

    private static Optional<ObjectNode> kept(String uri) {
        return adapter.getResponseCache().get(readKey(uri));
    }

    private static String readKey(String uri) {
        return adapter.getResponseCache().keyFor("resources/read", uri, null);
    }

    /** Client capabilities that declare {@code extension}, with {@code setting} when not null. */
    private static ObjectNode extension(String extension, String setting) {
        ObjectNode capabilities = JSON.createObjectNode();
        ObjectNode declared = capabilities.putObject("extensions").putObject(extension);
        if (setting != null) {
            declared.putObject(setting);
        }
        return capabilities;
    }

    private static ObjectNode callParams(String tool, String item) {
        ObjectNode params = JSON.createObjectNode().put("name", tool);
        params.putObject("arguments").put("item", item);
        return params;
    }

    private static JsonNode call(String tool, String item, ObjectNode clientCapabilities) {
        return send("tools/call", callParams(tool, item), clientCapabilities);
    }

    private static JsonNode read(String uri) {
        return send("resources/read", JSON.createObjectNode().put("uri", uri), NOTHING);
    }

    /** A state this adapter sealed for this very request, so that it opens it. */
    private static String state(String method, String name, JsonNode arguments) {
        return adapter.getRequestState().seal(McpCallContext.principal(),
                McpRequestState.digest(method, name, arguments), JSON.createObjectNode(),
                List.of());
    }

    private static JsonNode send(String method, ObjectNode params, ObjectNode clientCapabilities) {
        ObjectNode request = JSON.createObjectNode().put("jsonrpc", "2.0").put("id", 1)
                .put("method", method);
        ObjectNode sent = params.deepCopy();
        sent.putObject("_meta").put("io.modelcontextprotocol/protocolVersion",
                ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                .set(CAPABILITIES, clientCapabilities.deepCopy());
        request.set("params", sent);
        JsonNode response = new ProtocolDispatcher(adapter).dispatch(request).responseBody();
        assertThat(response.has("error")).as("error in %s", response).isFalse();
        assertThat(response.path("result").path("isError").asBoolean(false))
                .as("tool error in %s", response).isFalse();
        return response.path("result");
    }

    private static JsonNode awaitCompleted(String taskId, ObjectNode clientCapabilities)
            throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (true) {
            JsonNode task = send("tasks/get", JSON.createObjectNode().put("taskId", taskId),
                    clientCapabilities);
            if ("completed".equals(task.path("status").asString())) {
                return task;
            }
            assertThat(System.nanoTime()).as("still %s", task).isLessThan(deadline);
            Thread.sleep(20);
        }
    }

    /** The number the upstream gave the answer of a call. */
    private static int answerOf(JsonNode result) {
        return JSON.readTree(result.path("content").path(0).path("text").asString()).path("n")
                .asInt();
    }

    private static String contentOf(JsonNode result) {
        return result.path("contents").path(0).path("text").asString();
    }

    private static String yaml() {
        return """
                ikanos: "%s"
                capability:
                  consumes:
                  - type: http
                    namespace: api
                    baseUri: "http://localhost:%d"
                    resources:
                      count:
                        path: "/count"
                        operations:
                          count:
                            method: GET
                  aggregates:
                  - namespace: jobs
                    flows:
                      count:
                        description: "Counted, as a task when the client can"
                        semantics:
                          interaction:
                            mode: task
                        inputParameters:
                          item:
                            type: string
                            description: "The item"
                        steps:
                        - name: count
                          type: call
                          what: api.count
                  exposes:
                  - type: mcp
                    address: localhost
                    port: 0
                    namespace: exclusions
                    description: "What the response cache leaves out"
                    files: {}
                    skills:
                      install-ikanos:
                        description: "Guide a developer through installing Ikanos."
                    tools:
                      counted:
                        description: "Counted"
                        inputParameters:
                          item:
                            type: string
                            description: "The item"
                        call: api.count
                        cache: { ttl: PT5M }
                      counted-task:
                        description: "Counted, as a task when the client can"
                        ref: jobs.count
                        cache: { ttl: PT5M }
                      may-elicit:
                        description: "Asks its caller only about an unknown item"
                        inputParameters:
                          item:
                            type: string
                            description: "The item"
                        steps:
                        - name: confirm
                          type: elicit
                          onlyIf: "item == 'unknown'"
                          message: "Count?"
                          fields:
                            confirmed:
                              type: boolean
                              description: "Whether to count"
                        - name: count
                          type: call
                          what: api.count
                        cache: { ttl: PT5M }
                      may-sample:
                        description: "Asks the client's model only about an unknown item"
                        inputParameters:
                          item:
                            type: string
                            description: "The item"
                        steps:
                        - name: draft
                          type: sample
                          onlyIf: "item == 'unknown'"
                          messages:
                          - role: user
                            text: "Count?"
                          maxTokens: 10
                        - name: count
                          type: call
                          what: api.count
                        cache: { ttl: PT5M }
                      takes-file:
                        description: "Takes a file"
                        inputParameters:
                          report:
                            type: file
                            description: "The report"
                        steps:
                        - name: count
                          type: call
                          what: api.count
                        cache: { ttl: PT5M }
                      exports:
                        description: "Names a file that may expire"
                        inputParameters:
                          item:
                            type: string
                            description: "The item"
                        call: api.count
                        outputParameters:
                        - type: object
                          mapping: "$"
                          properties:
                            url:
                              type: string
                              mapping: "$.url"
                        download:
                          url: url
                        cache: { ttl: PT5M }
                    resources:
                      may-elicit:
                        title: "May elicit"
                        uri: "form://{ask}"
                        description: "Asks its caller only when told to"
                        steps:
                        - name: confirm
                          type: elicit
                          onlyIf: "ask == 'yes'"
                          message: "Count?"
                          fields:
                            confirmed:
                              type: boolean
                              description: "Whether to count"
                        - name: count
                          type: call
                          what: api.count
                        cache: { ttl: PT5M }
                      any-document:
                        title: "Any document"
                        uri: "{scheme}://{folder}/{file}"
                        description: "Also matches the URIs of the skill"
                        call: api.count
                        cache: { ttl: PT5M }
                  - type: control
                    address: localhost
                    port: 0
                    durability:
                      mode: memory
                """.formatted(VersionHelper.getSchemaVersion(), upstreamPort);
    }
}
