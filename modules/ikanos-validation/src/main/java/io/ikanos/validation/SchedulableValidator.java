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
package io.ikanos.validation;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.aggregates.AggregateFlowSpec;
import io.ikanos.spec.aggregates.AggregateSpec;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.http.HttpClientOperationSpec;
import io.ikanos.spec.consumes.http.HttpClientResourceSpec;
import io.ikanos.spec.consumes.http.HttpClientSpec;
import io.ikanos.spec.consumes.http.OAuth2AuthenticationSpec;
import io.ikanos.spec.consumes.mcp.McpClientSpec;
import io.ikanos.spec.events.SchedulableSpec;
import io.ikanos.spec.events.ScheduleSpec;
import io.ikanos.spec.exposes.ImportedExposesSpec;
import io.ikanos.spec.exposes.ServerSpec;
import io.ikanos.spec.exposes.control.ControlServerSpec;
import io.ikanos.spec.exposes.control.DurabilitySpec;
import io.ikanos.spec.exposes.mcp.McpSchedulesSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.exposes.mcp.McpServerToolSpec;
import io.ikanos.spec.exposes.mcp.McpToolHintsSpec;
import io.ikanos.spec.exposes.mcp.McpTrustSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.NestedSteps;
import io.ikanos.spec.util.OperationStepCallSpec;
import io.ikanos.spec.util.OperationStepSpec;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The schedules callers create at run time: checks the flows that allow them
 * ({@code schedulable}) and the MCP tools that create, list and cancel them ({@code schedule} on
 * a tool, {@code schedules} on its adapter), and generates the list and cancel tools.
 *
 * <p>A scheduled run has no caller. A schedulable flow therefore reads nothing of the caller's
 * validated token ({@code auth.claims}), in its own steps, in the flows it calls or in the
 * consumed operations it reaches, and asks the caller nothing: its upstream calls use the
 * consumed adapters' own credentials.</p>
 */
public final class SchedulableValidator {

    /** The create tool's argument that says when the flow runs. */
    public static final String SCHEDULE_ARGUMENT = "schedule";

    /** What marks the generated tool that lists the caller's schedules. */
    public static final String ACTION_LIST = "list";

    /** What marks the generated tool that cancels a schedule. */
    public static final String ACTION_CANCEL = "cancel";

    /** The generated cancel tool's argument. */
    public static final String SCHEDULE_ID = "scheduleId";

    /** A read of the caller's validated token, in a template, a guard or a body marker. */
    private static final Pattern CALLER = Pattern.compile(
            "(?<![A-Za-z0-9_.$-])(?:this\\s*\\.\\s*)*" + Pattern.quote(Templates.CALLER_ROOT)
                    + "\\s*(?:\\.\\s*this\\s*)*"
                    + "(?:\\.\\s*claims\\b|\\[\\s*[\"']claims[\"']\\s*\\])");

    /** The fields whose text describes rather than runs. */
    private static final Set<String> PROSE = Set.of("description", "title", "summary",
            "examples", "tags");

    /** The maps whose keys are names the author gives, so that none of those is prose. */
    private static final Set<String> NAMES = Set.of("inputParameters", "outputParameters",
            "outParameters", "properties", "mappings", "fields", "documents", "operations",
            "resources", "procedures", "tools", "steps");

    /** The fields whose value is the author's own, at any depth: nothing in it is prose. */
    private static final Set<String> VALUES = Set.of("with", "body", "data", "value", "const",
            "default", "arguments", "headers", "tokenRequestParameters");

    private SchedulableValidator() {
    }

