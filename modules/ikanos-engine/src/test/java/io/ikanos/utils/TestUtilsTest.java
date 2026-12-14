package io.ikanos.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import org.restlet.Server;
import org.restlet.data.Protocol;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class TestUtilsTest {

    private final List<Server> servers = new ArrayList<>();

    @AfterEach
    void stopServers() throws Exception {
        for (Server server : servers) {
            server.stop();
        }
    }

    @Test
    void freePortsShouldNeverRepeatAPort() throws Exception {
        // Separate "open port 0, read it, close it" calls returned the same port about once in
        // 10,000 pairs on Linux, enough to fail a CI run now and then.
        for (int round = 0; round < 2_000; round++) {
            int[] ports = TestUtils.freePorts(3);

            assertEquals(3, Arrays.stream(ports).distinct().count(), Arrays.toString(ports));
        }
    }

    @Test
    void startOnPortsShouldRetryOnFreshPortsWhenAnotherProcessTookAPort() throws Exception {
        // #832: another process binds a picked port before Jetty starts on it
        try (ServerSocket taken = takeLoopbackPort()) {
            int freePort = TestUtils.freePorts(1)[0];
            Deque<int[]> portSource = new ArrayDeque<>(
                    List.of(new int[] {taken.getLocalPort()}, new int[] {freePort}));
            List<Integer> startedOn = new ArrayList<>();

            TestUtils.startOnPorts(portSource::pop, ports -> {
                startServer(ports[0]);
                startedOn.add(ports[0]);
            }, () -> { });

            assertEquals(List.of(freePort), startedOn);
        }
    }

    @Test
    void startOnPortsShouldCleanUpBeforeRetrying() throws Exception {
        try (ServerSocket taken = takeLoopbackPort()) {
            Deque<int[]> portSource = new ArrayDeque<>(List.of(
                    new int[] {taken.getLocalPort()}, TestUtils.freePorts(1)));
            int[] cleanups = {0};

            TestUtils.startOnPorts(portSource::pop, ports -> startServer(ports[0]),
                    () -> cleanups[0]++);

            assertEquals(1, cleanups[0]);
        }
    }

    @Test
    void startOnPortsShouldGiveUpAfterThreeBindFailures() throws Exception {
        try (ServerSocket taken = takeLoopbackPort()) {
            int[] attempts = {0};

            IOException failure = assertThrows(IOException.class,
                    () -> TestUtils.startOnPorts(() -> new int[] {taken.getLocalPort()}, ports -> {
                        attempts[0]++;
                        startServer(ports[0]);
                    }, () -> { }));

            assertEquals(3, attempts[0]);
            assertTrue(TestUtils.isBindFailure(failure), failure.toString());
        }
    }

    @Test
    void startOnPortsShouldNotRetryAFailureOtherThanABind() {
        IllegalStateException cause = new IllegalStateException("capability failed to load");
        int[] attempts = {0};

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> TestUtils.startOnPorts(() -> TestUtils.freePorts(1), ports -> {
                    attempts[0]++;
                    throw cause;
                }, () -> { }));

        assertSame(cause, failure);
        assertEquals(1, attempts[0]);
    }

    /** Holds a port on the address the servers bind, as another process on the runner would. */
    private static ServerSocket takeLoopbackPort() throws IOException {
        return new ServerSocket(0, 50, InetAddress.getByName("localhost"));
    }

    private void startServer(int port) throws Exception {
        Server server = new Server(Protocol.HTTP, "localhost", port, null);
        servers.add(server);
        server.start();
    }
}
