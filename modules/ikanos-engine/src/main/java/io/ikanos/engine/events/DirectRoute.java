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

import java.util.Objects;
import java.util.Optional;

import io.ikanos.durable.store.EventRecord;
import io.ikanos.spec.events.McpExposedEventSpec;
import io.ikanos.validation.StepGuard;

/**
 * An exposed MCP event that serves a consumed source with no aggregate in between (plan item
 * 13): each event of the source that passes the route's {@code when}, once per event before any
 * subscriber, is published under the exposed event's name, with the source's ID, time, data
 * and trace, for the subscribers to read through their {@link SubscriberView}. The route keeps
 * no state of its own: the event log is its only store.
 */
public final class DirectRoute {

    private final String name;
    private final String source;
    private final String when;
    private final long evaluationLimit;

    /**
     * @param name the exposed event's name, under which its events are published
     */
    public DirectRoute(String name, McpExposedEventSpec spec, long evaluationLimit) {
        this.name = Objects.requireNonNull(name, "name");
        this.source = Objects.requireNonNull(spec.getSource(), "source");
        this.when = spec.getWhen();
        this.evaluationLimit = evaluationLimit;
    }

    /** The exposed event's name. */
    public String name() {
        return name;
    }

    /** The consumed source it serves, as {@code namespace.source}. */
    public String source() {
        return source;
    }

    /**
     * The event to publish for {@code event} of the source, or empty when {@code when} drops
     * it, or when {@code event} is of another source.
     */
    public Optional<EventRecord> route(EventEnvelope event) {
        if (!source.equals(event.name())) {
            return Optional.empty();
        }
        if (when != null && !StepGuard.holdsAs("The when of event '" + name + "'", when,
                event.guardParameters(), evaluationLimit)) {
            return Optional.empty();
        }
        return Optional.of(new EventEnvelope(event.eventId(), name, event.timestamp(),
                event.data(), event.trace()).toRecord());
    }
}