    /**
     * Adds the list and cancel tools an MCP adapter's {@code schedules} names to its tools, so
     * that everything downstream (tools/list, tool search, authorization) sees two ordinary
     * tools. A name a declared tool already has is left to {@link #check}, which refuses it.
     */
    public static void expand(IkanosSpec spec) {
        if (spec == null || spec.getCapability() == null
                || spec.getCapability().getExposes() == null) {
            return;
        }
        for (ServerSpec server : spec.getCapability().getExposes()) {
            if (!(server instanceof McpServerSpec mcp) || mcp.getSchedules() == null) {
                continue;
            }
            for (McpServerToolSpec tool : mcp.getTools().values()) {
                // Creating a schedule writes: an adapter's default readOnly hint is not its own
                if (tool != null && tool.getSchedule() != null && (tool.getHints() == null
                        || tool.getHints().getReadOnly() == null)) {
                    McpToolHintsSpec hints = tool.getHints() == null ? new McpToolHintsSpec()
                            : tool.getHints();
                    hints.setReadOnly(false);
                    tool.setHints(hints);
                }
            }
            McpSchedulesSpec schedules = mcp.getSchedules();
            if (schedules.getList() == null || schedules.getCancel() == null
                    || schedules.getList().equals(schedules.getCancel())) {
                continue;
            }
            if (!mcp.getTools().containsKey(schedules.getList())) {
                McpServerToolSpec list = generated(schedules.getList(), ACTION_LIST,
                        (schedules.sharesOwner()
                                ? "Lists the schedules created with this server's scheduling"
                                        + " tools that are still to run, whoever created them:"
                                        + " this server cannot tell its callers apart, so some"
                                        + " may not be yours. Each comes"
                                : "Lists the schedules you created, on the flows this server's"
                                        + " scheduling tools run, that are still to run: each")
                                + " with its scheduleId, flow, form, next time, expiry, inputs"
                                + " and whether its last time started a run."
                                + (schedules.getAdminScope() == null ? ""
                                        : " For an administrator, it lists every caller's"
                                                + " schedules: 'own' says which are yours, and"
                                                + " 'subject', 'clientId', 'issuer' and"
                                                + " 'adapter' who created each. 'truncated' says"
                                                + " that newer schedules of other callers are"
                                                + " left out."));
                McpToolHintsSpec hints = new McpToolHintsSpec();
                hints.setReadOnly(true);
                hints.setIdempotent(true);
                hints.setOpenWorld(false);
                list.setHints(hints);
                mcp.getTools().put(list.getName(), list);
            }
            if (!mcp.getTools().containsKey(schedules.getCancel())) {
                McpServerToolSpec cancel = generated(schedules.getCancel(), ACTION_CANCEL,
                        (schedules.sharesOwner()
                                ? "Cancels one of the schedules this server lists, by its"
                                        + " scheduleId, even one another caller created: it runs"
                                        + " no more."
                                : "Cancels one of the schedules you created, on the flows this server's"
                                        + " scheduling tools run, by its scheduleId:"
                                        + " it runs no more.")
                                + " Cancelling a schedule that is already gone succeeds; one of yours on a flow"
                                + " of another server is an error."
                                + (schedules.getAdminScope() == null ? ""
                                        : " For an administrator, it cancels any caller's"
                                                + " schedule: check 'own' in the list first."));
                InputParameterSpec id = new InputParameterSpec();
                id.setName(SCHEDULE_ID);
                id.setType("string");
                id.setRequired(true);
                id.setDescription("The scheduleId the scheduling tool returned, as the list"
                        + " tool gives it.");
                cancel.setInputParameters(Map.of(SCHEDULE_ID, id));
                McpToolHintsSpec hints = new McpToolHintsSpec();
                hints.setReadOnly(false);
                hints.setDestructive(true);
                hints.setIdempotent(true);
                hints.setOpenWorld(false);
                cancel.setHints(hints);
                mcp.getTools().put(cancel.getName(), cancel);
            }
        }
    }

    private static McpServerToolSpec generated(String name, String action, String description) {
        McpServerToolSpec tool = new McpServerToolSpec();
        tool.setName(name);
        tool.setDescription(description);
        tool.setScheduleAction(action);
        return tool;
    }

