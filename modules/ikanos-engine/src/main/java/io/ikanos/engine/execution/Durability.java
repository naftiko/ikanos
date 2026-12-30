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
package io.ikanos.engine.execution;

import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.logging.Logger;
import javax.crypto.SecretKey;
import io.ikanos.durable.core.JournaledRunner;
import io.ikanos.durable.store.ClientStateStore;
import io.ikanos.durable.store.PayloadCodec;
import io.ikanos.durable.store.StoreProvider;
import io.ikanos.durable.store.Stores;
import io.ikanos.engine.consumes.http.ConsumedAuthentication;
import io.ikanos.engine.util.Resolver;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.http.ConsumedOAuth2AuthenticationSpec;
import io.ikanos.spec.consumes.mcp.McpClientSpec;
import io.ikanos.spec.exposes.control.DurabilitySpec;
import io.ikanos.spec.exposes.control.DurabilityStoreSpec;
import io.ikanos.spec.exposes.ServerSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import java.time.Duration;
import java.time.format.DateTimeParseException;

/**
 * The durability mode of a capability, resolved at load time from the control port's
 * {@code durability} block.
 *
 * <p>{@code none} needs nothing. {@code memory} opens the {@code memory} store, {@code local}
 * the {@code h2} store at {@code store.path}, and {@code distributed} the {@code postgres} store
 * at {@code store.url}, which several replicas share; each is discovered with
 * {@code ServiceLoader}. When the store module is missing, the capability fails at load with an
 * error naming the module, and never falls back to {@code none}. {@code distributed} also fails
 * at load on a store that does not declare itself shared, or without a {@code sealingKey}.
 * {@link #close()} releases the store, such as the H2 file or the PostgreSQL connection pool.</p>
 *
 * <p>A durable mode also keeps the client side's state there ({@link #clients()}, read through
 * {@link ClientState}), sweeps what the store no longer needs ({@link RetentionSweeper}: the
 * executions that ended more than {@code retention} ago, the expired client entries), and, with a
 * declared {@code sealingKey}, seals the journal and inbox payloads ({@link SealedPayloadCodec}).</p>
 *
 * <p>An operator that runs the capability, such as Skipper on Kubernetes, declares the store and
 * the replica count it runs it with ({@link Placement}); {@link #checkPlacement} refuses at load a
 * durability that disagrees with them, before any store opens.</p>
 */
public final class Durability implements AutoCloseable {

    /**
     * Digest of a durability resolved without a spec, such as in tests. A loaded capability pins
     * its executions to the digest of its spec instead ({@link #fromSpec(DurabilitySpec, String)}).
     */
    static final String UNPINNED = "unpinned";

    private static final Logger LOGGER = Logger.getLogger(Durability.class.getName());

    /** The store type of the {@code local} mode. */
    static final String H2 = "h2";

    /** The store type of the {@code distributed} mode. */
    static final String POSTGRES = "postgres";

    /** The store type the operator runs the capability with, such as {@code h2}. */
    public static final String STORE_VARIABLE = "IKANOS_DURABILITY_STORE";

    /** The number of replicas the operator runs the capability as. */
    public static final String REPLICAS_VARIABLE = "IKANOS_REPLICAS";

    /** The store types an operator can declare. */
    private static final Set<String> OPERATOR_STORES = Set.of(H2, POSTGRES, "temporal");

    /** The module providing the {@code h2} and {@code postgres} stores. */
    private static final String JDBC_MODULE = "io.ikanos:ikanos-durable-store-jdbc";

    private static final Durability NONE =
            new Durability(DurabilitySpec.MODE_NONE, null, null, null, null);

    private final String mode;
    private final JournaledRunner runner;
    private final Long retentionMs;
    private final Stores stores;
    /** Who this process is to the store's leases, such as the retention sweep's. */
    private final String owner;
    private volatile boolean closed;
    private final RetentionSweeper sweeper;

    private Durability(String mode, JournaledRunner runner, Long retentionMs, Stores stores,
            String owner) {
        this.mode = mode;
        this.runner = runner;
        this.retentionMs = retentionMs;
        this.stores = stores;
        this.owner = owner;
        this.sweeper = stores == null ? null : new RetentionSweeper(stores,
                retentionMs == null ? null : Duration.ofMillis(retentionMs), owner);
    }

    /** The {@code none} mode. */
    public static Durability none() {
        return NONE;
    }

