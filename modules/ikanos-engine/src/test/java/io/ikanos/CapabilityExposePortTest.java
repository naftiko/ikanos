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
package io.ikanos;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.VersionHelper;
import io.ikanos.utils.TestUtils;

/** The port of an exposed adapter may come from a {@code binds} variable (#1646). */
class CapabilityExposePortTest {

    @TempDir
    Path tempDir;

    private Capability load(String port, String bound) throws Exception {
        Path file = tempDir.resolve("config.yaml");
        Files.writeString(file, "port: " + bound + "\n");
        return new Capability(TestUtils.parseYaml("""
                ikanos: "%s"
                info:
                  title: Expose port
                capability:
                  binds:
                  - namespace: env
                    location: "%s"
                    keys: { PORT: port }
                  exposes:
                  - type: rest
                    address: localhost
                    port: %s
                    namespace: api
                    resources:
                      ping:
                        path: /ping
                        operations:
                          ping:
                            method: GET
                            outputParameters:
                              status:
                                type: string
                                value: ok
                """.formatted(VersionHelper.getSchemaVersion(), file.toUri(), port)));
    }

    @Test
    void theAdapterShouldListenOnTheBoundPort() throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        Capability capability = load("\"{{PORT}}\"", String.valueOf(port));
        capability.start();
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(InetAddress.getByName("localhost"), port), 2_000);

            assertTrue(socket.isConnected());
        } finally {
            capability.stop();
        }
    }

    @Test
    void thePlaceholderShouldTakeTheNamespacedForm() throws Exception {
        assertEquals(18080, load("\"{{env.PORT}}\"", "18080").getServerAdapters().get(0)
                .getSpec().getPort());
    }

    @Test
    void theBoundPortShouldNotChangeTheSpecDigest() throws Exception {
        assertEquals(load("\"{{PORT}}\"", "18080").getSpecDigest(),
                load("\"{{PORT}}\"", "18081").getSpecDigest());
    }

    @Test
    void anUnboundPlaceholderShouldFailTheLoad() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> load("\"{{PROT}}\"", "18080"));

        assertEquals("The port of the exposed adapter 'api' ({{PROT}}) has no value: declare its"
                + " variable in capability.binds, and set it.", error.getMessage());
    }

    /** The store would stay open behind a capability that did not load. */
    @Test
    void aWrongPortShouldFailBeforeTheDurabilityStoreOpens() throws Exception {
        Path file = tempDir.resolve("config.yaml");
        Files.writeString(file, "port: none\n");
        // A `local` mode without store.path is refused when its store is opened
        IkanosSpec spec = TestUtils.parseYaml("""
                ikanos: "%s"
                info:
                  title: Control port
                capability:
                  binds:
                  - namespace: env
                    location: "%s"
                    keys: { PORT: port }
                  exposes:
                  - type: control
                    address: localhost
                    port: "{{PORT}}"
                    durability:
                      mode: local
                """.formatted(VersionHelper.getSchemaVersion(), file.toUri()));

        IllegalArgumentException error =
                assertThrows(IllegalArgumentException.class, () -> new Capability(spec));

        assertTrue(error.getMessage().contains("'control' ({{PORT}}) is not bound"),
                error.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"s3cr3t", "0", "65536", "80.5", "-1"})
    void aValueThatIsNotAPortShouldFailTheLoadWithoutShowingIt(String value) {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> load("\"{{PORT}}\"", value));

        assertTrue(error.getMessage().contains("'api' ({{PORT}}) is not bound to a whole number"),
                error.getMessage());
        assertFalse(error.getMessage().contains("s3cr3t"), error.getMessage());
    }
}