    /**
     * Checks the schedulable flows and the schedule tools of a capability, as it is before
     * {@link #expand}.
     *
     * @param flows the aggregate flows, by {@code namespace.flow}
     * @param imported the namespaces of the aggregates still imported from another file, whose
     *        flows are not seen here: {@code ikanos validate} does not resolve imports, while the
     *        engine checks once they are
     */
    static void check(IkanosSpec spec, Map<String, AggregateFlowSpec> flows,
            Set<String> imported, EventsValidator.Findings findings) {
        Map<String, AggregateFlowSpec> schedulable = new LinkedHashMap<>();
        flows.forEach((name, flow) -> {
            if (flow.getSchedulable() != null) {
                schedulable.put(name, flow);
            }
        });
        if (!schedulable.isEmpty()) {
            durability(spec, findings);
        }
        schedulable.forEach((name, flow) -> flow(spec, name, flow, flows, findings));
        List<ServerSpec> exposes = spec.getCapability().getExposes();
        if (exposes == null) {
            return;
        }
        for (ServerSpec server : exposes) {
            if (server instanceof McpServerSpec mcp) {
                adapter(mcp, flows, imported, findings);
            }
        }
    }

    private static void durability(IkanosSpec spec, EventsValidator.Findings findings) {
        DurabilitySpec durability = null;
        boolean unseen = false;
        List<ServerSpec> exposes = spec.getCapability().getExposes();
        if (exposes != null) {
            for (ServerSpec server : exposes) {
                if (server instanceof ControlServerSpec control && control.getDurability() != null) {
                    durability = control.getDurability();
                }
                unseen |= server instanceof ImportedExposesSpec;
            }
        }
        if (durability == null && unseen) {
            // The control port may be the import, which this check does not read
            return;
        }
        String mode = durability == null ? DurabilitySpec.MODE_NONE : durability.effectiveMode();
        if (!DurabilitySpec.MODE_LOCAL.equals(mode)
                && !DurabilitySpec.MODE_DISTRIBUTED.equals(mode)) {
            findings.errors().add("A flow is schedulable, and the schedules callers create are"
                    + " kept in the durability store, which durability mode '" + mode
                    + "' does not keep across a restart. Declare durability.mode 'local' or"
                    + " 'distributed' on the control port.");
            return;
        }
        if (durability.getSealingKey() == null || durability.getSealingKey().isBlank()) {
            findings.errors().add("A flow is schedulable, and the inputs of the schedules"
                    + " callers create are stored encrypted under durability.sealingKey, which"
                    + " is not declared: the next start could not open them. Declare"
                    + " durability.sealingKey on the control port.");
        }
    }

