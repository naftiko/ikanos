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

import org.restlet.data.MediaType;
import org.restlet.data.Status;
import org.restlet.representation.Representation;
import org.restlet.representation.StringRepresentation;
import org.restlet.resource.Get;
import org.restlet.resource.Put;
import org.restlet.resource.ServerResource;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.CallerClaims;
import io.ikanos.engine.exposes.ServerAdapter;
import io.ikanos.engine.exposes.mcp.McpServerAdapter;
import io.ikanos.engine.exposes.mcp.codemode.CodeMode;
import io.ikanos.engine.exposes.mcp.codemode.CodeModeFlag;
import io.ikanos.spec.exposes.mcp.McpCodeModeSpec;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Control port resource for the code mode flag, attached only when the control port declares
 * {@code management.codeMode}.
 *
 * <p>{@code GET /code-mode} returns the flag, the runs in progress and the counts since the
 * start, and the mode, callable tools and limits of each MCP endpoint in code mode.
 * {@code PUT /code-mode} with {@code {"enabled": true|false}} turns the flag on or off at once:
 * off refuses new flows and stops each running flow before its next step. The change is logged
 * with the caller's subject and lasts until the next restart, where the spec and
 * {@code IKANOS_CODE_MODE} decide again.</p>
 */
public class CodeModeResource extends ServerResource {

    private static final ObjectMapper MAPPER = IkanosMappers.json();

    @Get("json")
    public Representation getCodeMode() {
        Capability capability = (Capability) getContext().getAttributes().get("capability");
        return json(describe(capability));
    }

    @Put("json")
    public Representation putCodeMode(Representation entity) {
        Capability capability = (Capability) getContext().getAttributes().get("capability");
        JsonNode update;
        try {
            update = MAPPER.readTree(entity != null ? entity.getText() : "");
        } catch (JacksonException | java.io.IOException e) {
            return badRequest("The body must be a JSON object: {\"enabled\": true|false}");
        }
        if (update == null || !update.isObject() || !update.path("enabled").isBoolean()
                || update.size() != 1) {
            return badRequest("The body must be {\"enabled\": true|false}");
        }
        capability.getCodeModeFlag().set(update.get("enabled").asBoolean(), operator());
        return json(describe(capability));
    }

    /** Who changes the flag, for the log: the subject of a validated token, else the address. */
    private String operator() {
        String subject = CallerClaims.claim(CallerClaims.of(getRequest()), "sub");
        if (subject != null) {
            return subject;
        }
        String address = getClientInfo() != null ? getClientInfo().getAddress() : null;
        return "the control port caller at " + (address != null ? address : "an unknown address");
    }

    /** The state of code mode: what {@code GET /code-mode} answers. */
    static ObjectNode describe(Capability capability) {
        CodeModeFlag flag = capability.getCodeModeFlag();
        ObjectNode root = summary(flag);
        ArrayNode endpoints = root.putArray("endpoints");
        for (ServerAdapter adapter : capability.getServerAdapters()) {
            if (adapter instanceof McpServerAdapter mcp && mcp.getCodeMode() != null) {
                CodeMode codeMode = mcp.getCodeMode();
                McpCodeModeSpec spec = codeMode.spec();
                ObjectNode endpoint = endpoints.addObject();
                endpoint.put("namespace", codeMode.namespace());
                endpoint.put("mode", spec.modeOrDefault());
                endpoint.put("callableTools", codeMode.callableTools().size());
                ObjectNode limits = endpoint.putObject("limits");
                limits.put("maxFlowSize", spec.maxFlowSizeOrDefault());
                limits.put("maxSteps", spec.maxStepsOrDefault());
                limits.put("maxDepth", spec.maxDepthOrDefault());
                limits.put("maxParallelTracks", spec.maxParallelTracksOrDefault());
                limits.put("maxLoopItems", spec.maxLoopItemsOrDefault());
                limits.put("maxToolCalls", spec.maxToolCallsOrDefault());
                limits.put("timeoutMs", spec.timeoutMsOrDefault());
                limits.put("maxToolResultSize", spec.maxToolResultSizeOrDefault());
                limits.put("maxResultSize", spec.maxResultSizeOrDefault());
                limits.put("maxRunsInProgress", spec.maxRunsInProgressOrDefault());
                limits.put("maxRunsPerHour", spec.maxRunsPerHourOrDefault());
                // As runs apply them: within the engine's management.jsonPath
                limits.put("maxJsonPathNodes", codeMode.jsonPathLimits().maxNodes());
                limits.put("maxJsonPathResults", codeMode.jsonPathLimits().maxResults());
            }
        }
        return root;
    }

    /**
     * The flag and its counts, as {@code /status} and {@code /health/ready} show them.
     *
     * @return the summary, or {@code null} when the control port does not declare the flag
     */
    static ObjectNode summaryOrNull(Capability capability) {
        CodeModeFlag flag = capability.getCodeModeFlag();
        return flag != null && flag.isDeclared() ? summary(flag) : null;
    }

    private static ObjectNode summary(CodeModeFlag flag) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("enabled", flag.isEnabled());
        root.put("running", flag.running());
        root.put("runs", flag.runs());
        root.put("refusals", flag.refusals());
        return root;
    }

    private Representation badRequest(String message) {
        setStatus(Status.CLIENT_ERROR_BAD_REQUEST);
        ObjectNode error = MAPPER.createObjectNode();
        error.put("error", message);
        return json(error);
    }

    private static Representation json(JsonNode node) {
        return new StringRepresentation(node.toString(), MediaType.APPLICATION_JSON);
    }
}
