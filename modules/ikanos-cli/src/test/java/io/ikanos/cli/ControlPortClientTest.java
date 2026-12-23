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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ControlPortClientTest {

    private HttpServer server;
    private int port;
    private final AtomicBoolean called = new AtomicBoolean();
    private final AtomicReference<String> authorization = new AtomicReference<>();

    @BeforeEach
    void startServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        port = server.getAddress().getPort();
        server.createContext("/status", exchange -> {
            called.set(true);
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            exchange.sendResponseHeaders(200, 2);
            exchange.getResponseBody().write("{}".getBytes(StandardCharsets.UTF_8));
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void getShouldSendTheTokenAsABearerCredential() throws Exception {
        new ControlPortClient("http://localhost:" + port, "s3cr3t-token").get("/status");

        assertEquals("Bearer s3cr3t-token", authorization.get());
    }

    @Test
    void getShouldSendNoAuthorizationHeaderWhenTheTokenIsBlank() throws Exception {
        new ControlPortClient("http://localhost:" + port, "  ").get("/status");

        assertTrue(called.get());
        assertNull(authorization.get());
    }

    @Test
    void getShouldSendNoAuthorizationHeaderWhenThereIsNoToken() throws Exception {
        new ControlPortClient("http://localhost:" + port, null).get("/status");

        assertTrue(called.get());
        assertNull(authorization.get());
    }
}
