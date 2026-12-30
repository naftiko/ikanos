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

import java.time.DateTimeException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import dev.cel.common.types.CelType;
import dev.cel.common.types.SimpleType;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.aggregates.AggregateFlowSpec;
import io.ikanos.spec.aggregates.AggregateSpec;
import io.ikanos.spec.aggregates.ImportedAggregateSpec;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.http.ConsumedMtlsAuthenticationSpec;
import io.ikanos.spec.consumes.http.HttpClientSpec;
import io.ikanos.spec.consumes.http.ImportedConsumesHttpSpec;
import io.ikanos.spec.consumes.kafka.KafkaAuthenticationSpec;
import io.ikanos.spec.consumes.kafka.KafkaClientSpec;
import io.ikanos.spec.consumes.mcp.McpClientSpec;
import io.ikanos.spec.events.EventContractSpec;
import io.ikanos.spec.events.EventDeliverySpec;
import io.ikanos.spec.events.EventPayloadParameterSpec;
import io.ikanos.spec.events.EventSourceSpec;
import io.ikanos.spec.events.EventWindowSpec;
import io.ikanos.spec.events.FlowTriggerSpec;
import io.ikanos.spec.events.McpExposedEventSpec;
import io.ikanos.spec.events.ScheduleSpec;
import io.ikanos.spec.events.WebhooksSpec;
import io.ikanos.spec.exposes.ServerSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.exposes.rest.RestServerOperationSpec;
import io.ikanos.spec.exposes.rest.RestServerResourceSpec;
import io.ikanos.spec.exposes.rest.RestServerSpec;
import io.ikanos.spec.scripting.OperationStepScriptSpec;
import io.ikanos.spec.util.NestedSteps;
import io.ikanos.spec.util.OperationStepAwaitSpec;
import io.ikanos.spec.util.OperationStepCallSpec;
import io.ikanos.spec.util.OperationStepElicitSpec;
import io.ikanos.spec.util.OperationStepEmitSpec;
import io.ikanos.spec.util.OperationStepRootsSpec;
import io.ikanos.spec.util.OperationStepSampleSpec;
import io.ikanos.spec.util.OperationStepSpec;
import io.ikanos.validation.EventExpressions.Result;
import io.ikanos.validation.EventExpressions.Scope;

/**
 * Checks the MCP Events declarations of a capability when it loads and in
 * {@code ikanos validate} (#1465): event sources and webhooks of consumed adapters, contracts and
 * triggers of aggregates, {@code emit} and {@code await} steps, and the event types of exposed MCP
 * adapters.
 *
 * <ul>
 * <li>Every reference resolves: an {@code emit} step and an exposed {@code ref} name an aggregate
 * contract; a trigger and an {@code await} step name a consumed source or a contract; an exposed
 * {@code source} names a consumed source; the operations a source polls and a {@code webhooks}
 * block registers with are operations of the same adapter.</li>
 * <li>A {@code webhook} delivery needs the adapter's {@code webhooks}, and an {@code mcp}
 * delivery a consumed {@code mcp} adapter. A direct route's steps are {@code call} and
 * {@code script} steps only.</li>
 * <li>Every expression type-checks against the roots of its site ({@link EventExpressions}). In
 * {@code await.match}, a name that is neither a root, an input nor a step is a warning, as for an
 * {@code onlyIf}.</li>
 * <li>An input, a {@code with} key or a step may not take the name of an event root where a guard
 * reads that root next to inputs and step names: {@code event} in a flow with an {@code await}
 * step, and {@code data}, {@code eventId}, {@code name} or {@code timestamp} for a step of a
 * direct route.</li>
 * </ul>
 *
 * <p>These declarations are not run yet: {@link #declared} lists them for the engine, which
 * refuses to load a capability that has any.</p>
 */
public final class EventsValidator {

    /** What a check found. */
    public record Findings(List<String> errors, List<String> warnings) {
    }

    /** The roots a direct route's step guards read next to its step names. */
    static final Set<String> DIRECT_ROUTE_ROOTS = Set.of(EventExpressions.DATA,
            EventExpressions.EVENT_ID, EventExpressions.NAME, EventExpressions.TIMESTAMP);
    /** The roots {@code await.match} reads next to the flow's inputs and step names. */
    static final Set<String> AWAIT_ROOTS = Set.of(EventExpressions.EVENT);

    private EventsValidator() {
    }

    /** A consumed event source and its adapter. */
    private record Source(ClientSpec client, EventSourceSpec spec) {
    }

    /** The sources and contracts of a capability, by {@code namespace.name}. */
    /**
     * @param importedAggregates the namespaces of the aggregates still imported from another
     *        file, whose contracts this check cannot see: {@code ikanos validate} reads the
     *        document without resolving its imports, while the engine resolves them first
     * @param importedAdapters the same for consumed adapters, whose event sources are not seen
     */
    private record Index(Map<String, Source> sources, Map<String, EventContractSpec> contracts,
            Set<String> importedAggregates, Set<String> importedAdapters) {

        boolean exists(String event) {
            return sources.containsKey(event) || contracts.containsKey(event)
                    || isImportedContract(event) || isImportedSource(event);
        }

        /** Whether the event may be a contract of an aggregate imported from another file. */
        boolean isImportedContract(String event) {
            return importedAggregates.contains(namespaceOf(event));
        }

        /** Whether the event may be a source of a consumed adapter imported from another file. */
        boolean isImportedSource(String event) {
            return importedAdapters.contains(namespaceOf(event));
        }

        private static String namespaceOf(String event) {
            int dot = event.indexOf('.');
            return dot > 0 ? event.substring(0, dot) : "";
        }

        /** The payload fields of an event, or {@code null} when it is unknown. */
        Map<String, EventPayloadParameterSpec> payload(String event) {
            Source source = sources.get(event);
            if (source != null) {
                return source.spec().getOutputParameters();
            }
            EventContractSpec contract = contracts.get(event);
            return contract != null ? contract.getOutputParameters() : null;
        }

        /** The payload of the only event, or {@code null} for several, which read any data. */
        Map<String, EventPayloadParameterSpec> payload(List<String> events) {
            return events.size() == 1 ? payload(events.get(0)) : null;
        }
    }

    /**
     * @throws IllegalArgumentException naming each error
     */
    public static void validate(IkanosSpec spec) {
        List<String> errors = check(spec).errors();
        if (!errors.isEmpty()) {
            throw new IllegalArgumentException(String.join("; ", errors));
        }
    }

    /** @return the errors and the warnings of the events declarations */
    public static Findings check(IkanosSpec spec) {
        Findings findings = new Findings(new ArrayList<>(), new ArrayList<>());
        if (spec == null || spec.getCapability() == null) {
            return findings;
        }
        Index index = index(spec);
        List<ClientSpec> consumes = spec.getCapability().getConsumes();
        if (consumes != null) {
            for (ClientSpec client : consumes) {
                checkClient(client, findings);
            }
        }
        Map<String, AggregateSpec> aggregates = spec.getCapability().getAggregates();
        Map<String, AggregateFlowSpec> flows = new LinkedHashMap<>();
        if (aggregates != null) {
            for (AggregateSpec aggregate : aggregates.values()) {
                if (aggregate.getFlows() != null) {
                    aggregate.getFlows().values().forEach(flow -> flows.put(
                            aggregate.getNamespace() + "." + flow.getName(), flow));
                }
            }
        }
        flows.forEach((name, flow) -> checkFlow(name, flow, index, flows, findings));
        // The schedules callers create at run time: schedulable flows and their tools
        SchedulableValidator.check(spec, flows, index.importedAggregates(), findings);
        io.ikanos.spec.exposes.control.ScriptingManagementSpec scripting = scripting(spec);
        String location = scripting == null ? null : scripting.getDefaultLocation();
        String language = scripting == null ? null : scripting.getDefaultLanguage();
        flows.forEach((name, flow) -> {
            if (flow.getOn() != null) {
                EventScripts.check(NestedSteps.all(flow.getSteps()), "flow '" + name + "'",
                        location, language, findings.warnings());
            }
        });
        List<ServerSpec> exposes = spec.getCapability().getExposes();
        if (exposes != null) {
            for (ServerSpec server : exposes) {
                if (server instanceof McpServerSpec mcp) {
                    for (McpExposedEventSpec event : mcp.getEvents().values()) {
                        checkExposed(mcp.getNamespace(), event, index, findings);
                    }
                }
                outsideFlows(server, findings);
            }
        }
        return findings;
    }

