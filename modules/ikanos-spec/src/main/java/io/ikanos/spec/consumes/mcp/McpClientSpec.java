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
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import com.fasterxml.jackson.annotation.JsonGetter;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonSetter;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.http.AuthenticationSpec;
import io.ikanos.spec.consumes.http.ConsumedAuthenticationDeserializer;

/**
 * Consumed MCP server specification ({@code consumes: type: mcp}).
 *
 * <p>Targets one upstream MCP server over Streamable HTTP, in the revision {@code protocolVersion}
 * names: {@code 2026-07-28} ({@code modern}), {@code 2025-11-25} and earlier ({@code legacy}), or
 * whichever the server speaks ({@code auto}, the default). Declares the curated subset of upstream
 * tools, resources, prompts and skills a capability may use: tools, prompts and skills keyed by
 * their upstream name, so they keep it on both sides of the seam, resources by a local name with
 * their upstream {@code uri}. A name is unique across the four blocks.</p>
 *
 * <h2>Thread safety</h2>
 * Scalar fields are held in {@link AtomicReference}s and the tools map is synchronized, matching
 * {@code HttpClientSpec} (SonarQube {@code java:S3077}).
 */
@JsonDeserialize(using = ValueDeserializer.None.class)
public class McpClientSpec extends ClientSpec {

    /** Value of {@code type} for this spec. */
    public static final String TYPE = "mcp";

    /** {@code discovery: verify} — list upstream tools at start and check declared ones exist. */
    public static final String DISCOVERY_VERIFY = "verify";

    /** {@code discovery: off}: no start-up call; the first call discovers the upstream. */
    public static final String DISCOVERY_OFF = "off";

    /**
     * {@code discovery: search}: as {@code verify}, but each declared tool is found with the
     * upstream's search meta-tool rather than in one full {@code tools/list}.
     */
    public static final String DISCOVERY_SEARCH = "search";

    /** The search meta-tool {@code discovery: search} calls when it names none: Ikanos's own. */
    public static final String DEFAULT_SEARCH_TOOL = "search-tools";

    /** {@code protocolVersion: auto} (default): the revision the server speaks. */
    public static final String PROTOCOL_AUTO = "auto";

    /** {@code protocolVersion: modern}: {@code 2026-07-28} only. */
    public static final String PROTOCOL_MODERN = "modern";

    /** {@code protocolVersion: legacy}: {@code 2025-11-25} and earlier, with a session. */
    public static final String PROTOCOL_LEGACY = "legacy";

    private final AtomicReference<String> description = new AtomicReference<>();
    private final AtomicReference<String> endpoint = new AtomicReference<>();
    private final AtomicReference<AuthenticationSpec> authentication = new AtomicReference<>();
    private final AtomicReference<String> discovery = new AtomicReference<>(DISCOVERY_VERIFY);
    /** {@code discovery.card}: the URL of the upstream's server card, or {@code null}. */
    private final AtomicReference<String> discoveryCard = new AtomicReference<>();
    /** {@code discovery.searchTool}: the upstream's search meta-tool, or {@code null}. */
    private final AtomicReference<String> discoverySearchTool = new AtomicReference<>();
    /** {@code files} (experimental): the files extension, or {@code null} when not declared. */
    private final AtomicReference<McpClientFilesSpec> files = new AtomicReference<>();
    private final AtomicReference<String> protocolVersion = new AtomicReference<>();
    private final AtomicReference<McpClientLoggingSpec> logging = new AtomicReference<>();

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    @JsonDeserialize(using = McpClientToolMapDeserializer.class)
    private final Map<String, McpClientToolSpec> tools =
            Collections.synchronizedMap(new LinkedHashMap<>());

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    @JsonDeserialize(using = McpClientResourceMapDeserializer.class)
    private final Map<String, McpClientResourceSpec> resources =
            Collections.synchronizedMap(new LinkedHashMap<>());

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    @JsonDeserialize(using = McpClientPromptMapDeserializer.class)
    private final Map<String, McpClientPromptSpec> prompts =
            Collections.synchronizedMap(new LinkedHashMap<>());

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    @JsonDeserialize(using = McpClientSkillMapDeserializer.class)
    private final Map<String, McpClientSkillSpec> skills =
            Collections.synchronizedMap(new LinkedHashMap<>());

    public McpClientSpec() {
        super(TYPE, null);
    }

