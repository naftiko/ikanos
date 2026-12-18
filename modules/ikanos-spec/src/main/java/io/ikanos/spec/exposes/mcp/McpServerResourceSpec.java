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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.annotation.JsonSerialize;

import io.ikanos.spec.OutputParameterSpec;
import io.ikanos.spec.exposes.AuthorizationSpec;
import io.ikanos.spec.exposes.ServerCallSpec;
import io.ikanos.spec.util.OperationStepMapDeserializer;
import io.ikanos.spec.util.OperationStepListSerializer;
import io.ikanos.spec.util.OperationStepSpec;
import io.ikanos.spec.util.StepOrder;

/**
 * MCP Resource Specification Element.
 *
 * <h2>Thread safety</h2>
 * Each scalar field is held in an {@link AtomicReference}; the {@code with} parameter map is
 * stored as an immutable snapshot. {@code steps} is a synchronized {@link LinkedHashMap}.
 * {@code outputParameters} uses {@link CopyOnWriteArrayList}. This satisfies SonarQube
 * rule {@code java:S3077}.
 */
public class McpServerResourceSpec {

    private final AtomicReference<String> name = new AtomicReference<>();
    private final AtomicReference<String> title = new AtomicReference<>();
    private final AtomicReference<String> uri = new AtomicReference<>();
    private final AtomicReference<String> description = new AtomicReference<>();
    private final AtomicReference<String> mimeType = new AtomicReference<>();
    private final AtomicReference<ServerCallSpec> call = new AtomicReference<>();
    private final AtomicReference<String> ref = new AtomicReference<>();
    private final AtomicReference<Map<String, Object>> with = new AtomicReference<>();
    private final AtomicReference<String> location = new AtomicReference<>();
    private final AtomicReference<McpResourceMetaSpec> meta = new AtomicReference<>();
    private final AtomicReference<Integer> ttlMs = new AtomicReference<>();
    private final AtomicReference<String> cacheScope = new AtomicReference<>();
    private final AtomicReference<Boolean> ttlFromUpstream = new AtomicReference<>();
    private final AtomicReference<AuthorizationSpec> authorization = new AtomicReference<>();
    /** Completion values by template variable name, for {@code completion/complete}. */
    private final Map<String, McpCompletionSpec> completions =
            Collections.synchronizedMap(new LinkedHashMap<>());

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    @JsonDeserialize(using = OperationStepMapDeserializer.class)
    @JsonSerialize(using = OperationStepListSerializer.class)
    private final Map<String, OperationStepSpec> steps = StepOrder.newSteps();

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private final CopyOnWriteArrayList<OutputParameterSpec> outputParameters = new CopyOnWriteArrayList<>();

    public McpServerResourceSpec() {}

    public String getName() { return name.get(); }
    public void setName(String name) { this.name.set(name); }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getTitle() { return title.get(); }
    public void setTitle(String title) { this.title.set(title); }

    public String getUri() { return uri.get(); }
    public void setUri(String uri) { this.uri.set(uri); }

    public String getDescription() { return description.get(); }
    public void setDescription(String description) { this.description.set(description); }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getMimeType() { return mimeType.get(); }
    public void setMimeType(String mimeType) { this.mimeType.set(mimeType); }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public ServerCallSpec getCall() { return call.get(); }
    public void setCall(ServerCallSpec call) { this.call.set(call); }

