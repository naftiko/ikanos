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
package io.ikanos.engine.exposes.control;

import java.util.List;
import org.restlet.data.MediaType;
import org.restlet.data.Status;
import org.restlet.representation.Representation;
import org.restlet.representation.StringRepresentation;
import org.restlet.resource.Get;
import org.restlet.resource.ServerResource;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.mcp.codemode.CodeModeFlows;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Control port resource for the distinct flows code mode ran, which {@code ikanos export flows}
 * reads: {@code GET /code-mode/flows} lists them, and {@code GET /code-mode/flows/{hash}} answers
 * one with its parameterized form. Attached only when the control port declares
 * {@code management.codeMode}, behind the port's authentication.
 */
public class CodeModeFlowsResource extends ServerResource {

    private static final ObjectMapper MAPPER = IkanosMappers.json();

    @Get("json")
    public Representation getFlows() {
        Capability capability = (Capability) getContext().getAttributes().get("capability");
        List<CodeModeFlows.Flow> flows = capability.getCodeModeFlag().flows().list();
        String hash = getAttribute("hash");
        if (hash != null) {
            for (CodeModeFlows.Flow flow : flows) {
                if (flow.hash().equals(hash)) {
                    ObjectNode node = summary(flow);
                    node.set("flow", MAPPER.readTree(flow.flow()));
                    return json(node);
                }
            }
            setStatus(Status.CLIENT_ERROR_NOT_FOUND);
            ObjectNode error = MAPPER.createObjectNode();
            error.put("error", "No flow with this hash was run since the engine started");
            return json(error);
        }
        ObjectNode root = MAPPER.createObjectNode();
        ArrayNode list = root.putArray("flows");
        flows.forEach(flow -> list.add(summary(flow)));
        root.put("maxFlows", CodeModeFlows.MAX_FLOWS);
        return json(root);
    }

    private static ObjectNode summary(CodeModeFlows.Flow flow) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("namespace", flow.namespace());
        node.put("hash", flow.hash());
        node.put("runs", flow.runs());
        node.put("callers", flow.callers());
        ArrayNode tools = node.putArray("tools");
        flow.tools().forEach(tools::add);
        node.put("lastRun", flow.lastRun().toString());
        return node;
    }

    private static Representation json(ObjectNode node) {
        return new StringRepresentation(node.toString(), MediaType.APPLICATION_JSON);
    }
}
