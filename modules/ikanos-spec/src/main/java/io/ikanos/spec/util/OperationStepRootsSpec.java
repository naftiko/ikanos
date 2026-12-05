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
 * A {@code roots} step: asks the caller of the current invocation for its roots, the
 * directories or files it exposes, and continues with them as the step's output,
 * {@code {roots: [{uri, name}]}}.
 *
 * <p>Over MCP it becomes a {@code roots/list} input request, sent only to a client that declares
 * the {@code roots} capability; otherwise the request is answered with {@code -32021}.</p>
 */
public class OperationStepRootsSpec extends OperationStepSpec
        implements OperationStepInputRequestSpec {

    private volatile String requestKey;

    public OperationStepRootsSpec() {
        this(null);
    }

    public OperationStepRootsSpec(String name) {
        super("roots", name);
    }

    @Override
    public String getRequestKey() {
        return requestKey;
    }

    public void setRequestKey(String requestKey) {
        this.requestKey = requestKey;
    }
}
