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

import java.util.List;
import java.util.Map;
import java.util.Objects;
import io.ikanos.approval.ToolHints;
import io.ikanos.engine.exposes.mcp.McpServerAdapter;
import io.ikanos.spec.exposes.AuthorizationSpec;
import io.modelcontextprotocol.spec.McpSchema;

/**
 * One MCP tool of a capability, callable in the current JVM.
 *
 * <p>The tool keeps two names: the one its capability declares, which the engine is always called
 * with, and the one a framework shows to its model ({@link #exposedName()}), possibly prefixed to
 * keep tools of several capabilities apart.</p>
 *
 * <p>{@link #call} checks the arguments against the tool's input schema, as an MCP endpoint does
 * before {@code tools/call}, but no access rule: the application calling it is the trust boundary.
 * In particular the tool's {@code authorization} requirement ({@link #authorization()}) is not
 * checked; a bridge that serves callers of different rights checks it before calling.</p>
 */
public final class EmbeddedTool {

    private static final System.Logger LOGGER = System.getLogger(EmbeddedTool.class.getName());

    private final String namespace;
    private final McpSchema.Tool mcpTool;
    private final String exposedName;
    private final ToolInvoker invoker;
    private final AuthorizationSpec authorization;

    /**
     * Binds a tool to the invoker that runs it. The catalog creates tools; bridges create them
     * directly only to test with a stub invoker.
     *
     * @param namespace the namespace of the MCP exposes block that declares the tool
     * @param mcpTool the tool as the capability advertises it
     * @param exposedName the name shown to the model
     * @param invoker runs the tool
     */
    public EmbeddedTool(String namespace, McpSchema.Tool mcpTool, String exposedName,
            ToolInvoker invoker) {
        this(namespace, mcpTool, exposedName, invoker, null);
    }

    /**
     * Binds a tool to the invoker that runs it, with the authorization its MCP endpoint requires.
     *
     * @param namespace the namespace of the MCP exposes block that declares the tool
     * @param mcpTool the tool as the capability advertises it
     * @param exposedName the name shown to the model
     * @param invoker runs the tool
     * @param authorization the requirement {@code tools/call} checks for this tool, or
     *     {@code null} for none
     */
    public EmbeddedTool(String namespace, McpSchema.Tool mcpTool, String exposedName,
            ToolInvoker invoker, AuthorizationSpec authorization) {
        this.authorization = authorization;
        this.namespace = Objects.requireNonNull(namespace, "namespace");
        this.mcpTool = Objects.requireNonNull(mcpTool, "mcpTool");
        this.exposedName = Objects.requireNonNull(exposedName, "exposedName");
        this.invoker = Objects.requireNonNull(invoker, "invoker");
        if (exposedName.isBlank()) {
            throw new IllegalArgumentException("exposedName must not be blank");
        }
    }

    /** @return the namespace of the MCP exposes block that declares the tool */
    public String namespace() {
        return namespace;
    }

    /** @return the tool's name in its capability, which the engine is called with */
    public String name() {
        return mcpTool.name();
    }

    /** @return the name shown to the model */
    public String exposedName() {
        return exposedName;
    }

    /**
     * @return the tool as its capability advertises it over MCP: description, input schema and
     *     annotations, from which each framework builds its own tool definition
     */
    public McpSchema.Tool mcpTool() {
        return mcpTool;
    }

    /**
     * @return the authorization the tool's MCP endpoint requires of a caller before
     *     {@code tools/call} (the tool's own, else its exposes block's), or {@code null} for none;
     *     {@link #call} does not check it
     */
    public AuthorizationSpec authorization() {
        return authorization;
    }

    /** @return the tool's {@code readOnly} and {@code destructive} hints, as authored */
    public ToolHints hints() {
        McpSchema.ToolAnnotations annotations = mcpTool.annotations();
        return annotations == null ? ToolHints.NONE
                : new ToolHints(annotations.readOnlyHint(), annotations.destructiveHint());
    }

    /**
     * Runs the tool. Never throws for an engine failure: the exception is logged with the tool's
     * name and replaced by a {@link ToolOutcome.Failure} that names the tool only.
     *
     * <p>Arguments that break the tool's input schema get the answer of a direct
     * {@code tools/call}, a {@link ToolOutcome.VisibleError} that says why, and the tool does not
     * run. A {@code null} for an optional input counts as left out.</p>
     *
     * @param arguments the tool's arguments; {@code null} for none
     * @return how the call ended
     */
    public ToolOutcome call(Map<String, Object> arguments) {
        McpSchema.CallToolResult result;
        try {
            Map<String, Object> given = arguments == null ? Map.of() : arguments;
            // A tool built by hand, as in a bridge's own tests, may have no input schema
            if (mcpTool.inputSchema() != null) {
                given = McpServerAdapter.withoutOptionalNulls(mcpTool, given);
                String refusal = McpServerAdapter.argumentsRefusal(mcpTool, given);
                if (refusal != null) {
                    return new ToolOutcome.VisibleError(new McpSchema.CallToolResult(
                            List.of(McpSchema.TextContent.builder(refusal).build()), true, null,
                            null));
                }
            }
            result = invoker.invoke(name(), given);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return fail(e);
        } catch (Exception e) {
            return fail(e);
        }
        if (result == null) {
            LOGGER.log(System.Logger.Level.WARNING,
                    "Ikanos tool '" + name() + "' returned no result");
            return new ToolOutcome.Failure("Tool '" + name() + "' returned no result");
        }
        if (Boolean.TRUE.equals(result.isError())) {
            return new ToolOutcome.VisibleError(result);
        }
        return new ToolOutcome.Success(result);
    }

    private ToolOutcome fail(Exception e) {
        LOGGER.log(System.Logger.Level.WARNING, "Ikanos tool '" + name() + "' failed", e);
        return new ToolOutcome.Failure("Tool '" + name() + "' failed");
    }

    @Override
    public String toString() {
        return "EmbeddedTool[" + exposedName + " -> " + namespace + "/" + name() + "]";
    }
}
