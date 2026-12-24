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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import io.ikanos.Capability;
import io.ikanos.engine.events.AgentSchedules;
import io.ikanos.engine.events.EventsRuntime;
import io.ikanos.engine.exposes.AccessControl;
import io.ikanos.engine.exposes.CallerClaims;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.aggregates.AggregateFlowSpec;
import io.ikanos.spec.aggregates.AggregateSpec;
import io.ikanos.spec.events.SchedulableSpec;
import io.ikanos.spec.exposes.AuthorizationSpec;
import io.ikanos.spec.exposes.mcp.McpSchedulesSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.exposes.mcp.McpServerToolSpec;
import io.ikanos.validation.SchedulableValidator;
import io.modelcontextprotocol.spec.McpSchema;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The MCP tools through which a caller creates, lists and cancels schedules on the flows that
 * declare {@code schedulable}: a tool with {@code schedule: <namespace>.<flow>} creates one, and
 * the two tools the adapter's {@code schedules} names list and cancel them.
 *
 * <p>A schedule belongs to the owner the engine binds a caller's state to
 * ({@link McpCallContext#principal}), the same that owns the caller's tasks: the caller the
 * authentication names, for this adapter. The subject and the client of the validated token are
 * recorded beside it for audit. The token itself is never read here, and nothing of it is kept.
 * A caller lists and cancels its own schedules only, unless its token carries the adapter's
 * {@code schedules.adminScope}.</p>
 */
final class ScheduleTools {

    private static final String GUEST = "guest";
    private static final String TOKEN = "token";
    private static final String FORWARDED = "forwarded";

    private ScheduleTools() {
    }

    /**
     * The inputs of a tool that creates schedules on a flow: the flow's own, those its
     * {@code schedulable.with} binds left out, and the {@code schedule} argument, with the forms
     * the flow allows.
     *
     * @throws IllegalArgumentException when the flow is not schedulable
     */
    static List<InputParameterSpec> createInputs(Capability capability, McpServerToolSpec tool) {
        SchedulableSpec schedulable = schedulableOf(capability, tool.getSchedule());
        if (schedulable == null) {
            throw new IllegalArgumentException("MCP tool '" + tool.getName() + "' schedules '"
                    + tool.getSchedule() + "', which is not a schedulable aggregate flow");
        }
        Map<String, String> bound = schedulable.getWith() == null ? Map.of()
                : schedulable.getWith();
        List<InputParameterSpec> inputs = new ArrayList<>();
        for (InputParameterSpec input : capability.lookupFlow(tool.getSchedule())
                .getInputParameters()) {
            if (input.getName() != null && !bound.containsKey(input.getName())) {
                inputs.add(input);
            }
        }
        inputs.add(scheduleInput(schedulable));
        return List.copyOf(inputs);
    }

    /** The {@code schedule} argument: one property per form the flow allows. */
    static InputParameterSpec scheduleInput(SchedulableSpec schedulable) {
        List<String> forms = schedulable.getForms();
        boolean recurring = forms.contains(AgentSchedules.CRON)
                || forms.contains(AgentSchedules.EVERY_MS);
        InputParameterSpec schedule = new InputParameterSpec();
        schedule.setName(SchedulableValidator.SCHEDULE_ARGUMENT);
        schedule.setType("object");
        schedule.setRequired(true);
        schedule.setAdditionalProperties(false);
        schedule.setDescription("When to run. Give exactly one of: " + String.join(", ", forms)
                + ". Two runs are at least " + schedulable.getMinIntervalMs() + " ms apart, and"
                + " the schedule ends " + schedulable.getMaxLifetimeMs() + " ms after it is"
                + " created at the latest" + (recurring ? ", or at endAt if sooner." : "."));
        if (forms.contains(AgentSchedules.AT)) {
            schedule.getProperties().add(property(AgentSchedules.AT, "string",
                    "Run once, at this RFC 3339 time with an offset, such as"
                            + " 2027-01-15T09:00:00Z.", "date-time"));
        }
        if (forms.contains(AgentSchedules.CRON)) {
            schedule.getProperties().add(property(AgentSchedules.CRON, "string",
                    "Run at the times of this five-field cron expression (minute, hour, day of"
                            + " month, month, day of week), such as 0 9 * * 1.", null));
            schedule.getProperties().add(property(AgentSchedules.TIMEZONE, "string",
                    "The IANA zone the cron is read in, such as Europe/Paris. UTC when left"
                            + " out. With cron only.", null));
        }
        if (forms.contains(AgentSchedules.EVERY_MS)) {
            InputParameterSpec every = property(AgentSchedules.EVERY_MS, "integer",
                    "Run every so many milliseconds, the first time one period from now.", null);
            every.setMinimum(Math.max(schedulable.getMinIntervalMs(), 60_000L));
            schedule.getProperties().add(every);
        }
        if (recurring) {
            schedule.getProperties().add(property(AgentSchedules.END_AT, "string",
                    "Stop at this RFC 3339 time. With cron or everyMs only.", "date-time"));
        }
        return schedule;
    }

    private static InputParameterSpec property(String name, String type, String description,
            String format) {
        InputParameterSpec property = new InputParameterSpec();
        property.setName(name);
        property.setType(type);
        property.setDescription(description);
        if (format != null) {
            property.setFormat(format);
        }
        return property;
    }

    private static SchedulableSpec schedulableOf(Capability capability, String ref) {
        if (ref == null || capability.getSpec() == null
                || capability.getSpec().getCapability() == null) {
            return null;
        }
        for (AggregateSpec aggregate : capability.getSpec().getCapability().getAggregates()
                .values()) {
            if (aggregate.getFlows() == null) {
                continue;
            }
            for (AggregateFlowSpec flow : aggregate.getFlows().values()) {
                if (ref.equals(aggregate.getNamespace() + "." + flow.getName())) {
                    return flow.getSchedulable();
                }
            }
        }
        return null;
    }

    private static McpServerSpec serverOf(Capability capability, String namespace) {
        if (namespace == null || capability.getSpec() == null
                || capability.getSpec().getCapability() == null) {
            return null;
        }
        for (io.ikanos.spec.exposes.ServerSpec server : capability.getSpec().getCapability()
                .getExposes()) {
            if (server instanceof McpServerSpec mcp && namespace.equals(mcp.getNamespace())) {
                return mcp;
            }
        }
        return null;
    }

    /** The flows the adapter's tools create schedules on. */
    static Set<String> flowsOf(McpServerSpec server) {
        Set<String> flows = new LinkedHashSet<>();
        for (McpServerToolSpec tool : server.getTools().values()) {
            if (tool != null && tool.getSchedule() != null) {
                flows.add(tool.getSchedule());
            }
        }
        return flows;
    }

    /**
     * Runs a tool that creates, lists or cancels schedules.
     *
     * @param arguments the tool's arguments, declared, defaulted and checked against their types
     */
    static McpSchema.CallToolResult call(Capability capability, String namespace,
            McpServerToolSpec tool, Map<String, Object> arguments) {
        McpServerSpec server = serverOf(capability, namespace);
        if (server == null) {
            return ToolHandler.textResult("Schedules are not available on this server", true);
        }
        EventsRuntime events = capability.getEvents();
        AgentSchedules schedules = events == null ? null : events.agentSchedules();
        if (schedules == null) {
            return ToolHandler.textResult("Schedules are not available on this server", true);
        }
        try {
            AgentSchedules.Principal principal = principal();
            if (tool.getSchedule() != null) {
                return create(schedules, tool, principal, arguments);
            }
            boolean all = isAdministrator(server);
            Set<String> flows = flowsOf(server);
            if (SchedulableValidator.ACTION_LIST.equals(tool.getScheduleAction())) {
                ObjectNode listed = IkanosMappers.json().createObjectNode();
                ArrayNode list = schedules.list(principal, flows, all);
                listed.set("schedules", list);
                return result(listed);
            }
            Object id = arguments == null ? null : arguments.get(SchedulableValidator.SCHEDULE_ID);
            if (!(id instanceof String scheduleId) || scheduleId.isBlank()) {
                return ToolHandler.textResult("'" + SchedulableValidator.SCHEDULE_ID
                        + "' is required: the scheduleId of the schedule to cancel", true);
            }
            schedules.cancel(scheduleId, principal, flows, all);
            // The same answer whether it was there, gone already or another caller's
            ObjectNode cancelled = IkanosMappers.json().createObjectNode();
            cancelled.put(SchedulableValidator.SCHEDULE_ID, scheduleId);
            cancelled.put("active", false);
            return result(cancelled);
        } catch (AgentSchedules.RefusedException e) {
            return ToolHandler.textResult(e.getMessage(), true);
        }
    }

    private static McpSchema.CallToolResult create(AgentSchedules schedules,
            McpServerToolSpec tool, AgentSchedules.Principal principal,
            Map<String, Object> arguments) {
        Map<String, Object> inputs = new LinkedHashMap<>(arguments == null ? Map.of()
                : arguments);
        Object when = inputs.remove(SchedulableValidator.SCHEDULE_ARGUMENT);
        JsonNode schedule = when == null ? null : IkanosMappers.json().valueToTree(when);
        return result(schedules.create(tool.getSchedule(), principal, inputs, schedule));
    }

    private static McpSchema.CallToolResult result(ObjectNode node) {
        Map<String, Object> structured = IkanosMappers.json().convertValue(node,
                new TypeReference<Map<String, Object>>() {});
        return new McpSchema.CallToolResult(List.of(ToolHandler.textContent(node.toString())),
                false, structured, null);
    }

    /**
     * Who is calling, as schedules are owned: the owner the transport bound this request to,
     * and the subject and client of its validated token, when it has one.
     *
     * @throws AgentSchedules.RefusedException for a caller no schedule can belong to: one let
     *         through without a credential, or whose token names neither a subject nor a client
     */
    static AgentSchedules.Principal principal() {
        String owner = McpCallContext.principal();
        String kind = kindOf(owner);
        if (CallerClaims.isAnonymous() || GUEST.equals(kind)) {
            throw new AgentSchedules.RefusedException("Schedules need a caller: this request"
                    + " carries no credential");
        }
        if (TOKEN.equals(kind)) {
            throw new AgentSchedules.RefusedException("Schedules need a caller that outlives"
                    + " its token: this token names neither a subject (sub) nor a client"
                    + " (client_id)");
        }
        Map<String, Object> claims = CallerClaims.currentValidatedClaims();
        String subject = claims == null ? null : text(claims.get("sub"));
        String clientId = claims == null ? null : text(claims.get("client_id"));
        if (claims == null && FORWARDED.equals(kind)) {
            // The identity a trusted gateway forwarded, which is what owns the schedule
            subject = partOf(owner, 2);
        }
        return new AgentSchedules.Principal(owner, subject, clientId);
    }

    private static String text(Object claim) {
        return claim instanceof String value ? value : null;
    }

    /** The kind of an owner {@link AgentIdentityResolver#ownerOf} made, or {@code null}. */
    static String kindOf(String owner) {
        return partOf(owner, 1);
    }

    /** A part of an owner {@link AgentIdentityResolver#ownerOf} made, or {@code null}. */
    private static String partOf(String owner, int index) {
        if (owner == null || !owner.startsWith("[")) {
            return null;
        }
        try {
            JsonNode parts = IkanosMappers.json().readTree(owner);
            return parts.isArray() && parts.size() > index && parts.get(index).isString()
                    ? parts.get(index).asString() : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Whether the caller's validated token carries the adapter's {@code schedules.adminScope}. */
    static boolean isAdministrator(McpServerSpec server) {
        McpSchedulesSpec schedules = server.getSchedules();
        if (schedules == null || schedules.getAdminScope() == null
                || schedules.getAdminScope().isBlank() || CallerClaims.isAnonymous()) {
            return false;
        }
        Map<String, Object> claims = CallerClaims.currentValidatedClaims();
        if (claims == null) {
            return false;
        }
        AuthorizationSpec requirement = new AuthorizationSpec();
        requirement.setScopes(List.of(schedules.getAdminScope()));
        return AccessControl.check(requirement, claims) == null;
    }
}