    /**
     * Resolves the durability declared on the control port; {@code null} means {@code none}.
     *
     * @throws IllegalStateException when the mode's store module is missing, or its store cannot
     *         be opened
     * @throws IllegalArgumentException for an unknown mode, a store type the mode cannot use, or
     *         a {@code local} mode without {@code store.path}
     */
    public static Durability fromSpec(DurabilitySpec spec) {
        return fromSpec(spec, UNPINNED);
    }

    /**
     * Resolves the durability declared on the control port, pinning its executions to
     * {@code specDigest}: a restarted process fails an unfinished execution recorded under another
     * digest rather than replay it into steps that may have changed.
     *
     * @see #fromSpec(DurabilitySpec)
     */
    public static Durability fromSpec(DurabilitySpec spec, String specDigest) {
        return fromSpec(spec, specDigest, Map.of());
    }

    /**
     * Resolves the durability declared on the control port, with the store's connection
     * settings ({@code url}, {@code user}, {@code password}) resolved against {@code bindings}.
     *
     * @throws IllegalArgumentException also for a {@code distributed} mode without
     *         {@code store.url}, with a setting that does not resolve, or on a store that several
     *         replicas cannot share
     * @see #fromSpec(DurabilitySpec, String)
     */
    public static Durability fromSpec(DurabilitySpec spec, String specDigest,
            Map<String, Object> bindings) {
        return fromSpec(spec, specDigest, bindings, null);
    }

    /**
     * Resolves the durability declared on the control port, sealing the journal and inbox
     * payloads under {@code sealingKey} when one is declared.
     *
     * @param sealingKey the declared {@code durability.sealingKey}, resolved, or {@code null} when
     *        none is declared: payloads are then stored as they are, since a key drawn at random
     *        could not open them after a restart
     * @see #fromSpec(DurabilitySpec, String, Map)
     */
    public static Durability fromSpec(DurabilitySpec spec, String specDigest,
            Map<String, Object> bindings, SecretKey sealingKey) {
        String mode = spec == null ? DurabilitySpec.MODE_NONE : spec.effectiveMode();
        switch (mode) {
            case DurabilitySpec.MODE_NONE:
                return NONE;
            case DurabilitySpec.MODE_MEMORY: {
                String type = storeType(spec, DurabilitySpec.MODE_MEMORY);
                if (!DurabilitySpec.MODE_MEMORY.equals(type)) {
                    throw new IllegalArgumentException("Durability mode 'memory' keeps executions "
                            + "in process memory; it cannot use store type '" + type + "'");
                }
                return open(mode, type, "io.ikanos:ikanos-durable-store-memory", Map.of(),
                        retentionMs(spec.getRetention()), specDigest, sealingKey);
            }
            case DurabilitySpec.MODE_LOCAL: {
                String type = storeType(spec, H2);
                if (!H2.equals(type)) {
                    throw new IllegalArgumentException("Durability mode 'local' keeps executions "
                            + "in an embedded H2 file; it cannot use store type '" + type + "'");
                }
                String path = spec.getStore() != null ? spec.getStore().getPath() : null;
                if (path == null || path.isBlank()) {
                    throw new IllegalArgumentException("Durability mode 'local' needs "
                            + "durability.store.path: the file its executions are kept in");
                }
                return open(mode, type, JDBC_MODULE, Map.of("path", path),
                        retentionMs(spec.getRetention()), specDigest, sealingKey);
            }
            case DurabilitySpec.MODE_DISTRIBUTED:
                return distributed(spec, specDigest, bindings, sealingKey);
            default:
                throw new IllegalArgumentException("Unknown durability mode '" + mode
                        + "'; expected none, memory, local or distributed");
        }
    }

