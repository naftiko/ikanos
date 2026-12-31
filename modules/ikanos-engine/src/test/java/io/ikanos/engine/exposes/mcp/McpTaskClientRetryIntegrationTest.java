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
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.restlet.Component;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.MediaType;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.ServerAdapter;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * A journaled task whose consumed call waits before its next attempt (#384) when the process
 * stops, or when its caller cancels it.
 */
class McpTaskClientRetryIntegrationTest {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final String SEALING_KEY = Base64.getEncoder().encodeToString(new byte[16]);

    private final AtomicInteger calls = new AtomicInteger();
    private final List<Capability> started = new ArrayList<>();
    /** The upstream asks to come back in 20 seconds while this is set. */
    private volatile boolean busy = true;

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
        upstream.getDefaultHost().attach(new Restlet() {
            @Override
            public void handle(Request request, Response response) {
                calls.incrementAndGet();
                if (busy) {
                    response.setStatus(Status.SERVER_ERROR_SERVICE_UNAVAILABLE);
                    response.setRetryAfter(Date.from(Instant.now().plusSeconds(20)));
                } else {
                    response.setEntity("{\"found\":true}", MediaType.APPLICATION_JSON);
                }
            }
        });
        upstream.start();
    }

    @AfterEach
    void stop() throws Exception {
        for (Capability capability : started) {
            capability.stop();
        }
        upstream.stop();
    }

    private Capability capability() throws Exception {
        String yaml = """
                ikanos: "%s"
                capability:
                  consumes:
                    - type: http
                      namespace: port
                      baseUri: "http://localhost:%d"
                      resiliency: { retry: { maxAttempts: 3 } }
                      resources:
                        slots:
                          path: /slots
                          operations:
                            find: { method: GET }
                  aggregates:
                    - namespace: departure
                      flows:
                        find:
                          description: Find a slot.
                          semantics:
                            interaction: { mode: task }
                          steps:
                            - { name: find, type: call, what: port.find }
                  exposes:
                    - type: mcp
                      address: localhost
                      port: 0
                      namespace: tools
                      tools:
                        find: { description: Find a slot., ref: departure.find }
                    - type: control
                      address: localhost
                      port: 0
                      durability:
                        mode: local
                        store: { path: "%s" }
                        sealingKey: "%s"
                """.formatted(VersionHelper.getSchemaVersion(), port,
                directory.resolve("durable").toString().replace('\\', '/'), SEALING_KEY);
        Capability capability = new Capability(
                IkanosMappers.yaml().readValue(yaml, IkanosSpec.class));
        capability.start();
        started.add(capability);
        return capability;
    }

    private static JsonNode dispatch(Capability capability, String method, String params)
            throws Exception {
        for (ServerAdapter adapter : capability.getServerAdapters()) {
            if (adapter instanceof McpServerAdapter mcp) {
                ObjectNode request = (ObjectNode) JSON.readTree("""
                        {"jsonrpc":"2.0","id":1,"method":"%s","params":%s}
                        """.formatted(method, params));
                ((ObjectNode) request.get("params")).set("_meta", JSON.readTree("""
                        {"io.modelcontextprotocol/protocolVersion":"%s",
                         "io.modelcontextprotocol/clientCapabilities":
                          {"extensions":{"io.modelcontextprotocol/tasks":{}}}}
                        """.formatted(ProtocolDispatcher.MCP_PROTOCOL_VERSION)));
                return new ProtocolDispatcher(mcp).dispatch(request).responseBody()
                        .path("result");
            }
        }
        throw new IllegalStateException("No MCP adapter");
    }

    /** Starts the task and lets its call get the {@code 503} it waits after. */
    private String startWaitingTask(Capability capability) throws Exception {
        String task = dispatch(capability, "tools/call", "{\"name\":\"find\",\"arguments\":{}}")
                .path("taskId").asString();
        Instant deadline = Instant.now().plusSeconds(20);
        while (calls.get() == 0 && Instant.now().isBefore(deadline)) {
            Thread.sleep(20);
        }
        // Past the answer, into the wait
        Thread.sleep(300);
        assertEquals(1, calls.get());
        return task;
    }

    private static JsonNode settled(Capability capability, String task) throws Exception {
        Instant deadline = Instant.now().plusSeconds(20);
        JsonNode state;
        do {
            Thread.sleep(25);
            state = dispatch(capability, "tasks/get", "{\"taskId\":\"" + task + "\"}");
        } while ("working".equals(state.path("status").asString())
                && Instant.now().isBefore(deadline));
        return state;
    }

    @Test
    void aShutdownDuringTheWaitShouldLeaveTheCallToTheNextProcess() throws Exception {
        Capability first = capability();
        String task = startWaitingTask(first);

        Instant stopping = Instant.now();
        first.stop();
        started.remove(first);
        Duration took = Duration.between(stopping, Instant.now());
        assertEquals(1, calls.get(), "Stopping sends nothing more");
        assertTrue(took.toSeconds() < 15, "The wait is not sat out: " + took);

        busy = false;
        JsonNode state = settled(capability(), task);

        assertEquals("completed", state.path("status").asString(), state.toString());
        assertFalse(state.path("result").path("isError").asBoolean(false), state.toString());
        assertEquals(2, calls.get(), "The next process sends the call again");
    }

    @Test
    void aCancelDuringTheWaitShouldSendNothingMore() throws Exception {
        Capability capability = capability();
        String task = startWaitingTask(capability);
        busy = false;

        dispatch(capability, "tasks/cancel", "{\"taskId\":\"" + task + "\"}");

        assertEquals("cancelled", settled(capability, task).path("status").asString());
        Instant deadline = Instant.now().plusSeconds(10);
        while (runningTasks(capability) > 0 && Instant.now().isBefore(deadline)) {
            Thread.sleep(25);
        }
        assertEquals(0, runningTasks(capability), "Its worker ends without waiting further");
        assertEquals(1, calls.get());
    }

    private static int runningTasks(Capability capability) {
        return capability.getServerAdapters().stream()
                .filter(McpServerAdapter.class::isInstance)
                .mapToInt(adapter -> ((McpServerAdapter) adapter).getTaskService().runningCount())
                .sum();
    }
}
