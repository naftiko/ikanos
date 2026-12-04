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
package io.ikanos.engine.step;

import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * Immutable execution context provided to a {@link StepHandler}.
 */
public interface StepHandlerContext {

    /**
     * The parameters the replaced step would have received: the operation's input parameters,
     * the outputs of earlier call, script, handler and elicit steps by step name, and this step's
     * resolved 'with' values. A lookup step's output is only in {@link #stepOutputs()}, which
     * holds every earlier step's output.
     */
    Map<String, Object> inputParameters();

    /** Outputs from all previously executed steps, keyed by step name. */
    Map<String, JsonNode> stepOutputs();

    /**
     * Values from the step's 'with' block, after resolution, by key; empty when the step has
     * none. A call step's key whose value resolves to nothing is left out.
     */
    Map<String, Object> withValues();

    /** Convenience: get a specific step output by step name. */
    JsonNode stepOutput(String stepName);

    /** Convenience: get a specific input parameter. */
    Object inputParameter(String name);
}
