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
package io.ikanos.engine.exposes.mcp;

import java.util.List;
import java.util.Set;
import io.ikanos.engine.exposes.mcp.handler.LegacyInitializeHandler;
import io.ikanos.engine.exposes.mcp.model.RequestClientCapabilities;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The handshake-based MCP revisions this server also serves, statelessly (#747).
 *
 * <p>MCP 2026-07-28 lets a server serve both eras on one endpoint: a request carrying per-request
 * {@code _meta} is served under 2026-07-28, an {@code initialize} selects the legacy semantics.
 * This server answers {@code initialize} without assigning an {@code Mcp-Session-Id}, which the
 * earlier revisions allow, so it keeps no state: a later legacy request is recognized by its
 * {@code MCP-Protocol-Version} header (on stdio, by the process having been initialized), then
 * rewritten into its 2026-07-28 shape and dispatched to the same handlers.</p>
 *
 * <p>The client capabilities a legacy client declares at {@code initialize} cannot be
 * remembered, so its requests declare none: tools, resources and prompts work, while a tool that
 * asks for input or must run as a task answers with the error that names the missing client
 * capability.</p>
 */
public final class LegacyProtocol {

    /** The handshake-based revisions served, newest first: the one offered by default. */
    public static final List<String> VERSIONS = List.of("2025-11-25", "2025-06-18");

    /** Methods that exist only in the handshake-based revisions. */
    private static final Set<String> HANDSHAKE_METHODS =
            Set.of(LegacyInitializeHandler.METHOD_NAME, "notifications/initialized");

    private static final String PROTOCOL_VERSION_META = "io.modelcontextprotocol/protocolVersion";

    private LegacyProtocol() {
    }

    /** @return whether {@code version} is a handshake-based revision this server serves */
    public static boolean isLegacyVersion(String version) {
        return version != null && VERSIONS.contains(version);
    }

    /**
     * @param requested the version a client asked for at {@code initialize}, or {@code null}
     * @return the version to answer with: the requested one when served, else the newest served,
     *         which a client that does not support it may then refuse
     */
    public static String negotiate(String requested) {
        return isLegacyVersion(requested) ? requested : VERSIONS.get(0);
    }

    /**
     * @param request the JSON-RPC message
     * @param protocolVersionHeader the {@code MCP-Protocol-Version} HTTP header, or {@code null}
     * @return whether a handshake-based client sent it: an {@code initialize} or
     *         {@code notifications/initialized}, or a message whose header names a legacy revision
     */
    public static boolean isLegacy(JsonNode request, String protocolVersionHeader) {
        return isHandshake(request) || isLegacyVersion(protocolVersionHeader);
    }

    /** @return whether the message is an {@code initialize} or {@code notifications/initialized} */
    public static boolean isHandshake(JsonNode request) {
        return request != null && HANDSHAKE_METHODS.contains(request.path("method").asString(""));
    }

    /** @return whether the message carries the 2026-07-28 per-request protocol version */
    public static boolean carriesModernVersion(JsonNode request) {
        return request != null
                && request.path("params").path("_meta").path(PROTOCOL_VERSION_META).isString();
    }

    /**
     * Rewrite a legacy request into its 2026-07-28 shape: the protocol version goes into
     * {@code params._meta}, and any client capabilities there are dropped, since a legacy client
     * declares them only at {@code initialize}, which is not kept. The handshake messages, and
     * anything that is not a JSON-RPC object, are returned unchanged.
     *
     * @param request the legacy message
     * @return a copy in the 2026-07-28 shape, or {@code request} itself when nothing is rewritten
     */
    public static JsonNode toModern(JsonNode request) {
        if (!(request instanceof ObjectNode object) || isHandshake(request)
                || !request.path("method").isString()) {
            return request;
        }
        ObjectNode copy = object.deepCopy();
        JsonNode params = copy.get("params");
        ObjectNode paramsObject = params instanceof ObjectNode existing ? existing
                : copy.putObject("params");
        JsonNode meta = paramsObject.get("_meta");
        ObjectNode metaObject = meta instanceof ObjectNode existing ? existing
                : paramsObject.putObject("_meta");
        metaObject.put(PROTOCOL_VERSION_META, ProtocolDispatcher.MCP_PROTOCOL_VERSION);
        metaObject.remove(RequestClientCapabilities.META_KEY);
        return copy;
    }
}