    public McpClientSpec(String namespace, String endpoint) {
        super(TYPE, namespace);
        this.endpoint.set(endpoint);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getDescription() {
        return description.get();
    }

    public void setDescription(String description) {
        this.description.set(description);
    }

    /**
     * @return the Streamable HTTP endpoint URL, or {@code null} when the server card named by
     *         {@code discovery.card} gives it
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getEndpoint() {
        return endpoint.get();
    }

    public void setEndpoint(String endpoint) {
        this.endpoint.set(endpoint);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public AuthenticationSpec getAuthentication() {
        return authentication.get();
    }

    @JsonDeserialize(using = ConsumedAuthenticationDeserializer.class)
    public void setAuthentication(AuthenticationSpec authentication) {
        this.authentication.set(authentication);
    }

    /**
     * @return {@code verify} (default), {@code search} or {@code off}, the mode of
     *         {@code discovery}
     */
    @JsonIgnore
    public String getDiscovery() {
        return discovery.get();
    }

    @JsonIgnore
    public void setDiscovery(String discovery) {
        this.discovery.set(normalize(discovery, DISCOVERY_VERIFY));
    }

    /** @return the URL of the upstream's server card ({@code discovery.card}), or {@code null} */
    @JsonIgnore
    public String getDiscoveryCard() {
        return discoveryCard.get();
    }

    @JsonIgnore
    public void setDiscoveryCard(String card) {
        this.discoveryCard.set(card);
    }

    /**
     * @return the upstream's search meta-tool {@code discovery: search} calls
     *         ({@code discovery.searchTool}), or {@code null} when it names none
     */
    @JsonIgnore
    public String getDiscoverySearchTool() {
        return discoverySearchTool.get();
    }

    @JsonIgnore
    public void setDiscoverySearchTool(String searchTool) {
        this.discoverySearchTool.set(searchTool);
    }

    /** @return the search meta-tool {@code discovery: search} calls, {@code search-tools} by default */
    @JsonIgnore
    public String searchTool() {
        String declared = getDiscoverySearchTool();
        return declared == null ? DEFAULT_SEARCH_TOOL : declared;
    }

    /**
     * Reads {@code discovery}: a mode ({@code verify}, {@code search}, {@code off}, or
     * {@code false} for a bare YAML 1.1 {@code off}), or an object with an optional {@code mode},
     * a {@code card} URL and a {@code searchTool} name.
     */
    @JsonSetter("discovery")
    void readDiscovery(Object value) {
        if (value instanceof Map<?, ?> object) {
            Object mode = object.get("mode");
            setDiscovery(mode == null ? null : String.valueOf(mode));
            Object card = object.get("card");
            setDiscoveryCard(card == null ? null : String.valueOf(card));
            Object searchTool = object.get("searchTool");
            setDiscoverySearchTool(searchTool == null ? null : String.valueOf(searchTool));
        } else {
            setDiscovery(value == null ? null : String.valueOf(value));
            setDiscoveryCard(null);
            setDiscoverySearchTool(null);
        }
    }

    /**
     * Writes {@code discovery} as it was read: the mode alone, unless a card or a search tool is
     * named.
     */
    @JsonGetter("discovery")
    Object writeDiscovery() {
        if (getDiscoveryCard() == null && getDiscoverySearchTool() == null) {
            return getDiscovery();
        }
        Map<String, Object> object = new LinkedHashMap<>();
        object.put("mode", getDiscovery());
        if (getDiscoveryCard() != null) {
            object.put("card", getDiscoveryCard());
        }
        if (getDiscoverySearchTool() != null) {
            object.put("searchTool", getDiscoverySearchTool());
        }
        return object;
    }

    /**
     * @return the {@code files} block (experimental): the upstream's files extension is declared
     *         to it only when present; {@code null} otherwise
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public McpClientFilesSpec getFiles() {
        return files.get();
    }

    public void setFiles(McpClientFilesSpec files) {
        this.files.set(files);
    }

    /**
     * @return {@code modern}, {@code legacy} or {@code auto}, as declared, or {@code null} when
     *         left out ({@code auto})
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getProtocolVersion() {
        return protocolVersion.get();
    }

    public void setProtocolVersion(String protocolVersion) {
        this.protocolVersion.set(protocolVersion);
    }

    /** @return the revision the adapter speaks: {@code protocolVersion}, {@code auto} when left out */
    @JsonIgnore
    public String protocol() {
        String declared = getProtocolVersion();
        return declared == null ? PROTOCOL_AUTO : declared.toLowerCase(Locale.ROOT);
    }

    /** @return the {@code logging} block, or {@code null} */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public McpClientLoggingSpec getLogging() {
        return logging.get();
    }

    public void setLogging(McpClientLoggingSpec logging) {
        this.logging.set(logging);
    }

    /**
     * YAML 1.1 reads a bare {@code off} as boolean {@code false} (and {@code on} as {@code true});
     * Jackson then hands the setter {@code "false"}. Map those back to the documented values.
     */
    static String normalize(String value, String defaultValue) {
        return normalizeOff(value, defaultValue);
    }

    /**
     * @return {@code true} when the adapter must verify declared tools against the upstream at
     *         start: {@code verify}, or {@code search}, which finds them with a search instead
     */
    @JsonIgnore
    public boolean isDiscoveryVerify() {
        return !DISCOVERY_OFF.equalsIgnoreCase(getDiscovery());
    }

    /**
     * @return {@code true} when the declared tools are found with the upstream's search
     *         meta-tool ({@code discovery: search}) rather than in a full {@code tools/list}
     */
    @JsonIgnore
    public boolean isDiscoverySearch() {
        return DISCOVERY_SEARCH.equalsIgnoreCase(getDiscovery());
    }

    /** @return declared tools keyed by upstream tool name */
    public Map<String, McpClientToolSpec> getTools() {
        return tools;
    }

    public void setTools(Map<String, McpClientToolSpec> values) {
        tools.clear();
        if (values != null) {
            values.forEach((name, tool) -> {
                tool.setName(name);
                tools.put(name, tool);
            });
        }
    }

    /** @return declared resources keyed by local name */
    public Map<String, McpClientResourceSpec> getResources() {
        return resources;
    }

    public void setResources(Map<String, McpClientResourceSpec> values) {
        resources.clear();
        if (values != null) {
            values.forEach((name, resource) -> {
                resource.setName(name);
                resources.put(name, resource);
            });
        }
    }

    /** @return declared prompts keyed by upstream prompt name */
    public Map<String, McpClientPromptSpec> getPrompts() {
        return prompts;
    }

    public void setPrompts(Map<String, McpClientPromptSpec> values) {
        prompts.clear();
        if (values != null) {
            values.forEach((name, prompt) -> {
                prompt.setName(name);
                prompts.put(name, prompt);
            });
        }
    }

    /** @return declared skills keyed by upstream skill name */
    public Map<String, McpClientSkillSpec> getSkills() {
        return skills;
    }

    public void setSkills(Map<String, McpClientSkillSpec> values) {
        skills.clear();
        if (values != null) {
            values.forEach((name, skill) -> {
                skill.setName(name);
                skills.put(name, skill);
            });
        }
    }
}
