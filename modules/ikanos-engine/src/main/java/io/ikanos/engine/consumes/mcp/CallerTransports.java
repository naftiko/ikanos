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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Level;
import org.restlet.Context;
import io.ikanos.engine.consumes.oauth2.CallerKey;
import io.ikanos.engine.consumes.oauth2.OAuth2TokenManager;

/**
 * The transports of a consumed MCP adapter with {@code propagation: exchange} (#1631): one per
 * caller token. A transport remembers what its upstream answered (tools, definitions, how it
 * starts), which may depend on who asks, so no two callers share one.
 *
 * <p>Each starts with its caller's first call. The least recently used is dropped past
 * {@link #MAX_CALLERS}, and any that was idle for {@link #IDLE}; one in use is stopped once its
 * last call ends.</p>
 */
final class CallerTransports {

    /** The most callers with a transport of their own at once. */
    static final int MAX_CALLERS = 100;

    /** How long a transport is kept with no call. */
    static final Duration IDLE = Duration.ofMinutes(5);

    /** One caller's transport, with its calls in progress. Guarded by the enclosing object. */
    private static final class Held {

        private final RestletUpstreamTransport transport;
        private int calls;
        private long lastUsed;
        private boolean dropped;

        private Held(RestletUpstreamTransport transport) {
            this.transport = transport;
        }
    }

    private final OAuth2TokenManager tokens;
    private final Supplier<RestletUpstreamTransport> factory;
    /** Least recently used first. */
    private final Map<CallerKey, Held> held = new LinkedHashMap<>(16, 0.75f, true);
    private boolean open;

    /**
     * @param tokens  the adapter's token manager, which tells one caller from another
     * @param factory a new transport, not opened yet
     */
    CallerTransports(OAuth2TokenManager tokens, Supplier<RestletUpstreamTransport> factory) {
        this.tokens = tokens;
        this.factory = factory;
    }

    /** Lets calls start transports. */
    synchronized void open() {
        open = true;
    }

    /** Stops every transport, those in use included. */
    void stop() {
        List<Held> all;
        synchronized (this) {
            open = false;
            all = new ArrayList<>(held.values());
            held.clear();
        }
        all.forEach(this::stop);
    }

    /**
     * Runs {@code work} on the transport of the caller of this thread.
     *
     * @throws io.ikanos.engine.consumes.oauth2.CallerTokenException when it serves no caller
     */
    <T> T use(Function<RestletUpstreamTransport, T> work) {
        CallerKey key = tokens.forCaller().owner();
        List<Held> idle = new ArrayList<>();
        Held mine;
        synchronized (this) {
            if (!open) {
                throw new McpClientException("The MCP client of '" + tokens.getNamespace()
                        + "' is not started");
            }
            mine = held.get(key);
            if (mine == null) {
                mine = new Held(factory.get());
                mine.transport.open();
                held.put(key, mine);
            }
            mine.calls++;
            mine.lastUsed = System.nanoTime();
            drop(idle);
        }
        try {
            idle.forEach(this::stopLater);
            return work.apply(mine.transport);
        } finally {
            boolean last;
            synchronized (this) {
                mine.calls--;
                mine.lastUsed = System.nanoTime();
                last = mine.dropped && mine.calls == 0;
            }
            if (last) {
                stopLater(mine);
            }
        }
    }

    /** Stops a dropped transport on a thread of its own: no caller waits for another's. */
    private void stopLater(Held one) {
        Thread.ofVirtual().name("mcp-caller-transport-stop").start(() -> stop(one));
    }

    /** Stops one transport; a failure is logged, and keeps no other from being stopped. */
    private void stop(Held one) {
        try {
            one.transport.stop();
        } catch (RuntimeException e) {
            Context.getCurrentLogger().log(Level.WARNING, "consumes '" + tokens.getNamespace()
                    + "': a transport of a former caller did not stop cleanly", e);
        }
    }

    /** Forgets the transports past the bound or idle; adds to {@code idle} those to stop now. */
    private void drop(List<Held> idle) {
        long now = System.nanoTime();
        int excess = held.size() - MAX_CALLERS;
        for (var each = held.values().iterator(); each.hasNext();) {
            Held one = each.next();
            boolean unused = one.calls == 0 && now - one.lastUsed > IDLE.toNanos();
            if (excess-- <= 0 && !unused) {
                // In order of use: none after this one was idle for longer
                return;
            }
            one.dropped = true;
            each.remove();
            if (one.calls == 0) {
                idle.add(one);
            }
        }
    }

    /** @return how many callers have a transport, for the tests */
    synchronized int size() {
        return held.size();
    }
}