    /** The {@code management.scripting} of the control port, or {@code null}. */
    private static io.ikanos.spec.exposes.control.ScriptingManagementSpec scripting(
            IkanosSpec spec) {
        if (spec.getCapability().getExposes() == null) {
            return null;
        }
        for (ServerSpec server : spec.getCapability().getExposes()) {
            if (server instanceof io.ikanos.spec.exposes.control.ControlServerSpec control
                    && control.getManagement() != null
                    && control.getManagement().getScripting() != null) {
                return control.getManagement().getScripting();
            }
        }
        return null;
    }

    /**
     * Refuses an {@code emit} or {@code await} step in the steps of an exposed unit (an MCP tool,
     * resource or prompt, a REST operation), at any depth: an event is emitted and awaited by a
     * flow of an aggregate, which an exposed unit reaches with {@code ref}.
     */
    private static void outsideFlows(ServerSpec server, Findings findings) {
        if (server instanceof McpServerSpec mcp) {
            if (mcp.getTools() != null) {
                mcp.getTools().forEach((name, tool) -> outsideFlows(tool.getSteps(),
                        "MCP tool '" + name + "'", findings));
            }
            if (mcp.getResources() != null) {
                mcp.getResources().forEach((name, resource) -> outsideFlows(resource.getSteps(),
                        "MCP resource '" + name + "'", findings));
            }
            if (mcp.getPrompts() != null) {
                mcp.getPrompts().forEach((name, prompt) -> outsideFlows(prompt.getSteps(),
                        "MCP prompt '" + name + "'", findings));
            }
        } else if (server instanceof RestServerSpec rest && rest.getResources() != null) {
            for (RestServerResourceSpec resource : rest.getResources().values()) {
                if (resource.getOperations() == null) {
                    continue;
                }
                for (RestServerOperationSpec operation : resource.getOperations().values()) {
                    outsideFlows(operation.getSteps(), "REST operation '" + operation.getMethod()
                            + " " + resource.getPath() + "'", findings);
                }
            }
        }
    }

    private static void outsideFlows(Map<String, OperationStepSpec> steps, String where,
            Findings findings) {
        if (steps == null) {
            return;
        }
        for (OperationStepSpec step : NestedSteps.all(steps)) {
            if (step instanceof OperationStepEmitSpec || step instanceof OperationStepAwaitSpec) {
                findings.errors().add("Step '" + step.getName() + "' of " + where + " is an "
                        + step.getType() + " step, which runs only in a flow of an aggregate:"
                        + " move the steps to a flow and reach it with ref.");
            }
        }
    }

    /**
     * The places of a capability that declare MCP Events, which the engine does not run yet:
     * consumed {@code events} and {@code webhooks}, aggregate {@code events}, flow triggers,
     * {@code emit} and {@code await} steps, and exposed MCP {@code events}.
     *
     * @return each place, such as {@code "the webhooks of consumed adapter 'registry'"}; empty when
     *         none
     */
    public static List<String> declared(IkanosSpec spec) {
        List<String> places = new ArrayList<>();
        if (spec == null || spec.getCapability() == null) {
            return places;
        }
        if (spec.getCapability().getConsumes() != null) {
            for (ClientSpec client : spec.getCapability().getConsumes()) {
                if (client.getWebhooks() != null) {
                    places.add("the webhooks of consumed adapter '" + client.getNamespace() + "'");
                }
                if (!client.getEvents().isEmpty()) {
                    places.add("the events of consumed adapter '" + client.getNamespace() + "'");
                }
            }
        }
        if (spec.getCapability().getAggregates() != null) {
            for (AggregateSpec aggregate : spec.getCapability().getAggregates().values()) {
                if (!aggregate.getEvents().isEmpty()) {
                    places.add("the events of aggregate '" + aggregate.getNamespace() + "'");
                }
                if (aggregate.getFlows() == null) {
                    continue;
                }
                for (AggregateFlowSpec flow : aggregate.getFlows().values()) {
                    String where = "flow '" + aggregate.getNamespace() + "." + flow.getName() + "'";
                    if (flow.getOn() != null) {
                        places.add("the trigger (on) of " + where);
                    }
                    for (OperationStepSpec step : NestedSteps.all(flow.getSteps())) {
                        if (step instanceof OperationStepEmitSpec
                                || step instanceof OperationStepAwaitSpec) {
                            places.add("step '" + step.getName() + "' (" + step.getType() + ") of "
                                    + where);
                        }
                    }
                }
            }
        }
        if (spec.getCapability().getExposes() != null) {
            for (ServerSpec server : spec.getCapability().getExposes()) {
                if (server instanceof McpServerSpec mcp && !mcp.getEvents().isEmpty()) {
                    places.add("the events of MCP adapter '" + mcp.getNamespace() + "'");
                }
            }
        }
        return places;
    }

    /**
     * The places of a capability that declare what the engine does not run yet: an
     * {@code await} step's {@code lookbackMs} (B4: consumed events are not kept to look back on)
     * and Kafka share groups. The engine runs the rest: aggregate contracts, {@code emit} and
     * {@code await} steps, webhook, poll, upstream MCP, stream and Kafka sources, flow triggers,
     * ordered and stateful ones included, and exposed MCP {@code events}.
     *
     * @return each place, such as {@code "the lookbackMs of step 'wait' (await) of flow
     *         'voyages.clear'"}; empty when none
     */
    public static List<String> notRunYet(IkanosSpec spec) {
        List<String> places = new ArrayList<>();
        if (spec == null || spec.getCapability() == null) {
            return places;
        }
        if (spec.getCapability().getConsumes() != null) {
            for (ClientSpec client : spec.getCapability().getConsumes()) {
                for (Map.Entry<String, EventSourceSpec> source : client.getEvents().entrySet()) {
                    EventDeliverySpec delivery = source.getValue().getDelivery();
                    if (delivery != null && EventDeliverySpec.SHARE.equals(delivery.getGroup())) {
                        places.add("event source '" + client.getNamespace() + "."
                                + source.getKey() + "' (a Kafka share group)");
                    }
                }
            }
        }
        if (spec.getCapability().getAggregates() != null) {
            for (AggregateSpec aggregate : spec.getCapability().getAggregates().values()) {
                if (aggregate.getFlows() == null) {
                    continue;
                }
                for (AggregateFlowSpec flow : aggregate.getFlows().values()) {
                    String where = "flow '" + aggregate.getNamespace() + "." + flow.getName() + "'";
                    for (OperationStepSpec step : NestedSteps.all(flow.getSteps())) {
                        if (step instanceof OperationStepAwaitSpec await
                                && await.getLookbackMs() != null) {
                            places.add("the lookbackMs of step '" + step.getName() + "' ("
                                    + step.getType() + ") of " + where);
                        }
                    }
                }
            }
        }
        return places;
    }

