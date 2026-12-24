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
package io.ikanos.spec.consumes.mcp;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.databind.annotation.JsonDeserialize;
import io.ikanos.spec.OperationSpec;
import io.ikanos.spec.exposes.mcp.McpPromptArgumentMapDeserializer;
import io.ikanos.spec.exposes.mcp.McpPromptArgumentSpec;

/**
 * One consumed MCP prompt, keyed under {@code consumes[type=mcp].prompts} by the upstream prompt
 * name, as a consumed tool is.
 *
 * <p>Its {@code arguments} are the upstream prompt's, which {@code prompts/get} takes as strings:
 * only declared arguments are sent. Extends {@link OperationSpec} to reuse {@code name},
 * {@code description} and consumed {@code outputParameters}, evaluated against the prompt's
 * {@code messages}. The description is local, never copied from the upstream.</p>
 */
public class McpClientPromptSpec extends OperationSpec {

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    @JsonDeserialize(using = McpPromptArgumentMapDeserializer.class)
    private final Map<String, McpPromptArgumentSpec> arguments =
            Collections.synchronizedMap(new LinkedHashMap<>());

    public McpClientPromptSpec() {
        super();
    }

    /** @return the declared arguments, keyed by upstream argument name */
    public Map<String, McpPromptArgumentSpec> getArguments() {
        return arguments;
    }

    public void setArguments(Map<String, McpPromptArgumentSpec> values) {
        arguments.clear();
        if (values != null) {
            values.forEach((name, argument) -> {
                argument.setName(name);
                arguments.put(name, argument);
            });
        }
    }
}
