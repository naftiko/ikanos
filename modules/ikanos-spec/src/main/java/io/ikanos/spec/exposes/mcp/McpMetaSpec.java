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
import java.util.concurrent.atomic.AtomicReference;

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * The {@code meta} block of an exposed MCP tool or resource, emitted one-to-one as its
 * {@code _meta} (#1290).
 *
 * <p>{@code ui} is typed: it holds the MCP Apps metadata (SEP-1865) that the engine validates and
 * acts on. Every other key is free-form and passed through as written, for host-specific metadata
 * such as {@code openai/widgetAccessible}. Ikanos does not interpret those keys.</p>
 *
 * <h2>Thread safety</h2>
 * {@code ui} is held in an {@link AtomicReference}; the other keys in a synchronized
 * {@link LinkedHashMap} that keeps their declaration order. This satisfies SonarQube rule
 * {@code java:S3077}.
 *
 * @param <U> the type of the {@code ui} block
 */
public abstract class McpMetaSpec<U> {

    /**
     * Reported when a tool or resource still declares the {@code ui} block that 1.0.0-beta12 moved
     * under {@code meta}. The Polychro rule {@code ikanos-mcp-ui-moved} carries the same text.
     */
    public static final String UI_MOVED = "The 'ui' block of MCP tools and resources moved to "
            + "'meta.ui' in Ikanos 1.0.0-beta12. Write it as `meta: { ui: ... }`; see "
            + "https://github.com/naftiko/ikanos/issues/1290.";

    private final AtomicReference<U> ui = new AtomicReference<>();

    private final Map<String, Object> additional =
            Collections.synchronizedMap(new LinkedHashMap<>());

    /** The MCP Apps metadata, emitted as {@code _meta.ui}, or {@code null} when not declared. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public U getUi() { return ui.get(); }
    public void setUi(U ui) { this.ui.set(ui); }

    /** A snapshot of the free-form keys, in declaration order, emitted as-is next to {@code ui}. */
    @JsonAnyGetter
    public Map<String, Object> getAdditional() {
        synchronized (additional) {
            return new LinkedHashMap<>(additional);
        }
    }

    @JsonAnySetter
    public void putAdditional(String key, Object value) { additional.put(key, value); }
}
