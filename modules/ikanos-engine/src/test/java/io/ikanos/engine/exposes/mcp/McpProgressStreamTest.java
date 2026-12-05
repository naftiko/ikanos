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
package io.ikanos.engine.exposes.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.restlet.representation.Representation;
import io.ikanos.engine.execution.Progress;
import io.ikanos.engine.exposes.mcp.model.DispatchResult;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/** How {@link McpProgressStream} ends a call over SSE (#1213). */
class McpProgressStreamTest {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final JsonNode TOKEN = JSON.getNodeFactory().stringNode("progress-1");
    private static final JsonNode ID = JSON.getNodeFactory().numberNode(7);

    @Test
    void callThatThrowsAfterItsFirstNotificationShouldEndTheStreamWithAnInternalError()
            throws Exception {
        AtomicInteger released = new AtomicInteger();
        McpProgressStream[] holder = new McpProgressStream[1];
        CountDownLatch started = new CountDownLatch(1);
        holder[0] = McpProgressStream.start(JSON, TOKEN, ID, () -> {
            try {
                started.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            holder[0].progress(0, 2, null);
            throw new IllegalStateException("the engine broke after the first step started");
        }, released::incrementAndGet);
        started.countDown();

        assertNull(holder[0].awaitFirst(), "a call that reported progress is streamed");
        List<JsonNode> events = assertTimeoutPreemptively(Duration.ofSeconds(10),
                () -> write(holder[0].representation()));

        assertEquals(2, events.size(), events.toString());
        assertEquals("notifications/progress", events.get(0).path("method").asString());
        JsonNode error = events.get(1);
        assertEquals(7, error.path("id").asInt(), "the error answers the request");
        assertEquals(-32603, error.path("error").path("code").asInt(), error.toString());
        assertTrue(!error.path("error").path("message").asString().contains("broke"),
                "the detail stays in the log");
        awaitReleased(released);
    }

    @Test
    void callThatEndsWithoutProgressShouldBeAnsweredAsBefore() throws Exception {
        AtomicInteger released = new AtomicInteger();
        ObjectNode body = JSON.createObjectNode().put("jsonrpc", "2.0").put("id", 7);
        McpProgressStream stream = McpProgressStream.start(JSON, TOKEN, ID,
                () -> new DispatchResult(body), released::incrementAndGet);

        DispatchResult result = stream.awaitFirst();

        assertEquals(body, result.responseBody());
        awaitReleased(released);
    }

    @Test
    void callThatThrowsBeforeAnyProgressShouldRethrowItsException() throws Exception {
        AtomicInteger released = new AtomicInteger();
        McpProgressStream stream = McpProgressStream.start(JSON, TOKEN, ID, () -> {
            throw new IllegalArgumentException("refused");
        }, released::incrementAndGet);

        assertThrows(IllegalArgumentException.class, stream::awaitFirst);
        awaitReleased(released);
    }

    /** The JSON messages the representation writes, in order. */
    private static List<JsonNode> write(Representation representation) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        representation.write(out);
        List<JsonNode> events = new ArrayList<>();
        for (String line : out.toString(StandardCharsets.UTF_8).split("\\R")) {
            if (line.startsWith("data:")) {
                events.add(JSON.readTree(line.substring(5).trim()));
            }
        }
        return events;
    }

    /**
     * Waits for the release, which the call thread runs before it queues the outcome, then checks
     * it ran once.
     */
    private static void awaitReleased(AtomicInteger released) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (released.get() == 0 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(1, released.get());
    }
}