    /**
     * The variables of the webhook endpoint ({@code publicUrl}) and secrets that no binding gives:
     * they render from the bindings alone, once, when the capability loads, never from an event.
     * Also those of a stream's {@code subscribe} that neither {@code cursor}, its {@code with}
     * nor a binding gives.
     *
     * @param bindings the capability bindings, each key by name and under its namespace
     * @return one error per field that uses such a variable; empty when every one is bound
     */
    public static List<String> findUnboundVariables(IkanosSpec spec,
            Map<String, Object> bindings) {
        List<String> errors = new ArrayList<>();
        if (spec == null || spec.getCapability() == null
                || spec.getCapability().getConsumes() == null) {
            return errors;
        }
        for (ClientSpec client : spec.getCapability().getConsumes()) {
            for (Map.Entry<String, EventSourceSpec> source : client.getEvents().entrySet()) {
                EventDeliverySpec delivery = source.getValue().getDelivery();
                if (delivery != null && delivery.getSubscribe() != null) {
                    // Rendered with the checkpoint, the with inputs and the bindings
                    Map<String, Object> scope = new HashMap<>(
                            bindings != null ? bindings : Map.of());
                    scope.put("cursor", "");
                    if (delivery.getWith() != null) {
                        delivery.getWith().keySet().forEach(key -> scope.putIfAbsent(key, ""));
                    }
                    List<String> missing = Templates.unresolvedVariables(
                            delivery.getSubscribe(), scope);
                    if (!missing.isEmpty()) {
                        errors.add("The subscribe of event source '" + client.getNamespace()
                                + "." + source.getKey() + "' uses " + String.join(", ", missing)
                                + ", which neither cursor, its with, nor a key of"
                                + " capability.binds gives.");
                    }
                }
            }
            WebhooksSpec webhooks = client.getWebhooks();
            if (webhooks == null) {
                continue;
            }
            String where = "The webhooks of consumed adapter '" + client.getNamespace() + "'";
            unbound(webhooks.getPublicUrl(), where + ", publicUrl", bindings, errors);
            if (webhooks.getVerification() != null) {
                List<String> secrets = webhooks.getVerification().getSecrets();
                for (int i = 0; i < secrets.size(); i++) {
                    unbound(secrets.get(i), where + ", verification secret " + (i + 1), bindings,
                            errors);
                }
            }
        }
        return errors;
    }

    private static void unbound(String template, String where, Map<String, Object> bindings,
            List<String> errors) {
        if (template == null) {
            return;
        }
        // The message names the variables only, never a value: a secret may be bound
        Map<String, Object> values = bindings != null ? bindings : Map.of();
        List<String> missing = Templates.unresolvedVariables(template, values);
        if (!missing.isEmpty()) {
            errors.add(where + " uses " + String.join(", ", missing) + ", which no key of"
                    + " capability.binds gives: it renders from the bindings alone.");
        }
        // A whole bind namespace would render every value it holds (#942): name one key
        List<String> namespaces = Templates.namespaceVariables(template, values);
        if (!namespaces.isEmpty()) {
            errors.add(where + " uses " + String.join(", ", namespaces) + ", a whole bind"
                    + " namespace rather than one of its keys: name a key, such as"
                    + " {{namespace.KEY}}.");
        }
    }

    private static Index index(IkanosSpec spec) {
        Map<String, Source> sources = new LinkedHashMap<>();
        Map<String, EventContractSpec> contracts = new LinkedHashMap<>();
        Set<String> importedAdapters = new LinkedHashSet<>();
        Set<String> importedAggregates = new LinkedHashSet<>();
        if (spec.getCapability().getConsumes() != null) {
            for (ClientSpec client : spec.getCapability().getConsumes()) {
                if (client instanceof ImportedConsumesHttpSpec) {
                    addImported(importedAdapters, client::getNamespace);
                    continue;
                }
                for (Map.Entry<String, EventSourceSpec> source : client.getEvents().entrySet()) {
                    sources.put(client.getNamespace() + "." + source.getKey(),
                            new Source(client, source.getValue()));
                }
            }
        }
        if (spec.getCapability().getAggregates() != null) {
            for (AggregateSpec aggregate : spec.getCapability().getAggregates().values()) {
                if (aggregate instanceof ImportedAggregateSpec imports) {
                    addImported(importedAggregates, imports::getEffectiveNamespace);
                    continue;
                }
                for (Map.Entry<String, EventContractSpec> contract
                        : aggregate.getEvents().entrySet()) {
                    contracts.put(aggregate.getNamespace() + "." + contract.getKey(),
                            contract.getValue());
                }
            }
        }
        return new Index(sources, contracts, importedAggregates, importedAdapters);
    }

    private static void addImported(Set<String> imported,
            java.util.function.Supplier<String> namespace) {
        try {
            imported.add(namespace.get());
        } catch (IllegalStateException e) {
            // An import whose namespace is not read yet: nothing to tolerate under its name
        }
    }

    // ---------------------------------------------------------------------------------------
    // Consumed adapters
    // ---------------------------------------------------------------------------------------

    /**
     * The Kafka consumer properties the engine sets itself: the brokers, the security, the
     * group and its offsets, the isolation and the deserializers.
     */
    static final Set<String> KAFKA_RESERVED = Set.of("bootstrap.servers", "security.protocol",
            "sasl.mechanism", "sasl.jaas.config", "group.id", "group.protocol",
            "enable.auto.commit", "auto.offset.reset", "isolation.level", "key.deserializer",
            "value.deserializer");

    /** A Kafka adapter sets no property the engine sets, and sends no password in clear. */
    private static void checkKafka(KafkaClientSpec kafka, Findings findings) {
        String where = "Consumed kafka adapter '" + kafka.getNamespace() + "'";
        for (String property : kafka.getProperties().keySet()) {
            if (KAFKA_RESERVED.contains(property)) {
                findings.errors().add(where + " sets property '" + property + "', which the"
                        + " engine sets itself: declare it with the adapter's own fields, or"
                        + " leave it out.");
            }
        }
        KafkaAuthenticationSpec authentication = kafka.getAuthentication();
        if (authentication != null
                && KafkaAuthenticationSpec.PLAIN.equals(authentication.getMechanism())
                && !kafka.usesTls()) {
            findings.errors().add(where + " authenticates with SASL PLAIN without tls, which"
                    + " would send the password in clear: set tls: true, or use SCRAM.");
        }
    }