    /**
     * The aggregate flow this resource exposes ({@code namespace.flow-name}), or {@code null}.
     * The flow runs on every read, with the URI template variables as its inputs; the resource
     * then declares no {@code call}, {@code steps} or {@code location}.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getRef() { return ref.get(); }
    public void setRef(String ref) { this.ref.set(ref); }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Map<String, Object> getWith() { return with.get(); }
    public void setWith(Map<String, Object> with) { this.with.set(with != null ? Map.copyOf(with) : null); }

    public Map<String, OperationStepSpec> getSteps() { return steps; }
    public void setSteps(Map<String, OperationStepSpec> steps) {
        if (steps == null) return;
        StepOrder.requireOrdered(steps);
        synchronized (this.steps) { this.steps.clear(); this.steps.putAll(steps); }
    }

    public List<OutputParameterSpec> getOutputParameters() {
        return outputParameters;
    }

    @JsonDeserialize(using = io.ikanos.spec.OutputParameterListOrMapDeserializer.class)
    public void setOutputParameters(List<OutputParameterSpec> params) {
        outputParameters.clear();
        if (params != null) outputParameters.addAll(params);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getLocation() { return location.get(); }
    public void setLocation(String location) { this.location.set(location); }

    /** The resource's {@code meta}, emitted as its {@code _meta}, or {@code null} (#1290). */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public McpResourceMetaSpec getMeta() { return meta.get(); }
    public void setMeta(McpResourceMetaSpec meta) { this.meta.set(meta); }

    /** The MCP Apps metadata in {@code meta.ui}, or {@code null} when not declared. */
    @JsonIgnore
    public McpResourceUiSpec getUi() {
        McpResourceMetaSpec value = meta.get();
        return value != null ? value.getUi() : null;
    }

    /**
     * Refuses the {@code ui} block that 1.0.0-beta12 moved to {@code meta.ui} (#1290), with a
     * message naming the migration instead of silently ignoring it.
     */
    @JsonProperty("ui")
    void rejectUi(Object ignored) {
        throw new IllegalArgumentException(McpMetaSpec.UI_MOVED);
    }

    /** Freshness hint for reads of this resource, or {@code null} to use the adapter's. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Integer getTtlMs() { return ttlMs.get(); }
    public void setTtlMs(Integer ttlMs) { this.ttlMs.set(ttlMs); }

    /** Cache scope for reads of this resource, or {@code null} to use the adapter's. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getCacheScope() { return cacheScope.get(); }
    public void setCacheScope(String cacheScope) { this.cacheScope.set(cacheScope); }

    /** Whether reads take their TTL from the upstream's caching headers, or {@code null}. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Boolean getTtlFromUpstream() { return ttlFromUpstream.get(); }
    public void setTtlFromUpstream(Boolean ttlFromUpstream) {
        this.ttlFromUpstream.set(ttlFromUpstream);
    }

    /** @return whether reads take their TTL from the upstream's caching headers */
    public boolean isTtlFromUpstream() { return Boolean.TRUE.equals(ttlFromUpstream.get()); }

    /**
     * @return who may read this resource ({@code authorization}): its {@code access}, scopes or
     *         claims, or {@code null} when this level declares none
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public AuthorizationSpec getAuthorization() { return authorization.get(); }
    public void setAuthorization(AuthorizationSpec authorization) {
        this.authorization.set(authorization);
    }

    /** @return completion values by template variable name, empty when none is declared */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public Map<String, McpCompletionSpec> getCompletions() { return completions; }
    public void setCompletions(Map<String, McpCompletionSpec> completions) {
        synchronized (this.completions) {
            this.completions.clear();
            if (completions != null) this.completions.putAll(completions);
        }
    }

    @JsonIgnore
    public boolean isStatic() { return location.get() != null; }

    @JsonIgnore
    public boolean isTemplate() {
        String value = uri.get();
        return value != null && value.contains("{") && value.contains("}");
    }

    /**
     * A {@code {name}} variable of a resource URI. Names follow RFC 6570, so they have no
     * {@code -}: a kebab-case flow input is reached through {@code with}.
     */
    public static final Pattern TEMPLATE_VARIABLE = Pattern.compile("\\{([a-zA-Z0-9_]+)\\}");

    /** @return the names of the {@code {name}} variables of the URI, in order */
    @JsonIgnore
    public Set<String> getTemplateVariables() {
        Set<String> names = new LinkedHashSet<>();
        String value = uri.get();
        if (value != null) {
            Matcher matcher = TEMPLATE_VARIABLE.matcher(value);
            while (matcher.find()) {
                names.add(matcher.group(1));
            }
        }
        return names;
    }
}
