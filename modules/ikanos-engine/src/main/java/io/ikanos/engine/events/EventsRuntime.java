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
package io.ikanos.engine.events;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import io.ikanos.spec.exposes.control.DurabilitySpec;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.restlet.ext.mcp.McpEventErrors;
import org.restlet.ext.mcp.McpEventMode;
import org.restlet.ext.mcp.McpEventType;
import org.restlet.ext.mcp.McpEvents;
import org.restlet.ext.websocket.WebSocketClient;
import org.restlet.util.ReconnectPolicy;

import io.ikanos.Capability;
import io.ikanos.durable.RetryPolicy;
import io.ikanos.durable.core.JournaledRunner;
import io.ikanos.durable.store.EventLog;
import io.ikanos.durable.store.EventRecord;
import io.ikanos.durable.store.LoggedEvent;
import io.ikanos.durable.store.StoreProvider;
import io.ikanos.durable.store.StoreFeature;
import io.ikanos.durable.store.Stores;
import io.ikanos.durable.store.SubscriptionStore;
import io.ikanos.engine.aggregates.AggregateFlow;
import io.ikanos.engine.consumes.ClientAdapter;
import io.ikanos.engine.consumes.http.HttpClientAdapter;
import io.ikanos.engine.consumes.mcp.McpClientAdapter;
import io.ikanos.engine.exposes.ServerAdapter;
import io.ikanos.engine.exposes.mcp.McpServerAdapter;
import io.ikanos.engine.execution.Durability;
import io.ikanos.engine.observability.EventGauges;
import io.ikanos.engine.util.OperationStepExecutor;
import io.ikanos.engine.util.Secrets;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.aggregates.AggregateFlowSpec;
import io.ikanos.spec.aggregates.AggregateSpec;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.events.EventContractSpec;
import io.ikanos.spec.events.EventDeliverySpec;
import io.ikanos.spec.events.EventPayloadParameterSpec;
import io.ikanos.spec.events.EventSourceSpec;
import io.ikanos.spec.events.McpExposedEventSpec;
import io.ikanos.spec.events.OnFailureSpec;
import io.ikanos.spec.events.WebhooksSpec;
import io.ikanos.spec.exposes.ServerSpec;
import io.ikanos.spec.exposes.ServerTlsSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.util.OperationStepAwaitSpec;
import io.ikanos.spec.util.OperationStepSpec;
import io.ikanos.validation.EventExpressions;
import io.ikanos.validation.EventSchemas;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The MCP Events a capability runs (phase 1 of the design): the event log, the {@code emit}
 * steps that write to it, the webhook endpoints of consumed adapters, the direct routes of
 * exposed events, the flows that events start, and the serving of exposed events through the
 * MCP Events extension of each MCP adapter that declares them, with the event log as their
 * source.
 *
 * <p>Built when the capability loads, after durability is open and before the listeners are
 * shared out; started after the exposed adapters, so a resumed flow finds its upstreams and an
 * endpoint is registered once it can be reached; stopped before them, so the flows in progress
 * finish their step and stop while their upstreams and store are still open.</p>
 *
 * <p>An event reaches a flow in one of three ways. A webhook delivery starts the flows on its
 * source before it is answered ({@link #deliver}). A polled, upstream MCP or stream source
 * ({@link CheckSource}) starts them before it checkpoints its cursor. An event of an aggregate
 * contract, which an {@code emit} step appended to the log, is read back by a follower of the log
 * in each process, which starts the flows on it; every replica follows the whole log, and the
 * idempotent start makes one execution of each event per flow.</p>
 *
 * <p>The events that cannot be processed are kept as {@link DeadLetters}, which the control port
 * lists and replays ({@link #deadLetters}, {@link #replay}).</p>
 */
public final class EventsRuntime {

    /** How long the follower waits for an append before reading the log again. */
    static final Duration FOLLOW_INTERVAL = Duration.ofMillis(500);

    /** How long the follower waits after the log could not be read. */
    static final Duration FOLLOW_RETRY = Duration.ofSeconds(5);

    /** Events the follower reads at once. */
    static final int FOLLOW_PAGE = 100;

    /** How often the events retention no longer keeps are dropped. */
    static final Duration PRUNE_INTERVAL = Duration.ofMinutes(1);

    /** How often ended waits and stale buffer entries are purged (plan item 25). */
    static final Duration PURGE_INTERVAL = Duration.ofHours(1);

    /** How long a wait that ended is kept after it was registered, before it is purged. */
    static final Duration WAIT_RETENTION = Duration.ofDays(1);

    /**
     * How long an event a stateful trigger took (acknowledged) is kept, so a repeat of it is
     * still dropped, and how long a buffer no trigger keeps any more stays after its latest
     * event: as long as the durable log keeps events.
     */
    static final Duration BUFFER_RETENTION = Duration.ofDays(7);

    /** The most waits or buffers one purge, or one count for the gauges, reads. */
    static final int PURGE_LIMIT = 10_000;

    /**
     * How long the events of a durable log are kept: a poll or webhook cursor older than that
     * reads a gap ({@code truncated}).
     */
    static final Duration DURABLE_WINDOW = Duration.ofDays(7);

    /** How long the events of the in-memory log of {@code none} are kept. */
    static final Duration MEMORY_WINDOW = Duration.ofDays(1);

    /** The most events of a name the in-memory log of {@code none} keeps. */
    static final long MEMORY_MAX_EVENTS = 10_000;

    /**
     * No event recorded more recently is dropped, whatever the count: a client that polls within
     * it misses nothing (the {@code maxAgeMs} floor of the design).
     */
    static final Duration RETENTION_FLOOR = Duration.ofHours(1);

    /**
     * The origins, comma-separated, whose webhook callback URLs need neither {@code https} nor a
     * public address, such as a receiver on the same host: for development and tests only.
     */
    public static final String CALLBACK_ORIGINS_VARIABLE = "IKANOS_EVENTS_CALLBACK_ORIGINS";

    /** How long the flows in progress may take to stop when the capability stops. */
    static final Duration DRAIN_TIMEOUT = Duration.ofSeconds(30);

    /** The store type that holds the event log under {@code none}. */
    static final String MEMORY_STORE = "memory";

    private static final Logger LOGGER = Logger.getLogger(EventsRuntime.class.getName());

    private final JournaledRunner runner;
    private final EventLog log;
    private final long followFrom;
    /**
     * The head of the log when the runtime was built: the events up to it were read by an
     * earlier process already, so reading them again counts only the flows they start now.
     */
    private final long caughtUpAt;
    private final Stores ownStores;
    private final Clock clock;
    private final EventEmitter emitter;
    private final TriggeredExecutions executions;
    private final StatefulTriggers stateful;
    /**
     * The buffers of stateful triggers, listed and purged whenever there is a store, even when
     * no trigger keeps state any more: a spec change leaves buffers behind.
     */
    private final StatefulTriggers buffers;
    private final AwaitedEvents awaits;
    /** The waits in the store, whether or not a flow of this spec awaits, or {@code null}. */
    private final AwaitedEvents waitStore;
    /** The events an {@code await} step waits for. */
    private final Set<String> awaited;
    private final DurableTimers timers;
    private final Map<String, List<FlowTrigger>> triggers;
    private final Set<String> contracts;
    private final Map<String, List<DirectRoute>> routes;
    private final List<Served> served = new ArrayList<>();
    private final List<WebhookServerAdapter> webhooks = new ArrayList<>();
    private final List<WebhookRegistrar> registrars = new ArrayList<>();
    private final Map<String, CheckSource> checkSources = new LinkedHashMap<>();
    /** The schedules ({@code on.schedule}), by flow: check sources too. */
    private final Map<String, ScheduleSource> schedules = new LinkedHashMap<>();
    private final AtomicReference<SourceCheckpoints> sourceCheckpoints = new AtomicReference<>();
    /** The schedules callers create at run time ({@code schedulable}), or {@code null}. */
    private volatile AgentSchedules agentSchedules;
    /** The store's schedules, when it keeps any: purged even once no flow takes schedules. */
    private final io.ikanos.durable.store.ScheduleStore scheduleStore;
    private final List<WebSocketClient> webSocketClients =
            java.util.Collections.synchronizedList(new ArrayList<>());
    private final DeadLetters deadLetters;
    private final ReentrantLock appendLock = new ReentrantLock();
    private final Condition appended = appendLock.newCondition();
    private volatile boolean stopping;
    private volatile Thread follower;
    private volatile Thread registering;
    private final AtomicBoolean storesClosed = new AtomicBoolean();
    private final AtomicReference<Thread> watcher = new AtomicReference<>();
    private final AtomicReference<SubscriptionStore> subscriptions = new AtomicReference<>();

    /** The events an MCP adapter serves. */
    private record Served(McpServerAdapter adapter, List<ServedEvent> events) {
    }

    private final List<EventAccess> accesses = new ArrayList<>();

    /** The counts and backlog operators see (plan item 25). */
    private final EventOperations operations = new EventOperations();
    /** The delivery type of each consumed source, by name. */
    private Map<String, String> sourceTypes = Map.of();
    /** The flows with an {@code await} step. */
    private Set<String> awaitingFlows = Set.of();
    /** Reads the stored webhook subscriptions for operators, when a store keeps them. */
    private volatile StoredSubscriptions storedSubscriptions;
    private volatile Instant lastPurge;
    /** Purges and counts the backlog, apart from the watcher so a slow store never delays it. */
    private volatile ScheduledExecutorService housekeeping;
    private final Object purging = new Object();

    private EventsRuntime(JournaledRunner runner, Stores stores, EventLog log, Stores ownStores,
            Clock clock, Map<String, EventContractSpec> contractSpecs,
            Map<String, List<FlowTrigger>> triggers, Map<String, List<DirectRoute>> routes,
            Map<String, RetryPolicy> retries, Set<String> deadLettered, long limit,
            List<OperationStepAwaitSpec> awaitSteps) {
        this.runner = runner;
        this.log = log;
        // Taken now, before any adapter can deliver: what is appended later is followed
        this.followFrom = runner == null ? log.head() : 0L;
        this.caughtUpAt = log.head();
        this.ownStores = ownStores;
        this.scheduleStore = stores == null || stores.schedules().features().isEmpty() ? null
                : stores.schedules();
        this.clock = clock;
        this.triggers = triggers;
        this.contracts = Set.copyOf(contractSpecs.keySet());
        this.routes = routes;
        this.emitter = new EventEmitter(log, contractSpecs, clock, this::signal);
        Map<String, FlowTrigger> byFlow = new LinkedHashMap<>();
        triggers.values().forEach(list -> list.forEach(t -> byFlow.put(t.ref(), t)));
        this.deadLetters = new DeadLetters(runner, clock, deadLettered);
        this.executions = new TriggeredExecutions(runner, clock, byFlow, retries, deadLetters);
        StatefulTriggers kept = stores == null ? null
                : new StatefulTriggers(stores.inbox(), clock, executions, byFlow.values(), limit);
        AwaitedEvents waits = stores == null || runner == null ? null
                : new AwaitedEvents(runner, stores.index(), clock, awaitSteps, limit,
                        executions::wake);
        this.stateful = kept == null || kept.isEmpty() ? null : kept;
        this.buffers = kept;
        this.awaits = waits == null || waits.isEmpty() ? null : waits;
        // Kept whenever there is a store, as for the buffers: the waits an earlier spec left
        // are still listed and purged once no flow awaits any more
        this.waitStore = waits;
        Set<String> names = new LinkedHashSet<>();
        awaitSteps.forEach(step -> names.addAll(step.getEventNames()));
        this.awaited = this.awaits == null ? Set.of() : Set.copyOf(names);
        Map<String, DurableTimers.Handler> handlers = new LinkedHashMap<>();
        if (this.stateful != null) {
            handlers.put(StatefulTriggers.TIMER_KIND, kept::fire);
        }
        if (this.awaits != null) {
            handlers.put(AwaitedEvents.TIMER_KIND, waits::fire);
        }
        this.timers = handlers.isEmpty() ? null
                : new DurableTimers(stores.queue(), runner.owner(), handlers);
        if (this.stateful != null) {
            kept.useTimers(timers);
            kept.onOverflow(operations::overflow);
        }
        emitter.onEmit(operations::emitted);
        deadLetters.onKept(operations::deadLetter);
        executions.onRun(operations::flow);
        if (this.awaits != null) {
            waits.useTimers(timers);
        }
    }

    /**
     * The events runtime of a capability, or {@code null} when it declares no MCP Events.
     *
     * @param exposed the capability's exposed adapters, built: a webhook endpoint on the port of
     *        one shares its listener
     * @param exposeAddress the address every listener uses, set by the operator, or {@code null}
     */
    public static EventsRuntime build(Capability capability, IkanosSpec spec,
            Durability durability, List<ServerAdapter> exposed, String exposeAddress) {
        Map<String, EventContractSpec> contractSpecs = new LinkedHashMap<>();
        Map<String, List<FlowTrigger>> triggers = new LinkedHashMap<>();
        List<OperationStepAwaitSpec> awaitSteps = new ArrayList<>();
        Set<String> awaitingFlows = new LinkedHashSet<>();
        Map<String, String> sourceTypes = new LinkedHashMap<>();
        List<FlowTrigger> scheduled = new ArrayList<>();
        List<AgentSchedules.Target> schedulable = new ArrayList<>();
        long limit = capability.getGuardEvaluationLimit();
        for (AggregateSpec aggregate : spec.getCapability().getAggregates().values()) {
            aggregate.getEvents().forEach((key, contract) -> contractSpecs.put(
                    aggregate.getNamespace() + "." + key, contract));
            if (aggregate.getFlows() == null) {
                continue;
            }
            for (AggregateFlowSpec flowSpec : aggregate.getFlows().values()) {
                if (flowSpec.getOn() == null && flowSpec.getSchedulable() == null) {
                    continue;
                }
                if (flowSpec.getOn() != null && flowSpec.getOn().getStatefulOption() != null
                        && durability.stores() == null) {
                    throw new IllegalArgumentException("The trigger (on) of flow '"
                            + aggregate.getNamespace() + "." + flowSpec.getName() + "' keeps "
                            + "state (" + flowSpec.getOn().getStatefulOption() + "), which "
                            + "durability mode 'none' has no store for: declare 'memory', or "
                            + "'local' to keep it across a restart");
                }
                for (OperationStepSpec step : flowSpec.getSteps() == null
                        ? List.<OperationStepSpec>of() : flowSpec.getSteps().values()) {
                    if (step instanceof OperationStepAwaitSpec await) {
                        if (durability.stores() == null) {
                            throw new IllegalArgumentException("The await step '"
                                    + step.getName() + "' of flow '" + aggregate.getNamespace()
                                    + "." + flowSpec.getName() + "' waits for an event, which "
                                    + "durability mode 'none' has no store for: declare "
                                    + "'memory', or 'local' to keep the wait across a restart");
                        }
                        awaitSteps.add(await);
                        awaitingFlows.add(aggregate.getNamespace() + "." + flowSpec.getName());
                    }
                }
                AggregateFlow flow = capability.findFlow(aggregate.getNamespace(),
                        flowSpec.getName());
                if (flowSpec.getSchedulable() != null) {
                    // Each time of each schedule a caller creates is an event of the flow's own
                    // name, as the times of a declared schedule are
                    requireScheduleStore(flow.getRef(), capability, durability);
                    FlowTrigger created = FlowTrigger.schedulable(flow,
                            flowSpec.getSchedulable(), limit);
                    triggers.computeIfAbsent(FlowTrigger.scheduleName(created.ref()),
                            e -> new ArrayList<>()).add(created);
                    schedulable.add(new AgentSchedules.Target(created.ref(),
                            flowSpec.getSchedulable(), created, flow.getInputParameters()));
                    continue;
                }
                FlowTrigger trigger = new FlowTrigger(flow, flowSpec.getOn(), limit);
                for (String event : flowSpec.getOn().getEventNames()) {
                    triggers.computeIfAbsent(event, e -> new ArrayList<>()).add(trigger);
                }
                if (flowSpec.getOn().getSchedule() != null) {
                    // Each scheduled time is an event of the flow's own name, that it alone
                    // starts on
                    triggers.computeIfAbsent(FlowTrigger.scheduleName(trigger.ref()),
                            e -> new ArrayList<>()).add(trigger);
                    scheduled.add(trigger);
                }
            }
        }
        Map<String, List<DirectRoute>> routes = new LinkedHashMap<>();
        List<Served> served = new ArrayList<>();
        OperationStepExecutor steps = new OperationStepExecutor(capability);
        for (ServerSpec server : spec.getCapability().getExposes()) {
            if (server instanceof McpServerSpec mcp && !mcp.getEvents().isEmpty()) {
                List<ServedEvent> events = new ArrayList<>();
                for (Map.Entry<String, McpExposedEventSpec> event : mcp.getEvents().entrySet()) {
                    events.add(serve(mcp.getNamespace(), event.getKey(), event.getValue(),
                            contractSpecs, steps, routes, limit));
                }
                served.add(new Served(adapterOf(mcp, exposed), events));
            }
        }
        List<ClientSpec> withWebhooks = spec.getCapability().getConsumes().stream()
                .filter(client -> client.getWebhooks() != null).toList();
        Map<String, RetryPolicy> retries = new LinkedHashMap<>();
        Set<String> deadLettered = new java.util.HashSet<>();
        Map<String, ClientSpec> checked = new LinkedHashMap<>();
        for (ClientSpec client : spec.getCapability().getConsumes()) {
            for (Map.Entry<String, EventSourceSpec> source : client.getEvents().entrySet()) {
                if (source.getValue().getName() == null) {
                    source.getValue().setName(source.getKey());
                }
                String name = client.getNamespace() + "." + source.getKey();
                RetryPolicy retry = retryPolicy(source.getValue().getOnFailure());
                if (retry.maxAttempts() > 1) {
                    retries.put(name, retry);
                }
                OnFailureSpec onFailure = source.getValue().getOnFailure();
                if (onFailure != null && OnFailureSpec.STORE.equals(onFailure.getDeadLetter())) {
                    deadLettered.add(name);
                }
                EventDeliverySpec delivery = source.getValue().getDelivery();
                String type = delivery == null ? null : delivery.getType();
                sourceTypes.put(name, type);
                if (EventDeliverySpec.POLL.equals(type) || EventDeliverySpec.MCP.equals(type)
                        || EventDeliverySpec.STREAM.equals(type)
                        || EventDeliverySpec.KAFKA.equals(type)) {
                    checked.put(name, client);
                }
            }
        }
        if (contractSpecs.isEmpty() && triggers.isEmpty() && routes.isEmpty()
                && withWebhooks.isEmpty() && served.isEmpty() && checked.isEmpty()) {
            return null;
        }

        EventLog log = durability.events();
        Stores ownStores = null;
        if (log == null) {
            // The in-memory buffer of `none`: the memory store, whose journal stays unused
            StoreProvider provider = StoreProvider.find(MEMORY_STORE).orElseThrow(
                    () -> new IllegalStateException("MCP Events under durability mode 'none' "
                            + "need the store module io.ikanos:ikanos-durable-store-memory on "
                            + "the class path, for their in-memory event log"));
            ownStores = provider.open(Map.of());
            log = ownStores.events();
        }
        EventsRuntime runtime = new EventsRuntime(durability.runner(), durability.stores(), log,
                ownStores, Clock.systemUTC(), contractSpecs, triggers, routes, retries,
                deadLettered, limit, awaitSteps);
        runtime.sourceTypes = Map.copyOf(sourceTypes);
        runtime.awaitingFlows = Set.copyOf(awaitingFlows);
        try {
            runtime.buildWebhooks(capability, withWebhooks, exposed, exposeAddress, limit);
            runtime.buildCheckSources(capability, durability, checked, scheduled, limit);
            runtime.buildAgentSchedules(capability, durability, schedulable);
            runtime.serve(capability, durability, served,
                    callbackOrigins(System::getenv, System::getProperty));
        } catch (RuntimeException e) {
            runtime.closeStores();
            throw e;
        }
        return runtime;
    }

    /**
     * One exposed event: its wire name {@code <namespace>.<key>}, read under its contract for
     * {@code ref}, or under its own name for a direct route, which publishes under it.
     */
    private static ServedEvent serve(String namespace, String key, McpExposedEventSpec spec,
            Map<String, EventContractSpec> contracts, OperationStepExecutor steps,
            Map<String, List<DirectRoute>> routes, long limit) {
        String name = namespace + "." + key;
        String logName;
        String description = spec.getDescription();
        Map<String, EventPayloadParameterSpec> payload;
        if (spec.getRef() != null) {
            EventContractSpec contract = contracts.get(spec.getRef());
            if (contract == null) {
                throw new IllegalArgumentException("The ref of MCP event '" + name + "' is '"
                        + spec.getRef() + "', which is not an event contract of an aggregate");
            }
            logName = spec.getRef();
            payload = contract.getOutputParameters();
            if (description == null) {
                description = contract.getDescription();
            }
        } else {
            DirectRoute route = new DirectRoute(name, spec, (enrichment, parameters) -> {
                ObjectNode outputs = IkanosMappers.json().createObjectNode();
                steps.executeSteps(enrichment, new LinkedHashMap<>(parameters), namespace)
                        .stepContext.getAllStepOutputs().forEach(outputs::set);
                return outputs;
            }, limit);
            routes.computeIfAbsent(route.source(), s -> new ArrayList<>()).add(route);
            logName = name;
            payload = spec.getOutputParameters();
        }
        return new ServedEvent(name, logName, description,
                ServedEvent.named(spec.getInputParameters()), payload,
                new SubscriberView(name, spec, payload, limit), spec.getScopes());
    }

    private static McpServerAdapter adapterOf(McpServerSpec spec, List<ServerAdapter> exposed) {
        for (ServerAdapter adapter : exposed) {
            if (adapter instanceof McpServerAdapter mcp && mcp.getMcpServerSpec() == spec) {
                return mcp;
            }
        }
        throw new IllegalStateException("No MCP adapter serves namespace '"
                + spec.getNamespace() + "'");
    }

    /**
     * Configures the MCP Events extension of each adapter that serves events, before it starts:
     * the types {@code events/list} gives, the event log as their source, who may receive them,
     * and where webhook subscriptions are kept. Webhook delivery is offered on a durable store
     * only ({@code local} and {@code distributed}), which keeps the subscriptions and their
     * delivery positions; poll and stream in every mode.
     */
    private void serve(Capability capability, Durability durability, List<Served> adapters,
            Set<String> origins) {
        boolean durable = isDurableLog();
        Set<McpEventMode> modes = durable ? Set.of(McpEventMode.values())
                : Set.of(McpEventMode.POLL, McpEventMode.PUSH);
        SubscriptionStore store = durable ? durability.subscriptions() : null;
        boolean keyed = capability.hasDeclaredSealingKey();
        String owner = UUID.randomUUID().toString();
        for (Served adapter : adapters) {
            McpEvents events = adapter.adapter().getEvents();
            Map<String, StoredSubscriptions.Schemas> schemas = new LinkedHashMap<>();
            for (ServedEvent event : adapter.events()) {
                Map<String, Object> input = McpServerAdapter.inputSchemaOf(
                        event.inputParameters());
                Map<String, Object> payload = EventSchemas.payloadSchema(event.payload());
                events.getTypes().add(McpEventType.of(event.name(), event.description(), input,
                        payload, modes));
                schemas.put(event.name(), new StoredSubscriptions.Schemas(
                        IkanosMappers.json().valueToTree(input),
                        IkanosMappers.json().valueToTree(payload)));
            }
            EventAccess access = new EventAccess(adapter.events(), clock);
            accesses.add(access);
            events.setSource(new EventLogSource(log, durable, adapter.events()));
            events.setAuthorizer(access);
            events.setPrincipalResolver(adapter.adapter()::eventPrincipal);
            if (store != null) {
                StoredSubscriptions stored = new StoredSubscriptions(store,
                        capability.getSealingKey(), keyed, owner, access);
                stored.setSchemas(schemas);
                stored.onBroken(broken -> endBroken(events, broken));
                events.setSubscriptions(stored);
                storedSubscriptions = stored;
            }
            events.getAllowedCallbackOrigins().addAll(origins);
            served.add(adapter);
        }
        subscriptions.set(store);
    }

    /**
     * The callback origins the operator allows ({@value #CALLBACK_ORIGINS_VARIABLE}, or the
     * system property {@code ikanos.events.callbackOrigins}), each as
     * {@code scheme://host[:port]}.
     */
    static Set<String> callbackOrigins(java.util.function.Function<String, String> environment,
            java.util.function.Function<String, String> properties) {
        String value = environment.apply(CALLBACK_ORIGINS_VARIABLE);
        if (value == null || value.isBlank()) {
            value = properties.apply("ikanos.events.callbackOrigins");
        }
        Set<String> origins = new LinkedHashSet<>();
        if (value != null) {
            for (String origin : value.split(",")) {
                String trimmed = origin.strip();
                if (trimmed.endsWith("/")) {
                    trimmed = trimmed.substring(0, trimmed.length() - 1);
                }
                if (!trimmed.isEmpty()) {
                    origins.add(trimmed);
                }
            }
        }
        return origins;
    }

    /** Whether the log outlives the process, as under {@code local} and {@code distributed}. */
    private boolean isDurableLog() {
        return log.features().contains(StoreFeature.DURABLE);
    }

    /** How long the events of a name are kept: by age, and by count too in memory. */
    EventLog.Retention retentionOf(String name) {
        return retention(isDurableLog());
    }

    /** The retention of every name of a durable log, or of an in-memory one. */
    static EventLog.Retention retention(boolean durable) {
        return durable ? new EventLog.Retention(DURABLE_WINDOW, 0, RETENTION_FLOOR)
                : new EventLog.Retention(MEMORY_WINDOW, MEMORY_MAX_EVENTS, RETENTION_FLOOR);
    }

    private void buildWebhooks(Capability capability, List<ClientSpec> clients,
            List<ServerAdapter> exposed, String exposeAddress, long limit) {
        Map<String, Object> bindings = capability.getBindings();
        for (ClientSpec client : clients) {
            WebhooksSpec spec = client.getWebhooks();
            List<String> secrets = new ArrayList<>();
            if (spec.getVerification() != null) {
                for (String secret : spec.getVerification().getSecrets()) {
                    secrets.add(Secrets.resolve(secret, bindings));
                }
            }
            WebhookVerifier verifier;
            try {
                verifier = new WebhookVerifier(spec.getVerification(), secrets, clock, limit);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("The webhooks of consumed adapter '"
                        + client.getNamespace() + "': " + e.getMessage(), e);
            }
            if (!verifier.hasSignedTime()) {
                LOGGER.log(Level.INFO, () -> "The webhooks of consumed adapter '"
                        + client.getNamespace() + "' carry no signed time: a replayed delivery"
                        + " is only caught by its event ID");
            }
            List<EventSourceSpec> sources = new ArrayList<>();
            for (Map.Entry<String, EventSourceSpec> source : client.getEvents().entrySet()) {
                EventDeliverySpec delivery = source.getValue().getDelivery();
                if (delivery != null && EventDeliverySpec.WEBHOOK.equals(delivery.getType())) {
                    if (source.getValue().getName() == null) {
                        source.getValue().setName(source.getKey());
                    }
                    sources.add(source.getValue());
                }
            }
            WebhookEndpoint endpoint = new WebhookEndpoint(client.getNamespace(), verifier,
                    sources, clock, limit);
            int port = spec.getPort();
            String address = exposeAddress != null ? exposeAddress : "localhost";
            ServerTlsSpec tls = null;
            for (ServerAdapter adapter : exposed) {
                if (adapter.getSpec().getPort() == port && adapter.getServer() != null) {
                    address = adapter.getServer().getAddress();
                    tls = adapter.getSpec().getTls();
                    break;
                }
            }
            webhooks.add(new WebhookServerAdapter(capability, this, endpoint, address, port,
                    spec.getPath(), tls));
            if (spec.getRegister() != null && spec.getRegister().getCall() != null
                    && spec.getPublicUrl() != null) {
                registrars.add(new WebhookRegistrar(client.getNamespace(), spec.getRegister(),
                        Secrets.resolve(spec.getPublicUrl(), bindings),
                        new OperationStepExecutor(capability), limit));
            }
        }
    }

    /** The durable retry policy of {@code onFailure.retry}, or a single attempt without one. */
    static RetryPolicy retryPolicy(OnFailureSpec onFailure) {
        if (onFailure == null || onFailure.getRetry() == null
                || onFailure.getRetry().getMaxAttempts() == null) {
            return RetryPolicy.NONE;
        }
        OnFailureSpec.Retry retry = onFailure.getRetry();
        long initial = retry.getInitialDelayMs() != null ? retry.getInitialDelayMs()
                : OnFailureSpec.Retry.DEFAULT_INITIAL_DELAY_MS;
        long max = retry.getMaxDelayMs() != null ? retry.getMaxDelayMs()
                : OnFailureSpec.Retry.DEFAULT_MAX_DELAY_MS;
        double multiplier = retry.getMultiplier() != null ? retry.getMultiplier()
                : OnFailureSpec.Retry.DEFAULT_MULTIPLIER;
        return new RetryPolicy(retry.getMaxAttempts(), Duration.ofMillis(initial), multiplier,
                Duration.ofMillis(Math.max(max, initial)));
    }

    /**
     * Refuses a flow agents create schedules on ({@code schedulable}) when nothing keeps the
     * schedules across a restart, or nothing the next process can open: it needs
     * {@code durability.mode: local} or {@code distributed}, and a declared sealing key.
     */
    private static void requireScheduleStore(String ref, Capability capability,
            Durability durability) {
        String mode = durability.mode();
        if (durability.stores() == null || durability.runner() == null
                || !(DurabilitySpec.MODE_LOCAL.equals(mode)
                        || DurabilitySpec.MODE_DISTRIBUTED.equals(mode))) {
            throw new IllegalArgumentException("Flow '" + ref + "' is schedulable: the schedules"
                    + " callers create are kept in the durability store, which durability mode '"
                    + mode + "' does not keep across a restart: declare 'local' or"
                    + " 'distributed'");
        }
        if (durability.stores().schedules().features().isEmpty()) {
            throw new IllegalArgumentException("Flow '" + ref + "' is schedulable, and the"
                    + " durability store keeps no schedules");
        }
        if (!capability.hasDeclaredSealingKey()) {
            throw new IllegalArgumentException("Flow '" + ref + "' is schedulable: the inputs of"
                    + " the schedules callers create are stored encrypted under"
                    + " durability.sealingKey, which is not declared, so the next start could"
                    + " not open them");
        }
    }

    /**
     * The schedules callers create at run time on the flows that declare {@code schedulable},
     * read from the store by one replica at a time, under a lease, as a check source is.
     */
    private void buildAgentSchedules(Capability capability, Durability durability,
            List<AgentSchedules.Target> schedulable) {
        if (schedulable.isEmpty()) {
            return;
        }
        AgentSchedules created = new AgentSchedules(durability.stores().schedules(),
                new io.ikanos.engine.execution.JsonPayloadCodec(), capability.getSealingKey(),
                clock, schedulable, new AgentSchedules.Starter() {
                    @Override
                    public boolean start(FlowTrigger trigger, EventEnvelope event,
                            Map<String, Object> inputs) {
                        boolean started = executions.startScheduled(trigger, event, inputs);
                        operations.received(event.name(), started ? EventOperations.STARTED
                                : EventOperations.REPEATED, clock.instant());
                        return started;
                    }

                    @Override
                    public boolean wasStarted(FlowTrigger trigger, String eventId) {
                        return executions.wasStarted(trigger, eventId);
                    }

                    @Override
                    public boolean isRunning(String scheduleId) {
                        return executions.isScheduleRunning(scheduleId);
                    }
                });
        agentSchedules = created;
        operations.schedules(created::active);
        SourceCheckpoints checkpoints = sourceCheckpoints.get();
        if (checkpoints == null) {
            checkpoints = new SourceCheckpoints(durability.subscriptions(), clock,
                    UUID.randomUUID().toString());
            sourceCheckpoints.set(checkpoints);
        }
        CheckSource reader = new CheckSource(AgentSchedules.READER, checkpoints) {
            @Override
            Duration read(java.util.Optional<java.util.Optional<String>> cursor) {
                return created.fireDue();
            }

            @Override
            EventEnvelope envelope(ObjectNode delivery, Map<String, Object> roots) {
                throw new IllegalArgumentException("Schedules have no delivery to map");
            }
        };
        checkSources.put(reader.name(), reader);
    }

    /**
     * The schedules callers create at run time on the flows that declare {@code schedulable},
     * or {@code null} when no flow does.
     */
    public AgentSchedules agentSchedules() {
        return agentSchedules;
    }

    /**
     * The polled, upstream MCP and stream sources, each read by one replica at a time from the
     * cursor checkpointed in the store's subscriptions (in memory under {@code none}, or when the
     * store keeps none). A source that starts no flow and feeds no direct route is not read.
     * The schedules of flows ({@code on.schedule}) are read the same way, from the clock.
     */
    private void buildCheckSources(Capability capability, Durability durability,
            Map<String, ClientSpec> checked, List<FlowTrigger> scheduled, long limit) {
        SubscriptionStore store = durability.subscriptions();
        if (checked.isEmpty() && scheduled.isEmpty()) {
            // Nothing to read, but the purge still removes what a schedule that is gone left
            if (store != null && !store.features().isEmpty()) {
                sourceCheckpoints.set(new SourceCheckpoints(store, clock,
                        UUID.randomUUID().toString()));
            }
            return;
        }
        if (store != null && store.features().isEmpty()) {
            LOGGER.log(Level.WARNING, "The durability store keeps no subscriptions: the cursors"
                    + " of polled and upstream MCP event sources are kept in memory, and read"
                    + " from their startFrom again after a restart; a schedule starts from now"
                    + " again");
            store = null;
        }
        SourceCheckpoints checkpoints = new SourceCheckpoints(store, clock,
                UUID.randomUUID().toString());
        sourceCheckpoints.set(checkpoints);
        for (FlowTrigger trigger : scheduled) {
            ScheduleSource schedule = new ScheduleSource(trigger.ref(),
                    new ScheduleTimes(trigger.spec().getSchedule()), checkpoints,
                    new ScheduleSource.Flow() {
                        @Override
                        public ScheduleSource.Fired fire(EventEnvelope event) {
                            Delivery delivery = deliver(List.of(event), true);
                            if (delivery.started() > 0) {
                                return ScheduleSource.Fired.STARTED;
                            }
                            return delivery.repeated() > 0 ? ScheduleSource.Fired.REPEATED
                                    : ScheduleSource.Fired.GUARDED;
                        }

                        @Override
                        public boolean isRunning() {
                            return executions.isRunning(trigger.ref());
                        }
                    }, clock);
            schedules.put(trigger.ref(), schedule);
            checkSources.put(schedule.name(), schedule);
        }
        OperationStepExecutor executor = new OperationStepExecutor(capability);
        Map<String, Object> bindings = capability.getBindings();
        CheckSource.Sink sink = sink(true);
        for (Map.Entry<String, ClientSpec> entry : checked.entrySet()) {
            String name = entry.getKey();
            ClientSpec client = entry.getValue();
            EventSourceSpec source = client.getEvents().get(name.substring(
                    client.getNamespace().length() + 1));
            if (!triggers.containsKey(name) && !routes.containsKey(name)
                    && !awaited.contains(name)) {
                LOGGER.log(Level.INFO, () -> "Event source '" + name + "' starts no flow and"
                        + " feeds no MCP event: it is not read");
                continue;
            }
            EventDeliverySpec delivery = source.getDelivery();
            CheckSource checkSource;
            if (EventDeliverySpec.KAFKA.equals(delivery.getType())) {
                String namespace = client.getNamespace();
                // The group keeps the offsets, and the client adapter is built after this
                checkSource = new BrokerSource(new SourceMapping(name, source, clock, limit,
                        BrokerSource.TYPES, EventExpressions.DATA, BrokerSource.defaultEventId(name),
                        BrokerSource.DEFAULT_TIMESTAMP, BrokerSource.DEFAULT_KEY), checkpoints,
                        sink, () -> brokerClientOf(capability, namespace).open(name, source),
                        limit);
            } else if (EventDeliverySpec.STREAM.equals(delivery.getType())) {
                String namespace = client.getNamespace();
                // An emit source: its events' keys are kept as a webhook's are
                checkSource = new StreamSource(new SourceMapping(name, source, clock, limit,
                        StreamSource.TYPES, EventExpressions.DATA, null, null), checkpoints,
                        sink(false), StreamConnections.of(name, delivery,
                                () -> httpAdapterOf(capability, namespace),
                                webSocketClient()), limit);
            } else if (EventDeliverySpec.POLL.equals(delivery.getType())) {
                checkSource = new PollSource(new SourceMapping(name, source, clock, limit,
                        PollSource.TYPES, PollSource.ITEM, null, null), checkpoints, sink,
                        (step, call, parameters) -> {
                            Map<String, OperationStepSpec> steps = new LinkedHashMap<>();
                            steps.put(step, call);
                            OperationStepExecutor.StepExecutionResult result = executor
                                    .executeSteps(steps, new HashMap<>(parameters),
                                            client.getNamespace());
                            return result.stepContext.getStepOutput(step);
                        });
            } else {
                Map<String, Object> arguments = new LinkedHashMap<>();
                if (delivery.getWith() != null) {
                    delivery.getWith().forEach((key, value) -> arguments.put(key,
                            value instanceof String text ? Secrets.resolve(text, bindings)
                                    : value));
                }
                String namespace = client.getNamespace();
                // The client adapters are built after the events runtime: look it up on use
                checkSource = new UpstreamMcpSource(new SourceMapping(name, source, clock, limit,
                        UpstreamMcpSource.TYPES, EventExpressions.DATA, "$.eventId",
                        "$.timestamp"), checkpoints, sink, delivery.getEvent(), arguments,
                        () -> mcpAdapterOf(capability, namespace).getEventsClient(), clock,
                        ReconnectPolicy.DEFAULT);
            }
            checkSources.put(name, checkSource);
        }
    }

    /**
     * What a check source hands its deliveries to.
     *
     * @param checked whether a cursor re-reads the source's events (a polled or upstream MCP
     *        source), rather than the upstream pushing them once (a stream)
     */
    private CheckSource.Sink sink(boolean checked) {
        return new CheckSource.Sink() {
            @Override
            public void deliver(EventEnvelope event) {
                EventsRuntime.this.deliver(List.of(event), checked);
            }

            @Override
            public void deadLetter(String source, ObjectNode delivery, String message) {
                deadLetters.payload(source, delivery, message);
            }
        };
    }

    /** The WebSocket client of one stream source, made on first use, stopped with the runtime. */
    private Supplier<WebSocketClient> webSocketClient() {
        AtomicReference<WebSocketClient> made = new AtomicReference<>();
        return () -> made.updateAndGet(existing -> {
            if (existing != null) {
                return existing;
            }
            WebSocketClient client = StreamConnections.newWebSocketClient();
            webSocketClients.add(client);
            return client;
        });
    }

    private static HttpClientAdapter httpAdapterOf(Capability capability, String namespace) {
        List<ClientAdapter> adapters = capability.getClientAdapters();
        for (ClientAdapter adapter : adapters == null ? List.<ClientAdapter>of() : adapters) {
            if (adapter instanceof HttpClientAdapter http
                    && namespace.equals(http.getNamespace())) {
                return http;
            }
        }
        throw new IllegalStateException("No http adapter consumes namespace '" + namespace + "'");
    }

    private static BrokerClient brokerClientOf(Capability capability, String namespace) {
        List<ClientAdapter> adapters = capability.getClientAdapters();
        for (ClientAdapter adapter : adapters == null ? List.<ClientAdapter>of() : adapters) {
            if (adapter instanceof BrokerClient broker
                    && namespace.equals(adapter.getNamespace())) {
                return broker;
            }
        }
        throw new IllegalStateException("No broker adapter consumes namespace '" + namespace
                + "'");
    }

    private static McpClientAdapter mcpAdapterOf(Capability capability, String namespace) {
        List<ClientAdapter> adapters = capability.getClientAdapters();
        for (ClientAdapter adapter : adapters == null ? List.<ClientAdapter>of() : adapters) {
            if (adapter instanceof McpClientAdapter mcp && namespace.equals(mcp.getNamespace())) {
                return mcp;
            }
        }
        throw new IllegalStateException("No mcp adapter consumes namespace '" + namespace + "'");
    }

    /** The events that could not be processed. */
    DeadLetters deadLetters() {
        return deadLetters;
    }

    /**
     * At most {@code limit} dead letters, the oldest first, as the control port lists them.
     */
    public List<ObjectNode> listDeadLetters(int limit) {
        return deadLetters.list(limit).stream().map(DeadLetters.Entry::toJson).toList();
    }

    /** The dead letter {@code id}, as the control port gives it. */
    public java.util.Optional<ObjectNode> getDeadLetter(String id) {
        return deadLetters.get(id).map(DeadLetters.Entry::toJson);
    }

    /**
     * Replays a dead letter: a failed flow runs again as a new execution with the same event and
     * inputs; a delivery that did not fit its source is mapped again, with the source as it is
     * declared now, and starts its flows idempotently.
     *
     * @return what the replay started: {@code {"execution": id}} for a flow,
     *         {@code {"started": n, "repeated": m}} for a delivery
     * @throws java.util.NoSuchElementException when there is no such dead letter
     * @throws IllegalArgumentException when it cannot be replayed, such as a delivery that still
     *         does not fit, or a flow no longer triggered
     */
    public ObjectNode replay(String id) {
        DeadLetters.Entry entry = deadLetters.get(id).orElseThrow(
                () -> new java.util.NoSuchElementException("No dead letter '" + id + "'"));
        ObjectNode answer = IkanosMappers.json().createObjectNode();
        if (DeadLetters.FLOW.equals(entry.kind())) {
            answer.put("execution", executions.replay(entry));
            return answer;
        }
        CheckSource source = checkSources.get(entry.where());
        if (source == null || entry.delivery() == null || !entry.delivery().isObject()) {
            throw new IllegalArgumentException("Event source '" + entry.where()
                    + "' is not read any more");
        }
        ObjectNode delivery = (ObjectNode) entry.delivery();
        EventEnvelope event;
        try {
            // Mapped as the source maps it live: its roots, trace context and partition
            event = source.envelope(delivery, source.replayRoots(delivery));
        } catch (SourceMapping.Invalid e) {
            throw new IllegalArgumentException(e.getMessage(), e);
        }
        // Replayed once: a second replay is refused, though a repeat would start nothing new
        deadLetters.checkNotReplayed(id);
        Delivery delivered = deliver(List.of(event), true);
        try {
            deadLetters.markReplayed(id);
        } catch (DeadLetters.AlreadyReplayed e) {
            // Another replay of it ran meanwhile, which started the same flows
        }
        answer.put("started", delivered.started());
        answer.put("repeated", delivered.repeated());
        return answer;
    }

    /**
     * Purges what the events no longer need (plan item 25): the waits of {@code await} steps
     * that ended, registered more than {@link #WAIT_RETENTION} ago, and the buffer entries of
     * stateful triggers past {@link #BUFFER_RETENTION} (events taken, and buffers no trigger
     * keeps any more). Run every {@link #PURGE_INTERVAL}, and on demand from the control port.
     *
     * @return how many of each were removed: {@code {"waits": n, "bufferedEvents": m}}, and
     *         {@code "schedules"}, the checkpoints and pauses of schedules that are gone
     */
    public ObjectNode purge() {
        Instant now = clock.instant();
        return purge(now.minus(WAIT_RETENTION), now.minus(BUFFER_RETENTION));
    }

    /**
     * Purges the ended waits registered before {@code waitsBefore}, and the buffer entries
     * delivered before {@code buffersBefore}.
     */
    ObjectNode purge(Instant waitsBefore, Instant buffersBefore) {
        synchronized (purging) {
            return purgeOnce(waitsBefore, buffersBefore);
        }
    }

    private ObjectNode purgeOnce(Instant waitsBefore, Instant buffersBefore) {
        Instant now = clock.instant();
        lastPurge = now;
        int waits = 0;
        long buffered = 0;
        // Each apart, so one failing never keeps the other from running
        if (waitStore != null) {
            try {
                waits = waitStore.purgeEnded(waitsBefore, PURGE_LIMIT);
            } catch (RuntimeException e) {
                LOGGER.log(Level.WARNING, "Purging the ended waits failed; the next purge tries"
                        + " again", e);
            }
        }
        if (buffers != null) {
            try {
                buffered = buffers.purge(buffersBefore, PURGE_LIMIT);
            } catch (RuntimeException e) {
                LOGGER.log(Level.WARNING, "Purging the buffered events failed; the next purge"
                        + " tries again", e);
            }
        }
        if (waits > 0 || buffered > 0) {
            int purgedWaits = waits;
            long purgedEvents = buffered;
            LOGGER.log(Level.FINE, () -> "Purged " + purgedWaits + " ended wait(s) and "
                    + purgedEvents + " buffered event(s)");
        }
        int pruned = 0;
        SourceCheckpoints checkpoints = sourceCheckpoints.get();
        if (checkpoints != null) {
            try {
                // The cursor and the pause of a schedule whose flow, or schedule, is gone
                pruned = checkpoints.prune(source -> isScheduleName(source)
                        && !checkSources.containsKey(source));
            } catch (RuntimeException e) {
                LOGGER.log(Level.WARNING, "Pruning the checkpoints of removed schedules failed;"
                        + " the next purge tries again", e);
            }
        }
        long expired = 0;
        AgentSchedules created = agentSchedules;
        if (created != null) {
            try {
                // The schedules callers created on a flow that takes them no more
                expired = created.purge();
            } catch (RuntimeException e) {
                LOGGER.log(Level.WARNING, "Purging the expired schedules failed; the next purge"
                        + " tries again", e);
            }
        } else if (scheduleStore != null) {
            try {
                // No flow takes schedules any more: those callers created earlier go once
                // they expired, as nothing reads them
                expired = scheduleStore.purgeExpired(now.minus(AgentSchedules.PURGE_AFTER),
                        Set.of());
            } catch (RuntimeException e) {
                LOGGER.log(Level.WARNING, "Purging the expired schedules failed; the next purge"
                        + " tries again", e);
            }
        }
        ObjectNode purged = IkanosMappers.json().createObjectNode();
        purged.put("waits", waits);
        purged.put("bufferedEvents", buffered);
        purged.put("schedules", pruned);
        purged.put("expiredSchedules", expired);
        purged.put("at", now.toString());
        return purged;
    }

    /**
     * Whether a check source's name is a schedule's, {@code <namespace>.<flow>.schedule}: a
     * consumed source's, {@code <namespace>.<source>}, has one dot.
     */
    static boolean isScheduleName(String source) {
        String suffix = FlowTrigger.scheduleName("");
        return source.endsWith(suffix)
                && source.indexOf('.') < source.length() - suffix.length();
    }

    /**
     * The schedules of flows ({@code on.schedule}), as the control port lists them: each with
     * its flow, form, next time, whether it is paused, and what this replica fired and skipped.
     */
    public ObjectNode schedulesView() {
        ObjectNode root = IkanosMappers.json().createObjectNode();
        ArrayNode list = root.putArray("schedules");
        schedules.values().forEach(schedule -> list.add(schedule.view()));
        AgentSchedules created = agentSchedules;
        if (created != null) {
            // Those callers created, after the declared ones: kind "agent"
            if (created.operatorView(list)) {
                root.put("truncated", true);
            }
        }
        return root;
    }

    /**
     * Pauses the schedule of {@code flow}, or resumes it. A pause is kept in the store, so every
     * replica follows it and a restart keeps it; a resume applies {@code catchUp} to the times
     * that came due meanwhile.
     *
     * @return the schedule, as {@link #schedulesView} gives it
     * @throws java.util.NoSuchElementException when the flow has no schedule
     */
    public ObjectNode pauseSchedule(String flow, boolean paused) {
        ScheduleSource schedule = scheduleOf(flow);
        if (sourceCheckpoints.get().pause(schedule.name(), paused)) {
            LOGGER.log(Level.INFO, () -> "The schedule of flow '" + flow + "' is "
                    + (paused ? "paused" : "resumed"));
        }
        return schedule.view();
    }

    /**
     * Starts the flow of a schedule now, without moving its cursor.
     *
     * @return {@code {"started": true|false, ...}}, as {@link ScheduleSource#runNow} gives it
     * @throws java.util.NoSuchElementException when the flow has no schedule
     * @throws IllegalStateException when the start cannot be recorded now
     */
    public ObjectNode runSchedule(String flow) {
        return scheduleOf(flow).runNow();
    }

    /**
     * Cancels a schedule a caller created at run time, as an operator asks.
     *
     * @return {@code {"scheduleId", "cancelled": true}}
     * @throws java.util.NoSuchElementException when there is no such schedule
     */
    public ObjectNode cancelSchedule(String scheduleId) {
        // Of a flow that takes schedules no more too, even when none does: those stay until a day
        // after their expiry, and nobody else could remove them
        if (scheduleStore == null || !AgentSchedules.cancelByOperator(scheduleStore, scheduleId)) {
            throw new java.util.NoSuchElementException("No schedule '"
                    + AgentSchedules.printable(scheduleId) + "'");
        }
        ObjectNode answer = IkanosMappers.json().createObjectNode();
        answer.put("scheduleId", scheduleId);
        answer.put("cancelled", true);
        return answer;
    }

    private ScheduleSource scheduleOf(String flow) {
        ScheduleSource schedule = schedules.get(flow);
        if (schedule == null) {
            throw new java.util.NoSuchElementException("Flow '" + flow + "' has no schedule");
        }
        return schedule;
    }

    /**
     * Purges once {@link #PURGE_INTERVAL} passed since the last purge, then counts the backlog:
     * run every {@link #PRUNE_INTERVAL} by the housekeeping thread.
     */
    void housekeep() {
        try {
            Instant last = lastPurge;
            if (last == null || !clock.instant().isBefore(last.plus(PURGE_INTERVAL))) {
                purge();
            }
            refreshBacklog();
        } catch (RuntimeException e) {
            // A scheduled task that throws is never run again
            LOGGER.log(Level.WARNING, "Events housekeeping failed; trying again in "
                    + PRUNE_INTERVAL.toSeconds() + " s", e);
        }
    }

    /** Refreshes the backlog the gauges report: open waits, buffered events, subscriptions. */
    void refreshBacklog() {
        Map<String, Long> waits = new LinkedHashMap<>();
        Map<String, Long> buffered = Map.of();
        Map<String, Long> subscribed = new LinkedHashMap<>();
        try {
            if (awaits != null) {
                for (String flow : awaitingFlows) {
                    waits.put(flow, (long) awaits.count(flow, PURGE_LIMIT));
                }
            }
            if (buffers != null) {
                buffered = buffers.pendingByFlow(PURGE_LIMIT);
            }
            StoredSubscriptions stored = storedSubscriptions;
            if (stored != null) {
                for (Served adapter : served) {
                    for (ServedEvent event : adapter.events()) {
                        subscribed.put(event.name(), stored.count(event.name()));
                    }
                }
            }
        } catch (RuntimeException e) {
            LOGGER.log(Level.FINE, "Counting the events backlog failed; the gauges keep the"
                    + " previous counts", e);
            return;
        }
        operations.backlog(waits, buffered, subscribed);
        AgentSchedules created = agentSchedules;
        if (created != null) {
            try {
                // Counted on every replica: the one that reads the schedules is only one
                created.refreshActive();
            } catch (RuntimeException e) {
                LOGGER.log(Level.FINE, "Counting the schedules failed; the gauge keeps the"
                        + " previous counts", e);
            }
        }
    }

    /**
     * The event sources and contracts, as the control port lists them: each consumed source
     * with its delivery type and kind, whether it is read, the flows, routes and waits it feeds,
     * and what its events did since the capability started; each aggregate contract with the
     * events emitted and the flows it starts.
     */
    public ObjectNode sourcesView() {
        ObjectNode root = IkanosMappers.json().createObjectNode();
        ArrayNode sources = root.putArray("sources");
        sourceTypes.forEach((name, type) -> {
            ObjectNode source = sources.addObject();
            source.put("name", name);
            source.put("delivery", type);
            source.put("kind", EventDeliverySpec.WEBHOOK.equals(type)
                    || EventDeliverySpec.STREAM.equals(type) ? "emit" : "check");
            // A webhook is received on its adapter's endpoint; another source is read only when
            // it starts a flow, feeds a route or ends a wait
            source.put("read", EventDeliverySpec.WEBHOOK.equals(type)
                    || checkSources.containsKey(name));
            feeds(source, name);
            source.put("deadLetters", operations.deadLettersOf(name));
        });
        ArrayNode contractViews = root.putArray("contracts");
        for (String contract : new TreeSet<>(contracts)) {
            ObjectNode view = contractViews.addObject();
            view.put("name", contract);
            view.put("emitted", operations.emittedOf(contract));
            feeds(view, contract);
        }
        ArrayNode flows = root.putArray("flows");
        Set<String> refs = new LinkedHashSet<>();
        triggers.values().forEach(list -> list.forEach(trigger -> refs.add(trigger.ref())));
        for (String ref : refs) {
            ObjectNode flow = flows.addObject();
            flow.put("name", ref);
            flow.set("runs", operations.flowsOf(ref));
            flow.put("overflows", operations.overflowsOf(ref));
            flow.put("deadLetters", operations.deadLettersOf(ref));
        }
        return root;
    }

    /** What the events of {@code name} feed, and what they did. */
    private void feeds(ObjectNode view, String name) {
        ArrayNode flows = view.putArray("flows");
        triggers.getOrDefault(name, List.of()).forEach(trigger -> flows.add(trigger.ref()));
        ArrayNode routed = view.putArray("routes");
        routes.getOrDefault(name, List.of()).forEach(route -> routed.add(route.name()));
        view.put("awaited", awaited.contains(name));
        view.set("received", operations.receivedOf(name));
    }

    /**
     * The exposed events and their stored webhook subscriptions, without secrets. Webhook
     * subscriptions are kept under {@code local} and {@code distributed} only.
     */
    public ObjectNode subscriptionsView() {
        ObjectNode root = IkanosMappers.json().createObjectNode();
        StoredSubscriptions stored = storedSubscriptions;
        root.put("stored", stored != null);
        ArrayNode events = root.putArray("events");
        for (Served adapter : served) {
            for (ServedEvent event : adapter.events()) {
                ObjectNode view = events.addObject();
                view.put("name", event.name());
                view.put("adapter", adapter.adapter().getMcpServerSpec().getNamespace());
                ArrayNode list = view.putArray("subscriptions");
                if (stored != null) {
                    stored.describe(event.name()).forEach(list::add);
                }
            }
        }
        return root;
    }

    /** At most {@code limit} open waits of {@code await} steps, the oldest first. */
    public ObjectNode waitsView(int limit) {
        ObjectNode root = IkanosMappers.json().createObjectNode();
        ArrayNode list = root.putArray("waits");
        if (waitStore != null) {
            waitStore.list(limit).forEach(list::add);
        }
        return root;
    }

    /**
     * A page of at most {@code limit} buffers of stateful triggers, by ID after {@code after}:
     * the next page starts after the last ID of this one ({@code next}).
     */
    public ObjectNode buffersView(String after, int limit) {
        ObjectNode root = IkanosMappers.json().createObjectNode();
        ArrayNode list = root.putArray("buffers");
        if (buffers != null) {
            List<ObjectNode> page = buffers.list(after, limit);
            page.forEach(list::add);
            if (page.size() == limit) {
                root.put("next", page.get(page.size() - 1).path("id").asString());
            }
        }
        return root;
    }

    /** The counts and backlog of these events. */
    EventOperations operations() {
        return operations;
    }

    /** The publisher of {@code emit} steps. */
    public EventEmitter emitter() {
        return emitter;
    }

    /** The event log. */
    public EventLog log() {
        return log;
    }

    /** The webhook endpoints, one per consumed adapter with {@code webhooks}, not started. */
    public List<ServerAdapter> webhookAdapters() {
        return List.copyOf(webhooks);
    }

    /**
     * What a delivery started.
     *
     * @param started the executions started, and the events a stateful trigger kept
     * @param repeated the starts dropped as repeats of an earlier event with the same key, and
     *        the events a stateful trigger holds already
     */
    record Delivery(int started, int repeated) {
    }

    /**
     * Hands events of consumed sources over: starts the flows that pass their trigger's
     * {@code when}, then appends what their direct routes publish. In a durable mode, both are
     * committed when this returns. A route whose enrichment steps fail throws once the flows
     * are started, so the delivery is answered 500 and sent again.
     *
     * @param checked whether the events come from a source a cursor re-reads (the log, a polled
     *        or an upstream MCP source) rather than a webhook
     * @return the executions started, and the starts dropped as repeats
     * @throws IllegalArgumentException when the events fit no trigger they name, such as a
     *         key that gives no value: a trigger they do not fit is skipped, and logged, when
     *         another starts or finds its flow
     */
    Delivery deliver(List<EventEnvelope> events, boolean checked) {
        int started = 0;
        int repeated = 0;
        IllegalArgumentException refused = null;
        for (EventEnvelope event : events) {
            int offered = 0;
            if (awaits != null) {
                // Before the flows it starts: a wait it ends wakes an execution already parked
                offered = awaits.offer(event, clock.instant());
            }
            int eventStarted = 0;
            int eventRepeated = 0;
            boolean eventRefused = false;
            for (FlowTrigger trigger : triggers.getOrDefault(event.name(), List.of())) {
                try {
                    if (!trigger.admits(event)) {
                        continue;
                    }
                    if (trigger.isStateful()) {
                        // An event a stateful trigger kept counts as started; one it dropped
                        // (no key, past maxEvents, throttled) as neither
                        switch (stateful.offer(trigger, event)) {
                            case TAKEN -> eventStarted++;
                            case REPEATED -> eventRepeated++;
                            case DROPPED -> {
                            }
                        }
                    } else if (executions.start(trigger, event, checked)) {
                        eventStarted++;
                    } else {
                        eventRepeated++;
                    }
                } catch (IllegalArgumentException e) {
                    // This flow cannot start on it, such as a key that gives no value: the
                    // others still do
                    LOGGER.log(Level.WARNING, "Flow '" + trigger.ref() + "' does not start on"
                            + " event '" + event.eventId() + "' of '" + event.name() + "': "
                            + e.getMessage());
                    refused = refused == null ? e : refused;
                    eventRefused = true;
                }
            }
            started += eventStarted;
            repeated += eventRepeated;
            operations.received(event.name(), outcome(eventStarted, eventRepeated, eventRefused,
                    offered > 0 || routes.containsKey(event.name())), clock.instant());
        }
        // After the flows: a route whose steps fail answers the delivery 500, and its
        // redelivery finds the flows started (a repeat) and publishes the routed events again,
        // under the same event IDs
        List<EventRecord> published = new ArrayList<>();
        for (EventEnvelope event : events) {
            for (DirectRoute route : routes.getOrDefault(event.name(), List.of())) {
                route.route(event).ifPresent(published::add);
            }
        }
        if (!published.isEmpty()) {
            log.append(published);
            signal();
        }
        if (refused != null && started == 0 && repeated == 0) {
            // No flow could start on the delivery: refused, so the upstream sees it
            throw refused;
        }
        return new Delivery(started, repeated);
    }

    /**
     * What became of one event: the outcome its count is recorded under.
     *
     * @param routed whether a wait took it or a direct route reads it
     */
    static String outcome(int started, int repeated, boolean refused, boolean routed) {
        if (started > 0) {
            return EventOperations.STARTED;
        }
        if (repeated > 0) {
            return EventOperations.REPEATED;
        }
        if (refused) {
            return EventOperations.REFUSED;
        }
        return routed ? EventOperations.ROUTED : EventOperations.IGNORED;
    }

    /**
     * Resumes the flows a previous process left unfinished, starts following the log for the
     * events of aggregate contracts, opens the webhook endpoints that have a listener of their
     * own, and registers the endpoints upstream.
     */
    public void start() throws Exception {
        try {
            startAll();
        } catch (Exception | Error e) {
            // What already runs (the follower, the takeover sweep, an endpoint) stops with it
            try {
                stop();
            } catch (Exception stopping) {
                e.addSuppressed(stopping);
            }
            throw e;
        }
    }

    private void startAll() throws Exception {
        EventGauges.register(operations);
        int resumed = executions.resume();
        if (resumed > 0) {
            LOGGER.log(Level.INFO, () -> "Resumed " + resumed + " flow(s) started by events");
        }
        executions.takeOverPeriodically();
        if (timers != null) {
            timers.start();
        }
        for (CheckSource source : checkSources.values()) {
            source.start();
        }
        Set<String> followed = new LinkedHashSet<>(contracts);
        Set<String> started = new LinkedHashSet<>(triggers.keySet());
        started.addAll(awaited);
        followed.retainAll(started);
        if (!followed.isEmpty()) {
            Thread thread = Thread.ofVirtual().name("ikanos-events-follower")
                    .unstarted(() -> follow(followed));
            follower = thread;
            thread.start();
        }
        Thread watching = Thread.ofVirtual().name("ikanos-events-watcher")
                .unstarted(this::watch);
        watcher.set(watching);
        watching.start();
        ScheduledExecutorService keeping = Executors.newSingleThreadScheduledExecutor(
                Thread.ofVirtual().name("ikanos-events-housekeeping").factory());
        housekeeping = keeping;
        keeping.scheduleWithFixedDelay(this::housekeep, 0, PRUNE_INTERVAL.toMillis(),
                TimeUnit.MILLISECONDS);
        // A shared listener is started by the server host; an endpoint's own one here
        for (WebhookServerAdapter webhook : webhooks) {
            webhook.start();
        }
        if (!registrars.isEmpty()) {
            registering = Thread.ofVirtual().name("ikanos-webhooks-register").start(() -> {
                for (WebhookRegistrar registrar : registrars) {
                    if (!stopping) {
                        registrar.run(runner);
                    }
                }
            });
        }
    }

    /**
     * Closes the webhook endpoints that have a listener of their own (a shared listener still
     * answers until the server host stops, but no flow starts any more: a delivery then gets a
     * 500 and is redelivered), stops following the log, lets the flows in progress finish
     * their step, then releases the in-memory log of {@code none}.
     */
    public void stop() throws Exception {
        stopping = true;
        EventGauges.unregister(operations);
        ScheduledExecutorService keeping = housekeeping;
        if (keeping != null) {
            keeping.shutdownNow();
        }
        for (WebhookServerAdapter webhook : webhooks) {
            webhook.stop();
        }
        // A source stops before its next delivery; one cut short is read again from its cursor
        // All asked at once, then waited for together, within one FOLLOW_RETRY in all
        checkSources.values().forEach(CheckSource::requestStop);
        long sourcesDeadline = System.nanoTime() + FOLLOW_RETRY.toNanos();
        for (CheckSource source : checkSources.values()) {
            source.awaitStopped(Duration.ofNanos(sourcesDeadline - System.nanoTime()));
        }
        // The follower, the registrar and the watcher end before the flows drain and the stores close
        for (Thread thread : new Thread[] {follower, registering, watcher.get()}) {
            if (thread == null) {
                continue;
            }
            thread.interrupt();
            try {
                thread.join(FOLLOW_RETRY.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        synchronized (webSocketClients) {
            webSocketClients.forEach(WebSocketClient::stop);
            webSocketClients.clear();
        }
        if (keeping != null) {
            try {
                keeping.awaitTermination(FOLLOW_RETRY.toMillis(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (timers != null) {
            // A timer being fired finishes; the next ones fire in the next process
            timers.stop();
        }
        int cutShort = executions.drain(DRAIN_TIMEOUT);
        if (cutShort > 0) {
            LOGGER.log(Level.WARNING, () -> cutShort + " flow(s) started by events still running"
                    + " after " + DRAIN_TIMEOUT.toSeconds() + " s; the next start resumes them");
        }
        closeStores();
    }

    private void closeStores() {
        // Once, as a failed start already stopped the runtime
        if (ownStores != null && storesClosed.compareAndSet(false, true)) {
            ownStores.close();
        }
    }

    /**
     * Ends, with {@code schema_changed}, a stored webhook subscription whose event type changed
     * incompatibly since it was made (plan item 26), found when this replica lists it for
     * delivery: SEP-3415 puts no version on the wire, so a breaking change of a payload or of
     * the subscription arguments ends the subscriptions, and their clients subscribe again
     * against the new descriptor. Restlet ends them by event and principal, so a principal's
     * other subscriptions to the same event end too. Run apart, since Restlet's terminate lists
     * the subscriptions again.
     */
    private void endBroken(McpEvents events, StoredSubscriptions.Broken broken) {
        LOGGER.log(Level.INFO, () -> "Ending subscription '" + broken.id() + "' to '"
                + broken.name() + "': its " + broken.feature() + " changed incompatibly ("
                + broken.changes() + ")");
        if (broken.principal() == null) {
            return;
        }
        Thread.ofVirtual().name("ikanos-events-schema-changed").start(() -> {
            try {
                events.terminate(broken.name(), broken.principal(),
                        McpEventErrors.schemaChanged(broken.feature()));
            } catch (RuntimeException e) {
                LOGGER.log(Level.WARNING, "Ending subscription '" + broken.id() + "' failed",
                        e);
            }
        });
    }

    /** Wakes the follower after an append in this process. */
    void signal() {
        appendLock.lock();
        try {
            appended.signalAll();
        } finally {
            appendLock.unlock();
        }
    }

    /**
     * Tells the MCP adapters when the log has new events, at once after an append in this
     * process, else at the next look at its head (another replica's append, or one committed
     * through the journal's outbox), so their streams and webhook subscriptions read them; and
     * drops, every {@link #PRUNE_INTERVAL}, the events retention no longer keeps and the
     * webhook subscriptions that expired.
     */
    private void watch() {
        long head = -1;
        Instant nextPrune = clock.instant();
        while (!stopping) {
            try {
                long now = log.head();
                if (now != head) {
                    if (head >= 0) {
                        for (Served adapter : served) {
                            for (ServedEvent event : adapter.events()) {
                                adapter.adapter().getEvents().signal(event.name());
                            }
                        }
                    }
                    head = now;
                }
                if (!clock.instant().isBefore(nextPrune)) {
                    nextPrune = clock.instant().plus(PRUNE_INTERVAL);
                    prune();
                }
                await(FOLLOW_INTERVAL);
            } catch (InterruptedException e) {
                return;
            } catch (RuntimeException e) {
                if (stopping) {
                    return;
                }
                LOGGER.log(Level.WARNING, "Watching the event log failed; retrying in "
                        + FOLLOW_RETRY.toSeconds() + " s", e);
                try {
                    await(FOLLOW_RETRY);
                } catch (InterruptedException interrupted) {
                    return;
                }
            }
        }
    }

    /** Drops what retention no longer keeps: events, then expired webhook subscriptions. */
    void prune() {
        Instant now = clock.instant();
        long dropped = log.prune(now, this::retentionOf);
        if (dropped > 0) {
            LOGGER.log(Level.FINE, () -> "Dropped " + dropped + " event(s) past retention");
        }
        SubscriptionStore store = subscriptions.get();
        if (store != null) {
            store.purgeExpired(now);
        }
        accesses.forEach(EventAccess::evictExpired);
    }

    /**
     * Reads the log from its start, or under {@code none}, whose log is new, from its head when
     * this runtime was built (before any adapter could deliver), and starts the flows on each
     * contract event whose key is still kept. An event an emit step appended in this process
     * wakes it at once; one committed through the journal's outbox is read at the next poll.
     */
    private void follow(Set<String> names) {
        long cursor = followFrom;
        while (!stopping) {
            try {
                EventLog.Page page = log.read(names, cursor, FOLLOW_PAGE);
                for (LoggedEvent logged : page.events()) {
                    if (stopping) {
                        return;
                    }
                    startFromLog(logged);
                    cursor = logged.sequence();
                }
                cursor = Math.max(cursor, page.cursor());
                if (!page.hasMore()) {
                    await(FOLLOW_INTERVAL);
                }
            } catch (InterruptedException e) {
                return;
            } catch (RuntimeException e) {
                if (stopping) {
                    return;
                }
                LOGGER.log(Level.WARNING, "Reading the event log for the flows it starts failed;"
                        + " retrying in " + FOLLOW_RETRY.toSeconds() + " s", e);
                try {
                    await(FOLLOW_RETRY);
                } catch (InterruptedException interrupted) {
                    return;
                }
            }
        }
    }

    private void startFromLog(LoggedEvent logged) {
        EventEnvelope event;
        try {
            event = EventEnvelope.of(logged);
        } catch (RuntimeException e) {
            LOGGER.log(Level.WARNING, "Event '" + logged.event().eventId() + "' of '"
                    + logged.event().name() + "' could not be read; no flow starts on it", e);
            return;
        }
        Instant now = clock.instant();
        int offered = 0;
        if (awaits != null) {
            offered = awaits.offer(event, logged.recordedAt());
        }
        int started = 0;
        int repeated = 0;
        boolean refused = false;
        boolean considered = false;
        for (FlowTrigger trigger : triggers.getOrDefault(event.name(), List.of())) {
            // Older than its key: a start would no longer be recognized as a repeat
            if (logged.recordedAt().plus(trigger.keyTtl(true)).isBefore(now)) {
                continue;
            }
            considered = true;
            try {
                if (trigger.admits(event)) {
                    if (trigger.isStateful()) {
                        switch (stateful.offer(trigger, event)) {
                            case TAKEN -> started++;
                            case REPEATED -> repeated++;
                            case DROPPED -> {
                            }
                        }
                    } else if (executions.start(trigger, event, true)) {
                        started++;
                    } else {
                        repeated++;
                    }
                }
            } catch (IllegalArgumentException e) {
                LOGGER.log(Level.WARNING, "Flow '" + trigger.ref() + "' does not start on event '"
                        + event.eventId() + "' of '" + event.name() + "': " + e.getMessage());
                refused = true;
            }
        }
        if (!considered && offered == 0) {
            // Too old for every trigger, and no wait took it: nothing became of it now
            return;
        }
        if (logged.sequence() <= caughtUpAt && started == 0) {
            // Read again after a restart: an earlier process counted it already
            return;
        }
        // Every replica follows the whole log: its count is the events it read, of which the
        // starts another replica made already are repeats
        operations.received(event.name(), outcome(started, repeated, refused, offered > 0),
                logged.recordedAt());
    }

    private void await(Duration timeout) throws InterruptedException {
        appendLock.lock();
        try {
            appended.awaitNanos(timeout.toNanos());
        } finally {
            appendLock.unlock();
        }
    }

    /** The flows started by events, for the tests. */
    TriggeredExecutions executions() {
        return executions;
    }

    /** The durable timers of the stateful triggers, or {@code null} without any, for tests. */
    DurableTimers timers() {
        return timers;
    }

    /** The waits of the await steps, or {@code null} without any. */
    public AwaitedEvents awaits() {
        return awaits;
    }

    /** The stateful triggers, or {@code null} without any, for the tests. */
    StatefulTriggers stateful() {
        return stateful;
    }
}
