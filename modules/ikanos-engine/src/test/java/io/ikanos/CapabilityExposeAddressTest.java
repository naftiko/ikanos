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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Collections;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import io.ikanos.engine.exposes.ServerAdapter;
import io.ikanos.spec.util.VersionHelper;
import io.ikanos.utils.TestUtils;

/**
 * The address an operator sets with {@code IKANOS_EXPOSE_ADDRESS} replaces the one in the file on
 * every listener, so a file written for {@code localhost} is reached from outside a container.
 */
class CapabilityExposeAddressTest {

    private static final Function<String, String> NO_VARIABLES = name -> null;

    private static String yaml(String address, int port) {
        return """
                ikanos: "%s"
                info:
                  title: Expose address
                capability:
                  exposes:
                  - type: rest
                    %s
                    port: %d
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
                """.formatted(VersionHelper.getSchemaVersion(),
                address != null ? "address: " + address : "", port);
    }

    private static Function<String, String> override(String address) {
        return Map.of("IKANOS_EXPOSE_ADDRESS", address)::get;
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    /** An IPv4 address of this machine that isn't a loopback one, or null when it has none. */
    private static InetAddress outsideAddress() throws IOException {
        for (NetworkInterface face : Collections.list(NetworkInterface.getNetworkInterfaces())) {
            if (!face.isUp() || face.isLoopback()) {
                continue;
            }
            for (InetAddress address : Collections.list(face.getInetAddresses())) {
                if (address instanceof Inet4Address && !address.isLinkLocalAddress()) {
                    return address;
                }
            }
        }
        return null;
    }

    private static boolean answers(InetAddress address, int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(address, port), 2_000);
            return true;
        } catch (IOException refused) {
            return false;
        }
    }

    @Test
    void theOverrideShouldReplaceTheAddressInTheFile() throws Exception {
        Capability capability = new Capability(TestUtils.parseYaml(yaml("localhost", 0)), null,
                override("0.0.0.0"));

        for (ServerAdapter adapter : capability.getServerAdapters()) {
            assertEquals("0.0.0.0", adapter.getServer().getAddress());
        }
    }

    @Test
    void withoutTheOverrideTheFileAddressShouldStay() throws Exception {
        Capability capability = new Capability(TestUtils.parseYaml(yaml("localhost", 0)), null,
                NO_VARIABLES);

        assertEquals("localhost", capability.getServerAdapters().get(0).getServer().getAddress());
    }

    @Test
    void theOverrideShouldNotChangeTheSpecDigest() throws Exception {
        Capability plain = new Capability(TestUtils.parseYaml(yaml("localhost", 0)), null,
                NO_VARIABLES);
        Capability overridden = new Capability(TestUtils.parseYaml(yaml("localhost", 0)), null,
                override("0.0.0.0"));

        assertEquals(plain.getSpecDigest(), overridden.getSpecDigest(),
                "A durable run's journal must still match the same file");
    }

    @Test
    void aWrongValueShouldFailTheLoadAndNameTheVariable() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> new Capability(TestUtils.parseYaml(yaml("localhost", 0)), null,
                        override("0.0.0.0:8080")));

        assertTrue(error.getMessage().startsWith("The expose address '0.0.0.0:8080'"),
                error.getMessage());
    }

    @Test
    void adaptersThatTheOverridePutsOnOneListenerShouldFailWithTheReason() throws Exception {
        int port = freePort();
        String twoAddresses = yaml("127.0.0.1", port) + """
                  - type: rest
                    address: localhost
                    port: %d
                    namespace: other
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
                """.formatted(port);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> new Capability(TestUtils.parseYaml(twoAddresses), null, override("0.0.0.0")));

        assertTrue(error.getMessage().contains("set by IKANOS_EXPOSE_ADDRESS or ikanos serve --address"),
                error.getMessage());
    }

    @Test
    void aFileWrittenForLocalhostShouldBeReachedFromOutsideWithTheOverride() throws Exception {
        InetAddress outside = outsideAddress();
        assumeTrue(outside != null, "This machine has no address other than loopback");
        int port = freePort();
        Capability capability = new Capability(TestUtils.parseYaml(yaml("localhost", port)), null,
                override("0.0.0.0"));
        capability.start();
        try {
            assertTrue(answers(outside, port), "Listening on " + outside + ":" + port);
            assertTrue(answers(InetAddress.getLoopbackAddress(), port), "and on loopback");
        } finally {
            capability.stop();
        }
    }

    @Test
    void aFileWrittenForLocalhostShouldNotBeReachedFromOutsideWithoutTheOverride()
            throws Exception {
        InetAddress outside = outsideAddress();
        assumeTrue(outside != null, "This machine has no address other than loopback");
        int port = freePort();
        Capability capability = new Capability(TestUtils.parseYaml(yaml("localhost", port)), null,
                NO_VARIABLES);
        capability.start();
        try {
            assertFalse(answers(outside, port), "Only localhost listens");
        } finally {
            capability.stop();
        }
    }
}
