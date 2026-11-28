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

/**
 * Decides which tools an approval gate reviews before they run.
 *
 * <p>A tool needs approval when it may be destructive under the MCP defaults (see
 * {@link ToolHints#mayBeDestructive()}): every tool does, unless its author declared it read-only
 * or not destructive. A tool whose hints are unknown needs approval too.</p>
 *
 * <p>Hints are authored with the tool. The policy enforces the declared classification and never
 * infers one; the MCP specification also warns against trusting hints from untrusted servers.</p>
 */
public final class ToolApprovalPolicy {

    private ToolApprovalPolicy() {
    }

    /**
     * Whether a tool with these hints needs approval before it runs.
     *
     * @param hints the tool's hints, or {@code null} when it carries none
     * @return {@code false} only for a tool declared read-only or not destructive
     */
    public static boolean requiresApproval(ToolHints hints) {
        return hints == null || hints.mayBeDestructive();
    }
}
