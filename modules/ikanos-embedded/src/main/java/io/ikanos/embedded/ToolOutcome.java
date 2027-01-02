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
package io.ikanos.embedded;

import java.util.Objects;
import io.modelcontextprotocol.spec.McpSchema;

/**
 * How a call to an {@link EmbeddedTool} ended. A bridge maps each case to its framework: a
 * result, an error its model may read, or a failure.
 *
 * <p>Results stay MCP results rather than text: each framework serializes them the way its own
 * MCP client does, so a tool reads the same to its model in the JVM or over MCP.</p>
 */
public sealed interface ToolOutcome {

    /**
     * The tool ran and returned a result.
     *
     * @param result the MCP result, whose {@code isError} is not {@code true}
     */
    record Success(McpSchema.CallToolResult result) implements ToolOutcome {

        public Success {
            Objects.requireNonNull(result, "result");
        }
    }

    /**
     * The tool ran and returned an error its capability wrote, such as the upstream's error
     * body, or it did not run because the arguments break its input schema: safe for the model to
     * read, so it can explain, correct the arguments or try another path.
     *
     * @param result the MCP result, whose {@code isError} is {@code true}
     */
    record VisibleError(McpSchema.CallToolResult result) implements ToolOutcome {

        public VisibleError {
            Objects.requireNonNull(result, "result");
        }
    }

    /**
     * The engine failed. The exception was logged; the message names the tool only, so no
     * upstream URL, configuration or stack trace reaches a model.
     *
     * @param message {@code Tool '<name>' failed} or {@code Tool '<name>' returned no result}
     */
    record Failure(String message) implements ToolOutcome {

        public Failure {
            Objects.requireNonNull(message, "message");
        }
    }
}
