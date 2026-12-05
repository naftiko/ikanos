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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.util.IkanosMappers;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The stdio transport on the Restlet MCP server ({@link RestletMcpServer}, #838): one JSON message
 * per line on the input and one per line on the output, over pipes in place of stdin and stdout.
 */
class RestletMcpServerStdioIntegrationTest {

    private static final ObjectMapper JSON = IkanosMappers.lenientJson();
    private static final String VERSION = ProtocolDispatcher.MCP_PROTOCOL_VERSION;
    private static final String CAPABILITY =
            "src/test/resources/mcp/mcp-untyped-input-capability.yaml";

    /** A flow that runs as a task under the {@code memory} durability mode. */
    private static final String TASKS_CAPABILITY = """
            ikanos: "%s"
            info:
              title: "Departure clearance"
              description: "Tasks over stdio"
            capability:
              aggregates:
              - namespace: departure
                flows:
                  clear-for-departure:
                    description: Clear a voyage for departure.
                    semantics:
                      interaction:
                        mode: task
                    inputParameters:
                      voyageId:
                        type: string
                        description: Voyage to clear
                    outputParameters:
                      status:
                        type: string
                        value: cleared
              exposes:
              - type: mcp
                address: localhost
                port: 0
                namespace: shipyard-ops
                description: Shipyard operations.
                tools:
                  clear-for-departure:
                    description: Clear a voyage for departure.
                    ref: departure.clear-for-departure
              - type: control
                address: localhost
                port: 0
                durability:
                  mode: memory
            """.formatted(io.ikanos.spec.util.VersionHelper.getSchemaVersion());

    @Test
    void serverDiscoverShouldNameTheNamespaceAndAdvertiseTools() throws Exception {
        try (Session restlet = new Session()) {
            JsonNode result = restlet.request("server/discover", JSON.createObjectNode())
                    .path("result");

            assertTrue(result.path("supportedVersions").toString().contains(VERSION),
                    "supportedVersions: " + result);
            assertEquals("untyped-mcp", result.path("_meta")
                    .path("io.modelcontextprotocol/serverInfo").path("name").asString());
            assertTrue(result.path("capabilities").has("tools"), "capabilities: " + result);
        }
    }

    @Test
    void toolsListShouldListTheDeclaredTools() throws Exception {
        try (Session restlet = new Session()) {
            JsonNode tools = restlet.result("tools/list", JSON.createObjectNode());

            assertFalse(tools.path("tools").isEmpty(), "tools: " + tools);
            assertTrue(tools.toString().contains("\"name\":\"hello\""), "tools: " + tools);
            assertTrue(tools.toString().contains("\"name\":\"echo-owner\""), "tools: " + tools);
        }
    }

    @Test
    void toolsCallShouldAnswerFlowAndInlineTools() throws Exception {
        try (Session restlet = new Session()) {
            ObjectNode hello = call("hello", JSON.createObjectNode().put("name", "Ada"));
            ObjectNode echo = call("echo-owner", JSON.createObjectNode().put("owner", "naftiko")
                    .put("page", 2));

            JsonNode greeting = restlet.result("tools/call", hello.deepCopy());

            assertFalse(greeting.path("isError").asBoolean(), "tool call failed: " + greeting);
            // Neither tool declares an outputSchema: the result is the text content, as JSON
            assertEquals("Hello, Ada!", JSON.readTree(greeting.path("content").path(0)
                    .path("text").asString()).path("message").asString(), "greeting: " + greeting);
            JsonNode echoed = restlet.result("tools/call", echo);
            assertFalse(echoed.path("isError").asBoolean(), "tool call failed: " + echoed);
            assertEquals("naftiko", JSON.readTree(echoed.path("content").path(0).path("text")
                    .asString()).path("owner").asString(), "echoed: " + echoed);
        }
    }

    @Test
    void anUnknownToolAndAnUnknownMethodShouldGetJsonRpcErrors() throws Exception {
        try (Session restlet = new Session()) {
            ObjectNode unknownTool = call("no-such-tool", JSON.createObjectNode());

            JsonNode tool = restlet.result("tools/call", unknownTool);
            JsonNode method = restlet.result("no/such-method", JSON.createObjectNode());

            assertEquals(-32602, tool.path("code").asInt(), "tool: " + tool);
            assertTrue(tool.path("message").asString().contains("no-such-tool"), "tool: " + tool);
            assertEquals(-32601, method.path("code").asInt(), "method: " + method);
        }
    }

    @Test
    void aNotificationShouldGetNoAnswer() throws Exception {
        try (Session restlet = new Session()) {
            for (String notification : new String[] {
                    "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}",
                    "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\",\"params\":"
                            + "{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"" + VERSION
                            + "\"}}}"}) {
                restlet.send(notification);
            }

            // the next answer is the one of the next request: nothing came before it
            JsonNode answer = restlet.request("tools/list", JSON.createObjectNode());

            assertEquals(1, answer.path("id").asInt(), answer.toString());
            assertTrue(answer.has("result"), answer.toString());
            // and none follows it
            assertNull(restlet.lines.poll(500, TimeUnit.MILLISECONDS));
        }
    }

    @Test
    void aBlankLineShouldBeAnsweredWithAParseError() throws Exception {
        try (Session restlet = new Session()) {
            restlet.send("");

            JsonNode onRestlet = restlet.next();

            // Restlet's connector answers every line, a blank one with a parse error
            assertEquals(-32700, onRestlet.path("error").path("code").asInt(),
                    onRestlet.toString());
        }
    }

    @Test
    void aMalformedLineShouldBeAnsweredWithAParseError() throws Exception {
        try (Session restlet = new Session()) {
            restlet.send("{not json");

            JsonNode onRestlet = restlet.next();

            assertEquals(-32700, onRestlet.path("error").path("code").asInt(),
                    onRestlet.toString());
        }
    }

    @Test
    void anInputRequiredRoundShouldBeAskedAndAnsweredOverStdio() throws Exception {
        String yaml = RestletMcpServerRoundTripIntegrationTest.capability("");
        try (Session restlet = new Session(yaml)) {
            ObjectNode arguments = JSON.createObjectNode().put("voyageId", "VOY-1");
            ObjectNode elicitation = JSON.createObjectNode();
            elicitation.putObject("elicitation");

            JsonNode asked = restlet.result("tools/call", call("confirm-departure",
                    arguments.deepCopy()), elicitation);

            assertEquals("input_required", asked.path("resultType").asString(), asked.toString());
            assertFalse(asked.path("inputRequests").isEmpty(), asked.toString());

            ObjectNode retry = call("confirm-departure", arguments.deepCopy());
            retry.put("requestState", asked.path("requestState").asString());
            retry.putObject("inputResponses").set("steps/confirm", JSON.readTree(
                    "{\"action\":\"accept\",\"content\":{\"confirmed\":true}}"));
            JsonNode done = restlet.result("tools/call", retry, elicitation);

            assertEquals("complete", done.path("resultType").asString(), done.toString());
            assertTrue(done.path("structuredContent").path("confirmed").asBoolean(), done.toString());
        }
    }

    @Test
    void aTaskShouldBeStartedAndReadOverStdio() throws Exception {
        try (Session restlet = new Session(TASKS_CAPABILITY)) {
            ObjectNode tasks = JSON.createObjectNode();
            tasks.putObject("extensions").putObject("io.modelcontextprotocol/tasks");

            JsonNode created = restlet.result("tools/call", call("clear-for-departure",
                    JSON.createObjectNode().put("voyageId", "VOY-1")), tasks);

            assertEquals("task", created.path("resultType").asString(), created.toString());
            String taskId = created.path("taskId").asString();
            JsonNode task = null;
            for (int i = 0; i < 100; i++) {
                task = restlet.result("tasks/get", JSON.createObjectNode().put("taskId", taskId),
                        tasks);
                if (!"working".equals(task.path("status").asString())) {
                    break;
                }
                Thread.sleep(20);
            }
            assertEquals("completed", task.path("status").asString(), task.toString());
            assertTrue(task.path("result").toString().contains("cleared"), task.toString());
        }
    }

    private static ObjectNode call(String tool, ObjectNode arguments) {
        ObjectNode params = JSON.createObjectNode().put("name", tool);
        params.set("arguments", arguments);
        return params;
    }

    /** An adapter serving over pipes. */
    private static final class Session implements AutoCloseable {
        private final McpServerAdapter adapter;
        private final Pipe toServer = new Pipe();
        final BlockingQueue<String> lines = new LinkedBlockingQueue<>();
        private final Thread reader;
        private int ids;

        Session() throws Exception {
            this(null);
        }

        Session(String yaml) throws Exception {
            Pipe serverOutput = new Pipe();
            IkanosSpec spec = IkanosMappers.lenientYaml().readValue(
                    yaml != null ? yaml : Files.readString(Path.of(CAPABILITY)), IkanosSpec.class);
            ((McpServerSpec) spec.getCapability().getExposes().getFirst()).setTransport("stdio");
            adapter = RestletMcpServerIntegrationTest.build(spec);
            adapter.useStdioStreams(toServer.input(), serverOutput.output());
            adapter.start();
            reader = Thread.ofVirtual().start(() -> {
                try (BufferedReader in = new BufferedReader(
                        new InputStreamReader(serverOutput.input(), StandardCharsets.UTF_8))) {
                    for (String line = in.readLine(); line != null; line = in.readLine()) {
                        lines.add(line);
                    }
                } catch (IOException e) {
                    // the pipe closed with the server
                }
            });
        }

        /** Writes a line to the server. */
        void send(String line) throws IOException {
            toServer.output().write((line + "\n").getBytes(StandardCharsets.UTF_8));
        }

        /** The next message the server wrote. */
        JsonNode next() throws Exception {
            String line = lines.poll(15, TimeUnit.SECONDS);
            assertNotNull(line, "The server wrote nothing");
            return JSON.readTree(line);
        }

        /** A request and the response to it, whole. */
        JsonNode request(String method, ObjectNode params) throws Exception {
            return request(method, params, JSON.createObjectNode());
        }

        /** A request from a client with these capabilities, and the response to it, whole. */
        JsonNode request(String method, ObjectNode params, ObjectNode capabilities)
                throws Exception {
            ObjectNode meta = params.putObject("_meta");
            meta.put("io.modelcontextprotocol/protocolVersion", VERSION);
            meta.set("io.modelcontextprotocol/clientCapabilities", capabilities);
            ObjectNode request = JSON.createObjectNode().put("jsonrpc", "2.0").put("id", ++ids)
                    .put("method", method);
            request.set("params", params);
            send(JSON.writeValueAsString(request));
            return next();
        }

        /** The result of a request, or its error, without {@code _meta}. */
        JsonNode result(String method, ObjectNode params) throws Exception {
            return result(method, params, JSON.createObjectNode());
        }

        /** As {@link #result(String, ObjectNode)}, for a client with these capabilities. */
        JsonNode result(String method, ObjectNode params, ObjectNode capabilities)
                throws Exception {
            JsonNode response = request(method, params, capabilities);
            if (response.has("error")) {
                return response.path("error");
            }
            ObjectNode result = (ObjectNode) response.path("result");
            result.remove("_meta");
            return result;
        }

        @Override
        public void close() throws Exception {
            adapter.stop();
            reader.interrupt();
        }
    }

    /**
     * A one-way byte pipe between threads. {@code PipedInputStream} gives up once the thread that
     * wrote last has ended, and the server answers from a worker thread per request.
     */
    private static final class Pipe {
        private static final byte[] END = new byte[0];
        private final BlockingQueue<byte[]> chunks = new LinkedBlockingQueue<>();

        OutputStream output() {
            return new OutputStream() {
                @Override
                public void write(int b) {
                    chunks.add(new byte[] {(byte) b});
                }

                @Override
                public void write(byte[] bytes, int off, int len) {
                    chunks.add(java.util.Arrays.copyOfRange(bytes, off, off + len));
                }

                @Override
                public void close() {
                    chunks.add(END);
                }
            };
        }

        InputStream input() {
            return new InputStream() {
                private byte[] current = new byte[0];
                private int at;
                private boolean ended;

                @Override
                public int read() throws IOException {
                    byte[] one = new byte[1];
                    return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
                }

                @Override
                public int read(byte[] bytes, int off, int len) throws IOException {
                    if (len == 0) {
                        return 0;
                    }
                    try {
                        while (at >= current.length && !ended) {
                            byte[] next = chunks.take();
                            if (next == END) {
                                ended = true;
                            } else {
                                current = next;
                                at = 0;
                            }
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new InterruptedIOException();
                    }
                    if (at >= current.length) {
                        return -1;
                    }
                    int n = Math.min(len, current.length - at);
                    System.arraycopy(current, at, bytes, off, n);
                    at += n;
                    return n;
                }

                @Override
                public void close() {
                    chunks.add(END);
                }
            };
        }
    }
}
