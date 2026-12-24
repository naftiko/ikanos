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
package io.ikanos;

import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import tools.jackson.databind.ObjectMapper;
import org.restlet.Context;
import io.ikanos.engine.aggregates.Aggregate;
import io.ikanos.engine.aggregates.AggregateFlow;
import io.ikanos.engine.aggregates.AggregateRefResolver;
import io.ikanos.engine.aggregates.FlowCallValidator;
import io.ikanos.engine.execution.McpOnlyStepValidator;
import io.ikanos.engine.execution.RequestKeyValidator;
import io.ikanos.validation.OutputMappingValidator;
import io.ikanos.validation.DefinitionsExpander;
import io.ikanos.spec.asyncapi.AsyncClientExpander;
import io.ikanos.spec.openapi.OasClientExpander;
import io.ikanos.engine.step.StepHandler;
import io.ikanos.engine.step.StepHandlerRegistry;
import io.ikanos.engine.util.OperationStepExecutor;
import io.ikanos.spec.aggregates.AggregateSpec;
import io.ikanos.spec.util.ExecutionContext;
import io.ikanos.engine.consumes.ClientAdapter;
import io.ikanos.engine.imports.AggregatesImportStrategy;
import io.ikanos.engine.imports.BindsImportStrategy;
import io.ikanos.engine.imports.ConsumesImportStrategy;
import io.ikanos.engine.imports.ExposesImportStrategy;
import io.ikanos.engine.imports.ImportResolver;
import io.ikanos.engine.imports.NamespaceUniquenessValidator;
import io.ikanos.validation.EventsValidator;
import io.ikanos.validation.StepGuardValidator;
import io.ikanos.validation.RootSectionsValidator;
import io.ikanos.engine.imports.SourceFileLoader;
import io.ikanos.validation.BodyConditionValidator;
import io.ikanos.engine.consumes.ClientAdapterRegistry;
import io.ikanos.engine.consumes.ConsumedReferenceValidator;
import io.ikanos.engine.consumes.ConsumedWriteExposure;
import io.ikanos.validation.ConsumedQueryParameterValidator;
import io.ikanos.validation.ConsumedTemplateValidator;
import io.ikanos.engine.consumes.http.ConsumedAuthentication;
import io.ikanos.engine.consumes.http.ConsumedOAuth2Checks;
import io.ikanos.validation.ConsumedHeaderValidator;
import io.ikanos.engine.consumes.tunnel.Tunnel;
import io.ikanos.engine.consumes.tunnel.TunnelBootstrap;
import io.ikanos.engine.exposes.ExposeAddressOverride;
import io.ikanos.engine.scripting.ScriptRuntimes;
import io.ikanos.engine.exposes.ServerAdapter;
import io.ikanos.engine.exposes.ServerHost;
import io.ikanos.engine.exposes.control.ControlServerAdapter;
import io.ikanos.validation.InferredToolCallResolver;
import io.ikanos.engine.exposes.mcp.McpServerAdapter;
import io.ikanos.validation.ForwardTrustedHeadersValidator;
import io.ikanos.engine.exposes.rest.RestServerAdapter;
import io.ikanos.engine.observability.TelemetryBootstrap;
import io.ikanos.engine.util.BindingResolver;
import io.ikanos.validation.InputDefaults;
import io.ikanos.validation.QualifiedName;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.exposes.control.ControlServerSpec;
import io.ikanos.spec.exposes.control.FlowManagementSpec;
import io.ikanos.spec.exposes.control.GuardManagementSpec;
import io.ikanos.spec.exposes.control.ScriptingManagementSpec;
import io.ikanos.spec.exposes.rest.RestServerSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.exposes.ServerSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.YamlAliases;
import io.ikanos.engine.events.EventsRuntime;
import io.ikanos.engine.events.StaleSchedules;
import io.ikanos.engine.execution.Durability;
import io.ikanos.engine.exposes.mcp.McpRequestState;
import io.ikanos.engine.util.Resolver;
import io.ikanos.spec.exposes.control.DurabilitySpec;
import javax.crypto.SecretKey;

/**
 * Main Capability class that initializes and manages adapters based on configuration
 */
public class Capability {

    /**
     * The start of the message that refuses a capability declaring MCP Events this engine does
     * not run yet (#1465, #1474).
     */
    public static final String EVENTS_NOT_RUN = "MCP Events are not run by this engine yet: ";


