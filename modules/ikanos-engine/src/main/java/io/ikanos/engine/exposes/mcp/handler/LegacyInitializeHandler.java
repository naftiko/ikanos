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
package io.ikanos.engine.exposes.mcp.handler;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import io.ikanos.engine.exposes.mcp.LegacyProtocol;
import io.ikanos.engine.exposes.mcp.McpServerAdapter;
import io.ikanos.engine.exposes.mcp.SkillManifest;
import io.ikanos.engine.exposes.mcp.model.HandlerResult;
import io.ikanos.engine.exposes.mcp.model.HandlerSuccessResult;
import io.ikanos.engine.exposes.mcp.processor.ServerDataAppender;
import io.ikanos.spec.exposes.mcp.McpServerSpec;

import java.util.List;

/**
 * Answers the {@code initialize} handshake of the earlier MCP revisions (2025-06-18, 2025-11-25)
 * statelessly (#747).
 *
 * <p>The result negotiates a legacy version ({@link LegacyProtocol#negotiate}), and carries the
 * server's {@code serverInfo}, its {@code instructions} and the capabilities a legacy client
 * understands: {@code tools}, {@code resources} and {@code prompts}, as declared, with no
 * {@code listChanged} (the server sends no notifications). The 2026-07-28 extensions (skills
 * methods, tasks, MCP Apps) are not advertised: their methods need per-request metadata. No
 * session is created, so the transport assigns no {@code Mcp-Session-Id}; later requests are
 * recognized as legacy by their {@code MCP-Protocol-Version} header.</p>
 *
 * <p>Legacy clients send no MCP request headers and no {@code _meta}, so this handler has no
 * required headers and no pre- or post-processors. The constructor fixes that, so it cannot be
 * registered otherwise.</p>
 */
public class LegacyInitializeHandler extends McpCallHandler {

    public static final String METHOD_NAME = "initialize";

    public LegacyInitializeHandler(McpServerAdapter adapter) {
        super(adapter, List.of(), List.of(), List.of());
    }

    @Override
    public HandlerResult handle(JsonNode requestBody) {
        String requested = requestBody.path("params").path("protocolVersion").asString(null);

        ObjectNode result = MAPPER.createObjectNode();
        result.put("protocolVersion", LegacyProtocol.negotiate(requested));

        McpServerSpec spec = adapter.getMcpServerSpec();
        List<SkillManifest> skills = adapter.getSkillHandler() != null
                ? adapter.getSkillHandler().list() : List.of();
        ObjectNode capabilities = result.putObject("capabilities");
        if (!spec.getTools().isEmpty()) {
            capabilities.putObject("tools");
        }
        // Skills are resources, so a legacy client reads them with resources/read
        if (!spec.getResources().isEmpty() || !skills.isEmpty()) {
            capabilities.putObject("resources");
        }
        if (!spec.getPrompts().isEmpty()) {
            capabilities.putObject("prompts");
        }

        result.set("serverInfo", ServerDataAppender.serverInfo(adapter, MAPPER));

        String instructions = ServerDiscoverHandler.instructions(spec.getDescription(), skills);
        if (instructions != null) {
            result.put("instructions", instructions);
        }
        return new HandlerSuccessResult(result);
    }

    @Override
    public String getMethodName() {
        return METHOD_NAME;
    }
}
