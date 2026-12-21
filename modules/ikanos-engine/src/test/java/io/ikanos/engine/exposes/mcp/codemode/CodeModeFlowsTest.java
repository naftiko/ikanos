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
package io.ikanos.engine.exposes.mcp.codemode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;

class CodeModeFlowsTest {

    private static final String FLOW = "{\"a\":1}";

    /** A clock that moves one second each time it is read. */
    private static Clock ticking() {
        return new Clock() {
            private Instant now = Instant.parse("2026-12-21T00:00:00Z");

            @Override
            public java.time.ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public synchronized Instant instant() {
                now = now.plus(Duration.ofSeconds(1));
                return now;
            }
        };
    }

    private static String hash(int i) {
        return String.format("%064x", i);
    }

    @Test
    void listShouldRankByDistinctCallersBeforeRuns() {
        CodeModeFlows flows = new CodeModeFlows(ticking());
        for (int i = 0; i < 5; i++) {
            flows.record("fleet", hash(1), FLOW, List.of("a"), "one-caller");
        }
        flows.record("fleet", hash(2), FLOW, List.of("b"), "alice");
        flows.record("fleet", hash(2), FLOW, List.of("b"), "bob");

        List<CodeModeFlows.Flow> list = flows.list();

        assertEquals(hash(2), list.get(0).hash());
        assertEquals(2, list.get(0).callers());
        assertEquals(5, list.get(1).runs());
        assertEquals(1, list.get(1).callers());
    }

    @Test
    void recordShouldKeepTheSameHashOfTwoEndpointsApart() {
        CodeModeFlows flows = new CodeModeFlows(ticking());
        flows.record("fleet", hash(1), FLOW, List.of("a"), "alice");
        flows.record("cargo", hash(1), FLOW, List.of("a"), "alice");

        assertEquals(2, flows.list().size());
    }

    @Test
    void recordShouldDropTheFlowRunLeastRecentlyWhenFull() {
        CodeModeFlows flows = new CodeModeFlows(ticking());
        for (int i = 0; i < CodeModeFlows.MAX_FLOWS; i++) {
            flows.record("fleet", hash(i), FLOW, List.of(), "alice");
        }
        // The first flow runs again, so the second is now the least recent
        flows.record("fleet", hash(0), FLOW, List.of(), "alice");
        flows.record("fleet", hash(CodeModeFlows.MAX_FLOWS), FLOW, List.of(), "alice");

        List<String> hashes = flows.list().stream().map(CodeModeFlows.Flow::hash).toList();
        assertEquals(CodeModeFlows.MAX_FLOWS, hashes.size());
        assertTrue(hashes.contains(hash(0)));
        assertFalse(hashes.contains(hash(1)));
        assertTrue(hashes.contains(hash(CodeModeFlows.MAX_FLOWS)));
    }

    @Test
    void recordShouldCountCallersUpToTheLimit() {
        CodeModeFlows flows = new CodeModeFlows(ticking());
        for (int i = 0; i < CodeModeFlows.MAX_CALLERS + 10; i++) {
            flows.record("fleet", hash(1), FLOW, List.of(), "caller-" + i);
        }

        CodeModeFlows.Flow flow = flows.list().get(0);
        assertEquals(CodeModeFlows.MAX_CALLERS, flow.callers());
        assertEquals(CodeModeFlows.MAX_CALLERS + 10, flow.runs());
    }

    @Test
    void recordShouldDropTheFlowsRunLeastRecentlyPastTheCharacterBudget() {
        CodeModeFlows flows = new CodeModeFlows(ticking());
        String big = "x".repeat(CodeModeFlows.MAX_CHARS / 2);
        flows.record("fleet", hash(1), big, List.of(), "alice");
        flows.record("fleet", hash(2), big, List.of(), "alice");
        flows.record("fleet", hash(3), FLOW, List.of(), "alice");

        List<String> hashes = flows.list().stream().map(CodeModeFlows.Flow::hash).toList();
        assertEquals(List.of(hash(2), hash(3)), hashes.stream().sorted().toList());
    }
}
