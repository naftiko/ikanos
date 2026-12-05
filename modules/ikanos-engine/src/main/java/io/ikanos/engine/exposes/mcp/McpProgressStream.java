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
import java.util.function.Supplier;
import io.ikanos.engine.execution.Progress;
import io.ikanos.engine.exposes.mcp.model.DispatchResult;
import org.restlet.data.ServerSentEvent;
import org.restlet.representation.EventStreamRepresentation;
import org.restlet.representation.Representation;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Runs a {@code tools/call} whose client passed a {@code progressToken}, and answers it on the
 * Streamable HTTP transport (#1213).
 *
 * <p>The call runs on a virtual thread of its own while the request thread waits for its first
 * notification or its end. A call that ends without progress, such as a single {@code call:} or
 * one refused before its steps run, is answered as any other, with a JSON body and its HTTP
 * status. A call that reports progress is answered with an SSE stream: each
 * {@code notifications/progress} as an event, as it happens, then the response as the last
 * event, as the 2026-07-28 transport allows on the request's own stream.</p>
 */
final class McpProgressStream implements Progress.Listener {

    /** How the call ended: its result, or the exception it raised. */
    private record Outcome(DispatchResult result, RuntimeException failure) {
    }

    private final ObjectMapper mapper;
    private final JsonNode token;
    private final JsonNode requestId;
    private final BlockingQueue<Object> events = new LinkedBlockingQueue<>();
    private ObjectNode first;

    private McpProgressStream(ObjectMapper mapper, JsonNode token, JsonNode requestId) {
        this.mapper = mapper;
        this.token = token;
        this.requestId = requestId;
    }

    /**
     * Starts {@code call}, which dispatches the request, with its progress reported to the
     * stream. The OpenTelemetry context of the request thread goes with it. {@code release} runs
     * once the call has ended, however it ended, even when the client went away: it gives back the
     * request's slot in the adapter's {@code maxRequestsInProgress}, which the call holds while it
     * runs, streamed or not.
     */
    static McpProgressStream start(ObjectMapper mapper, JsonNode token, JsonNode requestId,
            Supplier<DispatchResult> call, Runnable release) {
        McpProgressStream stream = new McpProgressStream(mapper, token, requestId);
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
                DispatchResult result = Progress.reportingTo(stream, call);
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
            Thread.ofVirtual().name("mcp-tools-call-progress")
                    .start(io.opentelemetry.context.Context.current().wrap(run));
        } catch (RuntimeException | Error e) {
            releaseOnce.run();
            throw e;
        }
        return stream;
    }

    @Override
    public void progress(long progress, long total, String message) {
        events.add(McpProgress.notification(mapper, token, progress, total, message));
    }

    /**
     * Waits for the first notification or the end of the call.
     *
     * @return the result of a call that ended without progress, or {@code null} when it reported
     *         progress: answer with {@link #representation()}
     * @throws RuntimeException the exception the call raised, unchanged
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
     * The SSE stream of a call that reported progress: the first notification, the ones that
     * follow as they happen, then the response. A client that goes away stops the stream, not the
     * call.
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
            throw new IOException("Interrupted while waiting for the tool call", e);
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
