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

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import io.ikanos.durable.store.EventRecord;
import io.ikanos.spec.events.McpExposedEventSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.OperationStepSpec;
import io.ikanos.validation.EventExpressions;
import io.ikanos.validation.StepGuard;
import tools.jackson.databind.node.ObjectNode;

/**
 * An exposed MCP event that serves a consumed source with no aggregate in between (plan item
 * 13): each event of the source that passes the route's {@code when}, once per event before any
 * subscriber, is published under the exposed event's name, with the source's ID, time, data
 * and trace, for the subscribers to read through their {@link SubscriberView}. The route keeps
 * no state of its own: the event log is its only store.
 *
 * <p>Its {@code call} and {@code script} steps enrich each event once, before any subscriber,
 * under the capability's identity: they read the envelope's roots ({@code data},
 * {@code eventId}, {@code name}, {@code timestamp}) and the outputs of earlier steps, and their
 * outputs are published with the event, for the subscribers' {@code mappings} to read by step
 * name ({@code $.get-ship.vessel_name}).</p>
 */
public final class DirectRoute {

    /** Runs the enrichment steps of a route over the envelope's roots. */
    @FunctionalInterface
    public interface Enricher {

        /**
         * Runs {@code steps} with {@code parameters} and returns each step's output by name.
         *
         * @throws RuntimeException when a step fails: the event is not published
         */
        ObjectNode run(Map<String, OperationStepSpec> steps, Map<String, Object> parameters);
    }

    private final String name;
    private final String source;
    private final String when;
    private final Map<String, OperationStepSpec> steps;
    private final Enricher enricher;
    private final long evaluationLimit;

    /**
     * @param name the exposed event's name, under which its events are published
     */
    public DirectRoute(String name, McpExposedEventSpec spec, long evaluationLimit) {
        this(name, spec, null, evaluationLimit);
    }

    /**
     * @param name the exposed event's name, under which its events are published
     * @param enricher runs the route's steps; {@code null} only for a route without steps
     */
    public DirectRoute(String name, McpExposedEventSpec spec, Enricher enricher,
            long evaluationLimit) {
        this.name = Objects.requireNonNull(name, "name");
        this.source = Objects.requireNonNull(spec.getSource(), "source");
        this.when = spec.getWhen();
        this.steps = spec.getSteps();
        if (!steps.isEmpty() && enricher == null) {
            throw new IllegalArgumentException("Event '" + name + "' has enrichment steps and"
                    + " nothing to run them");
        }
        this.enricher = enricher;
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
     * What the enrichment steps read: the envelope's roots, {@code data} as plain values so that
     * templates such as {@code {{data.imo}}} reach its fields.
     */
    static Map<String, Object> roots(EventEnvelope event) {
        Map<String, Object> roots = new HashMap<>(event.guardParameters());
        roots.put(EventExpressions.DATA, IkanosMappers.json().convertValue(event.data(),
                Object.class));
        return roots;
    }

    /**
     * The enrichment steps of a route failed: the event is not published, and the delivery that
     * brought it is answered as not recorded, so the upstream sends it again.
     */
    static final class EnrichmentFailed extends IllegalStateException {

        private static final long serialVersionUID = 1L;

        EnrichmentFailed(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * The event to publish for {@code event} of the source, or empty when {@code when} drops
     * it, or when {@code event} is of another source.
     *
     * @throws IllegalStateException when the enrichment steps fail
     */
    public Optional<EventRecord> route(EventEnvelope event) {
        if (!source.equals(event.name())) {
            return Optional.empty();
        }
        if (when != null && !StepGuard.holdsAs("The when of event '" + name + "'", when,
                event.guardParameters(), evaluationLimit)) {
            return Optional.empty();
        }
        ObjectNode enrichment = null;
        if (!steps.isEmpty()) {
            try {
                enrichment = enricher.run(steps, roots(event));
            } catch (RuntimeException e) {
                // A failure to enrich, whatever its kind, is not the delivery's fault: retried
                throw new EnrichmentFailed("The steps of event '" + name + "' failed on event '"
                        + event.eventId() + "'", e);
            }
        }
        return Optional.of(new EventEnvelope(event.eventId(), name, event.timestamp(),
                event.data(), event.trace(), enrichment).toRecord());
    }
}
