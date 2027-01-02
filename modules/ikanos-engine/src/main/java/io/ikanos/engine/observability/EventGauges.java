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
package io.ikanos.engine.observability;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The backlog of the MCP Events each running capability holds, which the engine's gauges read on
 * each collection (plan item 25): parked {@code await} waits and buffered events by flow, webhook
 * subscriptions by exposed event. A capability registers its {@link Source} when its events start
 * and removes it when they stop; a source answers from a snapshot it refreshes itself, so a
 * collection never reads the store.
 */
public final class EventGauges {

    /** What one capability's events hold, each by flow or by event name. */
    public interface Source {

        /** The open waits of {@code await} steps, by flow. */
        Map<String, Long> waits();

        /** The events stateful triggers keep, pending, by flow. */
        Map<String, Long> buffered();

        /** The stored webhook subscriptions, by exposed event name. */
        Map<String, Long> subscriptions();

        /** The schedules callers created at run time that are still to run, by flow. */
        default Map<String, Long> activeSchedules() {
            return Map.of();
        }
    }

    private static final Set<Source> SOURCES = ConcurrentHashMap.newKeySet();

    private EventGauges() {
    }

    /** Adds the backlog of a capability whose events started. */
    public static void register(Source source) {
        SOURCES.add(source);
    }

    /** Removes the backlog of a capability whose events stopped. */
    public static void unregister(Source source) {
        SOURCES.remove(source);
    }

    /** The backlogs of the running capabilities. */
    public static Set<Source> sources() {
        return Set.copyOf(SOURCES);
    }
}
