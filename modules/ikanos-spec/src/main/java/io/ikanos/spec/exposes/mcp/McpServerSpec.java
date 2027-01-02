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
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import tools.jackson.databind.ValueDeserializer;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.databind.annotation.JsonDeserialize;
import io.ikanos.spec.DefinitionsSpec;
import io.ikanos.spec.exposes.ServerSpec;

/**
 * MCP Server Specification Element.
 * 
 * <p>Defines an MCP server that exposes tools, resources, and prompts over a configurable
 * transport. Supported transports:
 * <ul>
 *   <li>{@code http} (default) — Streamable HTTP via Restlet, for networked deployments</li>
 *   <li>{@code stdio} — stdin/stdout JSON-RPC, for local IDE development</li>
 * </ul>
 * Tools, resources, prompts and skills are keyed by their name. Resource names are kebab-case
 * identifiers and skill names follow the Agent Skills format (lowercase kebab-case). Tool names
 * also accept underscores, and prompt names underscores and dots, so a capability can keep the
 * snake_case names of the MCP server it re-implements.</p>
 */
@JsonDeserialize(using = ValueDeserializer.None.class)
public class McpServerSpec extends ServerSpec {

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private volatile String transport;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private volatile String namespace;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private volatile String description;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private volatile String maxBinarySize;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private volatile Integer ttlMs;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private volatile String cacheScope;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private final AtomicReference<McpTrustSpec> trust = new AtomicReference<>();

    /** Host header values this adapter accepts (#1209); {@code null} keeps the default. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private final AtomicReference<List<String>> allowedHosts = new AtomicReference<>();

    /** Origin header values this adapter accepts (#1209); {@code null} keeps the default. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private final AtomicReference<List<String>> allowedOrigins = new AtomicReference<>();

    /** Shared input parameter sets and schemas, visible to this namespace only (#910). */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private final AtomicReference<DefinitionsSpec> definitions = new AtomicReference<>();

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private final AtomicReference<McpToolHintsSpec> hints = new AtomicReference<>();

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private final AtomicReference<McpToolSearchSpec> toolSearch = new AtomicReference<>();

    /** MCP Server Card (SEP-2127): served when declared, even empty. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private final AtomicReference<McpServerCardSpec> card = new AtomicReference<>();

    /** The MCP files extension (experimental): absent means the extension is not advertised. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private final AtomicReference<McpFilesSpec> files = new AtomicReference<>();

    /** The tools that list and cancel the schedules callers created, or {@code null}. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private final AtomicReference<McpSchedulesSpec> schedules = new AtomicReference<>();

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    @JsonDeserialize(using = McpServerToolMapDeserializer.class)
    private final Map<String, McpServerToolSpec> tools =
            Collections.synchronizedMap(new LinkedHashMap<>());

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    @JsonDeserialize(using = McpServerResourceMapDeserializer.class)
    private final Map<String, McpServerResourceSpec> resources =
            Collections.synchronizedMap(new LinkedHashMap<>());

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    @JsonDeserialize(using = McpServerPromptMapDeserializer.class)
    private final Map<String, McpServerPromptSpec> prompts =
            Collections.synchronizedMap(new LinkedHashMap<>());

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    @JsonDeserialize(using = McpServerSkillMapDeserializer.class)
    private final Map<String, McpServerSkillSpec> skills =
            Collections.synchronizedMap(new LinkedHashMap<>());

    /** Event types served through the MCP Events extension (not run yet), keyed by name. */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    @JsonDeserialize(using = io.ikanos.spec.events.McpExposedEventMapDeserializer.class)
    private final Map<String, io.ikanos.spec.events.McpExposedEventSpec> events =
            Collections.synchronizedMap(new LinkedHashMap<>());

    public McpServerSpec() {
        this(null, 0, null, null);
    }

    public McpServerSpec(String address, int port, String namespace, String description) {
        super("mcp", address, port);
        this.namespace = namespace;
        this.description = description;
    }

    public String getTransport() {
        return transport != null ? transport : "http";
    }

    public void setTransport(String transport) {
        this.transport = transport;
    }

    @JsonIgnore
    public boolean isStdio() {
        return "stdio".equals(getTransport());
    }

    public String getNamespace() {
        return namespace;
    }

