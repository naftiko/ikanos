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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SubmittedFlowRunnerTest {

    @Test
    void runFailedExceptionShouldNameTheLimitOfCodeModeWhenAGuardPassesIt() {
        IllegalArgumentException cause = new IllegalArgumentException("Guard 'x' evaluated more"
                + " than 10000 sub-expressions and items, "
                + SubmittedFlowRunner.RunFailedException.GUARD_LIMIT_SETTING + ": make it cheaper");
        String message = SubmittedFlowRunner.RunFailedException.of(
                new IllegalStateException("step failed", cause), Map.of()).getMessage();
        assertFalse(message.contains("management.guards"), message);
        assertTrue(message.contains("the limit of code mode"), message);
    }
}
