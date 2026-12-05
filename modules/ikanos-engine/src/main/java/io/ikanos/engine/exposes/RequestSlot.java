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
package io.ikanos.engine.exposes;

import java.util.concurrent.atomic.AtomicBoolean;
import org.restlet.Request;

/**
 * The slot a request holds in its adapter's {@code maxRequestsInProgress} limit (#920).
 *
 * <p>{@link RequestsInProgressFilter} gives it back when the request has been handled. Work that
 * goes on after the response has started, such as a {@code tools/call} streaming its progress
 * over SSE (#1213), takes it over with {@link #defer(Request)} and gives it back itself when that
 * work ends, so it keeps counting against the limit until then. It is given back once, whoever
 * gives it back first.</p>
 */
public final class RequestSlot {

    static final String ATTRIBUTE = RequestSlot.class.getName();

    private static final Runnable NONE = () -> { };

    private final Runnable release;
    private final AtomicBoolean released = new AtomicBoolean();
    private volatile boolean deferred;

    RequestSlot(Runnable release) {
        this.release = release;
    }

    /**
     * Takes over the slot of {@code request}: the filter no longer gives it back, and the caller
     * must run the returned action, exactly when its work ends, whatever way it ends. A request
     * that holds no slot, such as one of an adapter without a limit, gets an action that does
     * nothing.
     */
    public static Runnable defer(Request request) {
        if (request == null
                || !(request.getAttributes().get(ATTRIBUTE) instanceof RequestSlot slot)) {
            return NONE;
        }
        slot.deferred = true;
        return slot::release;
    }

    /** Gives the slot back, unless the work that holds it took it over. */
    void releaseUnlessDeferred() {
        if (!deferred) {
            release();
        }
    }

    private void release() {
        if (released.compareAndSet(false, true)) {
            release.run();
        }
    }
}
