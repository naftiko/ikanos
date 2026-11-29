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
package io.ikanos.embedded;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import io.ikanos.Capability;
import io.ikanos.engine.consumes.ClientAdapter;
import io.ikanos.engine.execution.Durability;

/**
 * Capabilities whose tools run in the current JVM, and the lifecycle of their outbound clients.
 *
 * <p>{@link #start()} starts the client adapters of every capability, so its tools can call their
 * upstreams. It never starts a server adapter: no MCP, REST or Skill server runs and no port is
 * bound. {@link #stop()} stops the clients in reverse order and may be followed by another
 * {@link #start()}; {@link #close()} stops them for good and releases each capability's durability
 * store.</p>
 */
public final class EmbeddedCapabilities implements AutoCloseable {

    private static final System.Logger LOGGER =
            System.getLogger(EmbeddedCapabilities.class.getName());

    private final List<Capability> capabilities;
    private final Deque<ClientAdapter> started = new ArrayDeque<>();
    private boolean running;
    private boolean closed;

    private EmbeddedCapabilities(List<Capability> capabilities) {
        this.capabilities = capabilities;
    }

    /**
     * @param capabilities built capabilities, not started
     * @return their embedded lifecycle, not started
     */
    public static EmbeddedCapabilities of(Collection<Capability> capabilities) {
        Objects.requireNonNull(capabilities, "capabilities");
        return new EmbeddedCapabilities(List.copyOf(capabilities));
    }

    /**
     * @param capabilities built capabilities, not started
     * @return their embedded lifecycle, not started
     */
    public static EmbeddedCapabilities of(Capability... capabilities) {
        return of(List.of(capabilities));
    }

    /**
     * Builds a capability from a YAML file. Relative {@code import}s resolve against the file's
     * directory.
     *
     * @param file the capability YAML
     * @param telemetry whether Ikanos' own OpenTelemetry tracing and metrics are on
     * @return the capability, built but not started
     */
    public static Capability load(Path file, boolean telemetry) {
        return Capability.builder().loadFromFile(file).telemetry(telemetry).build();
    }

    /**
     * Builds a capability from a YAML stream, such as a resource inside a jar. The stream is
     * copied to a temporary file the engine parses, then deleted, so relative {@code import}s do
     * not resolve: use {@link #load(Path, boolean)} for a capability that has some.
     *
     * @param yaml the capability YAML; not closed
     * @param telemetry whether Ikanos' own OpenTelemetry tracing and metrics are on
     * @return the capability, built but not started
     * @throws IOException when the stream cannot be read or the temporary file written
     */
    public static Capability load(InputStream yaml, boolean telemetry) throws IOException {
        Path tmp = Files.createTempFile("ikanos-capability-", ".yml");
        try {
            Files.copy(yaml, tmp, StandardCopyOption.REPLACE_EXISTING);
            return load(tmp, telemetry);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /** @return the capabilities */
    public List<Capability> capabilities() {
        return capabilities;
    }

    /**
     * Starts the client adapters of every capability. Does nothing when already running. When an
     * adapter fails to start, those already started are stopped again before the failure is
     * thrown.
     *
     * @return this
     * @throws IllegalStateException when an adapter fails to start, or after {@link #close()}
     */
    public synchronized EmbeddedCapabilities start() {
        if (closed) {
            throw new IllegalStateException("Ikanos capabilities are closed");
        }
        if (running) {
            return this;
        }
        try {
            for (Capability capability : capabilities) {
                for (ClientAdapter adapter : capability.getClientAdapters()) {
                    adapter.start();
                    started.push(adapter);
                }
            }
        } catch (Exception e) {
            stopStarted();
            throw new IllegalStateException("Failed to start Ikanos client adapters", e);
        }
        running = true;
        return this;
    }

    /** Stops the client adapters in reverse order. Does nothing when not running. */
    public synchronized void stop() {
        if (!running) {
            return;
        }
        stopStarted();
        running = false;
    }

    /** @return whether the client adapters are started */
    public synchronized boolean isRunning() {
        return running;
    }

    /**
     * Stops the client adapters and releases each capability's durability store, such as the H2
     * file of the {@code local} mode. The capabilities cannot be started again.
     */
    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        stop();
        for (Capability capability : capabilities) {
            Durability durability = capability.getDurability();
            if (durability == null) {
                continue;
            }
            try {
                durability.close();
            } catch (RuntimeException e) {
                LOGGER.log(System.Logger.Level.WARNING,
                        "Failed to close the durability store of an Ikanos capability", e);
            }
        }
        closed = true;
    }

    private void stopStarted() {
        while (!started.isEmpty()) {
            ClientAdapter adapter = started.pop();
            try {
                adapter.stop();
            } catch (Exception e) {
                LOGGER.log(System.Logger.Level.WARNING,
                        "Failed to stop Ikanos client adapter " + adapter, e);
            }
        }
    }
}
