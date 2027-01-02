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
package io.ikanos.spec.consumes;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.databind.annotation.JsonDeserialize;

import io.ikanos.spec.events.EventSourceMapDeserializer;
import io.ikanos.spec.events.EventSourceSpec;
import io.ikanos.spec.events.WebhooksSpec;

/**
 * Base Consumed Adapter Specification Element
 */
@JsonDeserialize(using = ClientSpecDeserializer.class)
public abstract class ClientSpec {

    private volatile String type;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private volatile String namespace;

    /** The event sources of this upstream, keyed by name (MCP Events, not run yet). */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    @JsonDeserialize(using = EventSourceMapDeserializer.class)
    private volatile Map<String, EventSourceSpec> events = Map.of();

    /** The inbound webhook endpoint of this upstream (MCP Events, not run yet). */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private volatile WebhooksSpec webhooks;

    public ClientSpec() {
        this(null, null);
    }

    public ClientSpec(String type, String namespace) {
        this.type = type;
        this.namespace = namespace;
    }

    public String getType() {
        return type;
    }

    public void setType(String type) {
        this.type = type;
    }
    public String getNamespace() {
        return namespace;
    }

    public void setNamespace(String namespace) {
        this.namespace = namespace;
    }

    /** @return the event sources of this upstream, in declaration order; empty when none */
    public Map<String, EventSourceSpec> getEvents() {
        return events;
    }

    public void setEvents(Map<String, EventSourceSpec> events) {
        this.events = events == null ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(events));
    }

    /**
     * @return the inbound webhook endpoint, or {@code null}. Only the {@code http}, {@code oas}
     *         and {@code mcp} adapters declare one.
     */
    public WebhooksSpec getWebhooks() {
        return webhooks;
    }

    public void setWebhooks(WebhooksSpec webhooks) {
        this.webhooks = webhooks;
    }

    /** Value of an {@code off} switch such as {@code discovery: off}. */
    public static final String OFF = "off";

    /**
     * Read an enum-like value that has an {@code off} member. YAML 1.1 reads a bare {@code off} as
     * boolean {@code false} (and {@code on} as {@code true}); Jackson then hands the setter
     * {@code "false"}. Map that back to {@code off}, so every adapter reads the switch the same way.
     *
     * @param value the value as read, may be null
     * @param defaultValue the value when absent
     * @return the value, with {@code false} and {@code no} read as {@code off}
     */
    protected static String normalizeOff(String value, String defaultValue) {
        if (value == null) {
            return defaultValue;
        }
        if ("false".equalsIgnoreCase(value) || "no".equalsIgnoreCase(value)) {
            return OFF;
        }
        return value;
    }

}
