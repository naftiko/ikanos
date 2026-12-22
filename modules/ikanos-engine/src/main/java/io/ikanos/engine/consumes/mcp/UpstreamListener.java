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
package io.ikanos.engine.consumes.mcp;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;
import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.McpSchema.SubscriptionFilter;
import io.modelcontextprotocol.modern.client.McpAsyncClient;
import io.modelcontextprotocol.modern.client.SubscriptionEvent;
import reactor.core.Disposable;
import reactor.core.Exceptions;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.util.retry.Retry;

/**
 * The {@code subscriptions/listen} stream of one consumed MCP namespace (MCP {@code 2026-07-28}
 * only): the updates of the resources it subscribes to and the list changes it asks for, handed
 * to {@code onEvent} as they come.
 *
 * <p>The stream belongs to no call: it carries the credential the bindings alone render, as the
 * start's probe does. It is opened when the adapter starts, in the background, so an upstream that
 * cannot be reached yet does not hold the start up. When it breaks, or cannot be opened, it is
 * opened again after a wait that doubles from {@link #MIN_BACKOFF} up to {@link #MAX_BACKOFF},
 * the wait starting over once a stream delivered a change or lived that long; so it is when the
 * upstream ends it with a result, as a server that drains or redeploys does. The first failure in
 * a row, and every {@value #WARN_EVERY}th after it, are logged as warnings, so an upstream that
 * keeps refusing the credential is seen. Every connection starts with
 * {@link SubscriptionEvent.Subscribed}: changes made while no stream was open are not known, so
 * {@code onEvent} treats one that is not the first as a change of everything it listens to.</p>
 *
 * <p>It stops for good, with a log message, when the upstream speaks a legacy revision, which has
 * no listen stream, or answers the request with an error no new attempt changes: a method it does
 * not have, parameters or a revision it refuses ({@link #isTransient}).</p>
 */
final class UpstreamListener {

    private static final Logger LOGGER = Logger.getLogger(UpstreamListener.class.getName());

    /** The first wait before a stream is opened again. */
    static final Duration MIN_BACKOFF = Duration.ofSeconds(1);

    /** The longest wait before a stream is opened again. */
    static final Duration MAX_BACKOFF = Duration.ofMinutes(1);

    /** How many failures in a row are logged as one warning, after the first. */
    static final int WARN_EVERY = 10;

    /**
     * What a stream asks for.
     *
     * @param uris the upstream URIs of the subscribed resources
     * @param tools whether to listen for changes of the list of tools
     * @param resources whether to listen for changes of the list of resources
     * @param prompts whether to listen for changes of the list of prompts
     */
    record Filter(List<String> uris, boolean tools, boolean resources, boolean prompts) {

        Filter {
            uris = List.copyOf(uris);
        }

        /** Whether this filter asks for nothing, so no stream is needed. */
        boolean isEmpty() {
            return uris.isEmpty() && !tools && !resources && !prompts;
        }
    }

    private final RestletUpstreamTransport transport;
    private final String namespace;
    private final Filter filter;
    private final Consumer<SubscriptionEvent> onEvent;
    private final Duration minBackoff;
    private Disposable stream;
    private final AtomicInteger failures = new AtomicInteger();
    /** When the stream in progress was acknowledged ({@link System#nanoTime}), else 0. */
    private final AtomicLong connectedAt = new AtomicLong();

    UpstreamListener(RestletUpstreamTransport transport, String namespace, Filter filter,
            Consumer<SubscriptionEvent> onEvent) {
        this(transport, namespace, filter, onEvent, MIN_BACKOFF);
    }

    /** With another first wait, for the tests. */
    UpstreamListener(RestletUpstreamTransport transport, String namespace, Filter filter,
            Consumer<SubscriptionEvent> onEvent, Duration minBackoff) {
        this.transport = transport;
        this.namespace = namespace;
        this.filter = filter;
        this.onEvent = onEvent;
        this.minBackoff = minBackoff;
    }

    /** Opens the stream, in the background; does nothing when it is open already. */
    synchronized void start() {
        if (stream != null && !stream.isDisposed()) {
            return;
        }
        stream = Mono.fromCallable(this::client)
                .subscribeOn(Schedulers.boundedElastic())
                // A stream the upstream ends with a result is opened again, as a broken one is
                .flatMapMany(client -> spec(client).events()
                        .concatWith(Mono.error(() -> new StreamEndedException())))
                .doOnNext(this::connected)
                .retryWhen(Retry.from(signals -> signals.concatMap(signal ->
                        isTransient(signal.failure())
                                ? Mono.delay(retrying(signal.failure()))
                                : Mono.error(signal.failure()))))
                .subscribe(this::deliver, this::ended);
    }

    /** Closes the stream; a stopped listener can be started again. */
    synchronized void stop() {
        if (stream != null) {
            stream.dispose();
            stream = null;
        }
    }

    /** Whether the stream is open, or being opened again, for the tests. */
    synchronized boolean isListening() {
        return stream != null && !stream.isDisposed();
    }

    /** What the stream asks for. */
    Filter filter() {
        return filter;
    }

