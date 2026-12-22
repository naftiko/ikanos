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

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.annotation.JsonSerialize;
import io.ikanos.spec.exposes.AuthorizationSpec;

import io.ikanos.spec.util.OperationStepListSerializer;
import io.ikanos.spec.util.OperationStepMapDeserializer;
import io.ikanos.spec.util.OperationStepSpec;
import io.ikanos.spec.util.StepOrder;

/**
 * MCP Prompt Specification Element.
 *
 * Defines an MCP prompt template with typed arguments that agents can discover and render.
 * Two source types are supported:
 * <ul>
 *   <li><b>Inline</b> ({@code template}): prompt messages declared directly in YAML with
 *       {@code {{arg}}} placeholders.</li>
 *   <li><b>File-based</b> ({@code location}): prompt content loaded from a {@code file:///} URI;
 *       the file content becomes a single {@code user} role message.</li>
 * </ul>
 *
 * <p>A third kind re-exposes a prompt of a consumed MCP server ({@code call}): its messages are
 * the upstream's, got with the caller's declared arguments.</p>
 *
 * <p>An inline or file-based prompt may declare {@code steps}, run before the messages are rendered, as a dynamic
 * resource runs its steps: each step's output is then available to the template as
 * {@code {{step-name.field}}}. Only declared {@code arguments} are rendered, and none may share a
 * step's name. An {@code elicit} step makes {@code prompts/get} ask its caller
 * for input in rounds, as {@code tools/call} does.</p>
 */
public class McpServerPromptSpec {

    private volatile String name;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private volatile String title;

    private volatile String description;

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    @JsonDeserialize(using = McpPromptArgumentMapDeserializer.class)
    private final Map<String, McpPromptArgumentSpec> arguments =
            Collections.synchronizedMap(new LinkedHashMap<>());

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private final java.util.List<McpPromptMessageSpec> template;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private volatile String location;

    private volatile String call;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private volatile AuthorizationSpec authorization;

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    @JsonDeserialize(using = OperationStepMapDeserializer.class)
    @JsonSerialize(using = OperationStepListSerializer.class)
    private final Map<String, OperationStepSpec> steps = StepOrder.newSteps();

    public McpServerPromptSpec() {
        this.template = new java.util.concurrent.CopyOnWriteArrayList<>();
    }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getTitle() { return title; }
    public void setTitle(String title) { this.title = title; }

    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }

    public Map<String, McpPromptArgumentSpec> getArguments() { return arguments; }

    public void setArguments(Map<String, McpPromptArgumentSpec> arguments) {
        if (arguments == null) return;
        synchronized (this.arguments) {
            this.arguments.clear();
            this.arguments.putAll(arguments);
        }
    }

    public java.util.List<McpPromptMessageSpec> getTemplate() { return template; }

    public String getLocation() { return location; }
    public void setLocation(String location) { this.location = location; }

    /**
     * @return the consumed MCP prompt this prompt re-exposes ({@code call:},
     *         {@code namespace.prompt}), or {@code null}: its messages are then the upstream's
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getCall() { return call; }
    public void setCall(String call) { this.call = call; }

    /**
     * @return who may get this prompt ({@code authorization}): its {@code access}, scopes or
     *         claims, or {@code null} when this level declares none
     */
    public AuthorizationSpec getAuthorization() { return authorization; }
    public void setAuthorization(AuthorizationSpec authorization) {
        this.authorization = authorization;
    }

    /** The steps run before the messages are rendered, keyed by step name; empty without. */
    public Map<String, OperationStepSpec> getSteps() { return steps; }

    public void setSteps(Map<String, OperationStepSpec> steps) {
        if (steps == null) return;
        StepOrder.requireOrdered(steps);
        synchronized (this.steps) { this.steps.clear(); this.steps.putAll(steps); }
    }

    @JsonIgnore
    public boolean isFileBased() { return location != null; }
}
