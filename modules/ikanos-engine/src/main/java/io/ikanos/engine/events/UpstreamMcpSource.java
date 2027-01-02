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

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Stream;

import org.restlet.ext.mcp.McpEvent;
import org.restlet.ext.mcp.McpEventMode;
import org.restlet.ext.mcp.McpEventNotice;
import org.restlet.ext.mcp.McpEventPage;
import org.restlet.ext.mcp.McpEventType;
import org.restlet.ext.mcp.McpEventsClient;
import org.restlet.util.ReconnectPolicy;

import dev.cel.common.types.CelType;
import dev.cel.common.types.SimpleType;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.validation.EventExpressions;
import reactor.core.publisher.Sinks;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * A source delivered by {@code mcp} (plan item 18): an event type of the upstream MCP server of a
 * consumed {@code mcp} adapter, read as a SEP-3415 client through Restlet's
 * {@link McpEventsClient}, from the checkpointed upstream cursor, or from now when there is none.
 *
 * <p>Over {@code events/stream} when the upstream offers push: each event is handed over and its
 * cursor checkpointed, as the cursor of each heartbeat is; a drop is resumed by the client from
 * the cursor it last received. Else with {@code events/poll}, at the pace the upstream asks
 * ({@code nextPollMs}), {@value #DEFAULT_POLL_SECONDS} s by default, the next page at once when
 * it has more. A gap the upstream reports ({@code truncated}) is logged: the events in it are
 * lost to the flows. The delivery is the upstream envelope, {@code {"eventId", "name",
 * "timestamp", "data"}}; its {@code eventId} and {@code timestamp} are the source's defaults.</p>
 */
final class UpstreamMcpSource extends CheckSource {

    /** The wait between two polls when the upstream asks for none. */
    static final long DEFAULT_POLL_SECONDS = 30;

    /** How long a request to the upstream may take. */
    static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);

    /** How long the upstream's event types are kept before they are listed again. */
    static final Duration TYPES_TTL = Duration.ofMinutes(5);

    /** The pause before a stream that ended is opened again. */
    static final Duration STREAM_PAUSE = Duration.ofSeconds(1);

    /** The roots of a CEL {@code eventId} over an upstream envelope. */
    static final Map<String, CelType> TYPES = Map.of(EventExpressions.EVENT_ID, SimpleType.STRING,
            EventExpressions.NAME, SimpleType.STRING, EventExpressions.TIMESTAMP,
            SimpleType.STRING, EventExpressions.DATA, SimpleType.DYN);

    private static final Logger LOGGER = Logger.getLogger(UpstreamMcpSource.class.getName());
    private static final ObjectMapper MAPPER = IkanosMappers.json();

    private final String event;
    private final Map<String, Object> arguments;
    private final Supplier<McpEventsClient> client;
    private final Clock clock;
    private final ReconnectPolicy reconnect;
    private final Sinks.Empty<Void> stopped = Sinks.empty();
    private volatile McpEventType type;
    private volatile Instant typeListedAt;

    /**
     * @param event the upstream event type
     * @param arguments the subscription arguments, rendered
     * @param client the events client of the consumed adapter, started on first use
     */
    UpstreamMcpSource(SourceMapping mapping, SourceCheckpoints checkpoints, Sink sink,
            String event, Map<String, Object> arguments, Supplier<McpEventsClient> client,
            Clock clock, ReconnectPolicy reconnect) {
        super(mapping, checkpoints, sink);
        this.event = Objects.requireNonNull(event, "event");
        this.arguments = arguments == null ? Map.of() : Map.copyOf(arguments);
        this.client = client;
        this.clock = clock;
        this.reconnect = reconnect;
    }

    @Override
    void interrupt() {
        stopped.tryEmitEmpty();
    }

    @Override
    Duration read(Optional<Optional<String>> checkpoint) {
        McpEventsClient events = client.get();
        McpEventType listed = type(events);
        String cursor = checkpoint.flatMap(c -> c).orElse(null);
        if (listed.offers(McpEventMode.PUSH)) {
            stream(events, cursor);
            // Ended with events read: open it again after a short pause
            return STREAM_PAUSE;
        }
        McpEventPage page = events.poll(event, arguments, cursor, null).block(REQUEST_TIMEOUT);
        if (page == null) {
            throw new IllegalStateException("The upstream answered no page of '" + event + "'");
        }
        if (page.truncated() && checkpoint.isPresent()) {
            gap();
        }
        for (McpEvent each : page.events()) {
            if (isStopping()) {
                return Duration.ZERO;
            }
            offer(each);
        }
        checkpoints.write(name(), page.cursor() != null ? page.cursor() : cursor);
        if (page.hasMore()) {
            return Duration.ZERO;
        }
        return page.nextPollMs() != null && page.nextPollMs() > 0
                ? Duration.ofMillis(page.nextPollMs())
                : Duration.ofSeconds(DEFAULT_POLL_SECONDS);
    }

    /** The upstream's type of {@link #event}, listed again every {@link #TYPES_TTL}. */
    private McpEventType type(McpEventsClient events) {
        McpEventType known = type;
        Instant listedAt = typeListedAt;
        if (known != null && listedAt != null
                && clock.instant().isBefore(listedAt.plus(TYPES_TTL))) {
            return known;
        }
        List<McpEventType> types = events.list().block(REQUEST_TIMEOUT);
        McpEventType found = types == null ? null : types.stream()
                .filter(each -> event.equals(each.name())).findFirst().orElse(null);
        if (found == null) {
            throw new IllegalStateException("The upstream MCP server does not list the event '"
                    + event + "'");
        }
        type = found;
        typeListedAt = clock.instant();
        return found;
    }

    /**
     * Reads the upstream's stream until it ends, the source stops, or another replica takes the
     * lease over, checkpointing each event's and each heartbeat's cursor.
     *
     * @throws IllegalStateException when the upstream ends the stream ({@code terminated}), or
     *         closes it before any notice: read again after the source's backoff, not at once
     */
    private void stream(McpEventsClient events, String cursor) {
        boolean[] started = {cursor != null};
        String[] last = {cursor};
        int received = 0;
        try (Stream<McpEventNotice> notices = events.stream(event, arguments, cursor, reconnect,
                null).takeUntilOther(stopped.asMono()).toStream()) {
            Iterator<McpEventNotice> iterator = notices.iterator();
            while (iterator.hasNext() && !isStopping()) {
                McpEventNotice notice = iterator.next();
                received++;
                if (!checkpoints.claim(name(), LEASE)) {
                    LOGGER.log(Level.INFO, () -> "Event source '" + name() + "' is read by"
                            + " another replica now");
                    return;
                }
                switch (notice) {
                    case McpEventNotice.Active active -> {
                        if (active.truncated() && started[0]) {
                            gap();
                        }
                        started[0] = true;
                        checkpoint(active.cursor(), last);
                    }
                    case McpEventNotice.Event arrived -> {
                        offer(arrived.event());
                        checkpoint(arrived.event().cursor(), last);
                    }
                    case McpEventNotice.Heartbeat heartbeat -> checkpoint(heartbeat.cursor(), last);
                    case McpEventNotice.Failure failure -> LOGGER.log(Level.WARNING,
                            () -> "The upstream stream of event source '" + name()
                                    + "' reports: " + failure.error().getMessage());
                    case McpEventNotice.Terminated terminated -> throw new IllegalStateException(
                            "The upstream ended the stream of event source '" + name() + "'"
                                    + (terminated.error() == null ? ""
                                            : ": " + terminated.error().getMessage()));
                }
            }
        }
        if (received == 0 && !isStopping()) {
            throw new IllegalStateException("The upstream closed the stream of event source '"
                    + name() + "' at once");
        }
    }

    private void checkpoint(String cursor, String[] last) {
        if (cursor != null && !cursor.equals(last[0])) {
            checkpoints.write(name(), cursor);
            last[0] = cursor;
        }
    }

    private void gap() {
        LOGGER.log(Level.WARNING, () -> "The upstream of event source '" + name()
                + "' reports a gap (truncated): the events in it start no flow");
    }

    private void offer(McpEvent upstream) {
        ObjectNode document = MAPPER.createObjectNode();
        document.put(EventExpressions.EVENT_ID, upstream.eventId());
        document.put(EventExpressions.NAME, event);
        if (upstream.timestamp() != null) {
            document.put(EventExpressions.TIMESTAMP, upstream.timestamp().toString());
        }
        document.set(EventExpressions.DATA, MAPPER.valueToTree(
                upstream.data() == null ? Map.of() : upstream.data()));
        Map<String, Object> roots = new HashMap<>();
        roots.put(EventExpressions.EVENT_ID, upstream.eventId());
        roots.put(EventExpressions.NAME, event);
        roots.put(EventExpressions.TIMESTAMP,
                upstream.timestamp() == null ? null : upstream.timestamp().toString());
        roots.put(EventExpressions.DATA, document.get(EventExpressions.DATA));
        offer(document, roots);
    }
}
