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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;


import io.ikanos.Capability;
import io.ikanos.durable.store.LoggedEvent;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * Splitting one event into many (plan item 24): a {@code forEach} step with an {@code emit}
 * inside publishes one event per item, each with an event ID of its own, once.
 */
class ForEachSplittingIntegrationTest {

    private static final byte[] KEY = "a-webhook-key-of-32-bytes-length".getBytes(
            StandardCharsets.UTF_8);
    private static final String SECRET = "whsec_" + Base64.getEncoder().encodeToString(KEY);
    private static final String SEALING_KEY = Base64.getEncoder().encodeToString(new byte[16]);

    @TempDir
    Path folder;

    private final HttpClient client = HttpClient.newHttpClient();
    private Capability capability;

    @AfterEach
    void stop() throws Exception {
        if (capability != null) {
            capability.stop();
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private Capability load(String durability, int hookPort) throws Exception {
        Path secrets = folder.resolve("hooks.yaml");
        Files.writeString(secrets, "HOOK_SECRET: \"" + SECRET + "\"\n");
        String yaml = """
                ikanos: "%s"
                info:
                  title: Voyages
                  description: Manifests filed with the registry
                capability:
                  binds:
                    - namespace: hooks
                      location: "%s"
                      keys:
                        HOOK_SECRET: HOOK_SECRET
                  consumes:
                    - type: http
                      namespace: registry
                      baseUri: "http://localhost:1/api"
                      resources:
                        ships:
                          path: /ships
                          operations:
                            get-ship:
                              method: GET
                      webhooks:
                        port: %d
                        path: /registry
                        verification:
                          secrets: ["{{HOOK_SECRET}}"]
                      events:
                        manifest-filed:
                          description: A ship's cargo manifest was filed
                          delivery:
                            type: webhook
                          eventId: "$.body.delivery_id"
                          outputParameters:
                            imo: { type: string, mapping: "$.body.imo_number" }
                            containers: { type: array, mapping: "$.body.containers" }
                  aggregates:
                    - title: Voyages
                      namespace: voyages
                      events:
                        container-loaded:
                          description: A container was loaded on a ship
                          outputParameters:
                            imo: { type: string, required: true }
                            container: { type: string, required: true }
                      flows:
                        split-manifest:
                          description: Publishes one event per container of a manifest
                          on:
                            event: registry.manifest-filed
                            with: { imo: "$.data.imo", containers: "$.data.containers" }
                          inputParameters:
                            imo: { type: string, description: The ship, required: true }
                            containers: { type: array, description: The containers, required: true }
                          steps:
                            - name: each
                              type: forEach
                              items: containers
                              as: container
                              do:
                                name: loaded
                                type: emit
                                event: voyages.container-loaded
                                with: { imo: "{{imo}}", container: "{{container}}" }
                  exposes:
                    - type: control
                      address: localhost
                      port: 0
                %s
                """.formatted(VersionHelper.getSchemaVersion(), secrets.toUri(), hookPort,
                durability);
        return new Capability(IkanosMappers.yaml().readValue(yaml, IkanosSpec.class));
    }

    private static String durability(String mode, Path store) {
        if (mode == null) {
            return "";
        }
        String block = "      durability:\n        mode: " + mode + "\n";
        if ("local".equals(mode)) {
            block += "        store:\n          path: \"" + store.toString().replace('\\', '/')
                    + "\"\n        sealingKey: \"" + SEALING_KEY + "\"\n";
        }
        return block;
    }

    private HttpResponse<String> deliver(int port, String id, String body, boolean signed)
            throws Exception {
        String timestamp = Long.toString(Instant.now().getEpochSecond());
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(signed ? KEY : new byte[32], "HmacSHA256"));
        String signature = Base64.getEncoder().encodeToString(mac.doFinal(
                (id + "." + timestamp + "." + body).getBytes(StandardCharsets.UTF_8)));
        HttpRequest request = HttpRequest.newBuilder(
                URI.create("http://localhost:" + port + "/registry"))
                .header("webhook-id", id)
                .header("webhook-timestamp", timestamp)
                .header("webhook-signature", "v1," + signature)
                .header("x-registry-event", "ship.status-changed")
                .header("content-type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static String manifest(String deliveryId, String imo, String... containers) {
        return "{\"delivery_id\":\"" + deliveryId + "\",\"imo_number\":\"" + imo
                + "\",\"containers\":[\"" + String.join("\",\"", containers) + "\"]}";
    }

    private List<LoggedEvent> events() {
        return capability.getEvents().log().read(Set.of(), 0, 1000).events();
    }

    private List<LoggedEvent> awaitEvents(Predicate<List<LoggedEvent>> done) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        List<LoggedEvent> events = events();
        while (!done.test(events) && System.nanoTime() < deadline) {
            Thread.sleep(50);
            events = events();
        }
        return events;
    }

    private static long count(List<LoggedEvent> events, String name) {
        return events.stream().filter(e -> e.event().name().equals(name)).count();
    }

    private static List<LoggedEvent> named(List<LoggedEvent> events, String name) {
        return events.stream().filter(e -> e.event().name().equals(name)).toList();
    }

    private static String field(LoggedEvent event, String name) {
        return EventEnvelope.of(event).data().path(name).asString();
    }

    @Test
    void aForEachWithAnEmitShouldSplitAnEventIntoOnePerItemOnce() throws Exception {
        int port = freePort();
        capability = load(durability("local", folder.resolve("store")), port);
        capability.start();

        assertEquals(204, deliver(port, "msg-1", manifest("m-1", "IMO1", "C1", "C2", "C3"),
                true).statusCode());
        List<LoggedEvent> events = awaitEvents(found ->
                count(found, "voyages.container-loaded") == 3);
        List<LoggedEvent> loaded = named(events, "voyages.container-loaded");
        assertEquals(List.of("C1", "C2", "C3"), loaded.stream()
                .map(event -> field(event, "container")).toList());
        assertEquals(3, loaded.stream().map(event -> event.event().eventId()).distinct()
                .count(), "each item's event has an ID of its own");
        assertTrue(loaded.stream().allMatch(event -> "IMO1".equals(field(event, "imo"))));

        // Sent again: the flow does not start again, nothing is published twice
        assertEquals(204, deliver(port, "msg-1", manifest("m-1", "IMO1", "C1", "C2", "C3"),
                true).statusCode());
        Thread.sleep(300);
        assertEquals(3, count(events(), "voyages.container-loaded"));
    }
}
