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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;
import java.util.logging.Logger;

import io.ikanos.Capability;
import io.ikanos.durable.core.JournaledRunner;
import io.ikanos.durable.store.EventLog;
import io.ikanos.durable.store.EventRecord;
import io.ikanos.durable.store.LoggedEvent;
import io.ikanos.durable.store.StoreProvider;
import io.ikanos.durable.store.Stores;
import io.ikanos.engine.aggregates.AggregateFlow;
import io.ikanos.engine.exposes.ServerAdapter;
import io.ikanos.engine.execution.Durability;
import io.ikanos.engine.util.OperationStepExecutor;
import io.ikanos.engine.util.Secrets;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.aggregates.AggregateFlowSpec;
import io.ikanos.spec.aggregates.AggregateSpec;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.events.EventContractSpec;
import io.ikanos.spec.events.EventDeliverySpec;
import io.ikanos.spec.events.EventSourceSpec;
import io.ikanos.spec.events.McpExposedEventSpec;
import io.ikanos.spec.events.WebhooksSpec;
import io.ikanos.spec.exposes.ServerSpec;
import io.ikanos.spec.exposes.ServerTlsSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;

/**
 * The MCP Events a capability runs (phase 1 of the design): the event log, the {@code emit}
 * steps that write to it, the webhook endpoints of consumed adapters, the direct routes of
 * exposed events, and the flows that events start.
 *
 * <p>Built when the capability loads, after durability is open and before the listeners are
 * shared out; started after the exposed adapters, so a resumed flow finds its upstreams and an
 * endpoint is registered once it can be reached; stopped before them, so the flows in progress
 * finish their step and stop while their upstreams and store are still open.</p>
 *
 * <p>An event reaches a flow in one of two ways. A webhook delivery starts the flows on its
 * source before it is answered ({@link #deliver}). An event of an aggregate contract, which an
 * {@code emit} step appended to the log, is read back by a follower of the log in each process,
 * which starts the flows on it; every replica follows the whole log, and the idempotent start
 * makes one execution of each event per flow.</p>
 */
public final class EventsRuntime {

    /** How long the follower waits for an append before reading the log again. */
    static final Duration FOLLOW_INTERVAL = Duration.ofMillis(500);

    /** How long the follower waits after the log could not be read. */
    static final Duration FOLLOW_RETRY = Duration.ofSeconds(5);

    /** Events the follower reads at once. */
    static final int FOLLOW_PAGE = 100;

    /** How long the flows in progress may take to stop when the capability stops. */
    static final Duration DRAIN_TIMEOUT = Duration.ofSeconds(30);

    /** The store type that holds the event log under {@code none}. */
    static final String MEMORY_STORE = "memory";

    private static final Logger LOGGER = Logger.getLogger(EventsRuntime.class.getName());

    private final JournaledRunner runner;
    private final EventLog log;
    private final long followFrom;
    private final Stores ownStores;
    private final Clock clock;
    private final EventEmitter emitter;
    private final TriggeredExecutions executions;
    private final Map<String, List<FlowTrigger>> triggers;
    private final Set<String> contracts;
    private final Map<String, List<DirectRoute>> routes;
    private final List<WebhookServerAdapter> webhooks = new ArrayList<>();
    private final List<WebhookRegistrar> registrars = new ArrayList<>();
    private final ReentrantLock appendLock = new ReentrantLock();
    private final Condition appended = appendLock.newCondition();
    private volatile boolean stopping;
    private volatile Thread follower;
    private volatile Thread registering;
    private final AtomicBoolean storesClosed = new AtomicBoolean();