    private static void flow(IkanosSpec spec, String name, AggregateFlowSpec flow,
            Map<String, AggregateFlowSpec> flows, EventsValidator.Findings findings) {
        String where = "Flow '" + name + "'";
        SchedulableSpec schedulable = flow.getSchedulable();
        if (flow.getOn() != null) {
            findings.errors().add(where + " declares both 'schedulable' and 'on': a flow starts"
                    + " either on the schedules callers create or on its own trigger. Call it"
                    + " from a second flow for the other.");
        }
        if (flow.getUpload() != null) {
            findings.errors().add(where + " declares both 'schedulable' and 'upload': a"
                    + " schedule cannot keep a file.");
        }
        if (schedulable.getForms().isEmpty()) {
            findings.errors().add("The schedulable of " + where.toLowerCase().charAt(0)
                    + where.substring(1) + " lists no form: at, cron or everyMs.");
        }
        for (String form : schedulable.getForms()) {
            if (!SchedulableSpec.FORMS.contains(form)) {
                findings.errors().add(where + " allows the schedule form '" + form
                        + "', which is none of at, cron and everyMs.");
            }
        }
        bound(findings, where, "minIntervalMs", schedulable.getMinIntervalMs(),
                ScheduleSpec.MIN_PERIOD_MS, SchedulableSpec.MAX_LIFETIME_MS);
        bound(findings, where, "maxPerPrincipal", schedulable.getMaxPerPrincipal() == null ? null
                : schedulable.getMaxPerPrincipal().longValue(), 1,
                SchedulableSpec.MAX_PER_PRINCIPAL);
        bound(findings, where, "maxLifetimeMs", schedulable.getMaxLifetimeMs(),
                ScheduleSpec.MIN_PERIOD_MS, SchedulableSpec.MAX_LIFETIME_MS);
        if (schedulable.getMinIntervalMs() != null && schedulable.getMaxLifetimeMs() != null
                && schedulable.getMaxLifetimeMs() < schedulable.getMinIntervalMs()
                && schedulable.getForms().stream().anyMatch(f -> !SchedulableSpec.FORM_AT
                        .equals(f))) {
            findings.warnings().add(where + " lets a schedule live " + schedulable
                    .getMaxLifetimeMs() + " ms, less than the " + schedulable.getMinIntervalMs()
                    + " ms between two of its runs: a recurring schedule runs once at most.");
        }
        Map<String, InputParameterSpec> inputs = flow.getInputParameters() == null ? Map.of()
                : flow.getInputParameters();
        Map<String, String> with = schedulable.getWith() == null ? Map.of()
                : schedulable.getWith();
        for (String key : with.keySet()) {
            if (inputs.values().stream().noneMatch(input -> key.equals(input.getName()))) {
                findings.errors().add("The schedulable.with of " + lower(where) + " binds '"
                        + key + "', which is not an input of the flow. Declare it in"
                        + " inputParameters or remove it.");
            }
        }
        for (InputParameterSpec input : inputs.values()) {
            if (SCHEDULE_ARGUMENT.equals(input.getName())
                    && !with.containsKey(input.getName())) {
                findings.errors().add(where + " is schedulable and has an input named '"
                        + SCHEDULE_ARGUMENT + "', the name of the argument that says when it"
                        + " runs. Rename the input.");
            }
            if ("file".equals(input.getType())) {
                findings.errors().add(where + " is schedulable and takes a file ('"
                        + input.getName() + "'): a schedule cannot keep a file.");
            }
        }
        String asking = EventsValidator.asksCaller(name, flows, new LinkedHashSet<>());
        if (asking != null) {
            findings.errors().add(where + " is schedulable, and a scheduled run has no caller,"
                    + " but it reaches " + asking + ", which asks the caller: ask in a flow an"
                    + " exposed tool calls.");
        }
        String reading = readsCaller(name, flows, spec.getCapability().getConsumes(),
                new LinkedHashSet<>());
        if (reading != null) {
            findings.errors().add(where + " is schedulable, and a scheduled run has no caller,"
                    + " but " + reading + " reads the caller's token (auth.claims). A scheduled"
                    + " run calls upstream with the consumed adapter's own credentials: bind"
                    + " who created the schedule with schedulable.with"
                    + " ($.data.principal.subject, with $.data.principal.issuer and"
                    + " $.data.principal.adapter to tell apart the same subject of two issuers"
                    + " or adapters) instead, as a 'required' input: a creator whose token names no"
                    + " subject is then refused.");
        }
    }

    private static String lower(String where) {
        return where.substring(0, 1).toLowerCase() + where.substring(1);
    }

    private static void bound(EventsValidator.Findings findings, String where, String field,
            Long value, long least, long most) {
        if (value == null) {
            findings.errors().add(where + " is schedulable without '" + field + "': the three"
                    + " bounds (minIntervalMs, maxPerPrincipal, maxLifetimeMs) are required.");
        } else if (value < least || value > most) {
            findings.errors().add("The schedulable." + field + " of " + lower(where) + " is "
                    + value + ": it is at least " + least + " and at most " + most + ".");
        }
    }