    private static void checkClient(ClientSpec client, Findings findings) {
        String namespace = client.getNamespace();
        if (client instanceof KafkaClientSpec kafka) {
            checkKafka(kafka, findings);
        }
        for (Map.Entry<String, EventSourceSpec> entry : client.getEvents().entrySet()) {
            EventSourceSpec source = entry.getValue();
            String where = "event source '" + namespace + "." + entry.getKey() + "'";
            EventDeliverySpec delivery = source.getDelivery();
            if (delivery == null || delivery.getType() == null) {
                continue;
            }
            switch (delivery.getType()) {
                case EventDeliverySpec.WEBHOOK -> {
                    if (client.getWebhooks() == null) {
                        findings.errors().add("The " + where + " is delivered by webhook, but"
                                + " consumed adapter '" + namespace + "' declares no webhooks.");
                    }
                    expression(findings, "The match of " + where, delivery.getMatch(),
                            Result.BOOLEAN, new Scope()
                                    .root(EventExpressions.HEADERS, EventExpressions.STRING_MAP)
                                    .root(EventExpressions.BODY, SimpleType.DYN));
                }
                case EventDeliverySpec.MCP -> {
                    if (!(client instanceof McpClientSpec)) {
                        findings.errors().add("The " + where + " is an upstream MCP event, but"
                                + " consumed adapter '" + namespace + "' is not an mcp adapter.");
                    }
                }
                case EventDeliverySpec.POLL -> operation(findings, "The poll call of " + where,
                        delivery.getCall(), client);
                case EventDeliverySpec.STREAM -> checkStream(client, delivery, where, findings);
                case EventDeliverySpec.KAFKA -> {
                    if (!(client instanceof KafkaClientSpec)) {
                        findings.errors().add("The " + where + " is delivered by kafka, but"
                                + " consumed adapter '" + namespace + "' is not a kafka"
                                + " adapter.");
                    }
                    expression(findings, "The match of " + where, delivery.getMatch(),
                            Result.BOOLEAN, kafkaRoots(new Scope()));
                }
                default -> {
                    // The schema refuses any other type
                }
            }
            String eventId = source.getEventId();
            if (eventId != null && !EventSourceSpec.isJsonPath(eventId)) {
                expression(findings, "The eventId of " + where, eventId, Result.KEY,
                        deliveryRoots(delivery.getType()));
            }
            String key = source.getKey();
            if (key != null && !EventSourceSpec.isJsonPath(key)) {
                expression(findings, "The key of " + where, key, Result.KEY,
                        deliveryRoots(delivery.getType()));
            }
        }
        WebhooksSpec webhooks = client.getWebhooks();
        if (webhooks == null) {
            return;
        }
        String where = "the webhooks of consumed adapter '" + namespace + "'";
        if (webhooks.getVerification() != null) {
            WebhooksSpec.Verification verification = webhooks.getVerification();
            expression(findings, "The signedContent of " + where,
                    verification.getSignedContent(), Result.STRING, rawRequest());
            expression(findings, "The verification timestamp of " + where,
                    verification.getTimestamp(), Result.NUMBER, rawRequest());
        }
        if (webhooks.getRegister() != null) {
            operation(findings, "The register call of " + where,
                    webhooks.getRegister().getCall(), client);
            WebhooksSpec.Exists exists = webhooks.getRegister().getExists();
            if (exists != null) {
                operation(findings, "The register exists call of " + where, exists.getCall(),
                        client);
                expression(findings, "The register exists match of " + where, exists.getMatch(),
                        Result.BOOLEAN, new Scope()
                                .root(EventExpressions.RESULT, SimpleType.DYN)
                                .root(EventExpressions.PUBLIC_URL, SimpleType.STRING));
            }
        }
        if (webhooks.getUnregister() != null) {
            operation(findings, "The unregister call of " + where,
                    webhooks.getUnregister().getCall(), client);
        }
    }

    /**
     * The names a CEL {@code eventId} or {@code key} reads: the top-level fields of the delivery
     * document of its delivery type.
     */
    static Scope deliveryRoots(String type) {
        Scope scope = new Scope();
        switch (type) {
            case EventDeliverySpec.WEBHOOK -> scope
                    .root(EventExpressions.HEADERS, EventExpressions.STRING_MAP)
                    .root(EventExpressions.BODY, SimpleType.DYN);
            case EventDeliverySpec.POLL -> scope.root(EventExpressions.ITEM, SimpleType.DYN);
            case EventDeliverySpec.STREAM -> streamRoots(scope);
            case EventDeliverySpec.KAFKA -> kafkaRoots(scope);
            default -> scope.root(EventExpressions.EVENT_ID, SimpleType.STRING)
                    .root(EventExpressions.NAME, SimpleType.STRING)
                    .root(EventExpressions.TIMESTAMP, SimpleType.STRING)
                    .root(EventExpressions.DATA, SimpleType.DYN);
        }
        return scope;
    }

    /** The fields of a Kafka record: where it is, its key, headers and time, and its value. */
    private static Scope kafkaRoots(Scope scope) {
        return scope.root(EventExpressions.TOPIC, SimpleType.STRING)
                .root(EventExpressions.PARTITION, SimpleType.INT)
                .root(EventExpressions.OFFSET, SimpleType.INT)
                .root(EventExpressions.KEY, SimpleType.STRING)
                .root(EventExpressions.HEADERS, EventExpressions.STRING_MAP)
                .root(EventExpressions.TIMESTAMP, SimpleType.STRING)
                .root(EventExpressions.DELETED, SimpleType.BOOL)
                .root(EventExpressions.DATA, SimpleType.DYN);
    }

    /** The fields of a stream message: the SSE event ID and type, and the message. */
    private static Scope streamRoots(Scope scope) {
        return scope.root(EventExpressions.ID, SimpleType.STRING)
                .root(EventExpressions.STREAM_EVENT, SimpleType.STRING)
                .root(EventExpressions.DATA, SimpleType.DYN);
    }

    /**
     * A {@code stream} delivery opens an operation of an HTTP adapter (an {@code oas} adapter is
     * one once expanded), and only a WebSocket sends {@code subscribe}.
     */
    private static void checkStream(ClientSpec client, EventDeliverySpec delivery, String where,
            Findings findings) {
        if (!(client instanceof HttpClientSpec http)) {
            findings.errors().add("The " + where + " is delivered by stream, but consumed adapter"
                    + " '" + client.getNamespace() + "' is a " + client.getType() + " adapter:"
                    + " this engine reads streams of http and oas adapters only.");
        } else if (EventDeliverySpec.WEBSOCKET.equals(delivery.getProtocol())
                && (http.getTunnel() != null || http.getAuthentication()
                        instanceof ConsumedMtlsAuthenticationSpec)) {
            // The WebSocket client has its own connection: neither the tunnel nor the client
            // certificate of the adapter's HTTP client applies to it
            findings.errors().add("The " + where + " is a websocket stream, but consumed adapter"
                    + " '" + client.getNamespace() + "' declares a " + (http.getTunnel() != null
                            ? "tunnel" : "client certificate (mtls)") + ", which this engine"
                    + " does not apply to WebSocket connections.");
        }
        operation(findings, "The stream call of " + where, delivery.getCall(), client);
        if (delivery.getSubscribe() != null
                && !EventDeliverySpec.WEBSOCKET.equals(delivery.getProtocol())) {
            findings.errors().add("The " + where + " declares subscribe, which only a websocket"
                    + " stream sends.");
        }
        expression(findings, "The match of " + where, delivery.getMatch(), Result.BOOLEAN,
                streamRoots(new Scope()));
    }

    /** The roots of the verification fields: the headers, and the body as received. */
    private static Scope rawRequest() {
        return new Scope().root(EventExpressions.HEADERS, EventExpressions.STRING_MAP)
                .root(EventExpressions.BODY, SimpleType.STRING);
    }

    /**
     * An operation an adapter calls for its own events must be one of its own. Its name is checked
     * on HTTP and MCP adapters, whose operations the document lists; the others are checked
     * against their contract when the adapter is built.
     */
    private static void operation(Findings findings, String label, String call,
            ClientSpec client) {
        if (call == null) {
            return;
        }
        int dot = call.indexOf('.');
        String namespace = dot < 0 ? call : call.substring(0, dot);
        if (!namespace.equals(client.getNamespace())) {
            findings.errors().add(label + " is '" + call + "', but it must call an operation of"
                    + " consumed adapter '" + client.getNamespace() + "' itself.");
            return;
        }
        String name = call.substring(dot + 1);
        if (InferredToolCallResolver.listsOperations(client)
                && !InferredToolCallResolver.declares(client, name)) {
            findings.errors().add(label + " is '" + call + "', but consumed adapter '"
                    + client.getNamespace() + "' has no operation '" + name + "'.");
        }
    }

