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
package io.ikanos.engine.exposes.rest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import com.sun.net.httpserver.HttpServer;
import io.ikanos.Capability;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * #1546, end to end: a declared response selected on a consumed answer without a body still
 * answers its own body, whose values need no document and whose mappings find nothing.
 */
class RestResponseSelectionEmptyBodyIntegrationTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();

    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5)).build();
    private HttpServer upstream;
    private Capability capability;
    private int restPort;

    @BeforeEach
    void start() throws Exception {
        upstream = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        upstream.createContext("/orders/", exchange -> {
            if (exchange.getRequestURI().getPath().endsWith("/42")) {
                byte[] body = "{\"id\":\"42\"}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } else {
                exchange.sendResponseHeaders(204, -1);
            }
            exchange.close();
        });
        upstream.start();
        restPort = freePort();
        capability = new Capability(IkanosMappers.lenientYaml().readValue("""
                ikanos: "%s"
                capability:
                  consumes:
                    - namespace: up
                      type: http
                      baseUri: "http://localhost:%d"
                      resources:
                        orders:
                          path: "/orders/{{orderId}}"
                          operations:
                            get-order:
                              method: GET
                  exposes:
                    - type: rest
                      address: "localhost"
                      port: %d
                      namespace: demo
                      resources:
                        order:
                          path: "/orders/{orderId}"
                          operations:
                            get:
                              method: GET
                              call: up.get-order
                              inputParameters:
                                orderId:
                                  in: path
                                  type: string
                                  description: The order
                              with:
                                orderId: "{{orderId}}"
                              responses:
                                "200":
                                  description: The order
                                "404":
                                  description: No such order
                                  when: "output == null"
                                  outputParameters:
                                    - type: object
                                      properties:
                                        error:
                                          type: string
                                          value: "No order {{orderId}}"
                                        id:
                                          type: string
                                          mapping: $.id
                """.formatted(IKANOS, upstream.getAddress().getPort(), restPort),
                IkanosSpec.class));
        capability.start();
    }

    @AfterEach
    void stop() throws Exception {
        if (capability != null) {
            capability.stop();
        }
        upstream.stop(0);
    }

    @Test
    void aSelectedResponseShouldAnswerItsValuesWhenTheUpstreamSentNoBody() throws Exception {
        HttpResponse<String> missing = get("/orders/7");

        assertEquals(404, missing.statusCode(), missing.body());
        assertEquals("No order 7",
                IkanosMappers.json().readTree(missing.body()).path("error").asString(),
                missing.body());
    }

    @Test
    void anUpstreamBodyShouldStillAnswerTheDefault() throws Exception {
        HttpResponse<String> found = get("/orders/42");

        assertEquals(200, found.statusCode(), found.body());
        assertEquals("42", IkanosMappers.json().readTree(found.body()).path("id").asString(),
                found.body());
    }

    private HttpResponse<String> get(String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + restPort + path))
                .timeout(Duration.ofSeconds(15)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
