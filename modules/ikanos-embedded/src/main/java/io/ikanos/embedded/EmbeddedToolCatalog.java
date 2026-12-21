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
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.ServerAdapter;
import io.ikanos.engine.exposes.mcp.McpAppsMetadata;
import io.ikanos.engine.exposes.mcp.McpServerAdapter;
import io.modelcontextprotocol.spec.McpSchema;

/**
 * The MCP tools of a set of capabilities, under the names a framework shows to its model.
 *
 * <p>Only {@code type: mcp} exposes contribute tools, and not every tool of those: a tool whose
 * {@code ui.visibility} leaves out {@code model} (an MCP Apps app-only tool) is not in the catalog,
 * because MCP Apps forbids showing it to the model and no app runs in the JVM. Building fails fast
 * when two tools would be shown under the same name, or when a namespace to expose matches no MCP
 * exposes block, so a misconfiguration surfaces at startup rather than as a tool the model never
 * sees. The adapters are only read: none is started, and no port is bound.</p>
 */
public final class EmbeddedToolCatalog {

    private final List<EmbeddedTool> tools;
    private final Map<String, EmbeddedTool> byName;
    private final Map<String, McpServerAdapter> adapters;

    private EmbeddedToolCatalog(Map<String, EmbeddedTool> byName,
            Map<String, McpServerAdapter> adapters) {
        this.byName = Map.copyOf(byName);
        this.tools = List.copyOf(byName.values());
        this.adapters = Map.copyOf(adapters);
    }

    /**
     * @param exposedName a name shown to the model
     * @return the MCP adapter that declares the tool, which embedded code mode reads
     */
    McpServerAdapter adapterOf(String exposedName) {
        return adapters.get(exposedName);
    }

    /** @return the tools, in capability and declaration order */
    public List<EmbeddedTool> tools() {
        return tools;
    }

    /**
     * @param exposedName a name shown to the model
     * @return the tool shown under that name, if any
     */
    public Optional<EmbeddedTool> tool(String exposedName) {
        return Optional.ofNullable(byName.get(exposedName));
    }

    /** @return a builder for a catalog */
    public static Builder builder() {
        return new Builder();
    }

    /** Builds an {@link EmbeddedToolCatalog}. */
    public static final class Builder {

        private final List<Capability> capabilities = new ArrayList<>();
        private final Set<String> namespaces = new LinkedHashSet<>();
        private BiFunction<String, McpSchema.Tool, String> nameMapper =
                (namespace, tool) -> tool.name();

        private Builder() {
        }

        /**
         * @param capabilities capabilities whose MCP tools to list
         * @return this builder
         */
        public Builder capabilities(Collection<Capability> capabilities) {
            Objects.requireNonNull(capabilities, "capabilities");
            this.capabilities.addAll(capabilities);
            return this;
        }

        /**
         * @param capabilities capabilities whose MCP tools to list
         * @return this builder
         */
        public Builder capabilities(Capability... capabilities) {
            return capabilities(List.of(capabilities));
        }

        /**
         * @param capabilities started (or startable) capabilities whose MCP tools to list
         * @return this builder
         */
        public Builder capabilities(EmbeddedCapabilities capabilities) {
            return capabilities(capabilities.capabilities());
        }

        /**
         * Restricts the tools to these MCP exposes namespaces. Without any, every MCP exposes
         * block contributes.
         *
         * @param namespaces namespaces of MCP exposes blocks
         * @return this builder
         */
        public Builder exposeNamespaces(Collection<String> namespaces) {
            Objects.requireNonNull(namespaces, "namespaces");
            this.namespaces.addAll(namespaces);
            return this;
        }

        /**
         * @param namespaces namespaces of MCP exposes blocks
         * @return this builder
         * @see #exposeNamespaces(Collection)
         */
        public Builder exposeNamespaces(String... namespaces) {
            return exposeNamespaces(List.of(namespaces));
        }

        /**
         * Sets how a tool is named for the model. The engine is always called with the name the
         * capability declares.
         *
         * @param nameMapper from the exposes namespace and the tool to the name shown to the model
         * @return this builder
         */
        public Builder nameMapper(BiFunction<String, McpSchema.Tool, String> nameMapper) {
            this.nameMapper = Objects.requireNonNull(nameMapper, "nameMapper");
            return this;
        }

        /**
         * Shows every tool to the model as {@code prefix + name}.
         *
         * @param prefix the prefix; {@code null} or empty for none
         * @return this builder
         */
        public Builder toolNamePrefix(String prefix) {
            String effective = prefix == null ? "" : prefix;
            return nameMapper((namespace, tool) -> effective + tool.name());
        }

        /**
         * @return the catalog
         * @throws IllegalArgumentException when two tools would be shown under the same name, the
         *     name mapper returns no name, or a namespace to expose matches no MCP exposes block
         */
        public EmbeddedToolCatalog build() {
            Map<String, EmbeddedTool> byName = new LinkedHashMap<>();
            Map<String, McpServerAdapter> adapters = new LinkedHashMap<>();
            Set<String> matched = new LinkedHashSet<>();
            for (Capability capability : capabilities) {
                for (ServerAdapter adapter : capability.getServerAdapters()) {
                    if (!(adapter instanceof McpServerAdapter mcp)) {
                        continue;
                    }
                    String namespace = mcp.getMcpServerSpec().getNamespace();
                    if (!namespaces.isEmpty() && !namespaces.contains(namespace)) {
                        continue;
                    }
                    matched.add(namespace);
                    ToolInvoker invoker = mcp.getToolHandler()::handleToolCall;
                    for (McpSchema.Tool tool : mcp.getTools()) {
                        if (McpAppsMetadata.isAppOnly(tool)) {
                            // MCP Apps: a host must not show the model a tool whose visibility
                            // leaves out "model", and no app runs in the JVM to call it.
                            continue;
                        }
                        String exposedName = exposedName(namespace, tool);
                        add(byName, new EmbeddedTool(namespace, tool, exposedName, invoker,
                                mcp.requirementFor(tool.name())));
                        adapters.put(exposedName, mcp);
                    }
                }
            }
            Set<String> unknown = new LinkedHashSet<>(namespaces);
            unknown.removeAll(matched);
            if (!unknown.isEmpty()) {
                throw new IllegalArgumentException(
                        "No MCP expose found for namespace(s) " + unknown);
            }
            return new EmbeddedToolCatalog(byName, adapters);
        }

        String exposedName(String namespace, McpSchema.Tool tool) {
            String name = nameMapper.apply(namespace, tool);
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException(
                        "The tool name mapper returned no name for tool '" + tool.name()
                                + "' (MCP namespace '" + namespace + "')");
            }
            return name;
        }

        static void add(Map<String, EmbeddedTool> byName, EmbeddedTool tool) {
            EmbeddedTool previous = byName.putIfAbsent(tool.exposedName(), tool);
            if (previous != null) {
                throw new IllegalArgumentException("Duplicate Ikanos tool name '"
                        + tool.exposedName() + "' (MCP namespace '" + tool.namespace()
                        + "'). Use distinct tool names, restrict exposeNamespaces, or set a "
                        + "toolNamePrefix.");
            }
        }
    }
}