    private static Durability distributed(DurabilitySpec spec, String specDigest,
            Map<String, Object> bindings, SecretKey sealingKey) {
        String type = storeType(spec, POSTGRES);
        if (H2.equals(type) || DurabilitySpec.MODE_MEMORY.equals(type)) {
            throw notShared(type);
        }
        DurabilityStoreSpec store = spec.getStore();
        String url = setting(store == null ? null : store.getUrl(), "url", bindings);
        if (url == null) {
            throw new IllegalArgumentException("Durability mode 'distributed' needs "
                    + "durability.store.url: the JDBC URL of the database its replicas share");
        }
        if (spec.getSealingKey() == null || spec.getSealingKey().isBlank()) {
            // Without it, each replica draws its own key and rejects the state another sealed,
            // such as a requestState or an upstream task's credentials.
            throw new IllegalArgumentException("Durability mode 'distributed' needs "
                    + "durability.sealingKey: one key every replica shares");
        }
        Map<String, String> settings = new LinkedHashMap<>();
        settings.put("url", url);
        String user = setting(store.getUser(), "user", bindings);
        if (user != null) {
            settings.put("user", user);
        }
        String password = setting(store.getPassword(), "password", bindings);
        if (password != null) {
            settings.put("password", password);
        }
        if (store.getPoolSize() != null) {
            settings.put("poolSize", store.getPoolSize().toString());
        }
        Durability durability = open(DurabilitySpec.MODE_DISTRIBUTED, type,
                POSTGRES.equals(type) ? JDBC_MODULE : "the module of store type '" + type + "'",
                settings, retentionMs(spec.getRetention()), specDigest, sealingKey);
        if (!durability.runner.isShared()) {
            durability.close();
            throw notShared(type);
        }
        return durability;
    }

    /**
     * How an operator runs the capability: the store it gave it and its replica count, each
     * {@code null} when the operator declares none.
     *
     * @param store the store type, such as {@code h2} or {@code postgres}, or {@code null}
     * @param replicas the replica count, at least 1, or {@code null}
     */
    public record Placement(String store, Integer replicas) {

        /** No operator: nothing is checked, as under Docker or a plain {@code ikanos serve}. */
        public static final Placement NONE = new Placement(null, null);

        /**
         * Reads {@value Durability#STORE_VARIABLE} and {@value Durability#REPLICAS_VARIABLE}.
         *
         * @throws IllegalArgumentException when a variable is set to a value that does not parse
         */
        public static Placement fromEnvironment(Function<String, String> environment) {
            String store = blankToNull(environment.apply(STORE_VARIABLE));
            if (store != null && !OPERATOR_STORES.contains(store)) {
                throw new IllegalArgumentException(STORE_VARIABLE + " must be h2, postgres or "
                        + "temporal, not '" + store + "'");
            }
            String declared = blankToNull(environment.apply(REPLICAS_VARIABLE));
            Integer replicas = null;
            if (declared != null) {
                try {
                    replicas = Integer.valueOf(declared);
                } catch (NumberFormatException e) {
                    replicas = 0;
                }
                if (replicas < 1) {
                    throw new IllegalArgumentException(REPLICAS_VARIABLE + " must be a whole "
                            + "number of at least 1, not '" + declared + "'");
                }
            }
            return new Placement(store, replicas);
        }

        /** Whether an operator declared how it runs the capability. */
        boolean isManaged() {
            return store != null || replicas != null;
        }

        private static String blankToNull(String value) {
            return value == null || value.isBlank() ? null : value.trim();
        }
    }

