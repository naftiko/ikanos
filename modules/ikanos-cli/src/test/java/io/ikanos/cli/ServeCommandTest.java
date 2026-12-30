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
package io.ikanos.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import io.ikanos.bootstrap.CapabilityRuntime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

public class ServeCommandTest {

    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(2);

    @TempDir
    Path tempDir;

    @Test
    public void callShouldUseDefaultPathWhenNoArgumentProvided() {
        AtomicReference<String> capturedFilePath = new AtomicReference<>();
        CapabilityRuntime runtime = new CapabilityRuntime() {
            @Override
            public int serve(String filePath, String address, boolean allowInvalid) {
                capturedFilePath.set(filePath);
                return 0;
            }
        };

        int exitCode = new CommandLine(new ServeCommand(runtime)).execute();

        assertEquals(0, exitCode);
        assertEquals("ikanos.yaml", capturedFilePath.get());
    }

    @Test
    public void callShouldPassTheAddressOptionToTheRuntime() {
        AtomicReference<String> capturedAddress = new AtomicReference<>("unset");
        CapabilityRuntime runtime = new CapabilityRuntime() {
            @Override
            public int serve(String filePath, String address, boolean allowInvalid) {
                capturedAddress.set(address);
                return 0;
            }
        };

        int exitCode = new CommandLine(new ServeCommand(runtime))
                .execute("--address", "0.0.0.0", "capability.yaml");

        assertEquals(0, exitCode);
        assertEquals("0.0.0.0", capturedAddress.get());
    }

    @Test
    public void callShouldPassNoAddressWhenTheOptionIsLeftOut() {
        AtomicReference<String> capturedAddress = new AtomicReference<>("unset");
        CapabilityRuntime runtime = new CapabilityRuntime() {
            @Override
            public int serve(String filePath, String address, boolean allowInvalid) {
                capturedAddress.set(address);
                return 0;
            }
        };

        new CommandLine(new ServeCommand(runtime)).execute("capability.yaml");

        assertEquals(null, capturedAddress.get());
    }

    @Test
    public void callShouldPassAllowInvalidToTheRuntimeOnlyWhenGiven() {
        AtomicReference<Boolean> captured = new AtomicReference<>();
        CapabilityRuntime runtime = new CapabilityRuntime() {
            @Override
            public int serve(String filePath, String address, boolean allowInvalid) {
                captured.set(allowInvalid);
                return 0;
            }
        };

        new CommandLine(new ServeCommand(runtime, name -> null)).execute("capability.yaml");
        assertEquals(Boolean.FALSE, captured.get());

        new CommandLine(new ServeCommand(runtime, name -> null))
                .execute("--allow-invalid", "capability.yaml");
        assertEquals(Boolean.TRUE, captured.get());
    }

    @Test
    public void callShouldAllowAnInvalidFileOnlyWhenTheVariableIsTrue() {
        AtomicReference<Boolean> captured = new AtomicReference<>();
        CapabilityRuntime runtime = new CapabilityRuntime() {
            @Override
            public int serve(String filePath, String address, boolean allowInvalid) {
                captured.set(allowInvalid);
                return 0;
            }
        };

        for (String value : List.of("true", "TRUE", " true ")) {
            new CommandLine(new ServeCommand(runtime,
                    Map.of("IKANOS_ALLOW_INVALID", value)::get)).execute("capability.yaml");
            assertEquals(Boolean.TRUE, captured.get(), "'" + value + "' should allow it");
        }
        for (String value : List.of("false", "", "1", "yes")) {
            new CommandLine(new ServeCommand(runtime,
                    Map.of("IKANOS_ALLOW_INVALID", value)::get)).execute("capability.yaml");
            assertEquals(Boolean.FALSE, captured.get(), "'" + value + "' should not allow it");
        }
    }

    @Test
    public void callShouldKeepTheOptionWhenTheVariableIsFalse() {
        AtomicReference<Boolean> captured = new AtomicReference<>();
        CapabilityRuntime runtime = new CapabilityRuntime() {
            @Override
            public int serve(String filePath, String address, boolean allowInvalid) {
                captured.set(allowInvalid);
                return 0;
            }
        };

        new CommandLine(new ServeCommand(runtime, Map.of("IKANOS_ALLOW_INVALID", "false")::get))
                .execute("--allow-invalid", "capability.yaml");

        assertEquals(Boolean.TRUE, captured.get());
    }

    @Test
    public void executeShouldStartRuntimeWhenCapabilityLoads() throws Exception {
        int port = findFreePort();
        Path capabilityFile = createCapabilityFile(port);
        HttpClient httpClient = HttpClient.newHttpClient();
        AtomicInteger exitCode = new AtomicInteger(-1);
        AtomicReference<Throwable> failure = new AtomicReference<>();

        Thread runtimeThread = Thread.ofPlatform().start(() -> {
            try {
                exitCode.set(new CommandLine(new ServeCommand()).execute(capabilityFile.toString()));
            } catch (Throwable throwable) {
                failure.set(throwable);
            }
        });

        waitUntilReady(httpClient, port);

        runtimeThread.interrupt();
        runtimeThread.join(Duration.ofSeconds(10).toMillis());

        assertFalse(runtimeThread.isAlive(), "Runtime thread should exit after shutdown");
        assertNull(failure.get(), "Serve command should not fail");
        assertEquals(0, exitCode.get(), "Graceful shutdown should return exit code 0");

        waitUntilStopped(httpClient, port);
    }

    private Path createCapabilityFile(int port) throws IOException {
        Path source = Path.of("src", "test", "resources", "control", "control-capability.yaml");
        String yaml = Files.readString(source).replace("port: 9199", "port: " + port);
        Path target = tempDir.resolve("control-capability.yaml");
        Files.writeString(target, yaml);
        return target;
    }

    private void waitUntilReady(HttpClient httpClient, int port) throws Exception {
        Throwable lastFailure = null;
        // serve validates the file before it starts (#1549), which compiles the schema on a cold
        // JVM, and the first start of the Netty connector can take seconds on a loaded machine.
        for (int attempt = 0; attempt < 300; attempt++) {
            try {
                HttpResponse<String> response = httpClient.send(readyRequest(port),
                        HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200) {
                    assertTrue(response.body().contains("\"status\":\"UP\""));
                    return;
                }
                lastFailure = new IllegalStateException("Unexpected status: " + response.statusCode());
            } catch (IOException e) {
                lastFailure = e;
            }
            Thread.sleep(100);
        }

        assertNotNull(lastFailure, "Server should become ready or expose the last failure");
        throw new AssertionError("Control server did not become ready", lastFailure);
    }

    private void waitUntilStopped(HttpClient httpClient, int port) throws Exception {
        Throwable lastFailure = null;
        for (int attempt = 0; attempt < 50; attempt++) {
            try {
                HttpResponse<String> response = httpClient.send(readyRequest(port),
                        HttpResponse.BodyHandlers.ofString());
                lastFailure = new IllegalStateException("Server still responding with status "
                        + response.statusCode());
            } catch (ConnectException e) {
                return;
            } catch (IOException e) {
                throw new AssertionError("Unexpected I/O error while polling for shutdown", e);
            }
            Thread.sleep(100);
        }

        throw new AssertionError("Control server did not stop", lastFailure);
    }

    private HttpRequest readyRequest(int port) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/health/ready"))
                .timeout(REQUEST_TIMEOUT)
                .GET()
                .build();
    }

    private int findFreePort() throws IOException {
        try (java.net.ServerSocket socket = new java.net.ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
