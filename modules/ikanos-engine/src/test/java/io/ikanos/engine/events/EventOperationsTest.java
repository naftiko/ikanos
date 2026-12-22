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
import static org.junit.jupiter.api.Assertions.assertNull;

import java.time.Instant;
import java.util.Map;

import org.junit.jupiter.api.Test;

/** The counts operators see (plan item 25), in process. */
class EventOperationsTest {

    @Test
    void outcomeShouldPreferAStartToARepeatAndARepeatToARefusal() {
        assertEquals(EventOperations.STARTED, EventsRuntime.outcome(1, 2, true, true));
        assertEquals(EventOperations.REPEATED, EventsRuntime.outcome(0, 1, true, true));
        assertEquals(EventOperations.REFUSED, EventsRuntime.outcome(0, 0, true, true));
        assertEquals(EventOperations.IGNORED, EventsRuntime.outcome(0, 0, false, false));
    }

    @Test
    void outcomeShouldBeRoutedWhenNoFlowStartedButAWaitOrRouteTookTheEvent() {
        assertEquals(EventOperations.ROUTED, EventsRuntime.outcome(0, 0, false, true));
    }

    @Test
    void receivedShouldCountByOutcomeAndKeepTheLastTime() {
        EventOperations operations = new EventOperations();
        Instant at = Instant.parse("2026-12-22T08:00:00Z");
        operations.received("registry.ship-status-changed", EventOperations.STARTED, at);
        operations.received("registry.ship-status-changed", EventOperations.STARTED, at);
        operations.received("registry.ship-status-changed", EventOperations.IGNORED,
                at.plusSeconds(5));

        var counts = operations.receivedOf("registry.ship-status-changed");

        assertEquals(2, counts.path("started").asLong());
        assertEquals(1, counts.path("ignored").asLong());
        assertEquals("2026-12-22T08:00:05Z", counts.path("lastReceivedAt").asString());
        assertEquals(0, operations.receivedOf("unknown").size());
    }

    @Test
    void backlogShouldBeWhatTheGaugesRead() {
        EventOperations operations = new EventOperations();

        operations.backlog(Map.of("voyages.follow-voyage", 3L), Map.of("(stale)", 2L),
                Map.of("shipyard.completions", 1L));

        assertEquals(Map.of("voyages.follow-voyage", 3L), operations.waits());
        assertEquals(Map.of("(stale)", 2L), operations.buffered());
        assertEquals(Map.of("shipyard.completions", 1L), operations.subscriptions());
    }

    @Test
    void originShouldKeepOnlyTheSchemeHostAndPortOfACallback() {
        assertEquals("https://hooks.example:8443",
                StoredSubscriptions.origin("https://hooks.example:8443/in?token=secret"));
        assertEquals("https://hooks.example", StoredSubscriptions.origin("https://hooks.example/a"));
        assertNull(StoredSubscriptions.origin("not a url"));
        assertNull(StoredSubscriptions.origin(null));
    }
}