    /**
     * Refuses a durability that disagrees with how the operator runs the capability: a mode
     * that keeps executions in one process ({@code memory}, {@code local}) on more than one
     * replica, a store the operator gave a mode that uses none, a store type other than the one
     * the operator gave it, and a durable mode the operator gave no store. Nothing is checked
     * when no operator declares a placement. An unknown mode, and a store type its mode cannot
     * use, are errors in the capability itself, left to {@link #fromSpec}.
     *
     * @throws IllegalArgumentException on a disagreement, naming the operator's field to change
     */
    public static void checkPlacement(DurabilitySpec spec, Placement placement) {
        if (placement == null || !placement.isManaged()) {
            return;
        }
        String mode = spec == null ? DurabilitySpec.MODE_NONE : spec.effectiveMode();
        String store;
        // A store type the mode cannot use is an error in the capability itself: each case
        // leaves it to fromSpec rather than ask the operator for a change that fails next.
        switch (mode) {
            case DurabilitySpec.MODE_NONE:
                store = null;
                break;
            case DurabilitySpec.MODE_MEMORY:
                if (!DurabilitySpec.MODE_MEMORY.equals(
                        storeType(spec, DurabilitySpec.MODE_MEMORY))) {
                    return;
                }
                // The operator gives this mode no store: its executions live in the process.
                store = null;
                break;
            case DurabilitySpec.MODE_LOCAL:
                store = storeType(spec, H2);
                if (!H2.equals(store)) {
                    return;
                }
                break;
            case DurabilitySpec.MODE_DISTRIBUTED:
                store = storeType(spec, POSTGRES);
                if (H2.equals(store) || DurabilitySpec.MODE_MEMORY.equals(store)) {
                    return;
                }
                break;
            default:
                // An unknown mode is an error in the capability itself, which fromSpec reports.
                return;
        }
        boolean oneProcess = DurabilitySpec.MODE_MEMORY.equals(mode)
                || DurabilitySpec.MODE_LOCAL.equals(mode);
        if (oneProcess && placement.replicas() != null && placement.replicas() > 1) {
            throw new IllegalArgumentException("Durability mode '" + mode + "' keeps executions "
                    + "in one process; it cannot run as " + placement.replicas() + " replicas ("
                    + REPLICAS_VARIABLE + "). Use 'distributed', or set "
                    + "spec.durability.replicas to 1.");
        }
        if (store == null && placement.store() != null) {
            throw new IllegalArgumentException("Durability mode '" + mode + "' uses no store, "
                    + "but the operator runs this capability with store '" + placement.store()
                    + "' (" + STORE_VARIABLE + "). "
                    + (declarable(placement.store())
                            ? "Declare durability mode '" + modeOf(placement.store())
                                    + "' with store type '" + placement.store()
                                    + "' on the control port, or remove spec.durability.store."
                            : "Remove spec.durability.store."));
        }
        if (store != null && !store.equals(placement.store())) {
            String fix = "Set spec.durability.store to '" + store + "'";
            if (placement.store() != null && declarable(placement.store())) {
                fix += ", or declare durability mode '" + modeOf(placement.store())
                        + "' with store type '" + placement.store() + "' on the control port";
            }
            throw new IllegalArgumentException("Durability mode '" + mode + "' keeps executions "
                    + "in store '" + store + "', but the operator runs this capability "
                    + (placement.store() == null ? "without a store"
                            : "with store '" + placement.store() + "'")
                    + " (" + STORE_VARIABLE + "). " + fix + ".");
        }
    }

    /**
     * Whether a capability can declare the store type: one the schema allows and a provider
     * serves. Another, such as {@code temporal}, is only the operator's to set until its provider
     * exists, so the messages offer no capability-side fix for it.
     */
    private static boolean declarable(String store) {
        return H2.equals(store) || POSTGRES.equals(store);
    }

    /** The durability mode a store type an operator declares serves. */
    private static String modeOf(String store) {
        return H2.equals(store) ? DurabilitySpec.MODE_LOCAL : DurabilitySpec.MODE_DISTRIBUTED;
    }

    /**
     * Refuses {@code local} without a declared {@code sealingKey} when the capability keeps client
     * state in the store, sealed: the access tokens of its consumed {@code oauth2} adapters, the
     * upstream listings, reads and sessions of its consumed MCP adapters, the answers of the
     * exposed MCP tools and resources that declare {@code cache}. A key drawn at random could not
     * open them after a restart. A {@code local} capability with no such adapter loads as before;
     * {@code distributed} needs a key in any case ({@link #fromSpec}).
     *
     * @throws IllegalArgumentException naming the adapters that keep state
     */
    public static void requireSealingKey(IkanosSpec spec, DurabilitySpec durability) {
        if (durability == null || !DurabilitySpec.MODE_LOCAL.equals(durability.effectiveMode())
                || (durability.getSealingKey() != null && !durability.getSealingKey().isBlank())
                || spec == null || spec.getCapability() == null) {
            return;
        }
        List<String> keeping = new ArrayList<>();
        for (ClientSpec client : spec.getCapability().getConsumes()) {
            if (client instanceof McpClientSpec || ConsumedAuthentication
                    .authenticationOf(client) instanceof ConsumedOAuth2AuthenticationSpec) {
                keeping.add("'" + client.getNamespace() + "'");
            }
        }
        List<String> caching = new ArrayList<>();
        for (ServerSpec server : spec.getCapability().getExposes()) {
            if (server instanceof McpServerSpec mcp && (mcp.getTools().values().stream()
                    .anyMatch(tool -> tool.getCache() != null)
                    || mcp.getResources().values().stream()
                            .anyMatch(resource -> resource.getCache() != null))) {
                caching.add("'" + mcp.getNamespace() + "'");
            }
        }
        if (!keeping.isEmpty() || !caching.isEmpty()) {
            List<String> who = new ArrayList<>();
            if (!keeping.isEmpty()) {
                who.add("consumes " + String.join(", ", keeping));
            }
            if (!caching.isEmpty()) {
                who.add("exposes " + String.join(", ", caching) + " (cache)");
            }
            throw new IllegalArgumentException("Durability mode 'local' needs "
                    + "durability.sealingKey: " + String.join(" and ", who)
                    + " keep their state (access tokens, upstream definitions, cached answers) in"
                    + " the store, sealed, and a key drawn at random could not open it after a"
                    + " restart");
        }
    }

