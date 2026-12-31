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
package io.ikanos.engine.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.ikanos.Capability;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.JsonNode;

/**
 * A capability redeployed without the {@code await} step a run of its scheduled flow is parked
 * on, on the store of the version before (#1629), as its operator sees it on the control port.
 */
class RedeployIntegrationTest {

    private static final String FLOW = "finance.monthly-close";
    private static final String SEALING_KEY = Base64.getEncoder().encodeToString(new byte[16]);
    private static final String AWAIT = """
                            - name: wait-books
                              type: await
                              event: finance.books-closed
                              match: "event.data.day == day"
                              timeoutMs: 86400000
                """;

    @TempDir
    Path folder;

    private final HttpClient client = HttpClient.newHttpClient();
    private Capability capability;
    private int controlPort;

    @BeforeEach
    void choosePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            controlPort = socket.getLocalPort();
        }
    }

    @AfterEach
    void stop() throws Exception {
        if (capability != null) {
            capability.stop();
        }
    }

    private void start(boolean awaits) throws Exception {
        String yaml = """
                ikanos: "%s"
                info:
                  title: Finance
                  description: Closes the month on a schedule
                capability:
                  aggregates:
                    - title: Finance
                      namespace: finance
                      events:
                        books-closed:
                          description: The books of a day are closed
                          outputParameters:
                            day: { type: string, required: true }
                        month-closed:
                          description: A month was closed
                          outputParameters:
                            day: { type: string, required: true }
                      flows:
                        monthly-close:
                          description: Closes the month
                          on:
                            schedule:
                              everyMs: 3600000
                              overlap: skip
                            with: { day: "$.data.scheduledAt" }
                          inputParameters:
                            day: { type: string, description: The day, required: true }
                          steps:
                %s            - name: report
                              type: emit
                              event: finance.month-closed
                              with: { day: "{{day}}" }
                  exposes:
                    - type: control
                      address: localhost
                      port: %d
                      durability:
                        mode: local
                        store:
                          path: "%s"
                        sealingKey: "%s"
                """.formatted(VersionHelper.getSchemaVersion(), awaits ? AWAIT : "", controlPort,
                folder.resolve("store").toString().replace('\\', '/'), SEALING_KEY);
        capability = new Capability(IkanosMappers.yaml().readValue(yaml, IkanosSpec.class));
        capability.start();
    }

    private JsonNode control(String method, String path, int status) {
        try {
            HttpResponse<String> response = client.send(HttpRequest.newBuilder(
                    URI.create("http://localhost:" + controlPort + path))
                    .method(method, HttpRequest.BodyPublishers.noBody())
                    .header("Accept", "application/json").build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(status, response.statusCode(), response.body());
            return IkanosMappers.json().readTree(response.body());
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private int openWaits() {
        return control("GET", "/events/waits", 200).path("waits").size();
    }

    private long closed() {
        return capability.getEvents().log().read(java.util.Set.of("finance.month-closed"), 0, 10)
                .events().size();
    }

    private static void await(BooleanSupplier condition, String what) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        assertTrue(condition.getAsBoolean(), what);
    }

    @Test
    void scheduleShouldFireAgainAndTheParkedRunBeReplayableWhenItsAwaitIsRemoved()
            throws Exception {
        start(true);
        control("POST", "/events/schedules/" + FLOW + "/run", 202);
        await(() -> openWaits() == 1, "the run parks");
        control("POST", "/events/schedules/" + FLOW + "/run", 409);
        capability.stop();
        capability = null;

        start(false);

        assertEquals(0, openWaits());
        JsonNode letters = control("GET", "/events/dead-letters", 200).path("deadLetters");
        assertEquals(1, letters.size(), letters.toString());
        assertEquals(FLOW, letters.get(0).path("flow").asString());
        assertEquals("spec-changed", letters.get(0).path("failure").path("class").asString());
        assertEquals(0, closed(), "nothing is replayed unasked");

        // overlap: skip no longer finds a run going
        control("POST", "/events/schedules/" + FLOW + "/run", 202);
        await(() -> closed() == 1, "the new version runs");

        String letter = "/events/dead-letters/" + letters.get(0).path("id").asString();
        control("POST", letter, 202);
        await(() -> closed() == 2, "the replay runs");
        control("GET", letter, 404);
    }
}
