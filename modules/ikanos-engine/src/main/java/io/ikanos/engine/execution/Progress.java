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
 * nested flow. A call that runs no steps, such as a single {@code call:}, reports nothing.</p>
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
    }

    private static final ThreadLocal<Listener> CURRENT = new ThreadLocal<>();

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
}
