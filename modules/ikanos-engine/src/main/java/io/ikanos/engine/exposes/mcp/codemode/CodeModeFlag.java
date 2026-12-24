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
package io.ikanos.engine.exposes.mcp.codemode;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import io.ikanos.engine.observability.TelemetryBootstrap;
import io.ikanos.spec.exposes.ServerSpec;
import io.ikanos.spec.exposes.control.CodeModeManagementSpec;
import io.ikanos.spec.exposes.control.ControlServerSpec;

/**
 * The capability-wide flag of declarative code mode (experimental): whether {@code run-flow} may
 * run flows at all, and the kill switch that stops the runs in progress.
 *
 * <p>Its starting state comes from {@code management.codeMode.enabled} on the control port, else
 * the {@code IKANOS_CODE_MODE} environment variable, else off. The control port's
 * {@code PUT /code-mode} changes it at runtime; the change is not kept across a restart. Turning
 * it off refuses new runs at once, and each running flow stops before its next step: a tool call
 * already in flight completes.</p>
 */
public final class CodeModeFlag {

    private static final Logger LOGGER = LoggerFactory.getLogger(CodeModeFlag.class);

    private final boolean declared;
    /** Whether runs go to {@link #flows()}: only when a control port can read them. */
    private final boolean recordsFlows;
    private final boolean controlAuthenticated;
    private final AtomicBoolean enabled;
    /** Moves on each switch off, so a run started before it stops at its next step. */
    private final AtomicLong generation = new AtomicLong();
    private final AtomicInteger running = new AtomicInteger();
    private final AtomicLong runs = new AtomicLong();
    private final AtomicLong refusals = new AtomicLong();
    private final CodeModeFlows flows = new CodeModeFlows(java.time.Clock.systemUTC());

    CodeModeFlag(boolean declared, boolean controlAuthenticated, boolean startsEnabled,
            boolean recordsFlows) {
        this.declared = declared;
        this.recordsFlows = recordsFlows;
        this.controlAuthenticated = controlAuthenticated;
        this.enabled = new AtomicBoolean(startsEnabled);
        if (startsEnabled) {
            TelemetryBootstrap.get().getMetrics().recordCodeModeEnabled(true);
        }
    }

    /**
     * Reads the flag of a capability from its exposes: the first control port's
     * {@code management.codeMode}, and the environment.
     *
     * @param exposes the capability's exposed adapters
     * @param environment the environment variables, by name
     * @return the flag; off and undeclared without a control port that declares it
     */
    public static CodeModeFlag of(Iterable<ServerSpec> exposes,
            Function<String, String> environment) {
        for (ServerSpec adapter : exposes) {
            if (adapter instanceof ControlServerSpec control) {
                CodeModeManagementSpec spec = control.getManagement() != null
                        ? control.getManagement().getCodeMode() : null;
                boolean authenticated = control.getAuthentication() != null
                        && control.getAuthentication().getType() != null;
                if (spec == null) {
                    return new CodeModeFlag(false, authenticated, false, false);
                }
                String fromEnvironment = environment != null
                        ? environment.apply(CodeModeManagementSpec.ENVIRONMENT_VARIABLE) : null;
                return new CodeModeFlag(true, authenticated, spec.startsEnabled(fromEnvironment),
                        true);
            }
        }
        return new CodeModeFlag(false, false, false, false);
    }

    /**
     * @return a flag declared on an authenticated control port, for tests and embedding; with no
     *         control port to read them, its runs are not recorded in {@link #flows()}
     */
    public static CodeModeFlag on() {
        return new CodeModeFlag(true, true, true, false);
    }

    /** @return whether a control port declares {@code management.codeMode} */
    public boolean isDeclared() {
        return declared;
    }

    /** @return whether the control port that carries the flag requires authentication */
    public boolean isControlAuthenticated() {
        return controlAuthenticated;
    }

    /** @return whether new runs are accepted */
    public boolean isEnabled() {
        return enabled.get();
    }

    /**
     * Turns the flag on or off. Turning it off stops every run in progress before its next step.
     *
     * @param on the new state
     * @param operator who changed it, for the log: the subject of the control port's caller
     * @return the previous state
     */
    public boolean set(boolean on, String operator) {
        boolean previous = enabled.getAndSet(on);
        if (!on) {
            generation.incrementAndGet();
        }
        if (previous != on) {
            TelemetryBootstrap.get().getMetrics().recordCodeModeEnabled(on);
            LOGGER.warn("Code mode turned {} by {}", on ? "on" : "off",
                    operator == null || operator.isBlank() ? "an unauthenticated caller"
                            : operator);
        }
        return previous;
    }

    /** @return the current kill switch generation, which a run keeps from its start */
    long generation() {
        return generation.get();
    }

    /** @return whether a run started at {@code startGeneration} may go on */
    boolean allows(long startGeneration) {
        return enabled.get() && generation.get() == startGeneration;
    }

    void runStarted() {
        running.incrementAndGet();
        runs.incrementAndGet();
    }

    void runEnded() {
        running.decrementAndGet();
    }

    void refused() {
        refusals.incrementAndGet();
    }

    /** @return the runs in progress, on every endpoint of the capability */
    public int running() {
        return running.get();
    }

    /** @return the runs started since the capability started */
    public long runs() {
        return runs.get();
    }

    /**
     * @return the distinct flows run on every endpoint of the capability; always empty for a flag
     *         that no control port declares, such as {@link #on()}'s
     */
    public CodeModeFlows flows() {
        return flows;
    }

    /** @return whether runs are recorded in {@link #flows()}: when a control port declares it */
    boolean recordsFlows() {
        return recordsFlows;
    }

    /** @return the flows refused since the capability started, at any stage */
    public long refusals() {
        return refusals.get();
    }
}
