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

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;

/**
 * The distinct flows code mode ran, by endpoint and flow hash, which {@code ikanos export flows}
 * reads through the control port ({@code GET /code-mode/flows}) to find the flows worth making
 * authored tools.
 *
 * <p>It keeps each flow's parameterized form only ({@link io.ikanos.validation.SubmittedFlow
 * #parameterized()}: no input value and no literal the agent wrote), in memory, for at most
 * {@value #MAX_FLOWS} flows: past that, the flow run least recently is dropped. It counts each
 * flow's distinct callers, up to {@value #MAX_CALLERS}, and never answers who they are.</p>
 */
public final class CodeModeFlows {

    /** The most flows kept. */
    public static final int MAX_FLOWS = 1000;
    /** The most distinct callers counted for one flow. */
    public static final int MAX_CALLERS = 100;

    /**
     * One distinct flow.
     *
     * @param namespace the MCP endpoint that ran it
     * @param hash the SHA-256 of its canonical tree
     * @param flow its parameterized form
     * @param tools the tools it may call, in the order the flow names them
     * @param runs the runs started
     * @param callers the distinct callers that ran it, up to {@value #MAX_CALLERS}
     * @param lastRun when it last started
     */
    public record Flow(String namespace, String hash, JsonNode flow, List<String> tools,
            long runs, int callers, Instant lastRun) {
    }

    private static final class Tally {
        private final String namespace;
        private final String hash;
        private final JsonNode flow;
        private final List<String> tools;
        private final Set<String> callers = new HashSet<>();
        private long runs;
        private Instant lastRun;

        private Tally(String namespace, String hash, JsonNode flow, List<String> tools) {
            this.namespace = namespace;
            this.hash = hash;
            this.flow = flow;
            this.tools = tools;
        }

        private Flow snapshot() {
            return new Flow(namespace, hash, flow.deepCopy(), tools, runs, callers.size(),
                    lastRun);
        }
    }

    private final Map<String, Tally> flows = new HashMap<>();
    private final Clock clock;

    CodeModeFlows(Clock clock) {
        this.clock = clock;
    }

    /**
     * Counts a run of a flow.
     *
     * @param namespace the MCP endpoint that runs it
     * @param hash the flow's hash
     * @param flow its parameterized form, which is kept as given
     * @param tools the tools it may call
     * @param caller the caller's principal, counted and never answered
     */
    synchronized void record(String namespace, String hash, JsonNode flow, List<String> tools,
            String caller) {
        String key = namespace + '\n' + hash;
        Tally tally = flows.get(key);
        if (tally == null) {
            if (flows.size() >= MAX_FLOWS) {
                flows.values().stream().min(Comparator.comparing(t -> t.lastRun))
                        .ifPresent(oldest -> flows.remove(oldest.namespace + '\n' + oldest.hash));
            }
            tally = new Tally(namespace, hash, flow, List.copyOf(tools));
            flows.put(key, tally);
        }
        tally.runs++;
        tally.lastRun = clock.instant();
        if (tally.callers.size() < MAX_CALLERS && caller != null) {
            tally.callers.add(caller);
        }
    }

    /**
     * @return the flows, those with the most distinct callers first, then the most runs, so one
     *     caller cannot put a flow first by running it often
     */
    public synchronized List<Flow> list() {
        List<Flow> list = new ArrayList<>();
        for (Tally tally : flows.values()) {
            list.add(tally.snapshot());
        }
        list.sort(Comparator.comparingInt(Flow::callers).reversed()
                .thenComparing(Comparator.comparingLong(Flow::runs).reversed())
                .thenComparing(Flow::hash));
        return list;
    }
}
