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

import java.util.List;
import io.ikanos.engine.consumes.oauth2.BearerChallenge;

/**
 * An upstream MCP server answered {@code 403} with {@code error="insufficient_scope"} (#1220): the
 * adapter's token is valid but lacks a scope this call needs. A client-credentials client may step
 * up or abort; the engine aborts, and names the scopes the server asked for, so an operator can
 * grant them to the client or declare them in {@code scopes}. The call is never retried: a new
 * token of the same client would carry the same scopes.
 *
 * <p>The exposed adapters find it in the cause chain ({@link #find}) to say so, rather than
 * report a generic upstream failure. A journaled action records it under
 * {@link #FAILURE_CLASS}.</p>
 */
public class InsufficientScopeException extends McpClientException {

    private static final long serialVersionUID = 1L;

    /** The error class of the journal record of this failure; its message is {@link #toRecord}. */
    public static final String FAILURE_CLASS = "insufficient-scope";

    private final String namespace;
    private final List<String> scopes;

    /**
     * @param namespace the consumed adapter
     * @param scopes    the scopes the server's challenge asked for, already filtered to
     *                  well-formed scope tokens; may be empty
     */
    public InsufficientScopeException(String namespace, List<String> scopes) {
        super("The access token of '" + namespace + "' lacks a scope its MCP server asks for"
                + (scopes.isEmpty() ? "" : ": " + String.join(" ", scopes)));
        this.namespace = namespace;
        this.scopes = List.copyOf(scopes);
    }

    /** @return the consumed adapter's namespace */
    public String getNamespace() {
        return namespace;
    }

    /** @return the scopes the server asked for, possibly empty */
    public List<String> getScopes() {
        return scopes;
    }

    /** @return the journal record: the namespace, then the scopes, space-separated */
    public String toRecord() {
        return namespace + (scopes.isEmpty() ? "" : " " + String.join(" ", scopes));
    }

    /**
     * @param record a record written by {@link #toRecord}
     * @return the exception to throw
     */
    public static InsufficientScopeException fromRecord(String record) {
        String text = record == null ? "" : record.trim();
        int space = text.indexOf(' ');
        String namespace = space < 0 ? text : text.substring(0, space);
        return new InsufficientScopeException(namespace.isEmpty() ? "unknown" : namespace,
                BearerChallenge.scopes(space < 0 ? null : text.substring(space + 1)));
    }

    /**
     * @return the first {@link InsufficientScopeException} in the cause chain of {@code error},
     *         or {@code null} when there is none
     */
    public static InsufficientScopeException find(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof InsufficientScopeException insufficient) {
                return insufficient;
            }
            if (cause.getCause() == cause) {
                break;
            }
        }
        return null;
    }
}