    // ---------------------------------------------------------------------------------------
    // Aggregates
    // ---------------------------------------------------------------------------------------

    private static void checkFlow(String flowName, AggregateFlowSpec flow, Index index,
            Map<String, AggregateFlowSpec> flows, Findings findings) {
        String where = "flow '" + flowName + "'";
        FlowTriggerSpec on = flow.getOn();
        if (on != null) {
            List<String> events = on.getEventNames();
            for (String event : events) {
                if (!index.exists(event)) {
                    findings.errors().add("The trigger (on) of " + where + " names event '"
                            + event + "', which is neither a consumed event source nor an"
                            + " aggregate contract.");
                }
            }
            Scope when = new Scope();
            when.envelopeRoots(when.data(index.payload(events)));
            expression(findings, "The on.when of " + where, on.getWhen(), Result.BOOLEAN, when);
            Scope key = new Scope();
            key.envelopeRoots(key.data(index.payload(events)));
            expression(findings, "The on.key of " + where, on.getKey(), Result.KEY, key);
            triggerInputs(findings, where, flow, on);
            if (on.getSchedule() != null) {
                schedule(findings, where, on);
            } else {
                ordered(findings, where, on, index);
                stateful(findings, where, on);
            }
        }
        List<OperationStepSpec> steps = NestedSteps.all(flow.getSteps());
        if (on != null) {
            String asking = asksCaller(flowName, flows, new LinkedHashSet<>());
            if (asking != null) {
                findings.errors().add(where.substring(0, 1).toUpperCase() + where.substring(1)
                        + " starts on events (on), which have no caller, but reaches "
                        + asking + ", which asks the caller: ask in a flow an exposed tool"
                        + " calls.");
            }
        }
        calledAwait(findings, where, flow, flows);
        Set<String> visible = visibleNames(flow, steps);
        boolean awaits = false;
        for (OperationStepSpec step : steps) {
            String stepWhere = "step '" + step.getName() + "' of " + where;
            if (step instanceof OperationStepEmitSpec emit && emit.getEvent() != null) {
                EventContractSpec contract = index.contracts().get(emit.getEvent());
                if (contract != null) {
                    emitFields(findings, stepWhere, emit, contract);
                } else if (!index.isImportedContract(emit.getEvent())) {
                    findings.errors().add("The emit " + stepWhere + " names '" + emit.getEvent()
                            + "', which is not an event contract of an aggregate: only contracts"
                            + " are emitted.");
                }
            } else if (step instanceof OperationStepAwaitSpec await) {
                awaits = true;
                awaitPlace(findings, stepWhere, flow, on, await);
                List<String> events = await.getEventNames();
                for (String event : events) {
                    if (!index.exists(event)) {
                        findings.errors().add("The await " + stepWhere + " names event '" + event
                                + "', which is neither a consumed event source nor an aggregate"
                                + " contract.");
                    }
                }
                Scope scope = new Scope();
                scope.root(EventExpressions.EVENT,
                        scope.envelope(scope.data(index.payload(events))));
                scope.dyn(visible).open();
                EventExpressions.Check check = expression(findings, "The match of " + stepWhere,
                        await.getMatch(), Result.BOOLEAN, scope);
                if (check != null) {
                    for (String name : check.undeclared()) {
                        findings.warnings().add("The match of " + stepWhere + " reads '" + name
                                + "', which is neither the awaited event, an input nor a step of"
                                + " the flow: " + StepGuardValidator.whenAbsent(false));
                    }
                }
            }
        }
        if (awaits) {
            reserved(findings, where, AWAIT_ROOTS, inputNames(flow), steps,
                    "its await steps read the arriving event under that name");
        }
    }

    /**
     * Where an {@code await} step runs: a top-level step of a flow that starts on events, whose
     * execution is parked while it waits, not an ordered one, whose lane it would hold; and its
     * {@code match} holds an equality an arriving event finds its waits through
     * ({@link AwaitMatch}).
     */
    private static void awaitPlace(Findings findings, String stepWhere, AggregateFlowSpec flow,
            FlowTriggerSpec on, OperationStepAwaitSpec await) {
        if (on == null) {
            findings.errors().add("The await " + stepWhere + " is in a flow that does not start"
                    + " on events (on): only an execution started by an event waits for"
                    + " another. Declare on, or move the step to such a flow.");
        } else if (on.getOrdered() != null) {
            findings.errors().add("The await " + stepWhere + " is in a flow ordered by "
                    + on.getOrdered() + ": a waiting execution would hold its lane. Remove"
                    + " ordered, or the await.");
        }
        if (flow.getSteps() == null || flow.getSteps().values().stream().noneMatch(step -> step == await)) {
            findings.errors().add("The await " + stepWhere + " is nested in another step: an"
                    + " await is a top-level step of its flow.");
        }
        if (await.getMatch() != null && StepGuard.parseError(await.getMatch()) == null
                && AwaitMatch.of(await.getMatch()) == null) {
            findings.errors().add("The match of the await " + stepWhere + " has no top-level =="
                    + " between a field of the event and a value known when the step starts,"
                    + " such as event.data.imo == imo, through which an arriving event finds"
                    + " its waits (not under || or !).");
        }
        if (await.getOnTimeout() != null && !OperationStepAwaitSpec.TIMEOUT_FAIL.equals(
                await.getOnTimeout()) && !await.continuesOnTimeout()) {
            findings.errors().add("The await " + stepWhere + " declares onTimeout '"
                    + await.getOnTimeout() + "': use fail or continue.");
        }
    }

    /**
     * {@code on.ordered} needs events that carry what it orders on: an ordering key ({@code key}:
     * a source that declares {@code key}, or a Kafka source, whose record key is its default), or
     * a partition ({@code partition}: a Kafka source). An aggregate contract carries neither.
     */
    static void ordered(Findings findings, String where, FlowTriggerSpec on, Index index) {
        String ordered = on.getOrdered();
        if (ordered == null) {
            return;
        }
        for (String event : on.getEventNames()) {
            Source source = index.sources().get(event);
            if (source == null) {
                if (index.contracts().containsKey(event)) {
                    findings.errors().add("The trigger (on) of " + where + " is ordered by "
                            + ordered + ", but event '" + event + "' is an aggregate contract,"
                            + " which carries no " + ordered + ": order the flow on consumed"
                            + " sources only.");
                }
                continue;
            }
            boolean kafka = source.spec().getDelivery() != null
                    && EventDeliverySpec.KAFKA.equals(source.spec().getDelivery().getType());
            if (FlowTriggerSpec.ORDERED_PARTITION.equals(ordered)) {
                if (!kafka) {
                    findings.errors().add("The trigger (on) of " + where + " is ordered by"
                            + " partition, but event source '" + event + "' has no partitions:"
                            + " order it by key.");
                }
            } else if (source.spec().getKey() == null && !kafka) {
                findings.errors().add("The trigger (on) of " + where + " is ordered by key, but"
                        + " event source '" + event + "' declares no key: declare the source's"
                        + " key, such as the ship or the order each event is about.");
            }
        }
    }

    /** The root a correlation's {@code complete} predicate reads. */
    public static final String CORRELATION = "correlation";

    /** The fields of {@code $.correlation} a source's name may not take. */
    static final Set<String> CORRELATION_FIELDS = Set.of("key", "count", "events");

