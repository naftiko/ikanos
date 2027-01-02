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
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.Server;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import org.restlet.ext.websocket.WebSocketMessage;
import org.restlet.ext.websocket.WebSocketUpgrade;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import io.ikanos.Capability;
import io.ikanos.durable.store.LoggedEvent;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * Stream sources (plan item 19) start flows from the messages of a Server-Sent Events or
 * WebSocket stream, and resume after a restart from the checkpointed event ID; an ordered
 * trigger (plan item 33) runs the executions of one key one at a time, in order.
 */
class StreamSourcesIntegrationTest {

    private static final String MOVED = "voyages.ship-tracked";
    private static final String SEALING_KEY = java.util.Base64.getEncoder().encodeToString(
            new byte[16]);

    @TempDir
    Path folder;

    private final List<HttpServer> servers = new ArrayList<>();
    private final List<Server> restletServers = new ArrayList<>();
    /** The positions the registry streams, each {@code id: data}, in order. */
    private final List<String[]> positions = new CopyOnWriteArrayList<>();
    /** The Last-Event-ID of each connection to the stream, "" when none. */
    private final List<String> resumedFrom = new CopyOnWriteArrayList<>();
    /** The positions recorded upstream, in the order their flows recorded them. */
    private final List<String> recorded = new CopyOnWriteArrayList<>();
    private final Map<String, AtomicInteger> recording = new ConcurrentHashMap<>();
    private final AtomicInteger mostAtOnce = new AtomicInteger();
    private Capability capability;
    private int upstreamPort;

    @AfterEach
    void stop() throws Exception {
        if (capability != null) {
            capability.stop();
        }
        servers.forEach(server -> server.stop(0));
        for (Server server : restletServers) {
            server.stop();
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    /**
     * The registry: {@code /api/positions} streams the positions after the Last-Event-ID, and
     * those added later, as Server-Sent Events; {@code /api/record?imo=&seq=} records one,
     * slowly, counting the records of one ship in progress at once.
     */
    private int upstream() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/api/positions", this::stream);
        server.createContext("/api/record", exchange -> {
            String query = exchange.getRequestURI().getQuery();
            String imo = param(query, "imo");
            AtomicInteger inProgress = recording.computeIfAbsent(imo, i -> new AtomicInteger());
            mostAtOnce.accumulateAndGet(inProgress.incrementAndGet(), Math::max);
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            recorded.add(param(query, "seq"));
            inProgress.decrementAndGet();
            send(exchange, 200, "{\"ok\":true}");
        });
        server.start();
        servers.add(server);
        return server.getAddress().getPort();
    }

    private static String param(String query, String name) {
        for (String pair : query == null ? new String[0] : query.split("&")) {
            if (pair.startsWith(name + "=")) {
                return pair.substring(name.length() + 1);
            }
        }
        return "";
    }

    private void stream(HttpExchange exchange) throws IOException {
        String last = exchange.getRequestHeaders().getFirst("Last-Event-ID");
        resumedFrom.add(last == null ? "" : last);
        exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, 0);
        int next = 0;
        if (last != null) {
            for (int i = 0; i < positions.size(); i++) {
                if (positions.get(i)[0].equals(last)) {
                    next = i + 1;
                }
            }
        }
        try (OutputStream out = exchange.getResponseBody()) {
            long quietSince = System.nanoTime();
            while (true) {
                if (next < positions.size()) {
                    String[] position = positions.get(next++);
                    out.write(("id: " + position[0] + "\nevent: ship.moved\ndata: " + position[1]
                            + "\n\n").getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    quietSince = System.nanoTime();
                } else {
                    if (System.nanoTime() - quietSince > Duration.ofSeconds(1).toNanos()) {
                        // A comment as a heartbeat: fails once the client is gone
                        out.write(": ping\n\n".getBytes(StandardCharsets.UTF_8));
                        out.flush();
                        quietSince = System.nanoTime();
                    }
                    Thread.sleep(50);
                }
            }
        } catch (IOException | InterruptedException e) {
            // The client went away
        }
    }

    private static void send(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private void position(String id, String imo) {
        positions.add(new String[] {id, "{\"imo\":\"" + imo + "\",\"seq\":\"" + id + "\"}"});
    }

    private String local() {
        return "      durability:\n        mode: local\n        store:\n          path: \""
                + folder.resolve("store").toString().replace('\\', '/')
                + "\"\n        sealingKey: \"" + SEALING_KEY + "\"\n";
    }

    private Capability load(String source, String flowSteps) throws Exception {
        String yaml = """
                ikanos: "%s"
                info:
                  title: Tracking
                  description: Ship positions read from the registry's stream
                capability:
                  consumes:
                    - type: http
                      namespace: registry
                      baseUri: "http://127.0.0.1:%d/api"
                      resources:
                        positions:
                          path: /positions
                          operations:
                            watch:
                              method: GET
                              inputParameters:
                                channel: { in: query }
                        record:
                          path: /record
                          operations:
                            record-position:
                              method: GET
                              inputParameters:
                                imo: { in: query }
                                seq: { in: query }
                      events:
                        ship-moved:
                          description: A ship reported its position
                %s
                          eventId: "$.data.seq"
                          key: "data.imo"
                          outputParameters:
                            imo: { type: string, required: true, mapping: "$.data.imo" }
                            seq: { type: string, required: true, mapping: "$.data.seq" }
                  aggregates:
                    - title: Voyages
                      namespace: voyages
                      events:
                        ship-tracked:
                          description: A ship's position was recorded
                          outputParameters:
                            seq: { type: string, required: true }
                      flows:
                        track-ship:
                          description: Records each position, one at a time per ship
                          on:
                            event: registry.ship-moved
                            ordered: key
                            with: { imo: "$.data.imo", seq: "$.data.seq" }
                          inputParameters:
                            imo: { type: string, description: The ship, required: true }
                            seq: { type: string, description: The position, required: true }
                          steps:
                %s
                            - name: publish
                              type: emit
                              event: voyages.ship-tracked
                              with: { seq: "{{seq}}" }
                  exposes:
                    - type: control
                      address: localhost
                      port: %d
                %s
                """.formatted(VersionHelper.getSchemaVersion(), upstreamPort, source, flowSteps,
                freePort(), local());
        return new Capability(IkanosMappers.yaml().readValue(yaml, IkanosSpec.class));
    }

    private static final String SSE = """
                          delivery:
                            type: stream
                            protocol: sse
                            call: registry.watch
                            match: "event == 'ship.moved'"
                """;

    private static final String RECORD = """
                            - name: record
                              type: call
                              what: registry.record-position
                              with: { imo: "{{imo}}", seq: "{{seq}}" }
                """;

    private void start(String source, String steps) throws Exception {
        if (upstreamPort == 0) {
            upstreamPort = upstream();
        }
        capability = load(source, steps);
        capability.start();
    }

    private List<String> tracked() {
        List<String> seqs = new ArrayList<>();
        for (LoggedEvent logged : capability.getEvents().log().read(Set.of(MOVED), 0, 100)
                .events()) {
            seqs.add(EventEnvelope.of(logged).data().path("seq").asString());
        }
        return seqs;
    }

    private static void await(BooleanSupplier condition, String what) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(100);
        }
        assertTrue(condition.getAsBoolean(), what);
    }

