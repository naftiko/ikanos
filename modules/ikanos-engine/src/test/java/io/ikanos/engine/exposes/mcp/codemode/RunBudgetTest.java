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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;

/** The budget of one run, the kill switch and the secret scrubber of code mode. */
class RunBudgetTest {

    private static RunBudget budget(CodeModeFlag flag, AtomicLong clock) {
        return new RunBudget(3, 2, 100, 1_000, flag, clock::get);
    }

    @Test
    void beforeStepShouldStopTheRunWhenItPassesTheStepLimit() {
        RunBudget budget = budget(CodeModeFlag.on(), new AtomicLong());
        budget.beforeStep("a");
        budget.beforeStep("b");
        budget.beforeStep("c");
        RunStoppedException e = assertThrows(RunStoppedException.class,
                () -> budget.beforeStep("d"));
        assertEquals(RunStoppedException.TOO_MANY_STEPS, e.getCode());
    }

    @Test
    void beforeToolCallShouldStopTheRunWhenItPassesTheToolCallLimit() {
        RunBudget budget = budget(CodeModeFlag.on(), new AtomicLong());
        budget.beforeToolCall("a", "t");
        budget.beforeToolCall("b", "t");
        assertEquals(RunStoppedException.TOO_MANY_TOOL_CALLS, assertThrows(
                RunStoppedException.class, () -> budget.beforeToolCall("c", "t")).getCode());
    }

    @Test
    void beforeStepShouldStopTheRunWhenItRunsOutOfTime() {
        AtomicLong clock = new AtomicLong();
        RunBudget budget = budget(CodeModeFlag.on(), clock);
        clock.set(2_000_000_000L);
        assertEquals(RunStoppedException.TIMEOUT, assertThrows(RunStoppedException.class,
                () -> budget.beforeStep("a")).getCode());
    }

    @Test
    void beforeStepShouldStopTheRunWhenTheKillSwitchWasTurnedEvenIfTurnedBackOn() {
        CodeModeFlag flag = CodeModeFlag.on();
        RunBudget budget = budget(flag, new AtomicLong());
        flag.set(false, "test");
        flag.set(true, "test");
        assertEquals(RunStoppedException.DISABLED, assertThrows(RunStoppedException.class,
                () -> budget.beforeStep("a")).getCode());
        // A run started after it goes on
        assertDoesNotThrow(() -> budget(flag, new AtomicLong()).beforeStep("a"));
    }

    @Test
    void chargeToolResultShouldStopTheRunWhenOneResultOrAllOfThemAreTooLarge() {
        RunBudget budget = budget(CodeModeFlag.on(), new AtomicLong());
        assertEquals(RunStoppedException.TOOL_RESULT_TOO_LARGE, assertThrows(
                RunStoppedException.class, () -> budget.chargeToolResult("a", "t", 101))
                .getCode());
        RunBudget held = budget(CodeModeFlag.on(), new AtomicLong());
        for (int i = 0; i < RunBudget.HELD_RESULTS_FACTOR; i++) {
            held.chargeToolResult("a", "t", 100);
        }
        assertEquals(RunStoppedException.TOO_MUCH_DATA, assertThrows(RunStoppedException.class,
                () -> held.chargeToolResult("a", "t", 1)).getCode());
    }

    @Test
    void scrubShouldRemoveBindingValuesAndKnownTokensWhenTheyAppearInAResult() {
        SecretScrubber scrubber = SecretScrubber.ofBindings(Map.of("TOKEN", "s3cr3t-value-1234",
                "SHORT", "abc", "PORT", 8080));
        JsonNode result = IkanosMappers.json().readTree("""
                {"note": "key s3cr3t-value-1234 and Bearer abcdefghijklmnop",
                 "s3cr3t-value-1234": ["sk-ABCDEFGHIJKLMNOPQRSTUV", "abc"]}""");
        String scrubbed = scrubber.scrub(result).toString();
        assertFalse(scrubbed.contains("s3cr3t-value-1234"), scrubbed);
        assertFalse(scrubbed.contains("abcdefghijklmnop"), scrubbed);
        assertFalse(scrubbed.contains("sk-ABCDEF"), scrubbed);
        assertTrue(scrubbed.contains("\"abc\""), scrubbed);
    }

    @Test
    void scrubShouldKeepTextWhenItHoldsNoSecret() {
        SecretScrubber scrubber = new SecretScrubber(List.of("password-123456"));
        assertEquals("ships: 2", scrubber.scrub("ships: 2"));
    }
}
