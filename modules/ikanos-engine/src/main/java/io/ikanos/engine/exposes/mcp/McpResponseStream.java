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

import java.io.IOException;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import io.ikanos.engine.exposes.mcp.model.DispatchResult;
import org.restlet.data.ServerSentEvent;
import org.restlet.representation.EventStreamRepresentation;
import org.restlet.representation.Representation;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Answers a request that asked for notifications ({@link McpNotifications}) on the Streamable
 * HTTP transport: the notifications as SSE events while the request runs, then its response.
 *
 * <p>The request runs on a virtual thread of its own while the request thread waits for its first
 * notification or its end. A request that ends without a notification, such as one refused before
 * any work, is answered as any other, with a JSON body and its HTTP status. Once a notification
 * comes, the answer becomes an SSE stream: each notification as an event, as it happens, then the
 * response as the last event, as the 2026-07-28 transport allows on the request's own stream. The
 * stream knows nothing of what a notification says, so every kind goes through it.</p>
 */
final class McpResponseStream {

    /** How the request ended: its result, or the exception it raised. */
    private record Outcome(DispatchResult result, RuntimeException failure) {
    }

    private final ObjectMapper mapper;
    private final JsonNode requestId;
    private final BlockingQueue<Object> events = new LinkedBlockingQueue<>();
    private ObjectNode first;

    private McpResponseStream(ObjectMapper mapper, JsonNode requestId) {
        this.mapper = mapper;
        this.requestId = requestId;
    }

    /**
     * Starts {@code call}, which dispatches the request and sends its notifications to the sink
     * it is given. The OpenTelemetry context of the request thread goes with it. {@code release}
     * runs once the call has ended, however it ended, even when the client went away: it gives
     * back the request's slot in the adapter's {@code maxRequestsInProgress}, which the call
     * holds while it runs, streamed or not.
     */
    static McpResponseStream start(ObjectMapper mapper, JsonNode requestId,
            Function<Consumer<ObjectNode>, DispatchResult> call, Runnable release) {
        McpResponseStream stream = new McpResponseStream(mapper, requestId);
        // Given back before the outcome is queued, so the slot is free by the time the client
        // reads the answer; the finally covers a path that throws before that. Once only.
        AtomicBoolean released = new AtomicBoolean();
        Runnable releaseOnce = () -> {
            if (released.compareAndSet(false, true)) {
                release.run();
            }
        };
        Runnable run = () -> {
            try {
                DispatchResult result = call.apply(stream.events::add);
                releaseOnce.run();
                stream.events.add(new Outcome(result, null));
            } catch (RuntimeException e) {
                releaseOnce.run();
                stream.events.add(new Outcome(null, e));
            } catch (Error e) {
                releaseOnce.run();
                stream.events.add(new Outcome(null, new IllegalStateException(e)));
                throw e;
            } finally {
                releaseOnce.run();
            }
        };
        try {
            Thread.ofVirtual().name("mcp-response-stream")
                    .start(io.opentelemetry.context.Context.current().wrap(run));
        } catch (RuntimeException | Error e) {
            releaseOnce.run();
            throw e;
        }
        return stream;
    }

    /**
     * Waits for the first notification or the end of the request.
     *
     * @return the result of a request that ended without a notification, or {@code null} when it
     *         sent one: answer with {@link #representation()}
     * @throws RuntimeException the exception the request raised, unchanged
     */
    DispatchResult awaitFirst() throws InterruptedException {
        Object event = events.take();
        if (event instanceof Outcome outcome) {
            if (outcome.failure() != null) {
                throw outcome.failure();
            }
            return outcome.result();
        }
        first = (ObjectNode) event;
        return null;
    }

    /**
     * The SSE stream of a request that sent notifications: the first one, those that follow as
     * they happen, then the response. A client that goes away stops the stream, not the request.
     */
    Representation representation() {
        return new EventStreamRepresentation(sink -> {
            send(sink, first);
            while (true) {
                Object event = take();
                if (event instanceof ObjectNode notification) {
                    send(sink, notification);
                    continue;
                }
                Outcome outcome = (Outcome) event;
                send(sink, outcome.failure() != null
                        ? McpErrors.internalError(requestId, "Error processing request",
                                outcome.failure())
                        : outcome.result().responseBody());
                return;
            }
        });
    }

    private Object take() throws IOException {
        try {
            return events.take();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while waiting for the request", e);
        }
    }

    private void send(EventStreamRepresentation.EventSink sink, ObjectNode message)
            throws IOException {
        if (message == null) {
            return;
        }
        sink.send(ServerSentEvent.builder().data(mapper.writeValueAsString(message)).build());
    }
}
