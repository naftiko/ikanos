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

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.ikanos.spec.OperationSpec;

/**
 * One consumed MCP resource, keyed under {@code consumes[type=mcp].resources} by a local name.
 *
 * <p>Its {@code uri} is the upstream resource's URI, or a URI template whose {@code {variable}}s
 * are the inputs of a read: a step's {@code with}, or the variables of the exposed URI of an
 * {@code McpResource} that {@code call}s it. Extends {@link OperationSpec} to reuse {@code name},
 * {@code description} and consumed {@code outputParameters}, evaluated against the response
 * document of a read. The description is local, never copied from the upstream. With
 * {@code subscribe}, a resource of a fixed URI is listened for on the upstream's
 * {@code subscriptions/listen} stream.</p>
 */
public class McpClientResourceSpec extends OperationSpec {

    /** A {@code {variable}} of a URI template, as on an exposed {@code McpResource}. */
    public static final Pattern TEMPLATE_VARIABLE =
            io.ikanos.spec.exposes.mcp.McpServerResourceSpec.TEMPLATE_VARIABLE;

    private volatile String uri;
    private volatile String mimeType;
    private volatile boolean subscribe;

    public McpClientResourceSpec() {
        super();
    }

    /** @return the upstream URI, or URI template */
    public String getUri() {
        return uri;
    }

    public void setUri(String uri) {
        this.uri = uri;
    }

    /** @return the media type the capability expects, or {@code null} */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getMimeType() {
        return mimeType;
    }

    public void setMimeType(String mimeType) {
        this.mimeType = mimeType;
    }

    /**
     * @return whether the upstream's updates of this resource are listened for, and relayed to the
     *         subscribers of the exposed resources that {@code call} it
     */
    @JsonInclude(JsonInclude.Include.NON_DEFAULT)
    public boolean isSubscribe() {
        return subscribe;
    }

    public void setSubscribe(boolean subscribe) {
        this.subscribe = subscribe;
    }

    /** Whether {@link #getUri()} is a URI template, with at least one variable. */
    @JsonIgnore
    public boolean isTemplate() {
        return uri != null && TEMPLATE_VARIABLE.matcher(uri).find();
    }

    /** The variables of the URI template, in order; empty for a fixed URI. */
    @JsonIgnore
    public List<String> templateVariables() {
        List<String> variables = new ArrayList<>();
        if (uri != null) {
            Matcher matcher = TEMPLATE_VARIABLE.matcher(uri);
            while (matcher.find()) {
                variables.add(matcher.group(1));
            }
        }
        return variables;
    }
}