    @Test
    void sseSourceShouldRunTheFlowsOfAShipInOrderAndResumeFromItsLastEventIdAfterARestart()
            throws Exception {
        position("s1", "IMO1");
        position("s2", "IMO1");
        position("s3", "IMO1");
        start(SSE, RECORD);

        await(() -> tracked().size() == 3, "three positions tracked");
        // One ship's records ran one at a time, in the order of the stream
        assertEquals(List.of("s1", "s2", "s3"), recorded);
        assertEquals(1, mostAtOnce.get());
        assertEquals(List.of(""), resumedFrom);

        capability.stop();
        capability = null;
        position("s4", "IMO1");
        start(SSE, RECORD);
        await(() -> tracked().contains("s4"), "s4 tracked after the restart");
        // Resumed after s3: nothing ran twice
        assertEquals("s3", resumedFrom.get(resumedFrom.size() - 1));
        assertEquals(List.of("s1", "s2", "s3", "s4"), recorded);
    }

    @Test
    void webSocketSourceShouldSendItsSubscriptionAndStartFlowsFromEachTextMessage()
            throws Exception {
        List<String> subscriptions = new CopyOnWriteArrayList<>();
        int port = freePort();
        Server server = new Server(Protocol.HTTP, "127.0.0.1", port, new Restlet() {
            @Override
            public void handle(Request request, Response response) {
                if (!WebSocketUpgrade.isRequested(request)) {
                    response.setStatus(Status.CLIENT_ERROR_BAD_REQUEST);
                    return;
                }
                WebSocketUpgrade.accept(response, session -> {
                    WebSocketMessage subscribe = session.receive();
                    subscriptions.add(subscribe == null ? "" : subscribe.getText());
                    session.sendText("{\"imo\":\"IMO7\",\"seq\":\"w1\"}");
                    session.sendBinary(new byte[] {1, 2});
                    session.sendText("{\"imo\":\"IMO8\",\"seq\":\"w2\"}");
                    while (session.receive() != null) {
                        // Until the client closes it
                    }
                }, null);
            }
        });
        server.start();
        restletServers.add(server);
        upstreamPort = port;

        start("""
                          delivery:
                            type: stream
                            protocol: websocket
                            call: registry.watch
                            with: { channel: positions }
                            cursor: "$.data.seq"
                            subscribe: '{"channel": "{{channel}}", "after": "{{cursor}}"}'
                """, "");

        await(() -> tracked().size() == 2, "two positions tracked");
        // Two ships, two lanes: in any order
        assertEquals(Set.of("w1", "w2"), Set.copyOf(tracked()));
        assertEquals("{\"channel\": \"positions\", \"after\": \"\"}",
                subscriptions.get(0));
    }
}