    /**
     * What a flow reaches that reads the caller's validated token: the flow itself, a flow it
     * calls at any depth, or a consumed operation or adapter; {@code null} when nothing does.
     */
    static String readsCaller(String flowName, Map<String, AggregateFlowSpec> flows,
            List<ClientSpec> consumes, Set<String> visited) {
        AggregateFlowSpec flow = flows.get(flowName);
        if (flow == null || !visited.add(flowName)) {
            return null;
        }
        if (reads(IkanosMappers.json().valueToTree(flow))) {
            return "flow '" + flowName + "'";
        }
        List<String> called = new ArrayList<>();
        if (flow.getCall() != null && flow.getCall().getOperation() != null) {
            called.add(flow.getCall().getOperation());
        }
        for (OperationStepSpec step : NestedSteps.all(flow.getSteps())) {
            if (step instanceof OperationStepCallSpec call && call.getCall() != null) {
                called.add(call.getCall());
            }
        }
        for (String target : called) {
            if (flows.containsKey(target)) {
                String found = readsCaller(target, flows, consumes, visited);
                if (found != null) {
                    return found;
                }
                continue;
            }
            int dot = target.indexOf('.');
            if (dot <= 0 || consumes == null) {
                continue;
            }
            String namespace = target.substring(0, dot);
            String operation = target.substring(dot + 1);
            for (ClientSpec client : consumes) {
                if (namespace.equals(client.getNamespace()) && visited.add("consumed:" + target)
                        && readsCaller(client, operation)) {
                    return "consumed operation '" + target + "'";
                }
            }
        }
        return null;
    }

    /**
     * Whether a call of {@code operation} on a consumed adapter reads the caller's token: in the
     * operation itself, or in what the adapter sets on every call.
     */
    private static boolean readsCaller(ClientSpec client, String operation) {
        JsonNode adapter = IkanosMappers.json().valueToTree(client);
        if (client instanceof HttpClientSpec http) {
            for (HttpClientResourceSpec resource : http.getResources().values()) {
                for (HttpClientOperationSpec declared : resource.getOperations().values()) {
                    if (operation.equals(declared.getName())) {
                        JsonNode own = IkanosMappers.json().valueToTree(resource);
                        if (own instanceof ObjectNode node) {
                            node.remove("operations");
                        }
                        if (reads(IkanosMappers.json().valueToTree(declared)) || reads(own)) {
                            return true;
                        }
                    }
                }
            }
            return reads(without(adapter, "resources"));
        }
        if (client instanceof McpClientSpec mcp) {
            Object tool = mcp.getTools().get(operation);
            return (tool != null && reads(IkanosMappers.json().valueToTree(tool)))
                    || reads(without(adapter, "tools"));
        }
        // An adapter whose operations the document does not list one by one: all of it
        return reads(adapter);
    }

    private static JsonNode without(JsonNode adapter, String field) {
        if (adapter instanceof ObjectNode node) {
            node.remove(field);
            // What the adapter's events read belongs to no call of a flow
            node.remove("events");
            node.remove("webhooks");
        }
        return adapter;
    }

    /** Whether a declaration reads the caller's token in anything but its prose. */
    static boolean reads(JsonNode node) {
        return reads(node, false, false);
    }