    /**
     * Mutable runtime state held in {@link AtomicReference}s. This satisfies SonarQube rule
     * {@code java:S3077} (volatile on non-thread-safe types) and prepares the engine for the
     * Control-port "hot reload" feature, where a new {@code IkanosSpec} can be swapped in
     * atomically while request threads observe a consistent snapshot.
     *
     * <p>The list-typed slots (server/client adapters, aggregates) hold
     * {@link CopyOnWriteArrayList} instances internally so that iteration during request
     * handling is lock-free and safe even if a future hot-reload mutates the slot.</p>
     */
    private final AtomicReference<IkanosSpec> spec = new AtomicReference<>();
    private final AtomicReference<List<ServerAdapter>> serverAdapters = new AtomicReference<>();
    private final AtomicReference<ServerHost> serverHost = new AtomicReference<>();
    /** The MCP Events the capability runs, or {@code null} when it declares none (#1474). */
    private final AtomicReference<EventsRuntime> events = new AtomicReference<>();
    /**
     * What removes the schedule state earlier versions left, when the capability declares no
     * MCP Events any more and keeps a store (#1566); {@code null} otherwise.
     */
    private final AtomicReference<StaleSchedules> staleSchedules = new AtomicReference<>();
    private final AtomicReference<List<ClientAdapter>> clientAdapters = new AtomicReference<>();
    private final AtomicReference<List<Aggregate>> aggregates = new AtomicReference<>();
    private final AtomicReference<Map<String, Object>> bindings = new AtomicReference<>();
    /** Directory of the capability file; local contract files are resolved against it. */
    private final AtomicReference<Path> capabilityDir = new AtomicReference<>();
    private final AtomicReference<ScriptingManagementSpec> scriptingSpec = new AtomicReference<>();
    private final AtomicLong guardEvaluationLimit =
            new AtomicLong(GuardManagementSpec.DEFAULT_EVALUATION_LIMIT);
    private final AtomicReference<SecretKey> sealingKey = new AtomicReference<>();
    private final AtomicBoolean sealingKeyDeclared = new AtomicBoolean();
    private final AtomicReference<String> specDigest = new AtomicReference<>();
    private final AtomicReference<Durability> durability =
            new AtomicReference<>(Durability.none());
    private final AtomicReference<StepHandlerRegistry> stepHandlerRegistry = new AtomicReference<>();

    public Capability(IkanosSpec spec) throws Exception {
        this(spec, null);
    }

    /**
     * Creates a capability with an optional capability directory for binding file resolution.
     * 
     * @param spec The Ikanos specification
     * @param capabilityDir Directory containing the capability file (null for default)
     * @throws Exception if bindings cannot be resolved
     */
    public Capability(IkanosSpec spec, String capabilityDir) throws Exception {
        this(spec, capabilityDir, System::getenv, null);
    }

    /**
     * Creates a capability reading the operator's variables from {@code environment}: the
     * placement ({@code IKANOS_DURABILITY_STORE}, {@code IKANOS_REPLICAS}) and the address every
     * exposed adapter listens on ({@code IKANOS_EXPOSE_ADDRESS}, see
     * {@link ExposeAddressOverride}). {@code ikanos serve --address} and the tests pass their own.
     *
     * @param environment the value of an environment variable by name, or {@code null}
     */
    public Capability(IkanosSpec spec, String capabilityDir,
            java.util.function.Function<String, String> environment) throws Exception {
        this(spec, capabilityDir, environment, null);
    }

