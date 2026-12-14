package io.ikanos.utils;

import java.io.IOException;
import java.net.BindException;
import java.net.ServerSocket;
import tools.jackson.databind.ObjectMapper;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;

public class TestUtils {

    public static IkanosSpec parseYaml(String yaml) throws Exception {
        ObjectMapper mapper = IkanosMappers.lenientYaml();
        return mapper.readValue(yaml, IkanosSpec.class);
    }

    /**
     * Returns {@code count} distinct free ports. Each socket stays open until every port is read:
     * two separate "open port 0, read it, close it" calls can return the same port, and two
     * adapters on one port then refuse to load.
     */
    public static int[] freePorts(int count) throws IOException {
        ServerSocket[] sockets = new ServerSocket[count];
        try {
            int[] ports = new int[count];
            for (int i = 0; i < count; i++) {
                sockets[i] = new ServerSocket(0);
                ports[i] = sockets[i].getLocalPort();
            }
            return ports;
        } finally {
            for (ServerSocket socket : sockets) {
                if (socket != null) {
                    socket.close();
                }
            }
        }
    }

    /** How many sets of ports {@link #startOnFreePorts} tries before it lets a bind failure through. */
    static final int BIND_ATTEMPTS = 3;

    /** Starts servers on the ports it is given. */
    @FunctionalInterface
    public interface PortsStarter {
        void start(int[] ports) throws Exception;
    }

    /** Gives the ports of one start attempt. */
    @FunctionalInterface
    interface PortSource {
        int[] next() throws Exception;
    }

    /** Stops whatever an attempt that failed had already started. */
    @FunctionalInterface
    public interface Cleanup {
        void run() throws Exception;
    }

    /**
     * Starts servers on {@code count} free ports, and on fresh ones when a bind fails (#832).
     *
     * <p>A port from {@link #freePorts} is only free when it is read: another process can bind it
     * before the server starts, and Jetty then fails with "Failed to bind". On such a failure,
     * {@code cleanup} runs and {@code starter} gets new ports, up to {@value #BIND_ATTEMPTS}
     * attempts. Any other failure is thrown at once.</p>
     */
    public static void startOnFreePorts(int count, PortsStarter starter, Cleanup cleanup)
            throws Exception {
        startOnPorts(() -> freePorts(count), starter, cleanup);
    }

    static void startOnPorts(PortSource portSource, PortsStarter starter, Cleanup cleanup)
            throws Exception {
        for (int attempt = 1; ; attempt++) {
            try {
                starter.start(portSource.next());
                return;
            } catch (Exception e) {
                if (attempt >= BIND_ATTEMPTS || !isBindFailure(e)) {
                    throw e;
                }
                cleanup.run();
            }
        }
    }

    /** Whether {@code failure} comes from a port another process already holds. */
    static boolean isBindFailure(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t instanceof BindException) {
                return true;
            }
        }
        return false;
    }
}