    public void setNamespace(String namespace) {
        this.namespace = namespace;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    /**
     * @return the adapter-level {@code maxBinarySize} sized string (e.g. {@code "25MiB"}), or
     *         {@code null} when none is declared (engine default applies). See
     *         {@code blueprints/capability-binary-content.md} §4.7 / §8.1.
     */
    public String getMaxBinarySize() {
        return maxBinarySize;
    }

    public void setMaxBinarySize(String maxBinarySize) {
        this.maxBinarySize = maxBinarySize;
    }

    public Integer getTtlMs() {
        return ttlMs;
    }

    public void setTtlMs(Integer ttlMs) {
        this.ttlMs = ttlMs;
    }

    public String getCacheScope() {
        return cacheScope;
    }

    public void setCacheScope(String cacheScope) {
        this.cacheScope = cacheScope;
    }

    /**
     * @return the declared {@code trust} block, or {@code null} when omitted (mode {@code none}).
     */
    public McpTrustSpec getTrust() {
        return trust.get();
    }

    public void setTrust(McpTrustSpec trust) {
        this.trust.set(trust);
    }

    /**
     * @return the {@code Host} header values this adapter accepts, or {@code null} when none are
     *         declared: an adapter bound to loopback then accepts only loopback names, any other
     *         adapter accepts any value (DNS rebinding protection, #1209)
     */
    public List<String> getAllowedHosts() {
        return allowedHosts.get();
    }

    public void setAllowedHosts(List<String> allowedHosts) {
        this.allowedHosts.set(allowedHosts != null ? List.copyOf(allowedHosts) : null);
    }

    /**
     * @return the {@code Origin} header values this adapter accepts, or {@code null} when none
     *         are declared: an adapter bound to loopback then accepts only loopback origins, any
     *         other adapter accepts any value. A request without {@code Origin} is never refused
     *         for it (DNS rebinding protection, #1209)
     */
    public List<String> getAllowedOrigins() {
        return allowedOrigins.get();
    }

    public void setAllowedOrigins(List<String> allowedOrigins) {
        this.allowedOrigins.set(allowedOrigins != null ? List.copyOf(allowedOrigins) : null);
    }

    /**
     * @return the shared definitions of this namespace, or {@code null} when none are declared.
     *         Expanded at load time into the tools (or flows) that use them (#910).
     */
    public DefinitionsSpec getDefinitions() {
        return definitions.get();
    }

    public void setDefinitions(DefinitionsSpec definitions) {
        this.definitions.set(definitions);
    }

    /**
     * @return the default {@code hints} of every tool of this server, or {@code null} when none
     *         are declared
     */
    public McpToolHintsSpec getHints() {
        return hints.get();
    }

    public void setHints(McpToolHintsSpec hints) {
        this.hints.set(hints);
    }

    /**
     * @return how this server advertises its tools (listed or deferred), or {@code null} when the
     *         block is omitted, which means {@code listed} with client selection allowed
     */
    public McpToolSearchSpec getToolSearch() {
        return toolSearch.get();
    }

    public void setToolSearch(McpToolSearchSpec toolSearch) {
        this.toolSearch.set(toolSearch);
    }

    /**
     * @return the MCP Server Card block, or {@code null} when the server publishes no card
     */
    public McpServerCardSpec getCard() {
        return card.get();
    }

    public void setCard(McpServerCardSpec card) {
        this.card.set(card);
    }

    /**
     * @return the MCP files extension settings (experimental), or {@code null} when the adapter
     *         does not opt into the extension
     */
    public McpFilesSpec getFiles() {
        return files.get();
    }

    public void setFiles(McpFilesSpec files) {
        this.files.set(files);
    }

    /**
     * @return the tools that list and cancel the schedules callers created through this
     *         adapter's {@code schedule} tools, or {@code null}
     */
    public McpSchedulesSpec getSchedules() {
        return schedules.get();
    }

    public void setSchedules(McpSchedulesSpec schedules) {
        this.schedules.set(schedules);
    }

    /**
     * Resolve the hints a tool advertises. Each field comes from the tool's own {@code hints},
     * else from the server's {@code hints}. For a tool with {@code ref}, the engine has already
     * merged the hints derived from the flow's {@code semantics} under the tool's own hints, so
     * the order is: tool, then semantics, then server. A tool that declares {@code destructive:
     * true} without its own {@code readOnly} resolves {@code readOnly} to {@code false}, so it is
     * never advertised as read-only (see {@link McpToolHintsSpec#merge}). The tool spec is left
     * unchanged.
     *
     * @return the resolved hints, or {@code null} when neither the tool nor the server declares any
     */
    public McpToolHintsSpec resolveToolHints(McpServerToolSpec tool) {
        return McpToolHintsSpec.merge(getHints(), tool.getHints());
    }

    public Map<String, McpServerToolSpec> getTools() {
        return tools;
    }

    public void setTools(Map<String, McpServerToolSpec> tools) {
        if (tools == null) return;
        synchronized (this.tools) {
            this.tools.clear();
            this.tools.putAll(tools);
        }
    }

    public Map<String, McpServerResourceSpec> getResources() {
        return resources;
    }

    public void setResources(Map<String, McpServerResourceSpec> resources) {
        if (resources == null) return;
        synchronized (this.resources) {
            this.resources.clear();
            this.resources.putAll(resources);
        }
    }

    public Map<String, McpServerPromptSpec> getPrompts() {
        return prompts;
    }

    public void setPrompts(Map<String, McpServerPromptSpec> prompts) {
        if (prompts == null) return;
        synchronized (this.prompts) {
            this.prompts.clear();
            this.prompts.putAll(prompts);
        }
    }

    /** Agent Skills served through the Skills Extension (SEP-2640), keyed by skill name. */
    public Map<String, McpServerSkillSpec> getSkills() {
        return skills;
    }

    public void setSkills(Map<String, McpServerSkillSpec> skills) {
        if (skills == null) return;
        synchronized (this.skills) {
            this.skills.clear();
            this.skills.putAll(skills);
        }
    }

    /** Event types served through the MCP Events extension (SEP-3415), keyed by event name. */
    public Map<String, io.ikanos.spec.events.McpExposedEventSpec> getEvents() {
        return events;
    }

    public void setEvents(Map<String, io.ikanos.spec.events.McpExposedEventSpec> events) {
        if (events == null) return;
        synchronized (this.events) {
            this.events.clear();
            this.events.putAll(events);
        }
    }
}