    /**
     * Creates a capability whose step handlers are known while it loads, so the load-time checks
     * skip the steps a handler replaces, such as a script step whose runtime is not on the class
     * path (#748). Used by {@link Builder#build()} with a registry, and by the other constructors
     * without one.
     */
    private Capability(IkanosSpec spec, String capabilityDir,
            java.util.function.Function<String, String> environment, StepHandlerRegistry registry)
            throws Exception {
        this.stepHandlerRegistry.set(registry);
        this.spec.set(spec);
        this.capabilityDir.set(capabilityDir != null && !capabilityDir.isEmpty()
                ? Path.of(capabilityDir) : null);

        // A capability document keeps its sections under `capability`. A root section would be
        // ignored, since the document is not validated against the schema here: reject it.
        RootSectionsValidator.validate(spec);

        // Resolve imports across all four sections using the unified import mechanism.
        // A shared SourceFileLoader caches parsed source files across section resolvers.
        if (spec.getCapability() != null) {
            Path capabilityPath = (capabilityDir != null && !capabilityDir.isEmpty())
                    ? Path.of(capabilityDir) : null;

            SourceFileLoader loader = new SourceFileLoader();

            // §10 resolver pass order: consumes → aggregates → exposes → binds
            new ImportResolver<>(new ConsumesImportStrategy(), loader)
                    .resolveAll(spec.getCapability().getConsumes(), capabilityPath);
            // capability.aggregates is a Map<String, AggregateSpec>; resolve imports via a
            // mutable list snapshot, then write resolved entries back by namespace key.
            Map<String, AggregateSpec> aggregatesMap = spec.getCapability().getAggregates();
            if (aggregatesMap != null && !aggregatesMap.isEmpty()) {
                List<AggregateSpec> aggregatesList = new ArrayList<>(aggregatesMap.values());
                new ImportResolver<>(new AggregatesImportStrategy(), loader)
                        .resolveAll(aggregatesList, capabilityPath);
                Map<String, AggregateSpec> resolved = new LinkedHashMap<>();
                for (AggregateSpec agg : aggregatesList) {
                    resolved.put(agg.getNamespace(), agg);
                }
                spec.getCapability().setAggregates(resolved);
            }
            new ImportResolver<>(new ExposesImportStrategy(), loader)
                    .resolveAll(spec.getCapability().getExposes(), capabilityPath);
            new ImportResolver<>(new BindsImportStrategy(), loader)
                    .resolveAll(spec.getCapability().getBinds(), capabilityPath);
        }

        // A consumed OpenAPI adapter becomes the HTTP adapter its local document describes
        // (#1417): after imports, which may bring one, and before every check that reads the
        // consumed HTTP operations.
        for (String warning : OasClientExpander.expand(spec, this.capabilityDir.get())) {
            Context.getCurrentLogger().log(Level.WARNING, warning);
        }
        // A consumed AsyncAPI adapter becomes the adapter of its server's protocol, with the
        // event sources its document describes (#1481)
        for (String warning : AsyncClientExpander.expand(spec, this.capabilityDir.get())) {
            Context.getCurrentLogger().log(Level.WARNING, warning);
        }

        // A namespace has one owner across all sections, so `call: namespace.name` resolves to
        // either a consumed operation or an aggregate flow, never both.
        NamespaceUniquenessValidator.validate(spec);

        // Expand the shared definitions of MCP adapters, REST adapters and aggregates into their
        // tools, resources, operations and flows (#910, #1000): after imports, which carry the
        // definitions with their adapter or aggregate, and before ref resolution, so a ref tool
        // or operation sees the inputs its sets give it.
        DefinitionsExpander.expand(spec,
                warning -> Context.getCurrentLogger().log(Level.WARNING, warning));

        // An MCP tool without call, steps, ref or mock outputs calls the consumed operation named
        // like the tool (#988). Set that call now, so every later check sees an explicit `call:`.
        InferredToolCallResolver.resolve(spec);

        // Resolve aggregate function refs (validate + derive MCP hints) before adapter init
        AggregateRefResolver aggregateRefResolver = new AggregateRefResolver();
        aggregateRefResolver.resolve(spec);

        // Validate calls between aggregate flows: known targets, no cycles, no `call:` from an
        // exposed unit to a flow (exposed units use `ref:`).
        FlowCallValidator.validate(spec);

        // Output mappings compile, and their input placeholders sit in filters (#1104). Checked
        // once definitions are expanded and refs resolved, on the outputs the runtime reads.
        OutputMappingValidator.validate(spec);
        for (String warning : OutputMappingValidator.findWarnings(spec)) {
            Context.getCurrentLogger().log(Level.WARNING, warning);
        }
        // An elicit step's requestKey is used as written at any depth: refuse one an exposed
        // entry could ask under twice. After the flow calls are known to have no cycle.
        RequestKeyValidator.validate(spec);

        // Sampling and roots requests are MCP only: refuse a REST operation that reaches them.
        McpOnlyStepValidator.validate(spec);

        // Find management settings from the control adapter (if any) before building executors
        ScriptingManagementSpec resolvedScriptingSpec = null;
        int maxFlowCallDepth = FlowManagementSpec.DEFAULT_MAX_CALL_DEPTH;
        for (ServerSpec serverSpec : spec.getCapability().getExposes()) {
            if (serverSpec instanceof ControlServerSpec controlSpec
                    && controlSpec.getManagement() != null) {
                resolvedScriptingSpec = controlSpec.getManagement().getScripting();
                if (controlSpec.getManagement().getFlows() != null) {
                    maxFlowCallDepth = controlSpec.getManagement().getFlows().getMaxCallDepth();
                }
                if (controlSpec.getManagement().getGuards() != null) {
                    this.guardEvaluationLimit.set(
                            controlSpec.getManagement().getGuards().getEvaluationLimit());
                }
                break;
            }
        }
        this.scriptingSpec.set(resolvedScriptingSpec);

        // Durability is declared once per capability, on the control port.
        DurabilitySpec durabilitySpec = null;
        ControlServerSpec durabilityPort = null;
        for (ServerSpec serverSpec : spec.getCapability().getExposes()) {
            if (serverSpec instanceof ControlServerSpec controlSpec) {
                durabilityPort = controlSpec;
                durabilitySpec = controlSpec.getDurability();
                break;
            }
        }
        // Fails fast, before any store opens, when the operator runs the capability with other
        // replicas or another store than its durability needs (#1205).
        Durability.checkPlacement(durabilitySpec,
                Durability.Placement.fromEnvironment(environment));
        // Checked here with the other operator variables, so a wrong value fails before any
        // store, tunnel or socket opens; applied once the spec digest is taken, below.
        Optional<String> exposeAddress = ExposeAddressOverride.from(environment);

        // Build runtime aggregates (must happen after imports are resolved). The executor is
        // shared: each flow passes its own namespace when it calls it.
        List<Aggregate> aggregateList = new CopyOnWriteArrayList<>();
        if (!spec.getCapability().getAggregates().isEmpty()) {
            OperationStepExecutor sharedExecutor = new OperationStepExecutor(this);
            for (AggregateSpec aggSpec : spec.getCapability().getAggregates().values()) {
                aggregateList.add(new Aggregate(aggSpec, sharedExecutor, maxFlowCallDepth));
            }
        }
        this.aggregates.set(aggregateList);

        // Resolve bindings early for injection into adapters. They come from `capability.binds`,
        // whose import entries were replaced by the imported bindings above.
        BindingResolver bindingResolver = new BindingResolver();
        ExecutionContext context = new ExecutionContext() {
            @Override
            public String getVariable(String key) {
                return System.getenv(key);
            }
        };
        // Each key by name, {{KEY}}, and under its namespace, {{namespace.KEY}} (#942)
        this.bindings.set(bindingResolver.resolveBindings(spec.getCapability().getBinds(), context));
        this.sealingKey.set(sealingKey(durabilitySpec, this.bindings.get()));
        this.sealingKeyDeclared.set(durabilitySpec != null && durabilitySpec.getSealingKey() != null
                && !durabilitySpec.getSealingKey().isBlank());
        // MCP Events (#1465): checked as `ikanos validate` checks them, their endpoint and secrets
        // against the bindings, and those this engine does not run yet refused (#1474). Before
        // any store, tunnel or socket opens.
        EventsValidator.validate(spec);
        for (String warning : EventsValidator.check(spec).warnings()) {
            Context.getCurrentLogger().log(Level.WARNING, warning);
        }
        List<String> unboundEvents = EventsValidator.findUnboundVariables(spec,
                this.bindings.get());
        if (!unboundEvents.isEmpty()) {
            throw new IllegalArgumentException(String.join("; ", unboundEvents));
        }
        List<String> events = EventsValidator.notRunYet(spec);
        if (!events.isEmpty()) {
            throw new IllegalArgumentException(EVENTS_NOT_RUN + String.join(", ", events)
                    + ". `ikanos validate` accepts them; the engine runs them from a later"
                    + " release.");
        }
        // Opened once the bindings are known, which hold a shared store's URL and credentials. A
        // missing store module fails the load here rather than running a durable contract
        // without a journal.
        if (durabilityPort != null) {
            this.durability.set(Durability.fromSpec(durabilitySpec, specDigest(spec),
                    this.bindings.get()));
        }
        this.specDigest.set(specDigest(spec));

        // Initialize client adapters first
        List<ClientAdapter> clientList = new CopyOnWriteArrayList<>();

        // Then initialize server adapters with reference to source adapters
        List<ServerAdapter> serverList = new CopyOnWriteArrayList<>();

        if (spec.getCapability().getExposes().isEmpty()) {
            throw new IllegalArgumentException("Capability must expose at least one endpoint.");
        }

        // NOTE: `this` escapes to adapter constructors below before clientAdapters
        // and serverAdapters are published via AtomicReference.set() at the end of
        // this constructor. Adapter constructors MUST NOT call getClientAdapters()
        // or getServerAdapters() — those references are still null/unset at this
        // point. Defer any such cross-adapter lookup to a post-construction
        // lifecycle method (e.g. start()/init()) that runs after the constructor
        // returns. The AtomicReference migration (S3077) addresses field-level
        // visibility, not this construction-time publication ordering.
        // The address the operator gives replaces the file's on every listener. It is
        // set after the spec digest, so a durable run's journal still matches the same file.
        boolean addressOverridden = exposeAddress.isPresent()
                && ExposeAddressOverride.apply(spec, exposeAddress.get());

        for (ServerSpec serverSpec : spec.getCapability().getExposes()) {
            if ("rest".equals(serverSpec.getType())) {
                serverList.add(new RestServerAdapter(this, (RestServerSpec) serverSpec));
            } else if ("mcp".equals(serverSpec.getType())) {
                serverList.add(new McpServerAdapter(this, (McpServerSpec) serverSpec));
            } else if ("control".equals(serverSpec.getType())) {
                serverList.add(new ControlServerAdapter(this, (ControlServerSpec) serverSpec));
            }
        }

        // MCP Events (#1474): the event log, the flows events start, and the webhook endpoints
        // of consumed adapters, which share the listener of an exposed adapter on their port.
        EventsRuntime eventsRuntime = EventsRuntime.build(this, spec, this.durability.get(),
                serverList, exposeAddress.orElse(null));
        this.events.set(eventsRuntime);
        if (eventsRuntime == null) {
            // No runtime, so no purge: what its schedules left in the store is removed apart
            this.staleSchedules.set(StaleSchedules.of(spec, this.durability.get()));
        }
        List<ServerAdapter> hosted = new ArrayList<>(serverList);
        if (eventsRuntime != null) {
            hosted.addAll(eventsRuntime.webhookAdapters());
        }

        // Adapters that share an address and port are mounted on one listener, routed by host
        // and path. Mounts are validated here, before any tunnel is opened.
        try {
            this.serverHost.set(ServerHost.build(hosted, this.bindings.get()));
        } catch (IllegalArgumentException conflict) {
            if (!addressOverridden) {
                throw conflict;
            }
            // Adapters on the same port but different addresses in the file now share a listener.
            throw new IllegalArgumentException(conflict.getMessage() + " Every adapter listens on "
                    + exposeAddress.get() + ", set by " + ExposeAddressOverride.SOURCES
                    + ": give each adapter its own port, or a path to"
                    + " share one.",
                    conflict);
        }

        // Discover and start any reverse-tunnel transports declared by consumes-blocks
        // BEFORE constructing HttpClientAdapters, so the adapter constructors receive a
        // started (or empty) tunnel map. The 30s default readiness gate matches the
        // §6.5 design in blueprints/reverse-tunnel-private-network.md.
        // Templates are checked first, so a capability that cannot work never starts a tunnel.
        ConsumedTemplateValidator.validate(spec);
        InputDefaults.validate(spec);
        for (String warning : InputDefaults.findWarnings(spec)) {
            Context.getCurrentLogger().log(Level.WARNING, warning);
        }
        StepGuardValidator.validate(spec);
        for (String warning : StepGuardValidator.findWarnings(spec)) {
            Context.getCurrentLogger().log(Level.WARNING, warning);
        }
        ConsumedQueryParameterValidator.validate(spec);
        ForwardTrustedHeadersValidator.validate(spec);
        ConsumedHeaderValidator.validate(spec);
        List<String> unsupportedAuthentication = ConsumedAuthentication.findUnsupported(spec);
        if (!unsupportedAuthentication.isEmpty()) {
            throw new IllegalArgumentException(String.join("; ", unsupportedAuthentication));
        }
        List<String> namespaceCredentials = ConsumedTemplateValidator.findNamespaceCredentials(
                spec, this.bindings.get());
        if (!namespaceCredentials.isEmpty()) {
            throw new IllegalArgumentException(String.join("; ", namespaceCredentials));
        }
        List<String> oauth2Errors = ConsumedOAuth2Checks.findBindingErrors(spec,
                this.bindings.get());
        if (!oauth2Errors.isEmpty()) {
            throw new IllegalArgumentException(String.join("; ", oauth2Errors));
        }
        for (String warning : ConsumedTemplateValidator.findUnboundCredentials(spec,
                this.bindings.get())) {
            Context.getCurrentLogger().log(Level.WARNING, warning);
        }
        // A body $onlyIf that matches more than one input of its caller is refused, and one that
        // names none is never sent from it (#1132)
        BodyConditionValidator.validate(spec);
        for (String warning : BodyConditionValidator.findWarnings(spec)) {
            Context.getCurrentLogger().log(Level.WARNING, warning);
        }
        Map<String, Tunnel> tunnels = TunnelBootstrap.discoverAndStart(
                spec.getCapability().getConsumes(),
                java.time.Duration.ofSeconds(30),
                this.bindings.get());

        // Tunnels were started above: close them if the capability is rejected from here on, by
        // a consumed adapter that cannot be built (a contract file refused, a missing module) or
        // by the reference checks below.
        try {
            for (ClientSpec clientSpec : spec.getCapability().getConsumes()) {
                clientList.add(ClientAdapterRegistry.getDefault().create(this, clientSpec,
                        tunnels));
            }
            // Check call and forward references against the consumed adapters now that they
            // exist, so a spec mistake fails at load time rather than on the first request. A
            // read-only exposed entry must not reach a consumed write either: the readOnly of a
            // contract-described adapter may come from its contract, known only now.
            ConsumedWriteExposure.validate(spec.getCapability(), this, clientList);
            ConsumedReferenceValidator.validate(spec.getCapability(), clientList);
            // A script step whose runtime module is missing fails here rather than on its first
            // call; the runtimes are loaded only when the capability has a script step (#748).
            ScriptRuntimes.validateDefault(spec.getCapability(), this);
        } catch (RuntimeException | Error e) {
            // An Error too: a module missing a dependency fails with NoClassDefFoundError
            for (Tunnel tunnel : tunnels.values()) {
                try {
                    tunnel.close();
                } catch (Exception closeFailure) {
                    e.addSuppressed(closeFailure);
                }
            }
            throw e;
        }

        this.clientAdapters.set(clientList);
        this.serverAdapters.set(serverList);
    }