    private EventsRuntime(JournaledRunner runner, EventLog log, Stores ownStores, Clock clock,
            Map<String, EventContractSpec> contractSpecs, Map<String, List<FlowTrigger>> triggers,
            Map<String, List<DirectRoute>> routes) {
        this.runner = runner;
        this.log = log;
        // Taken now, before any adapter can deliver: what is appended later is followed
        this.followFrom = runner == null ? log.head() : 0L;
        this.ownStores = ownStores;
        this.clock = clock;
        this.triggers = triggers;
        this.contracts = Set.copyOf(contractSpecs.keySet());
        this.routes = routes;
        this.emitter = new EventEmitter(log, contractSpecs, clock, this::signal);
        Map<String, FlowTrigger> byFlow = new LinkedHashMap<>();
        triggers.values().forEach(list -> list.forEach(t -> byFlow.put(t.ref(), t)));
        this.executions = new TriggeredExecutions(runner, clock, byFlow);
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
        long limit = capability.getGuardEvaluationLimit();
        for (AggregateSpec aggregate : spec.getCapability().getAggregates().values()) {
            aggregate.getEvents().forEach((key, contract) -> contractSpecs.put(
                    aggregate.getNamespace() + "." + key, contract));
            if (aggregate.getFlows() == null) {
                continue;
            }
            for (AggregateFlowSpec flowSpec : aggregate.getFlows().values()) {
                if (flowSpec.getOn() == null) {
                    continue;
                }
                AggregateFlow flow = capability.findFlow(aggregate.getNamespace(),
                        flowSpec.getName());
                FlowTrigger trigger = new FlowTrigger(flow, flowSpec.getOn(), limit);
                for (String event : flowSpec.getOn().getEventNames()) {
                    triggers.computeIfAbsent(event, e -> new ArrayList<>()).add(trigger);
                }
            }
        }
        Map<String, List<DirectRoute>> routes = new LinkedHashMap<>();
        for (ServerSpec server : spec.getCapability().getExposes()) {
            if (server instanceof McpServerSpec mcp) {
                for (Map.Entry<String, McpExposedEventSpec> event : mcp.getEvents().entrySet()) {
                    if (event.getValue().getSource() != null) {
                        DirectRoute route = new DirectRoute(mcp.getNamespace() + "."
                                + event.getKey(), event.getValue(), limit);
                        routes.computeIfAbsent(route.source(), s -> new ArrayList<>())
                                .add(route);
                    }
                }
            }
        }
        List<ClientSpec> withWebhooks = spec.getCapability().getConsumes().stream()
                .filter(client -> client.getWebhooks() != null).toList();
        if (contractSpecs.isEmpty() && triggers.isEmpty() && routes.isEmpty()
                && withWebhooks.isEmpty()) {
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
        EventsRuntime runtime = new EventsRuntime(durability.runner(), log, ownStores,
                Clock.systemUTC(), contractSpecs, triggers, routes);
        try {
            runtime.buildWebhooks(capability, withWebhooks, exposed, exposeAddress, limit);
        } catch (RuntimeException e) {
            runtime.closeStores();
            throw e;
        }
        return runtime;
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
     * @param started the executions started
     * @param repeated the starts dropped as repeats of an earlier event with the same key
     */
    record Delivery(int started, int repeated) {
    }

    /**
     * Hands events of consumed sources over: appends what their direct routes publish, then
     * starts the flows that pass their trigger's {@code when}. In a durable mode, both are
     * committed when this returns.
     *
     * @param fromLog whether the events were read from the log
     * @return the executions started, and the starts dropped as repeats
     * @throws IllegalArgumentException when the events fit no trigger they name, such as a
     *         key that gives no value: a trigger they do not fit is skipped, and logged, when
     *         another starts or finds its flow
     */
    Delivery deliver(List<EventEnvelope> events, boolean fromLog) {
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
        int started = 0;
        int repeated = 0;
        IllegalArgumentException refused = null;
        for (EventEnvelope event : events) {
            for (FlowTrigger trigger : triggers.getOrDefault(event.name(), List.of())) {
                try {
                    if (!trigger.admits(event)) {
                        continue;
                    }
                    if (executions.start(trigger, event, fromLog)) {
                        started++;
                    } else {
                        repeated++;
                    }
                } catch (IllegalArgumentException e) {
                    // This flow cannot start on it, such as a key that gives no value: the
                    // others still do
                    LOGGER.log(Level.WARNING, "Flow '" + trigger.ref() + "' does not start on"
                            + " event '" + event.eventId() + "' of '" + event.name() + "': "
                            + e.getMessage());
                    refused = refused == null ? e : refused;
                }
            }
        }
        if (refused != null && started == 0 && repeated == 0) {
            // No flow could start on the delivery: refused, so the upstream sees it
            throw refused;
        }
        return new Delivery(started, repeated);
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
        int resumed = executions.resume();
        if (resumed > 0) {
            LOGGER.log(Level.INFO, () -> "Resumed " + resumed + " flow(s) started by events");
        }
        executions.takeOverPeriodically();
        Set<String> followed = new LinkedHashSet<>(contracts);
        followed.retainAll(triggers.keySet());
        if (!followed.isEmpty()) {
            Thread thread = Thread.ofVirtual().name("ikanos-events-follower")
                    .unstarted(() -> follow(followed));
            follower = thread;
            thread.start();
        }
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
        for (WebhookServerAdapter webhook : webhooks) {
            webhook.stop();
        }
        // The follower and the registrar end before the flows drain and the stores close
        for (Thread thread : new Thread[] {follower, registering}) {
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
        for (FlowTrigger trigger : triggers.getOrDefault(event.name(), List.of())) {
            // Older than its key: a start would no longer be recognized as a repeat
            if (logged.recordedAt().plus(trigger.keyTtl(true)).isBefore(now)) {
                continue;
            }
            try {
                if (trigger.admits(event)) {
                    executions.start(trigger, event, true);
                }
            } catch (IllegalArgumentException e) {
                LOGGER.log(Level.WARNING, "Flow '" + trigger.ref() + "' does not start on event '"
                        + event.eventId() + "' of '" + event.name() + "': " + e.getMessage());
            }
        }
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
}
