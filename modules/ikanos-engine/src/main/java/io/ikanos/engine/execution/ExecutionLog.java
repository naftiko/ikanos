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

import java.util.Locale;
import java.util.function.Supplier;
import io.ikanos.engine.util.OperationStepExecutor;
import io.ikanos.spec.util.OperationStepCallSpec;
import tools.jackson.databind.JsonNode;

/**
 * Sends what one call does to whoever asked to see it, such as an MCP client that set
 * {@code io.modelcontextprotocol/logLevel} in a request's {@code _meta} (#73).
 *
 * <p>The adapter sets a {@link Listener} around the call. The engine then reports each step that
 * starts, finishes or fails, and the adapter reports the call itself. A message only ever names
 * what the capability declares (a tool, a step, the operation a step calls) and what the engine
 * measured (an HTTP status, a duration, the kind of a failure). It never carries an input, an
 * output, a URL, a header, a body or an exception message, any of which may hold a secret or a
 * token. Without a listener nothing is built, so a call that nobody watches pays nothing.</p>
 *
 * <p>Unlike progress, which reports the caller's own sequence only, a log follows the call into
 * the flows its steps call: a nested step that fails is the one a developer looks for.</p>
 *
 * <p>The one exception to what a message carries is a log message an upstream MCP server sent
 * during the call ({@link Listener#relayed}): it is the upstream's own, passed on as it sent it,
 * under the consumed namespace's name, to a caller who asked for the call's log.</p>
 */
public final class ExecutionLog {

    /** The logger of the messages about a call as a whole, such as an MCP tool call. */
    public static final String CALL_LOGGER = "ikanos.call";

    /** The logger of the messages about the steps a call runs. */
    public static final String STEPS_LOGGER = "ikanos.steps";

    /** The severity of a message: the syslog levels of RFC 5424, as MCP names them. */
    public enum Level {
        DEBUG, INFO, NOTICE, WARNING, ERROR, CRITICAL, ALERT, EMERGENCY;

        /** @return the level's name on the wire, in lower case, such as {@code warning} */
        public String wireName() {
            return name().toLowerCase(Locale.ROOT);
        }

        /**
         * The level named {@code name}, as MCP spells it.
         *
         * @return the level, or {@code null} when {@code name} is no level
         */
        public static Level parse(String name) {
            if (name == null) {
                return null;
            }
            for (Level level : values()) {
                if (level.wireName().equals(name)) {
                    return level;
                }
            }
            return null;
        }

        /** Whether a message of this level is sent to a client that asked for {@code threshold}. */
        public boolean reaches(Level threshold) {
            return compareTo(threshold) >= 0;
        }
    }

    /** Receives the messages of a call. May be called on any thread that runs part of the call. */
    @FunctionalInterface
    public interface Listener {

        /**
         * One message.
         *
         * @param level its severity
         * @param logger what it is about, {@link #CALL_LOGGER} or {@link #STEPS_LOGGER}
         * @param message the message, free of secrets
         */
        void log(Level level, String logger, String message);

        /**
         * One log message an upstream sent during the call, as it sent it: its level and its
         * {@code data}, any JSON value. The upstream's text is untrusted: it goes to the caller
         * as data, under {@code logger}, the consumed namespace, never the upstream's own logger
         * name. The default drops it.
         *
         * @param level its severity
         * @param logger the consumed namespace it came from
         * @param data the upstream's data
         */
        default void relayed(Level level, String logger, JsonNode data) {
        }
    }

    private static final ThreadLocal<Listener> CURRENT = new ThreadLocal<>();

    private ExecutionLog() {
    }

    /** Runs {@code work} with {@code listener} receiving the messages of what it runs. */
    public static <T> T loggingTo(Listener listener, Supplier<T> work) {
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

    /** Whether a listener receives the messages of the call running on this thread. */
    public static boolean isActive() {
        return CURRENT.get() != null;
    }

    /**
     * Where an upstream called on this thread relays its log messages ({@link Listener#relayed}),
     * or {@code null} when nobody asked for the call's log.
     */
    public static Listener relayTarget() {
        return CURRENT.get();
    }

    /** Sends {@code message} to the listener of the call running on this thread, if any. */
    public static void log(Level level, String logger, String message) {
        Listener listener = CURRENT.get();
        if (listener != null) {
            listener.log(level, logger, message);
        }
    }

    /**
     * {@code runner}, reporting each step it runs to the listener of the call running on this
     * thread, or {@code runner} itself when there is none. The listener goes with each step,
     * which may run on a thread of its own, so the flows a step calls report their steps too.
     */
    static NodeRunner logging(NodeRunner runner) {
        Listener listener = CURRENT.get();
        if (listener == null) {
            return runner;
        }
        return (node, run) -> loggingTo(listener, () -> runLogged(listener, runner, node, run));
    }

    private static Object runLogged(Listener listener, NodeRunner runner, StepNode node,
            StepRun run) {
        String step = describe(node);
        listener.log(Level.DEBUG, STEPS_LOGGER, step + " started");
        long start = System.nanoTime();
        try {
            Object output = runner.run(node, run);
            listener.log(Level.DEBUG, STEPS_LOGGER,
                    step + " finished in " + millisSince(start) + " ms");
            return output;
        } catch (InputRequiredException | InteractionPendingException e) {
            // A question to the client, or a URL-mode elicit the user has not finished yet: the
            // call waits for the client, it did not fail
            listener.log(Level.INFO, STEPS_LOGGER, step + " waits for input from the client");
            throw e;
        } catch (RuntimeException e) {
            listener.log(Level.ERROR, STEPS_LOGGER, step + " failed after " + millisSince(start)
                    + " ms: " + failureOf(e));
            throw e;
        }
    }

    /**
     * The step as a message names it: its name, and for a call step the operation it calls,
     * such as {@code Step 'get-ship' (call registry.get-ship)}. Both come from the capability.
     */
    static String describe(StepNode node) {
        String name = node.step() != null ? node.step().getName() : null;
        StringBuilder text = new StringBuilder("Step '")
                .append(name != null ? name : node.path().value()).append('\'');
        if (node.step() instanceof OperationStepCallSpec call && call.getCall() != null) {
            text.append(" (call ").append(call.getCall()).append(')');
        } else if (node.step() != null && node.step().getType() != null) {
            text.append(" (").append(node.step().getType()).append(')');
        }
        return text.toString();
    }

    /**
     * What a failure was, without its message, which may carry a URL, an input or a token: the
     * upstream HTTP status of a failed call, otherwise the kind of exception.
     */
    public static String failureOf(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof OperationStepExecutor.StepFailedException stepFailed) {
                int status = stepFailed.getStatusCode();
                if (status <= 0) {
                    return "no response from the upstream";
                }
                if (status >= 1000 && status < 1100) {
                    return "connector error " + status;
                }
                return "upstream answered HTTP " + status;
            }
            if (cause.getCause() == cause) {
                break;
            }
        }
        return failure.getClass().getSimpleName();
    }

    /** The milliseconds since {@code startNanos}, a {@link System#nanoTime()} reading. */
    public static long millisSince(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }
}
