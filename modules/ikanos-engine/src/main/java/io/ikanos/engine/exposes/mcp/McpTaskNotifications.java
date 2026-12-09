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

import com.fasterxml.jackson.annotation.JsonValue;
import com.nimbusds.jwt.JWTClaimsSet;
import io.ikanos.engine.exposes.AccessControl;
import io.ikanos.engine.exposes.OAuth2AuthenticationRestlet;
import io.ikanos.engine.exposes.mcp.model.RequestClientCapabilities;
import io.ikanos.spec.util.IkanosMappers;
import io.modelcontextprotocol.modern.JsonRpc;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.feature.McpChangeBroadcaster;
import io.modelcontextprotocol.modern.server.feature.ServerChange;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.restlet.Request;
import org.restlet.ext.mcp.McpInterceptor;
import org.restlet.ext.mcp.McpRequestContext;
import org.restlet.ext.mcp.McpSubscription;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Task status notifications (the tasks extension, SEP-2663) on Restlet's
 * {@code subscriptions/listen} streams (MCP 2026-07-28): a client lists the tasks it waits on in
 * {@code notifications.taskIds}, and the server pushes a {@code notifications/tasks} each time one
 * of them changes status or asks new questions, carrying what {@code tasks/get} would return.
 *
 * <p>Restlet runs the stream: the acknowledgement, the subscription ID in every message's
 * {@code _meta}, heartbeats, the closing result with {@code resultType: complete}, and the end
 * when the adapter stops or the client goes away. Ikanos decides what the stream carries:</p>
 *
 * <ul>
 * <li><b>The agreed tasks.</b> {@link #interceptor()} checks the request, then agrees to the
 * caller's own tasks among those asked for (at most {@link #MAX_TASKS}), and over HTTP only those
 * whose tool's authorization the token meets, as {@code tasks/get} requires. The owner is the
 * Ikanos owner ({@link ProtocolDispatcher#ownerOf}), the one a task is created under, not
 * Restlet's principal. {@link #subscription()} honours {@code taskIds} with them, so the
 * acknowledgement names them, and never another owner's task.</li>
 * <li><b>Which stream gets a change.</b> Each change is a {@link ServerChange} of this class,
 * published through Restlet's {@code getChanges()} for one stream and one task: it is honoured
 * only by a stream whose acknowledged {@code taskIds} holds that stream's own entry for that
 * task ({@link AgreedTask}), which {@code McpNotification}'s equality on a scope cannot say.
 * Restlet coalesces a burst of changes to one task on a slow stream into the latest.</li>
 * <li><b>The current state first.</b> A stream sends the current state of each agreed task
 * first, so a change made before it opened is never missed. Restlet's stream starts taking
 * changes only after {@code subscriptions/listen} is honoured, so the states are published every
 * {@link #TICK} until the first one is handed to the stream for writing (Restlet then asks the
 * change for its {@code params()}), then once more for those published before the stream started
 * taking them.</li>
 * <li><b>The end.</b> A stream ends gracefully at the expiry of the caller's OAuth2 token
 * ({@code McpRequestContext.setStreamExpiry}), and once the final state of every agreed task has
 * been sent: its check ({@code setStreamCheck}) then refuses the next change, which an end marker
 * published for the stream provides. A stream that agrees to no task ends at once, after its
 * acknowledgement.</li>
 * </ul>
 *
 * <p>A caller keeps at most {@link #MAX_SUBSCRIPTIONS_PER_OWNER} streams open, and the callers the
 * adapter cannot tell apart, guests included, share {@link #MAX_ANONYMOUS_SUBSCRIPTIONS}: past that,
 * {@code subscriptions/listen} gets {@code -32600}.</p>
 *
 * <p>The changes heard are those this process makes ({@link McpTaskService#onChange}). On a store
 * several replicas share ({@code distributed}), a stream also reads its tasks again every
 * {@link #RESCAN_INTERVAL}, as a polling client would, so a change made on another replica
 * reaches it one interval later at worst; on another store every
 * {@link #LOCAL_RESCAN_INTERVAL}, so a task that expires or is deleted still ends the stream.
 * The streams share their reads ({@link SharedReads}): a task is read once for all the streams
 * that watch it, however many there are, so the store sees about one read per task and interval,
 * not one per stream.</p>
 *
 * <p>On stdio, where a stream has no connection to close, the server also tells the client that
 * it ended a stream, with {@code notifications/cancelled} naming the listen request, as MCP
 * 2026-07-28 requires ({@link StdioListenEnds}): Restlet's stdio connector does not.</p>
 */
final class McpTaskNotifications {

    private static final Logger LOGGER = Logger.getLogger(McpTaskNotifications.class.getName());

    /** The {@code subscriptions/listen} filter field of the tasks extension. */
    static final String FIELD = "taskIds";

    /** Method of a task status notification. */
    static final String METHOD = "notifications/tasks";

    /** Method that opens a stream. */
    static final String LISTEN = McpSchema.METHOD_SUBSCRIPTIONS_LISTEN;

    /** Most distinct tasks one stream may name: each costs a store read when it opens. */
    static final int MAX_TASKS = 100;

    /** Most streams one caller keeps open on this adapter at once. */
    static final int MAX_SUBSCRIPTIONS_PER_OWNER = 32;

    /** Most streams the callers this adapter cannot tell apart keep open, together. */
    static final int MAX_ANONYMOUS_SUBSCRIPTIONS = 256;

    /**
     * Most {@code subscriptions/listen} streams Restlet keeps open on the adapter, all callers
     * together: the per-caller limits above bound what each one holds.
     */
    static final int MAX_LISTEN_STREAMS = 1024;

    /** How often a stream that has sent nothing yet publishes its tasks' states again. */
    static final Duration TICK = Duration.ofMillis(50);

    /**
     * On a shared store, how often a stream reads its tasks again, as a client polling
     * {@code tasks/get} would: changes made on another replica reach no listener of this process.
     */
    static final Duration RESCAN_INTERVAL = Duration.ofMillis(McpTaskService.POLL_INTERVAL_MS);

    /**
     * On a store of one replica, how often a stream reads its tasks again: a task that expires
     * or is deleted reaches no listener, and the stream ends once its tasks are gone.
     */
    static final Duration LOCAL_RESCAN_INTERVAL = Duration.ofSeconds(10);

    /** How long {@link #endAll} leaves the streams' answers to be written. */
    static final Duration FLUSH = Duration.ofMillis(100);

    /** JSON-RPC Invalid Request. */
    static final int INVALID_REQUEST = -32600;

    /** JSON-RPC Invalid params. */
    static final int INVALID_PARAMS = -32602;

    /** Missing required client capability (MCP 2026-07-28). */
    static final int MISSING_REQUIRED_CLIENT_CAPABILITY = -32021;

    /** The request attribute that holds the stream the interceptor opened for the request. */
    private static final String STREAM = "io.ikanos.mcp.taskStream";

    private static final Set<String> TERMINAL = Set.of("completed", "failed", "cancelled");
    private static final ObjectMapper JSON = IkanosMappers.json();

    /** Times the streams' ticks: the work itself runs on {@link #work}. */
    private static final ScheduledExecutorService TIMER =
            Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "ikanos-mcp-task-notifications");
                thread.setDaemon(true);
                return thread;
            });

    private final McpTaskService tasks;
    private final McpChangeBroadcaster changes;
    private final ProtocolDispatcher dispatcher;
    /** Whether the adapter serves HTTP, where a token carries authorization and an expiry. */
    private final boolean http;
    private final String anonymousOwner;
    private final String guestOwner;
    private final Set<TaskStream> streams = ConcurrentHashMap.newKeySet();
    /** The time, in nanoseconds, that dates the reads the streams share. */
    private final LongSupplier clock;
    private final SharedReads reads = new SharedReads();
    /** Tells a stdio client that a stream ended, or {@code null} over HTTP. */
    private final StdioListenEnds stdioEnds;
    /**
     * Removes the change listener, which is registered only while a stream is open, so a task
     * change costs no lookup of its task ID when nobody listens. Guarded by {@link #streams}.
     */
    private Runnable unlisten;
    /** Store reads and publications, off the threads that report changes or write streams. */
    private final ExecutorService work = Executors.newVirtualThreadPerTaskExecutor();

    /**
     * @param tasks the adapter's tasks
     * @param changes Restlet's change broadcaster, {@code McpServerAdapter.getChanges()}
     * @param dispatcher the dispatcher that names a request's owner and a task's requirement
     * @param http whether the adapter serves HTTP rather than stdio
     * @param namespace the adapter's namespace, which names its anonymous owner
     */
    McpTaskNotifications(McpTaskService tasks, McpChangeBroadcaster changes,
            ProtocolDispatcher dispatcher, boolean http, String namespace) {
        this(tasks, changes, dispatcher, http, namespace, System::nanoTime);
    }

    /** As above, with the clock that dates the shared reads, for the tests. */
    McpTaskNotifications(McpTaskService tasks, McpChangeBroadcaster changes,
            ProtocolDispatcher dispatcher, boolean http, String namespace, LongSupplier clock) {
        this.clock = clock;
        this.stdioEnds = http ? null : new StdioListenEnds();
        this.tasks = tasks;
        this.changes = changes;
        this.dispatcher = dispatcher;
        this.http = http;
        this.anonymousOwner = AgentIdentityResolver.anonymousOwner(namespace);
        this.guestOwner = AgentIdentityResolver.guestOwner(namespace);
    }

    /** The {@code taskIds} field, honoured with the tasks {@link #interceptor()} agreed to. */
    McpSubscription subscription() {
        return new McpSubscription(FIELD, McpTaskNotifications::honour, false);
    }

    /**
     * Opens the task stream of a {@code subscriptions/listen} request before Restlet serves it,
     * and closes it once the request is answered.
     *
     * <ul>
     * <li>A malformed {@code notifications.taskIds}, or one naming more than {@link #MAX_TASKS}
     * distinct tasks, gets {@code -32602}, and asking for it without
     * declaring the tasks extension {@code -32021}, as the extension asks.</li>
     * <li>A caller past its limit of open streams gets {@code -32600}.</li>
     * <li>The stream ends at the token's expiry, and once every agreed task has ended; at once
     * when it agrees to none.</li>
     * </ul>
     */
    McpInterceptor interceptor() {
        return (message, context, chain) -> {
            if (!(message instanceof JsonRpc.JSONRPCRequest request)
                    || !LISTEN.equals(request.method())) {
                return chain.proceed(message, context);
            }
            return Mono.defer(() -> {
                JsonNode params = request.params() == null ? JSON.missingNode()
                        : JSON.valueToTree(request.params());
                JsonNode requested = params.path("notifications").path(FIELD);
                Set<String> taskIds = new LinkedHashSet<>();
                if (!requested.isMissingNode() && !requested.isNull()) {
                    if (!requested.isArray()) {
                        return Mono.just(invalidParams(request));
                    }
                    for (JsonNode taskId : requested) {
                        if (!taskId.isString()) {
                            return Mono.just(invalidParams(request));
                        }
                        taskIds.add(taskId.asString());
                    }
                    // Each ID costs a store read: a stream watches at most MAX_TASKS
                    if (taskIds.size() > MAX_TASKS) {
                        return Mono.just(invalidParams(request, "notifications.taskIds names more"
                                + " than " + MAX_TASKS + " tasks"));
                    }
                    if (!RequestClientCapabilities.from(params).supportsTasks()) {
                        return Mono.just(missingCapability(request));
                    }
                }
                Request transport = context.transportRequest().orElse(null);
                TaskStream stream;
                try {
                    stream = open(dispatcher.ownerOf(transport), List.copyOf(taskIds),
                            transport);
                } catch (TooManyStreams e) {
                    return Mono.just(JsonRpc.JSONRPCResponse.error(request.id(),
                            new JsonRpc.JSONRPCResponse.JSONRPCError(INVALID_REQUEST,
                                    "Invalid Request: " + e.getMessage(), null)));
                }
                context.attributes().put(STREAM, stream);
                if (stdioEnds != null) {
                    stdioEnds.expect(request.id());
                }
                if (stream.agreed.isEmpty()) {
                    // Nothing to send: acknowledged, then ended at once, gracefully
                    context.setStreamExpiry(Instant.EPOCH);
                } else {
                    tokenExpiry(transport).ifPresent(context::setStreamExpiry);
                    context.setStreamCheck(stream::mayDeliver);
                }
                return chain.proceed(message, context).doFinally(signal -> {
                    stream.close();
                    if (stdioEnds != null) {
                        // Answered by the server: told to the client. Cancelled by the client, or
                        // failed: there is nothing to tell.
                        stdioEnds.finished(request.id(), signal == SignalType.ON_COMPLETE
                                ? stream.endReason() : null);
                    }
                });
            });
        };
    }

    /** Honours {@code taskIds} with the stream's agreed tasks, or refuses it when there are none. */
    private static Object honour(McpRequestContext context, Object requested) {
        return context.attributes().get(STREAM) instanceof TaskStream stream
                && !stream.elements.isEmpty() ? stream.elements : null;
    }

    /**
     * Opens a stream to the agreed tasks among {@code taskIds}, within the caller's limit.
     *
     * @throws TooManyStreams when the caller already keeps its limit of streams open
     */
    TaskStream open(String owner, List<String> taskIds, Request transport) {
        // A caller at its limit costs no store read; the check under the lock decides
        checkLimit(owner);
        // Read before the lock, which every subscriptions/listen of the adapter takes
        List<String> agreed = agreed(owner, taskIds, transport);
        synchronized (streams) {
            checkLimit(owner);
            TaskStream stream = new TaskStream(owner, agreed);
            streams.add(stream);
            if (unlisten == null) {
                unlisten = tasks.onChange(this::changed);
            }
            stream.start();
            return stream;
        }
    }

    /** Forgets a stream that ended, and stops listening to changes once none is open. */
    private void closed(TaskStream stream) {
        synchronized (streams) {
            streams.remove(stream);
            if (streams.isEmpty()) {
                reads.clear();
                if (unlisten != null) {
                    unlisten.run();
                    unlisten = null;
                }
            }
        }
    }

    /**
     * Refuses a stream to a caller that already keeps its limit open. A stream holds a
     * connection and a stream slot for as long as it is open: this bounds what one caller keeps.
     * Callers the adapter cannot tell apart (no authentication, bearer, apikey, and the guests
     * of an adapter that lets a request through without a credential) share one owner each, so
     * they share a larger limit and one guest cannot use up the streams of the others.
     */
    private void checkLimit(String owner) {
        boolean anonymous = anonymousOwner.equals(owner) || guestOwner.equals(owner);
        int limit = anonymous ? MAX_ANONYMOUS_SUBSCRIPTIONS : MAX_SUBSCRIPTIONS_PER_OWNER;
        long open = streams.stream().filter(stream -> stream.owner.equals(owner)).count();
        if (open >= limit) {
            throw new TooManyStreams(anonymous
                    ? "Too many open subscriptions on this server for callers it does not "
                            + "identify (" + limit + "): end one before opening another"
                    : "Too many open subscriptions for this caller (" + limit
                            + "): end one before opening another");
        }
    }

    /** A caller already keeps its limit of streams open. */
    static final class TooManyStreams extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        TooManyStreams(String message) {
            super(message);
        }
    }

    /**
     * The tasks a stream agrees to, among at most {@link #MAX_TASKS} the interceptor let through:
     * the owner's own, as {@code tasks/get} reads them, and over HTTP those whose tool's
     * authorization the token meets. Another owner's task is left out as an unknown one is, so
     * the agreement never tells whether it exists.
     */
    private List<String> agreed(String owner, List<String> taskIds, Request transport) {
        Set<String> agreed = new LinkedHashSet<>();
        for (String taskId : taskIds) {
            // Over HTTP, a request the token cannot be read from agrees to nothing
            if (tasks.entryOf(taskId, owner).isPresent() && (!http || transport != null
                    && AccessControl.allows(dispatcher.taskRequirement(taskId, transport),
                            transport))) {
                agreed.add(taskId);
            }
        }
        return List.copyOf(agreed);
    }

    /** Runs a stream's store reads and publications, logging rather than losing a failure. */
    private static void safely(Runnable step) {
        try {
            step.run();
        } catch (RuntimeException e) {
            LOGGER.log(Level.WARNING, "A task notification stream failed to publish", e);
        }
    }

    /** When the caller's OAuth2 token expires, from the claims the authentication validated. */
    static Optional<Instant> tokenExpiry(Request transport) {
        Object claims = transport == null ? null : transport.getAttributes()
                .get(OAuth2AuthenticationRestlet.VALIDATED_CLAIMS_ATTRIBUTE);
        return claims instanceof JWTClaimsSet validated && validated.getExpirationTime() != null
                ? Optional.of(validated.getExpirationTime().toInstant()) : Optional.empty();
    }

    /** Publishes the change of a task to the streams that agreed to it and have started. */
    private void changed(String taskId) {
        // Every stream reads a state from this moment on, which they share
        long changedAt = clock.getAsLong();
        for (TaskStream stream : streams) {
            if (stream.joined && stream.agreed.contains(taskId)) {
                work.execute(() -> safely(() -> stream.refresh(taskId, changedAt)));
            }
        }
    }

    /**
     * Ends every open stream gracefully, with its {@code subscriptions/listen} result, while the
     * transport is still open: the adapter is stopping, and a stream cut by the transport would
     * look dropped to its client. Waits at most {@code timeout} for the streams to be answered,
     * then {@link #FLUSH} for the answers to be written.
     */
    void endAll(Duration timeout) {
        if (streams.isEmpty()) {
            return;
        }
        streams.forEach(stream -> stream.end("The server is stopping"));
        long deadline = System.nanoTime() + timeout.toNanos();
        try {
            while (!streams.isEmpty() && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            // A stream is answered as its request completes, just before the answer is written
            Thread.sleep(FLUSH.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** The number of reads the streams made of the store, for the tests. */
    long storeReads() {
        return reads.performed();
    }

    /** The output stdio is served on, which tells the client of the streams that ended. */
    java.io.OutputStream stdioOutput(java.io.OutputStream output) {
        return stdioEnds.wrap(output);
    }

    /** Hands the stdio connector's stream to the one that writes {@code notifications/cancelled}. */
    void stdioTransport(org.restlet.util.StreamTransport transport) {
        stdioEnds.bind(transport);
    }

    /** The number of open streams, for the tests. */
    int openStreams() {
        return streams.size();
    }

    private static JsonRpc.JSONRPCResponse invalidParams(JsonRpc.JSONRPCRequest request) {
        return invalidParams(request, "notifications.taskIds must be an array of task IDs");
    }

    private static JsonRpc.JSONRPCResponse invalidParams(JsonRpc.JSONRPCRequest request,
            String reason) {
        return JsonRpc.JSONRPCResponse.error(request.id(), new JsonRpc.JSONRPCResponse.JSONRPCError(
                INVALID_PARAMS, "Invalid params: " + reason, null));
    }

    private static JsonRpc.JSONRPCResponse missingCapability(JsonRpc.JSONRPCRequest request) {
        Map<String, Object> required = Map.of("extensions",
                Map.of(RequestClientCapabilities.TASKS_EXTENSION, Map.of()));
        return JsonRpc.JSONRPCResponse.error(request.id(), new JsonRpc.JSONRPCResponse.JSONRPCError(
                MISSING_REQUIRED_CLIENT_CAPABILITY, "Missing required client capability",
                Map.of("requiredCapabilities", required)));
    }

    /**
     * The reads of the streams' tasks, shared: a stream asks for a task's state read "not before"
     * a moment, and gets the read that started after it if there is one, in flight or done, in
     * place of reading the task again. Several streams on the same tasks, which one caller may
     * open 32 of and callers the adapter cannot tell apart 256, so cost the store one read per
     * task for each interval or change, not one per stream. A read is of one owner's task, as
     * {@code tasks/get} reads it: it is shared by the streams of that owner only. A read that
     * fails is not kept, and fails the streams waiting for it.
     */
    final class SharedReads {

        /** Past this many kept reads, those this old are dropped. */
        private static final int SWEEP_ABOVE = 1024;
        private static final long STALE_NANOS = TimeUnit.SECONDS.toNanos(10);

        private record Key(String owner, String taskId) {
        }

        private final Map<Key, Read> reads = new ConcurrentHashMap<>();
        private final AtomicLong performed = new AtomicLong();

        /**
         * The state of a task, as {@code tasks/get} gives it to its owner: from a read that
         * started at {@code notBefore} or later, nanoseconds of the clock, else from a new one.
         */
        Optional<ObjectNode> read(String owner, String taskId, long notBefore) {
            Key key = new Key(owner, taskId);
            while (true) {
                Read current = reads.get(key);
                if (current != null && current.startedAt - notBefore >= 0) {
                    return current.result();
                }
                Read mine = new Read(clock.getAsLong());
                boolean installed = current == null ? reads.putIfAbsent(key, mine) == null
                        : reads.replace(key, current, mine);
                if (installed) {
                    if (reads.size() > SWEEP_ABOVE) {
                        long now = clock.getAsLong();
                        reads.values().removeIf(read -> now - read.startedAt > STALE_NANOS);
                    }
                    return mine.perform(key);
                }
            }
        }

        long performed() {
            return performed.get();
        }

        void clear() {
            reads.clear();
        }

        /** One read of the store, by the stream that started it, awaited by the others. */
        private final class Read {
            final long startedAt;
            private final CompletableFuture<Optional<ObjectNode>> outcome =
                    new CompletableFuture<>();

            Read(long startedAt) {
                this.startedAt = startedAt;
            }

            Optional<ObjectNode> perform(Key key) {
                performed.incrementAndGet();
                try {
                    Optional<ObjectNode> state = tasks.notification(key.taskId(), key.owner());
                    outcome.complete(state);
                    return state;
                } catch (RuntimeException | Error e) {
                    reads.remove(key, this);
                    outcome.completeExceptionally(e);
                    throw e;
                }
            }

            Optional<ObjectNode> result() {
                try {
                    return outcome.join();
                } catch (CompletionException e) {
                    if (e.getCause() instanceof RuntimeException failure) {
                        throw failure;
                    }
                    if (e.getCause() instanceof Error failure) {
                        throw failure;
                    }
                    throw e;
                }
            }
        }
    }

    /**
     * One stream's entry for an agreed task in its acknowledged {@code taskIds}: written as the
     * task ID, so the acknowledgement lists the IDs, and kept as this object by Restlet's
     * subscription filter, so a change can tell its own stream apart from another one agreeing
     * to the same task.
     */
    record AgreedTask(TaskStream stream, String taskId) {

        @JsonValue
        @Override
        public String taskId() {
            return taskId;
        }

        @Override
        public String toString() {
            return taskId;
        }
    }

    /**
     * The state of one task for one stream, a {@code notifications/tasks}. Two of the same
     * stream and task are equal, so Restlet keeps only the latest one pending on a slow stream.
     */
    static final class TaskChange implements ServerChange {
        private final TaskStream stream;
        private final String taskId;
        private final Map<String, Object> params;
        private final boolean terminal;
        /** The round that published it, or 0 for a change published once the stream started. */
        private final int round;

        TaskChange(TaskStream stream, String taskId, Map<String, Object> params, boolean terminal,
                int round) {
            this.stream = stream;
            this.taskId = taskId;
            this.params = params;
            this.terminal = terminal;
            this.round = round;
        }

        /** The round that published it, or 0 once the stream started; for the tests. */
        int round() {
            return round;
        }

        @Override
        public String method() {
            return METHOD;
        }

        /**
         * The task's state. Restlet's stream asks for it once, as it sends the notification to
         * the client: that is when the stream learns the state was sent.
         */
        @Override
        public Object params() {
            stream.sent(this);
            return params;
        }

        @Override
        public boolean isHonouredBy(McpSchema.SubscriptionFilter honoured) {
            return stream.isHonouredBy(honoured, taskId);
        }

        String taskId() {
            return taskId;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof TaskChange change && change.stream == stream
                    && change.taskId.equals(taskId);
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(stream) * 31 + taskId.hashCode();
        }
    }

    /**
     * What ends a stream once every agreed task has ended: the stream's check refuses it, so
     * Restlet ends the stream instead of sending it, with the {@code subscriptions/listen} result.
     */
    static final class EndOfStream implements ServerChange {
        private final TaskStream stream;

        EndOfStream(TaskStream stream) {
            this.stream = stream;
        }

        @Override
        public String method() {
            return METHOD;
        }

        @Override
        public boolean isHonouredBy(McpSchema.SubscriptionFilter honoured) {
            return stream.isHonouredBy(honoured, null);
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof EndOfStream end && end.stream == stream;
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(stream);
        }
    }

    /** The task notifications of one {@code subscriptions/listen} stream. */
    final class TaskStream {
        final String owner;
        /** The agreed tasks, in the order the client asked for them. */
        final List<String> agreed;
        /** The {@code taskIds} the stream is acknowledged with. */
        final List<AgreedTask> elements;
        /**
         * How often the started stream reads its tasks again: {@link #RESCAN_INTERVAL} on a shared
         * store, where another replica's changes reach no listener here, else
         * {@link #LOCAL_RESCAN_INTERVAL}, for the tasks that expire or are deleted, which no
         * listener hears of either.
         */
        private final Duration rescan;
        private final Object lock = new Object();
        /** The status and questions last published per task. Guarded by {@link #lock}. */
        private final Map<String, String> published = new HashMap<>();
        /** The rounds of current states published before the stream started. Guarded. */
        private int rounds;
        /** Set once, by the first state that reached the client. */
        private final AtomicBoolean started = new AtomicBoolean();
        /** Whether a state reached the client: the stream takes every change published since. */
        private volatile boolean joined;
        /** Whether every agreed task has ended: the stream takes no more changes. */
        private volatile boolean ending;
        private volatile boolean open = true;
        /** The tasks whose final state was sent, or that can no longer be read. */
        private final Set<String> ended = ConcurrentHashMap.newKeySet();
        private final AtomicBoolean ticking = new AtomicBoolean();
        /** Why the server ended the stream, once it did; told to a stdio client. */
        private volatile String endReason;
        /** Guarded by this stream's monitor. */
        private ScheduledFuture<?> ticker;

        TaskStream(String owner, List<String> agreed) {
            this.owner = owner;
            this.agreed = agreed;
            List<AgreedTask> entries = new ArrayList<>();
            agreed.forEach(taskId -> entries.add(new AgreedTask(this, taskId)));
            this.elements = List.copyOf(entries);
            this.rescan = tasks.isShared() ? RESCAN_INTERVAL : LOCAL_RESCAN_INTERVAL;
            if (agreed.isEmpty()) {
                this.endReason = "The subscription names no task of this caller";
            }
        }

        /** Why the server ended the stream, for a stdio client; never {@code null}. */
        String endReason() {
            String reason = endReason;
            return reason != null ? reason : "Every task of the subscription has ended";
        }

        /**
         * Starts publishing the agreed tasks' current states every {@link #TICK}, until one
         * reaches the client.
         */
        void start() {
            if (!agreed.isEmpty()) {
                schedule(Duration.ZERO, TICK, this::tick);
            }
        }

        /**
         * Runs {@code step} every {@code period} after {@code delay} on {@link #work}, one run at
         * a time, in place of what ran before.
         */
        private synchronized void schedule(Duration delay, Duration period, Runnable step) {
            if (ticker != null) {
                ticker.cancel(false);
            }
            if (!open) {
                return;
            }
            ticker = TIMER.scheduleAtFixedRate(() -> {
                if (open && ticking.compareAndSet(false, true)) {
                    work.execute(() -> {
                        try {
                            safely(step);
                        } finally {
                            ticking.set(false);
                        }
                    });
                }
            }, delay.toMillis(), period.toMillis(), TimeUnit.MILLISECONDS);
        }

        /** Stops publishing: the stream has ended, however it ended. */
        void close() {
            synchronized (this) {
                open = false;
                if (ticker != null) {
                    ticker.cancel(false);
                }
            }
            closed(this);
        }

        /** The stream's check: it takes changes until every agreed task has ended. */
        boolean mayDeliver() {
            return !ending;
        }

        /**
         * Whether a stream acknowledged with {@code honoured} is this one and agreed to
         * {@code taskId}, or to any task for {@code null}.
         */
        boolean isHonouredBy(McpSchema.SubscriptionFilter honoured, String taskId) {
            if (!(honoured.get(FIELD) instanceof List<?> entries)) {
                return false;
            }
            for (Object entry : entries) {
                if (entry instanceof AgreedTask task && task.stream() == this
                        && (taskId == null || task.taskId.equals(taskId))) {
                    return true;
                }
            }
            return false;
        }

        /**
         * Before the stream has sent anything: publishes every agreed task's current state again,
         * as the stream may not be taking changes yet; once it ends, the end marker, which it may
         * not have taken.
         */
        private void tick() {
            if (ending) {
                changes.broadcast(new EndOfStream(this));
                return;
            }
            synchronized (lock) {
                if (!joined) {
                    int round = ++rounds;
                    // A read of the last TICK is as good as a new one
                    long notBefore = clock.getAsLong() - TICK.toNanos();
                    for (String taskId : agreed) {
                        publish(taskId, true, round, notBefore);
                    }
                }
            }
        }

        /**
         * Once started: reads every agreed task again, for the changes no listener hears; once
         * it ends, publishes the end marker again, in case it was published before the stream
         * took changes.
         */
        void rescan() {
            if (ending) {
                changes.broadcast(new EndOfStream(this));
                return;
            }
            // Another stream's read of this interval is shared: half an interval is how far apart
            // two streams' reads of one task may be
            long notBefore = clock.getAsLong() - rescan.toNanos() / 2;
            synchronized (lock) {
                for (String taskId : agreed) {
                    publish(taskId, false, 0, notBefore);
                }
            }
        }

        /**
         * Publishes a task's state if its status or questions changed since last published, as
         * read since {@code changedAt}, the moment the change was reported.
         */
        void refresh(String taskId, long changedAt) {
            synchronized (lock) {
                publish(taskId, false, 0, changedAt);
            }
        }

        /**
         * Publishes a task's current state, if {@code force} or its status or questions changed
         * since last published. A task that can no longer be read, expired or deleted, has ended.
         * Called with {@link #lock} held, so states are published in the order they are read.
         */
        private void publish(String taskId, boolean force, int round, long notBefore) {
            if (!open || ending || ended.contains(taskId)) {
                return;
            }
            Optional<ObjectNode> task = reads.read(owner, taskId, notBefore);
            if (task.isEmpty()) {
                ended.add(taskId);
                endIfDone();
                return;
            }
            String status = task.get().path("status").asString("");
            String state = status + task.get().path("inputRequests");
            if (!force && state.equals(published.get(taskId))) {
                return;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> params = JSON.convertValue(task.get(), Map.class);
            changes.broadcast(new TaskChange(this, taskId, params, TERMINAL.contains(status),
                    round));
            published.put(taskId, state);
        }

        /**
         * Records that a state is being written to the client. The first one says the stream has
         * started. It runs on the thread draining Restlet's stream, so it takes no lock and reads
         * nothing: the follow-up runs on {@link #work}.
         */
        void sent(TaskChange change) {
            if (started.compareAndSet(false, true)) {
                joined = true;
                int round = change.round;
                int index = Math.max(0, agreed.indexOf(change.taskId()));
                // A state read before the stream took changes may miss one made since
                long joinedAt = clock.getAsLong();
                work.execute(() -> afterStart(round, index, joinedAt));
            }
            if (change.terminal) {
                ended.add(change.taskId());
                endIfDone();
            }
        }

        /**
         * Once the first state, of round {@code round} and the agreed task at {@code index},
         * reached the client. The states published in that round before it never reached the
         * stream, which took changes only from it on, so they are published again; the tasks
         * that changed since their round's state are too, as no change was published for them
         * before. Both are read since {@code joinedAt}, the moment the stream took changes. Then
         * the stream reads its tasks again only every {@link #rescan}.
         */
        private void afterStart(int round, int index, long joinedAt) {
            try {
                synchronized (lock) {
                    // Forgotten first, so a read that fails leaves them to the next rescan
                    for (int i = 0; round > 0 && i < index; i++) {
                        published.remove(agreed.get(i));
                    }
                    for (String taskId : agreed) {
                        publish(taskId, false, 0, joinedAt);
                    }
                }
            } catch (RuntimeException e) {
                LOGGER.log(Level.WARNING, "A task notification stream failed to publish", e);
            } finally {
                schedule(rescan, rescan, this::rescan);
            }
        }

        private void endIfDone() {
            if (ended.containsAll(agreed)) {
                end();
            }
        }

        /** Ends the stream: its check refuses the end marker published for it, or any change. */
        void end() {
            end(null);
        }

        /** As {@link #end()}, saying why to a stdio client. */
        void end(String reason) {
            if (!ending) {
                if (reason != null && endReason == null) {
                    endReason = reason;
                }
                ending = true;
                changes.broadcast(new EndOfStream(this));
            }
        }
    }
}