    private static IllegalArgumentException notShared(String type) {
        return new IllegalArgumentException("Durability mode 'distributed' needs a store "
                + "several replicas share; store type '" + type + "' is not one");
    }

    /**
     * A store setting resolved against the bindings, or {@code null} when it is not declared.
     *
     * @throws IllegalArgumentException when it names a binding that does not resolve
     */
    static String setting(String declared, String name, Map<String, Object> bindings) {
        if (declared == null || declared.isBlank()) {
            return null;
        }
        String resolved = declared.contains("{{")
                ? Resolver.resolveMustacheTemplate(declared, bindings) : declared;
        if (resolved == null || resolved.isBlank() || resolved.contains("{{")) {
            // Never quotes the value: it may be a secret.
            throw new IllegalArgumentException("durability.store." + name
                    + " does not resolve: declare its variable in capability.binds");
        }
        return resolved;
    }

    private static String storeType(DurabilitySpec spec, String defaultType) {
        return spec.getStore() != null && spec.getStore().getType() != null
                ? spec.getStore().getType() : defaultType;
    }

    private static Durability open(String mode, String type, String module,
            Map<String, String> settings, Long retentionMs, String specDigest,
            SecretKey sealingKey) {
        StoreProvider provider = StoreProvider.find(type)
                .orElseThrow(() -> new IllegalStateException("Durability mode '" + mode
                        + "' needs the store module " + module + " on the class path; available "
                        + "store types: " + StoreProvider.available()));
        Stores stores = provider.open(settings);
        if (ClientState.writesInFlight(stores.clients()) == 0) {
            LOGGER.warning("Durability mode '" + mode + "': a store.poolSize of 1 leaves no "
                    + "connection for writes in the background, so cached answers, consumed MCP "
                    + "resource reads and tool listings are kept in the memory of this process, "
                    + "not in the store. Set store.poolSize to 2 or more to share them");
        }
        PayloadCodec codec = sealingKey == null ? new JsonPayloadCodec()
                : new SealedPayloadCodec(new JsonPayloadCodec(), sealingKey);
        Durability durability = new Durability(mode, new JournaledRunner(stores, codec,
                Clock.systemUTC(), specDigest), retentionMs, stores,
                "ikanos-" + UUID.randomUUID());
        durability.sweeper.start();
        return durability;
    }

    /**
     * Stops the retention sweep and releases the store, such as the H2 file of {@code local};
     * nothing under {@code none}.
     */
    @Override
    public void close() {
        closed = true;
        if (sweeper != null) {
            sweeper.close();
        }
        if (runner != null) {
            runner.close();
        }
        if (stores != null) {
            stores.close();
        }
    }

    static Long retentionMs(String retention) {
        if (retention == null || retention.isBlank()) {
            return null;
        }
        try {
            return Duration.parse(retention).toMillis();
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("durability.retention must be an ISO 8601 "
                    + "duration such as P7D, not '" + retention + "'", e);
        }
    }

    /**
     * How long an ended execution (completed, failed or cancelled) is kept, in milliseconds, or
     * {@code null} if unbounded: the task lifetime advertised to MCP clients.
     */
    public Long retentionMs() {
        return retentionMs;
    }

    /** The resolved mode. */
    public String mode() {
        return mode;
    }

    /** Whether several replicas share the store, as under {@code distributed}. */
    public boolean isShared() {
        return runner != null && runner.isShared();
    }

    /** Whether executions are journaled. */
    public boolean isDurable() {
        return runner != null;
    }

    /**
     * The client state store of the durable modes, which {@link ClientState} reads and writes, or
     * {@code null} under {@code none}.
     */
    public ClientStateStore clients() {
        return stores == null ? null : stores.clients();
    }

    /** Whether {@link #close()} was called: the store then answers nothing any more. */
    boolean isClosed() {
        return closed;
    }

    /** Who this process is to the store's leases, or {@code null} under {@code none}. */
    String owner() {
        return owner;
    }

    /** The stores of the durable modes, for the tests; {@code null} under {@code none}. */
    Stores stores() {
        return stores;
    }

    /** The runner of the durable modes, or {@code null} under {@code none}. */
    public JournaledRunner runner() {
        return runner;
    }
}