    public IkanosSpec getSpec() {
        return spec.get();
    }

    public void setSpec(IkanosSpec config) {
        this.spec.set(config);
    }

    /** @return the directory of the capability file, or {@code null} when it has none */
    public Path getCapabilityDir() {
        return capabilityDir.get();
    }

    public List<ClientAdapter> getClientAdapters() {
        return clientAdapters.get();
    }

    /** The MCP Events the capability runs, or {@code null} when it declares none. */
    public EventsRuntime getEvents() {
        return events.get();
    }

    /** The capability's durability mode, {@code none} unless the control port declares one. */
    public Durability getDurability() {
        return durability.get();
    }

    /**
     * The key sealing state handed to clients, such as an MCP {@code requestState}: the declared
     * {@code durability.sealingKey}, or a random key drawn once for this capability.
     */
    public SecretKey getSealingKey() {
        return sealingKey.get();
    }

    /**
     * Whether the sealing key is declared ({@code durability.sealingKey}), so state it seals is
     * opened by the next process too; else it is random, and lost with this one.
     */
    public boolean hasDeclaredSealingKey() {
        return sealingKeyDeclared.get();
    }

    /**
     * Digest of this capability's spec, with object keys sorted. Replicas running the same spec
     * share it; state sealed for clients is bound to it, so a replica running another version
     * rejects it rather than replaying answers into changed steps. Durable executions are pinned
     * to it too: after a restart, an unfinished execution recorded under another digest fails
     * instead of resuming.
     */
    public String getSpecDigest() {
        return specDigest.get();
    }