    /** The modern client of the transport, started now if no call started it. */
    private McpAsyncClient client() {
        McpAsyncClient client = transport.modern();
        if (client == null) {
            throw new LegacyUpstreamException(transport.legacyRefusal(
                    "opens no listen stream (subscribe, list changes)"));
        }
        return client;
    }

    /**
     * Counts a connection as healthy, so the next failure waits {@link #minBackoff} again: once
     * it delivered a change, or lived {@link #MAX_BACKOFF}. A stream that is acknowledged then
     * closed at once, as an idle timeout may do, keeps the wait growing.
     */
    private void connected(SubscriptionEvent event) {
        long now = System.nanoTime();
        if (event instanceof SubscriptionEvent.Subscribed) {
            connectedAt.set(now);
        } else {
            failures.set(0);
        }
    }

    /**
     * Logs a failure the stream is opened again after, a warning now and then, else fine, and
     * gives the wait before it: doubling from {@link #minBackoff} with the failures in a row, up
     * to {@link #MAX_BACKOFF}.
     */
    private Duration retrying(Throwable failure) {
        long since = connectedAt.getAndSet(0);
        if (since != 0 && System.nanoTime() - since >= MAX_BACKOFF.toNanos()) {
            failures.set(0);
        }
        int count = failures.incrementAndGet();
        Level level = failure instanceof StreamEndedException ? Level.FINE
                : count == 1 || count % WARN_EVERY == 0 ? Level.WARNING : Level.FINE;
        LOGGER.log(level, () -> "consumes '" + namespace + "': the upstream's listen stream"
                + " ended (" + Exceptions.unwrap(failure).getMessage() + "); opening it again"
                + (count > 1 ? " (" + count + " failures in a row)" : ""));
        return backoff(minBackoff, count);
    }

    /** The wait before attempt {@code count}: {@code min} doubled, at most {@link #MAX_BACKOFF}. */
    static Duration backoff(Duration min, int count) {
        int doublings = Math.min(Math.max(count - 1, 0), 16);
        Duration wait = min.multipliedBy(1L << doublings);
        return wait.compareTo(MAX_BACKOFF) > 0 ? MAX_BACKOFF : wait;
    }

    /** The upstream ended the stream with a result: it is opened again. */
    static final class StreamEndedException extends McpClientException {

        private static final long serialVersionUID = 1L;

        StreamEndedException() {
            super("the upstream ended the stream");
        }
    }

    /** A legacy upstream, which no new attempt will change. */
    static final class LegacyUpstreamException extends McpClientException {

        private static final long serialVersionUID = 1L;

        LegacyUpstreamException(String message) {
            super(message);
        }
    }

    /** The listen request of {@link #filter}. */
    private McpAsyncClient.ListenSpec spec(McpAsyncClient client) {
        McpAsyncClient.ListenSpec listen = client.listen();
        if (!filter.uris().isEmpty()) {
            listen = listen.resourceUpdates(filter.uris().toArray(String[]::new));
        }
        if (filter.tools()) {
            listen = listen.toolsChanged();
        }
        if (filter.resources()) {
            listen = listen.resourcesChanged();
        }
        if (filter.prompts()) {
            listen = listen.promptsChanged();
        }
        return listen;
    }

    /**
     * Whether a failure may pass: a broken or ended stream, an upstream that cannot be reached,
     * refused the credential, or answered an error that may not last, such as an internal error
     * while it redeploys. An upstream that has no such method, refuses the request's parameters
     * or its revision, and a legacy upstream, will not change on a new attempt.
     */
    static boolean isTransient(Throwable failure) {
        Throwable cause = Exceptions.unwrap(failure);
        if (cause instanceof LegacyUpstreamException) {
            return false;
        }
        if (cause instanceof McpException answered && answered.error() != null) {
            int code = answered.error().code();
            return code != McpSchema.ErrorCodes.METHOD_NOT_FOUND
                    && code != McpSchema.ErrorCodes.INVALID_PARAMS
                    && code != McpSchema.ErrorCodes.UNSUPPORTED_PROTOCOL_VERSION;
        }
        return true;
    }

    private void deliver(SubscriptionEvent event) {
        if (event instanceof SubscriptionEvent.Subscribed subscribed) {
            SubscriptionFilter missing = subscribed.missing();
            if (!missing.isEmpty()) {
                LOGGER.warning("consumes '" + namespace + "': the upstream does not agree to"
                        + " report " + missing.fields().keySet() + " on its listen stream");
            }
        }
        try {
            onEvent.accept(event);
        } catch (RuntimeException e) {
            LOGGER.log(Level.WARNING, "consumes '" + namespace + "': an upstream change could"
                    + " not be relayed", e);
        }
    }

    private void ended(Throwable failure) {
        Throwable cause = Exceptions.unwrap(failure);
        // A legacy upstream is told at INFO, unless a resource subscribes, which then never fires
        LOGGER.log(cause instanceof LegacyUpstreamException && filter.uris().isEmpty()
                ? Level.INFO : Level.WARNING,
                () -> "consumes '" + namespace + "': stopped listening to the upstream: "
                + cause.getMessage());
    }
}
