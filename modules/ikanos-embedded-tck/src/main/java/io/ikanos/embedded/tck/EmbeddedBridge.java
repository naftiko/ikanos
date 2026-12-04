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
package io.ikanos.embedded.tck;

import java.util.List;
import io.ikanos.approval.ToolHints;

/**
 * What a framework bridge looks like to the conformance cases: the tools its framework shows to a
 * model, and a call as that framework's tool-calling loop would make it.
 */
public interface EmbeddedBridge {

    /** @return the names of the tools, as the framework shows them to its model */
    List<String> toolNames();

    /**
     * @param exposedName a tool name from {@link #toolNames()}
     * @return the tool's description, as the framework shows it to its model
     */
    String description(String exposedName);

    /**
     * @param exposedName a tool name from {@link #toolNames()}
     * @return the tool's {@code readOnly} and {@code destructive} hints, as the framework carries
     *     them (MCP annotations, tool metadata), which its approval gate classifies with
     *     {@link io.ikanos.approval.ToolApprovalPolicy}
     */
    ToolHints hints(String exposedName);

    /**
     * Calls a tool the way the framework's tool-calling loop does.
     *
     * @param exposedName a tool name from {@link #toolNames()}
     * @param jsonArguments the arguments the model wrote, as a JSON object
     * @return how the call ended, as the framework reports it
     */
    BridgeResult call(String exposedName, String jsonArguments);

    /** How a call ended, as the framework reports it. */
    sealed interface BridgeResult {

        /**
         * The tool returned a result.
         *
         * @param text the result the model receives
         */
        record Text(String text) implements BridgeResult {
        }

        /**
         * The tool returned an error the model receives, so it can explain or try another path.
         *
         * @param text the error the model receives
         */
        record VisibleError(String text) implements BridgeResult {
        }

        /**
         * The call failed: the framework raised an error, or handed the model only a generic
         * message.
         *
         * @param message the message of the framework's error, or the generic text the model
         *     receives
         */
        record Failure(String message) implements BridgeResult {
        }
    }
}
