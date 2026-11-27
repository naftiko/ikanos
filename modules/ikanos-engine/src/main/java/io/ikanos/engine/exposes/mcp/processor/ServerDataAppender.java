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
package io.ikanos.engine.exposes.mcp.processor;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import io.ikanos.engine.exposes.mcp.McpServerAdapter;
import io.ikanos.engine.exposes.mcp.ProtocolDispatcher;
import io.ikanos.engine.exposes.mcp.ServerCardBuilder;
import io.ikanos.exception.ProcessorException;
import io.ikanos.spec.InfoSpec;

import static io.ikanos.engine.exposes.mcp.model.JsonRpcError.INTERNAL_ERROR;
import static io.ikanos.engine.util.JsonRpcResponseBuilder.buildJsonRpcError;

/**
 * A post-processor that appends server data to responses.
 */
public class ServerDataAppender implements DispatchPostProcessor {

    private final JsonNode serverInfo;

    public ServerDataAppender(McpServerAdapter adapter, ObjectMapper mapper) {
        ObjectNode serverInfoData = mapper.createObjectNode();
        serverInfoData.put("name", adapter.getMcpServerSpec().getNamespace());
        // The same version as the server card (SEP-2127): card.version, else info.version
        InfoSpec infoSpec = adapter.getCapability().getSpec().getInfo();
        String version = ServerCardBuilder.resolveVersion(adapter.getMcpServerSpec(), infoSpec);
        serverInfoData.put("version", version != null ? version : "unspecified");
        ObjectNode severInfoObjectNode = mapper.createObjectNode();
        severInfoObjectNode.set("io.modelcontextprotocol/serverInfo", serverInfoData);
        this.serverInfo = severInfoObjectNode;
    }

    @Override
    public void apply(ObjectNode response) throws ProcessorException {
        response.put("jsonrpc", ProtocolDispatcher.JSONRPC_VERSION);
        ObjectNode result = (ObjectNode) response.get("result");

        if (result == null) {
            throw new ProcessorException("Internal error: expected a result tag", INTERNAL_ERROR,
                    buildJsonRpcError(null, INTERNAL_ERROR.getCode(), "Internal error: expected a result tag"));
        }

        // Keep what the result already carries in _meta, such as download targets (files
        // extension); a copy, so that no response shares, or changes, the server info node
        if (result.get("_meta") instanceof ObjectNode meta) {
            meta.setAll((ObjectNode) serverInfo.deepCopy());
        } else {
            result.set("_meta", serverInfo.deepCopy());
        }
    }
}