    static String specDigest(IkanosSpec spec) {
        try {
            return McpRequestState.digest("spec", "",
                    IkanosMappers.json().valueToTree(spec));
        } catch (RuntimeException e) {
            // A spec that cannot be serialized gets a scope of its own: its state is simply not
            // portable across replicas.
            return java.util.UUID.randomUUID().toString();
        }
    }

    /**
     * Resolves the declared sealing key against the bindings.
     *
     * @throws IllegalArgumentException when a declared key does not resolve to an AES key
     */
    static SecretKey sealingKey(DurabilitySpec durabilitySpec, Map<String, Object> bindings) {
        String declared = durabilitySpec != null ? durabilitySpec.getSealingKey() : null;
        if (declared == null || declared.isBlank()) {
            return McpRequestState.randomKey();
        }
        String resolved = Resolver.resolveMustacheTemplate(declared, bindings);
        if (resolved == null || resolved.isBlank() || resolved.contains("{{")) {
            throw new IllegalArgumentException(
                    "durability.sealingKey does not resolve: declare its variable in "
                            + "capability.binds");
        }
        return McpRequestState.parseKey(resolved);
    }

    /**
     * Completed when the capability is done with stdio: every adapter it exposes is a stdio MCP
     * adapter, and the input of each has ended. The process should then exit (MCP 2026-07-28,
     * stdio). Never completed when the capability exposes anything else (REST, control, an HTTP
     * MCP adapter): the end of stdin, which a process started without one (a Kubernetes pod,
     * {@code docker run} without {@code -i}) reads at once, then ends only that stdio transport,
     * and the other adapters keep serving.
     *
     * @return the end of the last stdio transport to end, of a stdio-only capability
     */
    public java.util.concurrent.CompletableFuture<Void> stdioEnded() {
        List<ServerAdapter> adapters = getServerAdapters();
        boolean onlyStdio = !adapters.isEmpty() && adapters.stream().allMatch(adapter ->
                adapter instanceof io.ikanos.engine.exposes.mcp.McpServerAdapter mcp
                        && mcp.getMcpServerSpec().isStdio());
        if (!onlyStdio) {
            return new java.util.concurrent.CompletableFuture<>();
        }
        return java.util.concurrent.CompletableFuture.allOf(adapters.stream()
                .map(adapter -> ((io.ikanos.engine.exposes.mcp.McpServerAdapter) adapter)
                        .stdioEnded())
                .toArray(java.util.concurrent.CompletableFuture[]::new));
    }

