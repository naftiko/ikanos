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
package io.ikanos.spec.util;

/**
 * A step that asks the caller of the current invocation for something and continues with the
 * answer as its output: {@code elicit} (input from the user), {@code sample} (a completion from
 * the client's model) and {@code roots} (the client's roots). Over MCP each becomes one input
 * request of an {@code InputRequiredResult}, asked and answered under the step's key.
 */
public interface OperationStepInputRequestSpec {

    /** The step's name. */
    String getName();

    /**
     * The key of the step's input request, as the caller sees it in {@code inputRequests} and
     * answers under it in {@code inputResponses}; {@code null} for the default, the step's path
     * ({@code steps/<name>}, under the path of the steps calling its flow). Unique among the
     * input requests one exposed entry can make, at any depth.
     */
    String getRequestKey();
}
