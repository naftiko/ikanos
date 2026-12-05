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
package io.ikanos.spec.exposes.mcp;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Completion values of an MCP prompt argument or resource-template variable, served by
 * {@code completion/complete}.
 *
 * <p>The values are suggestions, not constraints: a client may still send any other value. The
 * server returns the values that start with what the client has typed so far, in the declared
 * order.</p>
 */
public class McpCompletionSpec {

    private final List<String> values = new CopyOnWriteArrayList<>();

    public McpCompletionSpec() {}

    public McpCompletionSpec(List<String> values) {
        setValues(values);
    }

    public List<String> getValues() {
        return values;
    }

    public void setValues(List<String> values) {
        this.values.clear();
        if (values != null) {
            this.values.addAll(values);
        }
    }
}
