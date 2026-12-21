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

import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.restlet.ext.mcp.McpEvent;
import org.restlet.ext.mcp.McpEventContext;
import org.restlet.ext.mcp.McpEventErrors;
import org.restlet.ext.mcp.McpEventPage;
import org.restlet.ext.mcp.McpEventSource;
import org.restlet.ext.mcp.McpEventType;

import io.ikanos.durable.store.EventLog;
import io.ikanos.durable.store.LoggedEvent;
import io.ikanos.spec.util.IkanosMappers;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.node.ObjectNode;

/**
 * The events an exposed MCP adapter serves, read from the event log (plan items 35 and 7):
 * Restlet's Events extension answers {@code events/poll} from it, and feeds the streams and
 * webhook subscriptions of the adapter from it too.
 *
 * <p>The cursor is the log's sequence, prefixed with the log's epoch: {@value #DURABLE} for a
 * log in a durable store, which survives a restart, and a random word for the in-memory log of
 * {@code none} or {@code memory}, which starts again empty with each process. A cursor of
 * another epoch, one that does not parse, or one beyond the log's head, is read from the start
 * of the log, as a truncated page.</p>
 *
 * <p>Each event is read under its log name, then given to the subscriber through its
 * {@link SubscriberView}: an event its {@code filter} leaves out, or that its {@code mappings}
 * cannot shape, still moves the cursor.</p>
 */
public final class EventLogSource implements McpEventSource {

    /** The epoch of a durable log's cursors. */
    static final String DURABLE = "d";

    private static final Logger LOGGER = Logger.getLogger(EventLogSource.class.getName());
    private static final SecureRandom RANDOM = new SecureRandom();

    private final EventLog log;
    private final String epoch;
    private final Map<String, ServedEvent> events = new LinkedHashMap<>();

    /**
     * @param durable whether the log survives a restart
     */
    public EventLogSource(EventLog log, boolean durable, List<ServedEvent> served) {
        this.log = log;
        byte[] random = new byte[6];
        RANDOM.nextBytes(random);
        this.epoch = durable ? DURABLE : "m" + HexFormat.of().formatHex(random);
        served.forEach(event -> events.put(event.name(), event));
    }

    @Override
    public Mono<McpEventPage> check(McpEventType type, Map<String, Object> arguments,
            String cursor, int limit, McpEventContext context) {
        return Mono.fromCallable(() -> read(type.name(), arguments, cursor, limit,
                context.notBefore())).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * Reads a page of the events {@code name} serves after {@code cursor}, for a subscriber
     * with {@code arguments}.
     */
    McpEventPage read(String name, Map<String, Object> arguments, String cursor, int limit,
            Instant notBefore) {
        ServedEvent served = events.get(name);
        if (served == null) {
            throw McpEventErrors.unknownEvent(name);
        }
        if (cursor == null) {
            // From now: no events, the current position
            return McpEventPage.at(format(log.head()));
        }
        Long position = parse(cursor);
        boolean truncated = false;
        if (position == null || position > log.head()) {
            position = 0L;
            truncated = true;
        }
        EventLog.Page page = log.read(Set.of(served.logName()), position, limit);
        Map<String, Object> args = served.arguments(arguments);
        List<McpEvent> found = new ArrayList<>();
        for (LoggedEvent logged : page.events()) {
            event(served, logged, args, notBefore).ifPresent(found::add);
        }
        McpEventPage result = McpEventPage.of(found, format(page.cursor()));
        if (truncated) {
            // Read from the start of the log: the client resumes after the gap from there
            result = result.asTruncatedFrom(format(position));
        } else if (page.truncated()) {
            result = result.asTruncated();
        }
        return page.hasMore() ? result.withMore() : result;
    }

    private Optional<McpEvent> event(ServedEvent served, LoggedEvent logged,
            Map<String, Object> args, Instant notBefore) {
        EventEnvelope envelope;
        try {
            envelope = EventEnvelope.of(logged);
        } catch (RuntimeException e) {
            LOGGER.log(Level.WARNING, "Event '" + logged.event().eventId() + "' of '"
                    + logged.event().name() + "' could not be read; it is not served", e);
            return Optional.empty();
        }
        if (notBefore != null && envelope.timestamp().isBefore(notBefore)) {
            return Optional.empty();
        }
        Optional<ObjectNode> data;
        try {
            data = served.view().data(envelope, args);
        } catch (RuntimeException e) {
            // The message names the field, never the value
            LOGGER.log(Level.WARNING, () -> "Event '" + envelope.eventId() + "' of '"
                    + served.name() + "' does not fit a subscriber's shape: " + e.getMessage());
            return Optional.empty();
        }
        return data.map(values -> new McpEvent(envelope.eventId(), envelope.timestamp(),
                IkanosMappers.json().convertValue(values, Map.class), null,
                format(logged.sequence())));
    }

    /** A cursor of this log at {@code sequence}. */
    String format(long sequence) {
        return epoch + "." + sequence;
    }

    /** The sequence of a cursor of this log, or {@code null} for any other cursor. */
    Long parse(String cursor) {
        int dot = cursor.lastIndexOf('.');
        if (dot <= 0 || !cursor.substring(0, dot).equals(epoch)) {
            return null;
        }
        try {
            long sequence = Long.parseLong(cursor.substring(dot + 1));
            return sequence < 0 ? null : sequence;
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
