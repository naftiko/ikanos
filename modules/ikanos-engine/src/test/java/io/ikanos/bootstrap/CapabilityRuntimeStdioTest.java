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
package io.ikanos.bootstrap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.ikanos.Capability;
import io.ikanos.engine.exposes.mcp.McpServerAdapter;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * {@code ikanos serve} of a stdio MCP server exits when its standard input is closed, as MCP
 * 2026-07-28 asks of a stdio server, once the requests it read are answered: on the default
 * server and on the Restlet one (#838).
 */
class CapabilityRuntimeStdioTest {

    private static final String CAPABILITY = """
            ikanos: "%s"
            capability:
              exposes:
              - type: mcp
                transport: stdio
                namespace: stdio-end
                tools:
                  hello:
                    description: Say hello
                    outputParameters:
                      greeting:
                        type: string
                        value: Hello
            """;

    /** A stdio MCP adapter beside a REST adapter, whose port is filled in. */
    private static final String STDIO_BESIDE_REST = """
            ikanos: "%s"
            capability:
              aggregates:
              - title: Side
                namespace: side
                flows:
                  ping:
                    description: Answer pong
                    outputParameters:
                      status:
                        type: string
                        value: pong
              exposes:
              - type: mcp
                transport: stdio
                namespace: stdio-side
                tools:
                  ping:
                    description: Answer pong
                    ref: side.ping
              - type: rest
                address: localhost
                port: %d
                namespace: side-rest
                resources:
                  ping:
                    path: /ping
                    description: Ping resource
                    operations:
                      ping:
                        method: GET
                        ref: side.ping
            """;

    /**
     * Beside an HTTP adapter, the end of stdin, which a process started without one reads at once,
     * ends only the stdio transport: the runtime keeps running and the REST adapter keeps serving.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void runUntilShutdownShouldKeepServingHttpWhenStdinClosesBesideARestAdapter(
            boolean onRestlet) throws Exception {
        int port;
        try (java.net.ServerSocket socket = new java.net.ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        Capability capability = build(STDIO_BESIDE_REST.formatted(
                VersionHelper.getSchemaVersion(), port), onRestlet);
        McpServerAdapter adapter = capability.getServerAdapters().stream()
                .filter(McpServerAdapter.class::isInstance).map(McpServerAdapter.class::cast)
                .findFirst().orElseThrow();
        // No input at all, as a process started without stdin reads
        adapter.useStdioStreams(new ByteArrayInputStream(new byte[0]),
                new ByteArrayOutputStream());
        Thread runtime = Thread.ofVirtual().start(() -> {
            try {
                new CapabilityRuntime().runUntilShutdown(capability);
            } catch (Exception e) {
                // reported by the assertions below
            }
        });
        try {
            adapter.stdioEnded().get(20, java.util.concurrent.TimeUnit.SECONDS);

            runtime.join(Duration.ofSeconds(2));

            assertTrue(runtime.isAlive(), "the runtime stopped when stdin closed");
            java.net.http.HttpResponse<String> response = null;
            try (java.net.http.HttpClient client = java.net.http.HttpClient.newHttpClient()) {
                // The REST adapter may start after the stdio one has read its end of input
                long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
                while (response == null) {
                    try {
                        response = client.send(java.net.http.HttpRequest.newBuilder(
                                java.net.URI.create("http://localhost:" + port + "/ping"))
                                .GET().build(), java.net.http.HttpResponse.BodyHandlers.ofString());
                    } catch (java.net.ConnectException notYet) {
                        if (System.nanoTime() > deadline) {
                            throw notYet;
                        }
                        Thread.sleep(100);
                    }
                }
            }
            assertEquals(200, response.statusCode(), response.body());
            assertTrue(response.body().contains("pong"), response.body());
        } finally {
            capability.stop();
            runtime.interrupt();
            runtime.join(Duration.ofSeconds(10));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void runUntilShutdownShouldEndWhenStdinClosesAfterAnsweringItsRequests(boolean onRestlet)
            throws Exception {
        Capability capability = build(onRestlet);
        McpServerAdapter adapter = (McpServerAdapter) capability.getServerAdapters().getFirst();
        String request = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":"
                + "{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\","
                + "\"io.modelcontextprotocol/clientCapabilities\":{}}}}\n";
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        // A request piped in, then the end of the input
        adapter.useStdioStreams(
                new ByteArrayInputStream(request.getBytes(StandardCharsets.UTF_8)), output);
        AtomicReference<Exception> failure = new AtomicReference<>();
        Thread runtime = Thread.ofVirtual().start(() -> {
            try {
                new CapabilityRuntime().runUntilShutdown(capability);
            } catch (Exception e) {
                failure.set(e);
            }
        });

        runtime.join(Duration.ofSeconds(20));

        boolean alive = runtime.isAlive();
        if (alive) {
            capability.stop();
            runtime.interrupt();
        }
        assertFalse(alive, "the runtime kept running after its stdin closed");
        assertTrue(failure.get() == null, String.valueOf(failure.get()));
        assertTrue(output.toString(StandardCharsets.UTF_8).contains("\"hello\""),
                "the piped request must be answered first: " + output);
    }

    private static Capability build(boolean onRestlet) throws Exception {
        return build(CAPABILITY.formatted(VersionHelper.getSchemaVersion()), onRestlet);
    }

    private static Capability build(String yaml, boolean onRestlet) throws Exception {
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(yaml, IkanosSpec.class);
        String previous = System.getProperty(McpServerAdapter.SERVER_PROPERTY);
        try {
            if (onRestlet) {
                System.setProperty(McpServerAdapter.SERVER_PROPERTY,
                        McpServerAdapter.RESTLET_SERVER);
            } else {
                System.clearProperty(McpServerAdapter.SERVER_PROPERTY);
            }
            return new Capability(spec);
        } finally {
            if (previous == null) {
                System.clearProperty(McpServerAdapter.SERVER_PROPERTY);
            } else {
                System.setProperty(McpServerAdapter.SERVER_PROPERTY, previous);
            }
        }
    }
}
