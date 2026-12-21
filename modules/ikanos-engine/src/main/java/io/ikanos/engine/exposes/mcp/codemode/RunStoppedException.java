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

/**
 * A run of a submitted flow stopped by its budget, the kill switch or a size cap: a named error
 * the agent can read, never a failure of the engine.
 */
public class RunStoppedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** The flag was turned off while the flow ran. */
    public static final String DISABLED = "code-mode-disabled";
    /** The flow ran past {@code timeoutMs}. */
    public static final String TIMEOUT = "timeout";
    /** The flow executed more steps than its budget. */
    public static final String TOO_MANY_STEPS = "too-many-steps";
    /** The flow made more tool calls than {@code maxToolCalls}. */
    public static final String TOO_MANY_TOOL_CALLS = "too-many-tool-calls";
    /** One tool result was larger than {@code maxToolResultSize}. */
    public static final String TOOL_RESULT_TOO_LARGE = "tool-result-too-large";
    /** The tool results the flow held were larger than its budget. */
    public static final String TOO_MUCH_DATA = "too-much-data";
    /** The flow's mapped output was larger than {@code maxResultSize}. */
    public static final String RESULT_TOO_LARGE = "result-too-large";
    /** The caller lost the right to call a tool while the flow ran. */
    public static final String FORBIDDEN = "forbidden";

    private final String code;

    public RunStoppedException(String code, String message) {
        super(message);
        this.code = code;
    }

    /** @return the name of the limit that stopped the run */
    public String getCode() {
        return code;
    }

    /**
     * The first {@link RunStoppedException} in the cause chain of {@code error}, which the step
     * machinery may have wrapped.
     *
     * @return the exception, or {@code null} when none is in the chain
     */
    public static RunStoppedException find(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof RunStoppedException stopped) {
                return stopped;
            }
            if (current.getCause() == current) {
                break;
            }
        }
        return null;
    }
}
