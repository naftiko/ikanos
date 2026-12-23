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

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import io.ikanos.engine.exposes.CallerClaims;
import io.ikanos.engine.exposes.mcp.McpServerAdapter;
import io.ikanos.engine.exposes.mcp.codemode.CodeMode;
import io.ikanos.engine.exposes.mcp.codemode.CodeModeFlag;
import io.ikanos.engine.exposes.mcp.codemode.SubmittedFlowToolInvoker;
import io.ikanos.engine.exposes.mcp.search.ToolSearchProviders;
import io.ikanos.engine.util.JsonPathLimits;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.exposes.mcp.McpServerToolSpec;
import io.ikanos.spec.exposes.mcp.McpToolHintsSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.exposes.AuthorizationSpec;
import io.modelcontextprotocol.spec.McpSchema;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Declarative code mode in the harness's own process (experimental, #1467): the
 * {@code search-tools}, {@code get-schema} and {@code run-flow} meta-tools over the tools of an
 * {@link EmbeddedToolCatalog}, with no MCP server and no port.
 *
 * <p>The model finds tools with {@code search-tools}, reads their schemas with
 * {@code get-schema}, and submits a short Ikanos flow to {@code run-flow}: the engine validates it
 * as untrusted input, runs it over the catalog's tools as the {@link Builder#caller caller}, and
 * returns only its mapped result. The validator, the runner, the limits and the scrubbing are the
 * server's. A flow that calls a tool needing approval, or moves data from a source tool to a sink
 * tool, runs only once the harness's {@link Builder#approvals approval callback} approves it;
 * without a callback, such a flow is refused. There is no control port: building an instance
 * turns code mode on, and {@link #close()} is the kill switch, which also stops the flows in
 * progress before their next step.</p>
 *
 * <pre>{@code
 * EmbeddedCodeMode codeMode = EmbeddedCodeMode.builder()
 *     .catalog(catalog)
 *     .limits(CodeModeLimits.defaults())
 *     .approvals(request -> ui.confirm(request))
 *     .caller(claims)
 *     .build();
 * List<EmbeddedTool> metaTools = codeMode.tools();   // search-tools, get-schema, run-flow
 * }</pre>
 *
 * <p>It needs the {@code ikanos-tool-search} module on the classpath, for {@code search-tools}.</p>
 */
public final class EmbeddedCodeMode implements AutoCloseable {

    /** The namespace of the meta-tools, and of the endpoint they serve. */
    public static final String NAMESPACE = "code-mode";

    private static final ObjectMapper JSON = IkanosMappers.json();

    private final CodeMode codeMode;
    private final CodeModeFlag flag;
    private final List<EmbeddedTool> tools;

    private EmbeddedCodeMode(Builder builder) {
        this.flag = CodeModeFlag.on();
        this.codeMode = CodeMode.embedded(endpoint(builder.catalog, builder.limits), flag,
                builder.approver);
        this.tools = toolsAs(builder.claims);
    }

    /** @return a builder */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * @return the meta-tools, {@code search-tools}, {@code get-schema} and {@code run-flow}, for
     *         a framework to show its model in place of, or beside, the catalog's tools
     */
    public List<EmbeddedTool> tools() {
        return tools;
    }

    /**
     * The meta-tools for one caller of an application that serves several, over the same
     * code mode: its limits per caller ({@code maxRunsInProgress}, {@code maxRunsPerHour}) key on
     * each caller's {@code sub}, and {@link #close()} stops them all.
     *
     * @param claims the identity flows run as, as {@link Builder#caller} takes it
     * @return the meta-tools, {@code search-tools}, {@code get-schema} and {@code run-flow}
     * @throws IllegalArgumentException when the claims carry no {@code sub}
     */
    public List<EmbeddedTool> tools(Map<String, Object> claims) {
        return toolsAs(copy(claims));
    }

    /**
     * A copy without the claims whose value is null, which carry nothing and which
     * {@link Map#copyOf}, as the caller root copies them, refuses.
     */
    static Map<String, Object> copy(Map<String, Object> claims) {
        if (claims == null) {
            return null;
        }
        Map<String, Object> copy = new LinkedHashMap<>();
        claims.forEach((name, value) -> {
            if (value != null) {
                copy.put(name, value);
            }
        });
        return Collections.unmodifiableMap(copy);
    }

    List<EmbeddedTool> toolsAs(Map<String, Object> claims) {
        Map<String, Object> caller = claims != null ? CallerClaims.of(claims) : null;
        Object subject = claims != null ? claims.get("sub") : null;
        if (claims != null && (subject == null || subject.toString().isBlank())) {
            // Callers without a subject would share one bucket of limits
            throw new IllegalArgumentException("The caller's claims must carry a 'sub'");
        }
        // A prefix keeps a subject named like the claimless caller out of its limits
        String principal = subject != null ? "sub:" + subject : "embedded";
        List<EmbeddedTool> metaTools = new ArrayList<>();
        for (McpSchema.Tool tool : codeMode.metaTools()) {
            metaTools.add(new EmbeddedTool(NAMESPACE, tool, tool.name(),
                    (name, arguments) -> call(caller, principal, name, arguments)));
        }
        return List.copyOf(metaTools);
    }

    /** @return the flag this code mode runs under, which records no run: no port can read it */
    CodeModeFlag flag() {
        return flag;
    }

    /** @return whether code mode still accepts calls: until {@link #close()} */
    public boolean isOpen() {
        return flag.isEnabled();
    }

    /**
     * Turns code mode off: every later call of a meta-tool is refused, and a flow in progress
     * stops before its next step.
     */
    @Override
    public void close() {
        flag.set(false, "the embedding application");
    }

    /** Calls a meta-tool, as the caller. */
    McpSchema.CallToolResult call(Map<String, Object> caller, String principal,
            String toolName, Map<String, Object> arguments) {
        ObjectNode params = JSON.createObjectNode();
        params.set("arguments", JSON.valueToTree(arguments));
        // Never anonymous: the harness is the caller, as when it calls a tool of the catalog
        CodeMode.Answer answer = CallerClaims.runAs(caller, false,
                () -> codeMode.call(toolName, params, principal, state -> {
                    throw new IllegalArgumentException("Embedded code mode takes no requestState");
                }, (bound, expiresAt) -> {
                    throw new IllegalStateException("Embedded code mode seals no requestState");
                }, true));
        ObjectNode result = answer.result();
        result.remove("resultType");
        return JSON.treeToValue(result, McpSchema.CallToolResult.class);
    }

    /**
     * The tools of the catalog, under the names the catalog shows, with what code mode reads of
     * each from the MCP adapter that declares it.
     */
    static CodeMode.Endpoint endpoint(EmbeddedToolCatalog catalog, CodeModeLimits limits) {
        McpServerSpec server = new McpServerSpec();
        server.setNamespace(NAMESPACE);
        server.setDescription("The tools of the embedded capabilities");
        server.setCodeMode(limits.toSpec());

        Map<McpServerAdapter, CodeMode.Endpoint> sources = new IdentityHashMap<>();
        List<McpSchema.Tool> tools = new ArrayList<>();
        Map<String, McpServerToolSpec> specs = new LinkedHashMap<>();
        Map<McpServerToolSpec, McpToolHintsSpec> hints = new IdentityHashMap<>();
        Map<String, Boolean> excluded = new LinkedHashMap<>();
        Map<String, AuthorizationSpec> requirements = new LinkedHashMap<>();
        Map<String, SubmittedFlowToolInvoker> invokers = new LinkedHashMap<>();
        Map<String, Object> bindings = new LinkedHashMap<>();
        for (EmbeddedTool tool : catalog.tools()) {
            McpServerAdapter adapter = catalog.adapterOf(tool.exposedName());
            if (adapter == null) {
                continue;
            }
            CodeMode.Endpoint source = sources.computeIfAbsent(adapter,
                    McpServerAdapter::codeModeEndpoint);
            String name = tool.name();
            McpServerToolSpec spec = source.toolSpec().apply(name);
            if (spec == null) {
                continue;
            }
            McpSchema.Tool mcp = tool.mcpTool();
            tools.add(new McpSchema.Tool(tool.exposedName(), mcp.title(), mcp.description(),
                    mcp.inputSchema(), mcp.outputSchema(), mcp.annotations(), mcp.meta(),
                    mcp.icons()));
            specs.put(tool.exposedName(), spec);
            hints.put(spec, source.hints().apply(spec));
            excluded.put(tool.exposedName(), source.excluded().test(name));
            requirements.put(tool.exposedName(), source.toolRequirement().apply(name));
            SubmittedFlowToolInvoker invoker = source.invoker();
            invokers.put(tool.exposedName(), (exposed, arguments) -> invoker.call(name,
                    arguments));
        }
        // Every capability's values, even under one name: the scrubber removes values. The
        // engine's JSONPath limits are the lowest of the capabilities whose tools a flow calls
        int index = 0;
        JsonPathLimits jsonPathLimits = JsonPathLimits.DEFAULT;
        for (CodeMode.Endpoint source : sources.values()) {
            jsonPathLimits = jsonPathLimits.within(source.jsonPathLimits());
            if (source.bindings() != null) {
                for (Map.Entry<String, Object> binding : source.bindings().entrySet()) {
                    bindings.put(index + "/" + binding.getKey(), binding.getValue());
                }
            }
            index++;
        }
        return new CodeMode.Endpoint(NAMESPACE, server, List.copyOf(tools), specs::get,
                hints::get, name -> !Boolean.FALSE.equals(excluded.get(name)),
                requirements::get, (name, arguments) -> {
                    SubmittedFlowToolInvoker invoker = invokers.get(name);
                    if (invoker == null) {
                        throw new IllegalArgumentException("Unknown tool: " + name);
                    }
                    return invoker.call(name, arguments);
                }, bindings, ToolSearchProviders.find(), jsonPathLimits);
    }

    /** Builds an {@link EmbeddedCodeMode}. */
    public static final class Builder {

        private EmbeddedToolCatalog catalog;
        private CodeModeLimits limits = CodeModeLimits.defaults();
        private CodeMode.Approver approver;
        private Map<String, Object> claims;

        private Builder() {
        }

        /**
         * @param catalog the tools a flow may call: those of the catalog that may not ask for
         *        input, run as a task, take a file or be app-only, and whose
         *        {@code codeMode.callable} is not {@code false}
         * @return this builder
         */
        public Builder catalog(EmbeddedToolCatalog catalog) {
            this.catalog = Objects.requireNonNull(catalog, "catalog");
            return this;
        }

        /**
         * @param limits what a flow may declare and a run may spend; the defaults of
         *        {@code codeMode} when not set
         * @return this builder
         */
        public Builder limits(CodeModeLimits limits) {
            this.limits = Objects.requireNonNull(limits, "limits");
            return this;
        }

        /**
         * @param approver asks the harness's user to approve a flow before any of its tools
         *        runs; without one, a flow that needs approval is refused
         * @return this builder
         */
        public Builder approvals(CodeMode.Approver approver) {
            this.approver = approver;
            return this;
        }

        /**
         * @param claims the identity flows run as: each tool's {@code authorization} is checked
         *        against these claims, and {@code sub} keys the per-caller limits; without them,
         *        flows run without a caller, and every tool whose
         *        {@code authorization} requires one ({@code access: authenticated}, scopes or
         *        claims) is refused, as {@link io.ikanos.engine.exposes.AccessControl#check}
         *        refuses it; {@code access: anonymous} is met. The caller
         *        of {@link EmbeddedCodeMode#tools()}; {@link EmbeddedCodeMode#tools(Map)} gives
         *        the meta-tools of another caller. Claims must carry a {@code sub}: a build
         *        without one fails with {@link IllegalArgumentException}. A claim whose value
         *        is {@code null} is left out
         * @return this builder
         */
        public Builder caller(Map<String, Object> claims) {
            this.claims = copy(claims);
            return this;
        }

        /**
         * @return code mode, on
         * @throws IllegalStateException when no catalog is set
         * @throws IllegalArgumentException when no tool search provider is installed, the
         *         caller's claims carry no {@code sub}, or a meta-tool takes the name of a tool
         *         of the catalog
         */
        public EmbeddedCodeMode build() {
            if (catalog == null) {
                throw new IllegalStateException("Embedded code mode needs a catalog");
            }
            return new EmbeddedCodeMode(this);
        }
    }
}
