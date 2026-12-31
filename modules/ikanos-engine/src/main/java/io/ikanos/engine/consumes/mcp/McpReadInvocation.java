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
package io.ikanos.engine.consumes.mcp;

import java.util.Map;
import io.ikanos.engine.consumes.ConsumedInvocation;
import io.ikanos.engine.consumes.ConsumedOperationView;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.engine.consumes.RetryPolicy;
import io.ikanos.engine.observability.OtelNullSafety;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import tools.jackson.databind.node.ObjectNode;

/**
 * A prepared MCP {@code resources/read} or {@code prompts/get}: its params are built, nothing is
 * sent until {@link #invoke()}.
 *
 * <p>The client span, its status, and failure recording come from {@link ConsumedInvocation}; this
 * class adds the consumed resource's or prompt's local name as a span attribute.</p>
 */
final class McpReadInvocation extends ConsumedInvocation {

    static final AttributeKey<String> ATTR_MCP_RESOURCE =
            AttributeKey.stringKey("mcp.resource.name");
    static final AttributeKey<String> ATTR_MCP_PROMPT = AttributeKey.stringKey("mcp.prompt.name");

    private final McpClientAdapter adapter;
    private final String method;
    private final String name;
    private final ObjectNode params;
    private final ConsumedOperationView operation;
    private final Map<String, Object> templates;

    /**
     * @param method {@code resources/read} or {@code prompts/get}
     * @param name the local name of the consumed resource, or the prompt's name
     * @param params the request's params
     */
    McpReadInvocation(McpClientAdapter adapter, String method, String name, ObjectNode params,
            ConsumedOperationView operation, Map<String, Object> templates) {
        this.adapter = adapter;
        this.method = method;
        this.name = name;
        this.params = params;
        this.operation = operation;
        this.templates = templates;
    }

    /** @return the request's params (for tests) */
    ObjectNode params() {
        return params;
    }

    @Override
    public String namespace() {
        return adapter.getNamespace();
    }

    /** A resource read or a prompt get changes nothing upstream: sent again on resume. */
    @Override
    public boolean idempotent() {
        return true;
    }

    @Override
    public ConsumedOperationView operation() {
        return operation;
    }

    @Override
    protected RetryPolicy retryPolicy() {
        return adapter.retryPolicyOfACall();
    }

    @Override
    protected boolean isStopped() {
        return adapter.isStopped();
    }

    @Override
    protected ClientSpanDescriptor spanDescriptor() {
        return new ClientSpanDescriptor(method, adapter.getEndpoint());
    }

    @Override
    protected ConsumedResult doInvoke() {
        boolean resource = UpstreamMethods.RESOURCES_READ.equals(method);
        Span.current().setAttribute(OtelNullSafety.nonNullStringKey(
                resource ? ATTR_MCP_RESOURCE : ATTR_MCP_PROMPT), name);
        return resource ? adapter.readResource(name, params, operation, templates)
                : adapter.getPrompt(name, params, operation, templates);
    }
}