    /**
     * @param names whether the keys of {@code node} are names the author gives
     * @param values whether {@code node} is a value of the author's own
     */
    private static boolean reads(JsonNode node, boolean names, boolean values) {
        if (node == null) {
            return false;
        }
        if (node.isString()) {
            return CALLER.matcher(node.asString()).find()
                    || Templates.readsCallerClaims(node.asString());
        }
        if (node.isObject()) {
            for (Map.Entry<String, JsonNode> entry : node.properties()) {
                String key = entry.getKey();
                if (CALLER.matcher(key).find()
                        || ((names || values || !PROSE.contains(key))
                                && reads(entry.getValue(), !names && NAMES.contains(key),
                                        values || (!names && VALUES.contains(key))))) {
                    return true;
                }
            }
            return false;
        }
        if (node.isArray()) {
            for (JsonNode item : node) {
                if (reads(item, false, values)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void adapter(McpServerSpec mcp, Map<String, AggregateFlowSpec> flows,
            Set<String> imported, EventsValidator.Findings findings) {
        String adapter = "The mcp adapter '" + mcp.getNamespace() + "'";
        McpSchedulesSpec schedules = mcp.getSchedules();
        List<String> creating = new ArrayList<>();
        for (McpServerToolSpec tool : mcp.getTools().values()) {
            if (tool == null || tool.getSchedule() == null) {
                continue;
            }
            creating.add(tool.getName());
            String where = "MCP tool '" + tool.getName() + "'";
            AggregateFlowSpec target = flows.get(tool.getSchedule());
            int dot = tool.getSchedule().indexOf('.');
            if (target == null && dot > 0
                    && imported.contains(tool.getSchedule().substring(0, dot))) {
                // A flow of an import this check does not read
            } else if (target == null) {
                findings.errors().add(where + " schedules '" + tool.getSchedule()
                        + "', which is not an aggregate flow.");
            } else if (target.getSchedulable() == null) {
                findings.errors().add(where + " schedules flow '" + tool.getSchedule()
                        + "', which does not declare 'schedulable': the flow's author decides"
                        + " whether callers may schedule it, and within which bounds.");
            }
            if (tool.getHints() != null && Boolean.TRUE.equals(tool.getHints().getReadOnly())) {
                findings.errors().add(where + " creates schedules and declares"
                        + " 'hints.readOnly: true': creating a schedule writes, and arranges for"
                        + " its flow to run. Remove the hint.");
            }
            if (tool.getRef() != null || tool.getCall() != null
                    || (tool.getSteps() != null && !tool.getSteps().isEmpty())
                    || tool.getWith() != null || !tool.getInputParameters().isEmpty()
                    || !tool.getInputParameterSets().isEmpty()
                    || !tool.getOutputParameters().isEmpty() || !tool.getMappings().isEmpty()
                    || !tool.getContent().isEmpty() || tool.getDownload() != null
                    || tool.getUi() != null) {
                findings.errors().add(where + " declares 'schedule' beside what defines an"
                        + " execution or a result (ref, call, steps, with, mappings, inputs,"
                        + " outputs, content, download or ui): it only creates a schedule on"
                        + " the flow, whose inputs it takes.");
            }
            if (schedules == null) {
                findings.errors().add(where + " creates schedules, but " + lower(adapter)
                        + " declares no 'schedules': a caller that can create a schedule must"
                        + " be able to list and cancel it. Declare schedules.list and"
                        + " schedules.cancel.");
            }
        }
        if (!creating.isEmpty() || schedules != null) {
            owner(mcp, adapter, schedules != null && schedules.sharesOwner(), findings);
        }
        if (schedules == null) {
            return;
        }
        if (schedules.getList() == null || schedules.getCancel() == null) {
            findings.errors().add("The schedules of " + lower(adapter) + " name both tools:"
                    + " list and cancel.");
            return;
        }
        if (schedules.getList().equals(schedules.getCancel())) {
            findings.errors().add("The schedules of " + lower(adapter) + " give list and cancel"
                    + " the same name '" + schedules.getList() + "'.");
        }
        for (String name : List.of(schedules.getList(), schedules.getCancel())) {
            McpServerToolSpec declared = mcp.getTools().get(name);
            if (declared != null && declared.getScheduleAction() == null) {
                findings.errors().add("The schedules of " + lower(adapter) + " name the tool '"
                        + name + "', which 'tools' already declares: the list and cancel tools"
                        + " are generated, under names of their own.");
            }
        }
        if (creating.isEmpty()) {
            findings.errors().add(adapter + " declares 'schedules', but none of its tools"
                    + " creates one: give a tool 'schedule: <namespace>.<flow>', or remove"
                    + " 'schedules'.");
        }
        if (schedules.getAdminScope() != null && validatesTokens(mcp) && trustsForwarded(mcp)) {
            findings.errors().add("The schedules.adminScope of " + lower(adapter)
                    + " does not go with 'trust' with mode 'forwarded': the scopes may be those"
                    + " of the gateway's own token, which would make each of its callers an"
                    + " administrator.");
        } else if (schedules.getAdminScope() != null && !validatesTokens(mcp)) {
            findings.errors().add("The schedules.adminScope of " + lower(adapter)
                    + " needs 'authentication: oauth2', over HTTP: a scope is read from the"
                    + " caller's validated token.");
        } else if (schedules.getAdminScope() != null
                && mcp.getAuthentication() instanceof OAuth2AuthenticationSpec oauth2
                && (oauth2.getScopes() == null
                        || !oauth2.getScopes().contains(schedules.getAdminScope()))) {
            findings.errors().add("The schedules.adminScope of " + lower(adapter) + " is '"
                    + schedules.getAdminScope() + "', which is not listed in"
                    + " 'authentication.scopes': list it, so that clients learn of it.");
        }
    }

    /**
     * Refuses schedule tools on an adapter that cannot tell its callers apart, unless it
     * declares that they own their schedules together, and that declaration on one that can.
     */
    private static void owner(McpServerSpec mcp, String adapter, boolean shared,
            EventsValidator.Findings findings) {
        boolean named = namesCallers(mcp);
        if (!named && !shared) {
            findings.errors().add(adapter + " lets callers create, list and cancel schedules, but "
                    + whyUnnamed(mcp) + ": all of them would be one owner, so each would see and"
                    + " cancel the others' schedules, inputs included, and they would share one"
                    + " maxPerPrincipal. " + (validatesTokens(mcp)
                            ? "Keep one of the two: remove 'trust' when each caller sends their"
                                    + " own token, or authenticate the gateway another way, such"
                                    + " as 'bearer', when it forwards the caller."
                            : "Declare 'authentication: oauth2' on the adapter, over HTTP, or"
                                    + " 'trust' with mode 'forwarded' behind a gateway that names"
                                    + " the caller.")
                    + " If a single agent uses this adapter, or its callers may manage"
                    + " each other's schedules, declare 'schedules.sharedOwner: true'.");
        } else if (named && shared) {
            findings.errors().add(adapter + " declares 'schedules.sharedOwner: true', but its"
                    + " authentication names each caller, who owns their own schedules. Remove"
                    + " 'sharedOwner': it is for an adapter that cannot tell its callers apart.");
        }
    }

    /** Whether the adapter validates OAuth 2.1 tokens: stdio runs no authentication. */
    private static boolean validatesTokens(McpServerSpec mcp) {
        return !mcp.isStdio() && mcp.getAuthentication() instanceof OAuth2AuthenticationSpec;
    }

    /**
     * Whether the adapter learns who is calling: from a validated token, or from a trusted
     * gateway. A {@code basic}, {@code digest}, {@code bearer} or {@code apikey} credential is
     * one the callers share. An adapter with both does not: the token may be the gateway's own,
     * the same for all its callers, or the caller's, passed on, and nothing says which.
     */
    static boolean namesCallers(McpServerSpec mcp) {
        return validatesTokens(mcp) != trustsForwarded(mcp);
    }

    /** Whether a trusted gateway forwards who is calling: stdio has none. */
    private static boolean trustsForwarded(McpServerSpec mcp) {
        return !mcp.isStdio() && mcp.getTrust() != null
                && McpTrustSpec.MODE_FORWARDED.equals(mcp.getTrust().getMode());
    }

    private static String whyUnnamed(McpServerSpec mcp) {
        if (mcp.isStdio()) {
            return "its transport, stdio, authenticates nobody";
        }
        if (validatesTokens(mcp)) {
            return "with both 'authentication: oauth2' and 'trust' with mode 'forwarded', it"
                    + " cannot tell a caller's token from the gateway's own";
        }
        return mcp.getAuthentication() == null ? "it declares no authentication that names them"
                : "its authentication, '" + mcp.getAuthentication().getType() + "', is one"
                        + " credential that names no caller";
    }
}
