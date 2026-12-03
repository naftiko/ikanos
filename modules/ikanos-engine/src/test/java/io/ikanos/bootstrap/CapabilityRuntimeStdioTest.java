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
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(
                CAPABILITY.formatted(VersionHelper.getSchemaVersion()), IkanosSpec.class);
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