    public List<ServerAdapter> getServerAdapters() {
        return serverAdapters.get();
    }

    public ServerHost getServerHost() {
        return serverHost.get();
    }

    public List<Aggregate> getAggregates() {
        return aggregates.get();
    }

    public ScriptingManagementSpec getScriptingSpec() {
        return scriptingSpec.get();
    }

    /**
     * @return the most sub-expressions one evaluation of a step guard may evaluate, from
     *         {@code management.guards.evaluationLimit} on the control port
     */
    public long getGuardEvaluationLimit() {
        return guardEvaluationLimit.get();
    }

    public StepHandlerRegistry getStepHandlerRegistry() {
        return stepHandlerRegistry.get();
    }

    public void setStepHandlerRegistry(StepHandlerRegistry registry) {
        this.stepHandlerRegistry.set(registry);
    }

    /**
     * Look up an aggregate flow by ref key ({@code "namespace.flowName"}).
     *
     * @param ref the ref key, e.g. {@code "forecast.get-forecast"}
     * @return the matching {@link AggregateFlow}
     * @throws IllegalArgumentException if the ref cannot be resolved
     */
    public AggregateFlow lookupFlow(String ref) {
        QualifiedName name = QualifiedName.parse(ref);
        if (name == null) {
            throw new IllegalArgumentException(
                    "Invalid aggregate flow ref format: '" + ref
                            + "'. Expected 'namespace.flowName'");
        }
        AggregateFlow flow = findFlow(name.namespace(), name.name());
        if (flow == null) {
            throw new IllegalArgumentException(
                    "Unknown aggregate flow ref: '" + ref + "'");
        }
        return flow;
    }

