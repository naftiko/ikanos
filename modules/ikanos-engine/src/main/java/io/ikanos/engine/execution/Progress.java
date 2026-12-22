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

import java.util.function.Supplier;

/**
 * Reports the progress of the steps of one call to whoever asked for it, such as an MCP client
 * that passed a {@code progressToken} on {@code tools/call} (#1213).
 *
 * <p>The adapter sets a {@link Listener} around the call. The first sequence of steps that runs in
 * it takes the listener and reports to it: {@code 0} of its step count when it starts, then the
 * position of each step that finished, with the step's name as the message. The flows its steps
 * call run their own steps without reporting, so the progress is the caller's, never reset by a
 * nested flow. A call that runs no steps, such as a single {@code call:}, reports nothing of its
 * own.</p>
 *
 * <p>An upstream that reports its own progress, such as a consumed MCP server, relays it through
 * {@link #relayTarget()}: inside a step, into that step's slice of the range, so the caller sees
 * one bar that only moves forward; in a call that runs no steps, such as a re-exposed tool, as the
 * upstream reports it.</p>
 */
public final class Progress {

    /** Receives the progress of a call. Called on the thread that runs the steps. */
    @FunctionalInterface
    public interface Listener {

        /**
         * One notification: {@code progress} of {@code total}, increasing from one call to the
         * next.
         *
         * @param progress the steps done so far
         * @param total the steps of the sequence
         * @param message what was just done, or {@code null}
         */
        void progress(long progress, long total, String message);

        /**
         * One notification relayed from an upstream: {@code progress}, of {@code total} when it
         * is known, both as the upstream reported them. The default rounds them for
         * {@link #progress(long, long, String)}, and drops a notification without a total.
         *
         * @param progress the progress so far
         * @param total the total, or {@code null} when unknown
         * @param message the upstream's message, or {@code null}
         */
        default void relayed(double progress, Double total, String message) {
            if (total != null) {
                progress((long) progress, Math.round(total), message);
            }
        }
    }

    /** Receives the progress an upstream reports during one call. */
    @FunctionalInterface
    public interface Relay {

        /**
         * One notification of the upstream.
         *
         * @param progress the progress so far, as the upstream reported it
         * @param total its total, or {@code null} when it reported none
         * @param message its message, or {@code null}
         */
        void relay(double progress, Double total, String message);
    }

    private static final ThreadLocal<Listener> CURRENT = new ThreadLocal<>();

    /** The slice of the step that runs on this thread, while it runs. */
    private static final ThreadLocal<Relay> SLICE = new ThreadLocal<>();

    private Progress() {
    }

    /** Runs {@code work} with {@code listener} receiving the progress of the steps it runs. */
    public static <T> T reportingTo(Listener listener, Supplier<T> work) {
        Listener previous = CURRENT.get();
        CURRENT.set(listener);
        try {
            return work.get();
        } finally {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        }
    }

    /**
     * Takes the listener of the current call, or {@code null}: once taken, the runs that follow
     * on this thread, such as those of the flows a step calls, report nothing.
     */
    static Listener take() {
        Listener listener = CURRENT.get();
        if (listener != null) {
            CURRENT.remove();
        }
        return listener;
    }

    /**
     * Where an upstream called on this thread relays its progress, or {@code null} when nobody
     * listens: the slice of the step that runs, when steps report; otherwise the listener of the
     * call, which no steps took, unscaled.
     */
    public static Relay relayTarget() {
        Relay slice = SLICE.get();
        if (slice != null) {
            return slice;
        }
        Listener listener = CURRENT.get();
        return listener == null ? null : listener::relayed;
    }

    /** Runs {@code work} with {@code slice} receiving what upstreams relay on this thread. */
    static <T> T inSlice(Relay slice, Supplier<T> work) {
        Relay previous = SLICE.get();
        SLICE.set(slice);
        try {
            return work.get();
        } finally {
            if (previous == null) {
                SLICE.remove();
            } else {
                SLICE.set(previous);
            }
        }
    }
}
