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
package io.ikanos.approval;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The texts are a contract with Spring AI Ikanos, whose tests assert them: a change here changes
 * what models and operators read in every framework.
 */
class ToolApprovalMessagesTest {

    @Test
    void deniedShouldPrefixTheReviewerReason() {
        assertEquals("Denied: needs a change ticket",
                ToolApprovalMessages.denied("needs a change ticket"));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   "})
    void deniedShouldGiveDefaultReasonWhenReviewerGivesNone(String reason) {
        assertEquals("Denied: the tool call was not approved", ToolApprovalMessages.denied(reason));
    }

    @Test
    void deniedShouldReadAsDisabledWhenDestructiveToolsAreDisabled() {
        assertEquals("Denied: destructive tools are disabled in this deployment",
                ToolApprovalMessages.denied(ToolApprovalMessages.DENY_DESTRUCTIVE_REASON));
    }

    @Test
    void missingHandlerShouldNameTheGatedToolsAndTheMcpRule() {
        assertEquals("No tool approval handler for tools that may be destructive: [delete-ship, "
                + "dock-ship]. MCP treats a tool as destructive unless it is annotated "
                + "readOnlyHint=true or destructiveHint=false.",
                ToolApprovalMessages.missingHandler(List.of("delete-ship", "dock-ship")));
    }
}