    /** The most hopping windows one event may fall in: {@code sizeMs / advanceMs}. */
    public static final long MAX_HOPS = 100;

    /**
     * Checks the stateful options of a trigger (phase 3): at most one of {@code correlate},
     * {@code window}, {@code debounce} and {@code throttle}; the fields of each only with it;
     * and the bounds of open issue B7, without which their state would grow with no limit: a
     * correlation needs {@code withinMs} and {@code maxEvents}, a window {@code maxEvents}, and
     * a hopping window at most {@value #MAX_HOPS} windows per event.
     */
    static void stateful(Findings findings, String where, FlowTriggerSpec on) {
        List<String> options = on.getStatefulOptions();
        String prefix = "The trigger (on) of " + where;
        if (options.size() > 1) {
            findings.errors().add(prefix + " declares " + String.join(" and ", options)
                    + ": a trigger keeps one kind of state, so declare one of them.");
        }
        String option = options.isEmpty() ? null : options.get(0);
        boolean correlates = on.getCorrelate() != null;
        boolean windowed = on.getWindow() != null;
        if (!correlates) {
            for (String field : new String[] {"complete", "withinMs", "onTimeout"}) {
                if (declared(on, field)) {
                    findings.errors().add(prefix + " declares " + field + " without correlate:"
                            + " it applies to a correlation only.");
                }
            }
        }
        if (!correlates && !windowed) {
            for (String field : new String[] {"maxEvents", "onOverflow"}) {
                if (declared(on, field)) {
                    findings.errors().add(prefix + " declares " + field + " without correlate"
                            + " or window: it bounds their events only.");
                }
            }
        }
        if (on.getGroupBy() != null && (option == null || correlates)) {
            findings.errors().add(prefix + " declares groupBy " + (correlates
                    ? "with correlate, whose key is correlate itself" : "without window, debounce"
                            + " or throttle") + ": remove it.");
        }
        if (option != null && on.getKeyTtlMs() != null) {
            findings.errors().add(prefix + " declares keyTtlMs with " + option + ", which keeps"
                    + " its own state: it drops a repeat of an event's ID for as long as the store"
                    + " keeps it. Remove keyTtlMs.");
        }
        if (option != null && on.getKey() != null) {
            // The buffer drops a repeat of the key for good: a key shared by several events
            // would let one through, ever
            findings.errors().add(prefix + " declares key with " + option + ", which drops a"
                    + " repeat of the key for as long as the store keeps it, so a key shared by"
                    + " several events would take only the first: remove key (the event ID is"
                    + " the key).");
        }
        if (correlates) {
            if (on.getComplete() == null) {
                findings.errors().add(prefix + " correlates without complete: declare when a"
                        + " correlation is complete (all, count: n or a condition).");
            }
            if (on.getWithinMs() == null) {
                findings.errors().add(prefix + " correlates without withinMs: a correlation"
                        + " must end, or its state grows with every key that never completes."
                        + " Declare how long it waits for its events.");
            }
            if (on.getMaxEvents() == null) {
                findings.errors().add(prefix + " correlates without maxEvents: declare the most"
                        + " events one correlation keeps.");
            }
            Integer count = on.getCompleteCount();
            if (count != null && on.getMaxEvents() != null && count > on.getMaxEvents()) {
                findings.errors().add(prefix + " completes at " + count + " events but keeps"
                        + " at most " + on.getMaxEvents() + " (maxEvents): it could never"
                        + " complete.");
            }
            if (on.getComplete() != null && count == null && !(on.getComplete() instanceof String)) {
                findings.errors().add(prefix + " has a complete that is neither all, count: n"
                        + " nor a condition.");
            }
            Scope scope = new Scope();
            scope.root(CORRELATION, EventExpressions.DYN_MAP);
            expression(findings, "The on.complete of " + where, on.getCompletePredicate(),
                    Result.BOOLEAN, scope);
            Map<String, String> names = new LinkedHashMap<>();
            for (String event : on.getEventNames()) {
                String name = event.substring(event.indexOf('.') + 1);
                if (CORRELATION_FIELDS.contains(name)) {
                    findings.errors().add(prefix + " correlates event '" + event + "', whose"
                            + " name '" + name + "' is a field of $.correlation: give the source"
                            + " or contract another name.");
                }
                String other = names.put(name, event);
                if (other != null) {
                    findings.errors().add(prefix + " correlates '" + other + "' and '" + event
                            + "', which share the name '" + name + "' under $.correlation:"
                            + " rename one.");
                }
            }
        }
        if (windowed) {
            if (on.getMaxEvents() == null) {
                findings.errors().add(prefix + " has a window without maxEvents: declare the"
                        + " most events one window keeps.");
            }
            EventWindowSpec window = on.getWindow();
            Long size = window.getSizeMs();
            Long advance = window.getAdvanceMs();
            String kind = window.getKind();
            if (EventWindowSpec.HOPPING.equals(kind)) {
                if (advance == null) {
                    findings.errors().add(prefix + " has a hopping window without advanceMs.");
                } else if (size != null && advance >= size) {
                    findings.errors().add(prefix + " has a hopping window whose advanceMs is"
                            + " not less than its sizeMs: use a tumbling window.");
                } else if (size != null && Math.ceilDiv(size, advance) > MAX_HOPS) {
                    findings.errors().add(prefix + " has a hopping window in which each event"
                            + " falls in " + Math.ceilDiv(size, advance) + " windows, more than "
                            + MAX_HOPS + ": raise advanceMs.");
                }
            } else if (advance != null) {
                findings.errors().add(prefix + " declares advanceMs on a " + kind + " window:"
                        + " only a hopping window advances.");
            }
            if (EventWindowSpec.SESSION.equals(kind)
                    && on.getOnOverflow() != null) {
                findings.errors().add(prefix + " declares onOverflow on a session window, which"
                        + " closes when it holds maxEvents: remove it.");
            }
        }
    }

    /** Whether the trigger declares the correlation or bound field {@code field}. */
    private static boolean declared(FlowTriggerSpec on, String field) {
        return switch (field) {
            case "complete" -> on.getComplete() != null;
            case "withinMs" -> on.getWithinMs() != null;
            case "onTimeout" -> on.getOnTimeout() != null;
            case "maxEvents" -> on.getMaxEvents() != null;
            case "onOverflow" -> on.getOnOverflow() != null;
            default -> false;
        };
    }

    /**
     * A flow that calls a flow with an {@code await} step, as its {@code call} or from a step at
     * any depth: the await would park the caller's execution, inside the step that calls (a
     * {@code forEach} item, a {@code parallel} track), or holding the caller's lane, so the
     * checks of {@link #awaitPlace} would not hold. An await runs in the flow an event starts.
     */
    private static void calledAwait(Findings findings, String where, AggregateFlowSpec flow,
            Map<String, AggregateFlowSpec> flows) {
        Set<String> called = new LinkedHashSet<>();
        if (flow.getCall() != null && flow.getCall().getOperation() != null) {
            called.add(flow.getCall().getOperation());
        }
        for (OperationStepSpec step : NestedSteps.all(flow.getSteps())) {
            if (step instanceof OperationStepCallSpec call && call.getCall() != null) {
                called.add(call.getCall());
            }
        }
        for (String name : called) {
            AggregateFlowSpec callee = flows.get(name);
            if (callee == null) {
                continue;
            }
            for (OperationStepSpec step : NestedSteps.all(callee.getSteps())) {
                if (step instanceof OperationStepAwaitSpec) {
                    findings.errors().add(where.substring(0, 1).toUpperCase() + where.substring(1)
                            + " calls flow '" + name + "', whose step '" + step.getName()
                            + "' awaits an event: an await runs only in the flow an event"
                            + " starts, not in a flow another calls. Move the await to the"
                            + " flow that starts on events.");
                    break;
                }
            }
        }
    }