    /**
     * Find an aggregate flow by namespace and name.
     *
     * @param namespace the aggregate namespace
     * @param flowName  the flow name
     * @return the flow, or {@code null} when there is no such flow
     */
    public AggregateFlow findFlow(String namespace, String flowName) {
        List<Aggregate> current = aggregates.get();
        if (current == null || namespace == null) {
            return null;
        }
        for (Aggregate agg : current) {
            if (namespace.equals(agg.getNamespace())) {
                AggregateFlow flow = agg.findFlow(flowName);
                if (flow != null) {
                    return flow;
                }
            }
        }
        return null;
    }

    /**
     * @param namespace a namespace
     * @return {@code true} when an aggregate declares {@code namespace}
     */
    public boolean hasAggregate(String namespace) {
        List<Aggregate> current = aggregates.get();
        if (current == null || namespace == null) {
            return false;
        }
        for (Aggregate agg : current) {
            if (namespace.equals(agg.getNamespace())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns the map of resolved bindings. These are injected into parameter resolution contexts.
     * 
     * @return Map of variable name to resolved value
     */
    public Map<String, Object> getBindings() {
        return bindings.get();
    }

    public void start() throws Exception {
        for (ClientAdapter adapter : getClientAdapters()) {
            adapter.start();
        }

        // Shared listeners first, so adapters announce themselves once they can be reached.
        // Adapters on a shared listener leave it to the server host.
        serverHost.get().start();

        for (ServerAdapter adapter : getServerAdapters()) {
            adapter.start();
        }

        // Once the upstreams and the exposed adapters run: resumes the flows events started,
        // opens the webhook endpoints and registers them upstream.
        EventsRuntime eventsRuntime = events.get();
        if (eventsRuntime != null) {
            eventsRuntime.start();
        }
        StaleSchedules stale = staleSchedules.get();
        if (stale != null) {
            stale.start();
        }

        IkanosSpec currentSpec = spec.get();
        String capabilityName = currentSpec.getInfo() != null && currentSpec.getInfo().getTitle() != null
                ? currentSpec.getInfo().getTitle() : "unknown";
        TelemetryBootstrap.get().getMetrics().capabilityStarted(capabilityName);
    }

    public void stop() throws Exception {
        IkanosSpec currentSpec = spec.get();
        String capabilityName = currentSpec.getInfo() != null && currentSpec.getInfo().getTitle() != null
                ? currentSpec.getInfo().getTitle() : "unknown";
        TelemetryBootstrap.get().getMetrics().capabilityStopped(capabilityName);

        // First: no delivery is accepted any more, and the flows in progress finish their step
        // while their upstreams and store are still open.
        EventsRuntime eventsRuntime = events.get();
        if (eventsRuntime != null) {
            eventsRuntime.stop();
        }
        StaleSchedules stale = staleSchedules.get();
        if (stale != null) {
            stale.stop();
        }

        for (ServerAdapter adapter : getServerAdapters()) {
            adapter.stop();
        }

        serverHost.get().stop();

        for (ClientAdapter adapter : getClientAdapters()) {
            adapter.stop();
        }

        // Last, once nothing serves calls any more: releases the store, such as the H2 file.
        durability.get().close();
    }

    /** Create a new builder for embedding the Naftiko engine as a library. */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Builder for embedding the Naftiko engine as a library. Loads a capability from YAML
     * (classpath or file), optionally exposes the spec for post-load modification, and registers
     * step handlers.
     *
     * <p>Usage:
     * <pre>{@code
     * Capability capability = Capability.builder()
     *     .loadFromClasspath("/my-capability.yml")
     *     .stepHandler("validate", new MyHandler())
     *     .build();
     * capability.start();
     * }</pre>
     */
    public static class Builder {

        private IkanosSpec spec;
        private String capabilityDir;
        private final StepHandlerRegistry registry = new StepHandlerRegistry();
        private boolean telemetryEnabled;

        /** Load a capability from a YAML resource on the classpath. */
        public Builder loadFromClasspath(String resourcePath) {
            try (InputStream is = getClass().getResourceAsStream(resourcePath)) {
                if (is == null) {
                    throw new IllegalArgumentException(
                            "Classpath resource not found: " + resourcePath);
                }
                ObjectMapper mapper = IkanosMappers.lenientYaml();
                this.spec = mapper.readValue(YamlAliases.reject(is.readAllBytes()), IkanosSpec.class);
                this.capabilityDir = null;
            } catch (IllegalArgumentException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalArgumentException(
                        "Failed to load capability from classpath: " + resourcePath, e);
            }
            return this;
        }

        /** Load a capability from a YAML file. */
        public Builder loadFromFile(Path yamlPath) {
            File file = yamlPath.toFile();
            if (!file.exists()) {
                throw new IllegalArgumentException("File not found: " + yamlPath);
            }
            try {
                ObjectMapper mapper = IkanosMappers.lenientYaml();
                this.spec = mapper.readValue(YamlAliases.reject(Files.readAllBytes(yamlPath)),
                        IkanosSpec.class);
                this.capabilityDir = file.getParent();
            } catch (Exception e) {
                throw new IllegalArgumentException(
                        "Failed to load capability from file: " + yamlPath, e);
            }
            return this;
        }

        /** Set an already-loaded (and possibly modified) IkanosSpec. */
        public Builder spec(IkanosSpec spec) {
            this.spec = spec;
            return this;
        }

        /** Register a step handler by step name. Takes precedence over normal execution. */
        public Builder stepHandler(String stepName, StepHandler handler) {
            registry.register(stepName, handler);
            return this;
        }

        /**
         * Enable OpenTelemetry tracing and metrics. Disabled by default in embedded mode
         * for zero overhead. When enabled, the OTel SDK autoconfigure is used.
         */
        public Builder telemetry(boolean enabled) {
            this.telemetryEnabled = enabled;
            return this;
        }

        /** Build and return the capability (does not start it). */
        public Capability build() {
            if (spec == null) {
                throw new IllegalStateException(
                        "No capability loaded. Call loadFromClasspath() or loadFromFile() first.");
            }
            try {
                if (telemetryEnabled) {
                    String serviceName = "ikanos";
                    if (spec.getInfo() != null && spec.getInfo().getTitle() != null) {
                        serviceName = "ikanos-" + spec.getInfo().getTitle();
                    }
                    TelemetryBootstrap.init(serviceName);
                }
                return new Capability(spec, capabilityDir, System::getenv, registry);
            } catch (Exception e) {
                throw new IllegalStateException("Failed to initialize capability", e);
            }
        }
    }

}