    /**
     * The first {@code elicit}, {@code sample} or {@code roots} step a flow reaches, in its own
     * steps or in the flows it calls at any depth, as {@code <type> step '<name>' of flow
     * '<flow>'}; {@code null} when none.
     */
    static String asksCaller(String flowName, Map<String, AggregateFlowSpec> flows,
            Set<String> visited) {
        AggregateFlowSpec flow = flows.get(flowName);
        if (flow == null || !visited.add(flowName)) {
            return null;
        }
        if (flow.getCall() != null && flow.getCall().getOperation() != null) {
            String found = asksCaller(flow.getCall().getOperation(), flows, visited);
            if (found != null) {
                return found;
            }
        }
        for (OperationStepSpec step : NestedSteps.all(flow.getSteps())) {
            if (step instanceof OperationStepElicitSpec || step instanceof OperationStepSampleSpec
                    || step instanceof OperationStepRootsSpec) {
                return step.getType() + " step '" + step.getName() + "' of flow '" + flowName
                        + "'";
            }
            if (step instanceof OperationStepCallSpec call && call.getCall() != null) {
                String found = asksCaller(call.getCall(), flows, visited);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    /**
     * Checks an {@code emit} step's {@code with} against its contract's {@code outputParameters}:
     * each key names a field of the contract, and each field the contract marks
     * {@code required} is set, since the event would otherwise break its own payload schema.
     */
    static void emitFields(Findings findings, String stepWhere, OperationStepEmitSpec emit,
            EventContractSpec contract) {
        Map<String, EventPayloadParameterSpec> fields = contract.getOutputParameters() == null
                ? Map.of() : contract.getOutputParameters();
        Map<String, Object> with = emit.getWith() == null ? Map.of() : emit.getWith();
        for (String key : with.keySet()) {
            if (!fields.containsKey(key)) {
                findings.errors().add("The with of the emit " + stepWhere + " sets '" + key
                        + "', which is not a field of contract '" + emit.getEvent()
                        + "'. Its fields are " + (fields.isEmpty() ? "none"
                                : "'" + String.join("', '", fields.keySet()) + "'")
                        + ".");
            }
        }
        for (Map.Entry<String, EventPayloadParameterSpec> field : fields.entrySet()) {
            if (Boolean.TRUE.equals(field.getValue().getRequired())
                    && !with.containsKey(field.getKey())) {
                findings.errors().add("The emit " + stepWhere + " does not set '"
                        + field.getKey() + "', a required field of contract '" + emit.getEvent()
                        + "'. Set it in the step's with.");
            }
        }
    }

    /**
     * Checks the trigger's {@code with} against the flow's inputs: each key names an input, and
     * each required input without a {@code default} is bound, since an event gives a triggered
     * execution no other value.
     */
    static void triggerInputs(Findings findings, String where, AggregateFlowSpec flow,
            FlowTriggerSpec on) {
        Map<String, InputParameterSpec> inputs = flow.getInputParameters() == null ? Map.of()
                : flow.getInputParameters();
        Set<String> declared = new LinkedHashSet<>();
        for (InputParameterSpec input : inputs.values()) {
            if (input.getName() != null) {
                declared.add(input.getName());
            }
        }
        Map<String, String> with = on.getWith() == null ? Map.of() : on.getWith();
        for (String key : with.keySet()) {
            if (!declared.contains(key)) {
                findings.errors().add("The on.with of " + where + " binds '" + key
                        + "', which is not an input of the flow. Declare it in inputParameters"
                        + " or remove it.");
            }
        }
        for (InputParameterSpec input : inputs.values()) {
            if (input.getName() != null && input.isRequired() && input.getDefaultValue() == null
                    && !with.containsKey(input.getName())) {
                findings.errors().add("The required input '" + input.getName() + "' of " + where
                        + " is not bound by on.with, so an event could never start the flow."
                        + " Bind it from the event, give it a default, or make it optional.");
            }
        }
    }

    /** The most missed times a schedule's {@code maxCatchUp} can ask for. */
    static final int MAX_CATCH_UP_LIMIT = 10_000;

    /**
     * A trigger's {@code schedule}: one form ({@code cron} or {@code everyMs}), a cron and a zone
     * that read, a period of a minute at least, bounds in order, and none of the options that
     * only events have.
     */
    static void schedule(Findings findings, String where, FlowTriggerSpec on) {
        ScheduleSpec schedule = on.getSchedule();
        String label = "The on.schedule of " + where;
        List<String> errors = findings.errors();
        if (!on.getEventNames().isEmpty()) {
            errors.add(label + " is declared beside " + (on.getEvent() != null ? "event"
                    : "events") + ": a flow starts on a schedule or on events, not both. Start a"
                    + " second flow on the events, or emit an event from the scheduled flow.");
        }
        // As the schema: the stateful options, their fields, and what reads an event source
        Map<String, Object> eventOnly = new LinkedHashMap<>();
        eventOnly.put("correlate", on.getCorrelate());
        eventOnly.put("complete", on.getComplete());
        eventOnly.put("withinMs", on.getWithinMs());
        eventOnly.put("onTimeout", on.getOnTimeout());
        eventOnly.put("window", on.getWindow());
        eventOnly.put("groupBy", on.getGroupBy());
        eventOnly.put("debounce", on.getDebounce());
        eventOnly.put("throttle", on.getThrottle());
        eventOnly.put("maxEvents", on.getMaxEvents());
        eventOnly.put("onOverflow", on.getOnOverflow());
        eventOnly.put("keyTtlMs", on.getKeyTtlMs());
        eventOnly.put("ordered", on.getOrdered());
        List<String> refused = new ArrayList<>();
        eventOnly.forEach((option, value) -> {
            if (value != null) {
                refused.add(option);
            }
        });
        for (String option : refused) {
            errors.add(label + " is declared beside " + option + ", which only a trigger on"
                    + " events reads. Remove " + option + ".");
        }
        if ((schedule.getCron() == null) == (schedule.getEveryMs() == null)) {
            errors.add(label + " declares " + (schedule.getCron() == null ? "neither" : "both")
                    + " cron and everyMs: declare exactly one.");
        }
        if (schedule.getCron() != null) {
            try {
                CronExpression.parse(schedule.getCron());
            } catch (IllegalArgumentException e) {
                errors.add("The cron '" + schedule.getCron() + "' of " + where + " is not valid: "
                        + e.getMessage() + ".");
            }
        }
        if (schedule.getTimezone() != null) {
            try {
                ZoneId.of(schedule.getTimezone());
            } catch (DateTimeException e) {
                errors.add("The timezone '" + schedule.getTimezone() + "' of the schedule of "
                        + where + " is not an IANA time zone, such as Europe/Paris.");
            }
            if (schedule.getCron() == null && schedule.getEveryMs() != null) {
                findings.warnings().add("The timezone of the schedule of " + where + " is not"
                        + " read: everyMs counts a fixed period, whatever the zone.");
            }
        }
        Long every = schedule.getEveryMs();
        if (every != null && every < ScheduleSpec.MIN_PERIOD_MS) {
            errors.add("The everyMs of the schedule of " + where + " is " + every
                    + ": a schedule fires once a minute at most (" + ScheduleSpec.MIN_PERIOD_MS
                    + ").");
        }
        Instant start = scheduleBound(findings, where, "startAt", schedule.getStartAt());
        Instant end = scheduleBound(findings, where, "endAt", schedule.getEndAt());
        if (start != null && end != null && !end.isAfter(start)) {
            errors.add("The endAt of the schedule of " + where + " is not after its startAt:"
                    + " it would never fire.");
        }
        if (schedule.getOverlap() != null && !Set.of(ScheduleSpec.OVERLAP_SKIP,
                ScheduleSpec.OVERLAP_QUEUE, ScheduleSpec.OVERLAP_ALLOW)
                .contains(schedule.getOverlap())) {
            errors.add("The overlap of the schedule of " + where + " is '"
                    + schedule.getOverlap() + "': declare skip, queue or allow.");
        }
        if (schedule.getCatchUp() != null && !Set.of(ScheduleSpec.CATCH_UP_NONE,
                ScheduleSpec.CATCH_UP_ONE, ScheduleSpec.CATCH_UP_ALL)
                .contains(schedule.getCatchUp())) {
            errors.add("The catchUp of the schedule of " + where + " is '"
                    + schedule.getCatchUp() + "': declare none, one or all.");
        }
        Integer max = schedule.getMaxCatchUp();
        if (max != null && (max < 1 || max > MAX_CATCH_UP_LIMIT)) {
            errors.add("The maxCatchUp of the schedule of " + where + " is " + max
                    + ": declare from 1 to " + MAX_CATCH_UP_LIMIT + ".");
        }
        Long jitter = schedule.getJitterMs();
        if (jitter != null && jitter < 0) {
            errors.add("The jitterMs of the schedule of " + where + " is negative.");
        } else if (jitter != null && every != null && jitter >= every) {
            errors.add("The jitterMs of the schedule of " + where + " (" + jitter
                    + ") is not less than its everyMs (" + every + "): a firing could be"
                    + " delayed past the next one.");
        }
    }

    private static Instant scheduleBound(Findings findings, String where, String field,
            String value) {
        if (value == null) {
            return null;
        }
        try {
            return OffsetDateTime.parse(value.strip()).toInstant();
        } catch (DateTimeException e) {
            findings.errors().add("The " + field + " '" + value + "' of the schedule of " + where
                    + " is not an RFC 3339 time, such as 2027-01-01T00:00:00Z.");
            return null;
        }
    }

    /** The names a guard of the flow can read: inputs, {@code with} keys and steps. */
    private static Set<String> visibleNames(AggregateFlowSpec flow,
            List<OperationStepSpec> steps) {
        Set<String> names = new LinkedHashSet<>(inputNames(flow));
        names.add(Templates.CALLER_ROOT);
        names.add(StepOutcomeNames.ROOT);
        for (OperationStepSpec step : steps) {
            if (step.getName() != null) {
                names.add(step.getName());
            }
        }
        for (String name : List.copyOf(names)) {
            names.add(GuardNames.snake(name));
        }
        return names;
    }

    private static Set<String> inputNames(AggregateFlowSpec flow) {
        Set<String> names = new LinkedHashSet<>();
        if (flow.getInputParameters() != null) {
            for (InputParameterSpec input : flow.getInputParameters().values()) {
                if (input.getName() != null) {
                    names.add(input.getName());
                }
            }
        }
        if (flow.getWith() != null) {
            names.addAll(flow.getWith().keySet());
        }
        return names;
    }

    /**
     * Refuses an input, a {@code with} key or a step named after a root that a guard of the unit
     * reads next to them: the root would hide it, or it the root.
     */
    static void reserved(Findings findings, String where, Set<String> roots, Set<String> inputs,
            List<OperationStepSpec> steps, String why) {
        for (String input : inputs) {
            if (roots.contains(input) || roots.contains(GuardNames.snake(input))) {
                findings.errors().add("An input or a 'with' key of " + where + " is named '"
                        + input + "', which is reserved: " + why + ". Rename it.");
            }
        }
        for (OperationStepSpec step : steps) {
            String name = step.getName();
            if (name != null && (roots.contains(name) || roots.contains(GuardNames.snake(name)))) {
                findings.errors().add("Step '" + name + "' of " + where + " is named after a"
                        + " reserved name: " + why + ". Rename it.");
            }
        }
    }

    // ---------------------------------------------------------------------------------------
    // Exposed MCP events
    // ---------------------------------------------------------------------------------------

    private static void checkExposed(String server, McpExposedEventSpec event, Index index,
            Findings findings) {
        String where = "MCP event '" + event.getName() + "' of adapter '" + server + "'";
        Map<String, EventPayloadParameterSpec> payload = null;
        if (event.getRef() != null) {
            if (!index.contracts().containsKey(event.getRef())
                    && !index.isImportedContract(event.getRef())) {
                findings.errors().add("The ref of " + where + " is '" + event.getRef()
                        + "', which is not an event contract of an aggregate.");
            } else {
                payload = index.payload(event.getRef());
            }
        }
        if (event.getSource() != null) {
            if (!index.sources().containsKey(event.getSource())
                    && !index.isImportedSource(event.getSource())) {
                findings.errors().add("The source of " + where + " is '" + event.getSource()
                        + "', which is not an event source of a consumed adapter.");
            } else {
                payload = index.payload(event.getSource());
            }
        }
        Scope filter = new Scope();
        filter.envelopeRoots(filter.data(payload));
        filter.root(EventExpressions.ARGS, arguments(filter, event.getInputParameters()));
        expression(findings, "The filter of " + where, event.getFilter(), Result.BOOLEAN, filter);
        Scope when = new Scope();
        when.envelopeRoots(when.data(payload));
        expression(findings, "The when of " + where, event.getWhen(), Result.BOOLEAN, when);
        List<OperationStepSpec> steps = NestedSteps.all(event.getSteps());
        for (OperationStepSpec step : event.getSteps().values()) {
            if (!(step instanceof OperationStepCallSpec) && !(step instanceof OperationStepScriptSpec)) {
                findings.errors().add("Step '" + step.getName() + "' of " + where + " is a "
                        + step.getType() + " step, but a direct route enriches an event with call"
                        + " and script steps only.");
            }
            String error = StepGuard.parseError(step.getOnlyIf());
            if (error != null) {
                findings.errors().add("The onlyIf of step '" + step.getName() + "' of " + where
                        + ": " + error);
            }
        }
        reserved(findings, where, DIRECT_ROUTE_ROOTS, Set.of(), steps,
                "the guards of its steps read the event's envelope under that name");
    }

    /** A struct type of the subscription arguments, from the exposed event's inputs. */
    private static CelType arguments(Scope scope, Map<String, InputParameterSpec> inputs) {
        Map<String, EventPayloadParameterSpec> fields = new LinkedHashMap<>();
        if (inputs != null) {
            for (InputParameterSpec input : inputs.values()) {
                if (input.getName() == null) {
                    continue;
                }
                String type = input.getType();
                // A number, an object or an array is read as anything: only scalars are typed
                fields.put(input.getName(), new EventPayloadParameterSpec(
                        "string".equals(type) || "boolean".equals(type) ? type : null));
            }
        }
        // No inputs, no arguments: an empty struct refuses any args.x a filter reads
        return scope.struct(fields);
    }

    // ---------------------------------------------------------------------------------------

    private static EventExpressions.Check expression(Findings findings, String label,
            String expression, Result result, Scope scope) {
        if (expression == null || expression.isBlank()) {
            return null;
        }
        EventExpressions.Check check = EventExpressions.check(expression, result, scope);
        if (check.error() != null) {
            findings.errors().add(label + ": " + check.error());
        }
        return check;
    }
}
