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
package io.ikanos.engine.aggregates;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.concurrent.Callable;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.ikanos.Capability;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.engine.observability.TelemetryBootstrap;
import io.ikanos.validation.FileInputs;
import io.ikanos.validation.InputDefaults;
import io.ikanos.engine.util.OperationStepExecutor;
import io.ikanos.validation.QualifiedName;
import io.ikanos.engine.util.Resolver;
import io.ikanos.spec.aggregates.AggregateFlowSpec;
import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.OutputParameterSpec;
import io.ikanos.spec.aggregates.SemanticsSpec;
import io.ikanos.spec.util.OperationStepSpec;
import io.ikanos.spec.exposes.ServerCallSpec;
import io.ikanos.spec.util.StepOutputMappingSpec;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Scope;
import io.ikanos.spec.util.IkanosMappers;

/**
 * Runtime-executable wrapper around an {@link AggregateFlowSpec}.
 *
 * <p>Holds the spec data (from YAML) plus the {@link OperationStepExecutor} needed to actually
 * run the flow. Adapters (MCP tools, REST operations) that reference an aggregate flow
 * delegate execution here instead of duplicating the flow's fields.</p>
 */
public class AggregateFlow {

    /** Default limit on how many flows may be active on one call chain, including the first. */
    public static final int DEFAULT_MAX_CALL_DEPTH = 8;

    /**
     * Qualified names of the flows executing on the current thread, outermost first. Flows that
     * call flows run on the caller's thread, so this is the call chain.
     */
    private static final ThreadLocal<Deque<String>> CALL_CHAIN = new ThreadLocal<>();

    /**
     * Shared by every mock flow's answer: a mapper is costly to build, and a Jackson 3 mapper
     * cannot change once built (#919).
     */
    private static final ObjectMapper MAPPER = IkanosMappers.json();

    private final AggregateFlowSpec spec;
    private final OperationStepExecutor stepExecutor;
    private final String namespace;
    private final int maxCallDepth;
    private final FlowUpload upload;

    AggregateFlow(AggregateFlowSpec spec, OperationStepExecutor stepExecutor,
            String namespace) {
        this(spec, stepExecutor, namespace, DEFAULT_MAX_CALL_DEPTH);
    }

    AggregateFlow(AggregateFlowSpec spec, OperationStepExecutor stepExecutor,
            String namespace, int maxCallDepth) {
        this.spec = spec;
        this.stepExecutor = stepExecutor;
        this.namespace = namespace;
        this.maxCallDepth = maxCallDepth;
        checkUpload(spec, namespace);
        this.upload = spec.getUpload() != null
                ? new FlowUpload(spec.getUpload(), stepExecutor, namespace,
                        namespace + "." + spec.getName(), spec.getSemantics())
                : null;
    }

    /**
     * Refuses an {@code upload} block that cannot work: without its two calls, or on a flow that
     * takes no file.
     */
    static void checkUpload(AggregateFlowSpec spec, String namespace) {
        if (spec.getUpload() == null) {
            return;
        }
        String flow = namespace + "." + spec.getName();
        if (spec.getUpload().getPresign() == null || spec.getUpload().getPresign().getCall() == null
                || spec.getUpload().getVerify() == null
                || spec.getUpload().getVerify().getCall() == null) {
            throw new IllegalArgumentException("Flow '" + flow + "' declares upload without a "
                    + "presign and a verify call");
        }
        if (spec.getInputParameters() == null
                || !FileInputs.takesFiles(spec.getInputParameters().values())) {
            throw new IllegalArgumentException("Flow '" + flow + "' declares upload but takes no "
                    + "file (type: file)");
        }
        for (var input : spec.getInputParameters().values()) {
            if (input != null && input.isFile() && !input.getAccept().isEmpty()
                    && spec.getUpload().getVerify().getPeek() == null) {
                throw new IllegalArgumentException("Flow '" + flow + "' declares upload, and its "
                        + "file input '" + input.getName() + "' declares accept: upload.verify "
                        + "needs a peek call that reads the leading bytes, to check the type");
            }
        }
    }

    /**
     * @return how the flow's file inputs are stored out of band, through presigned URLs, or
     *         {@code null} when the flow declares no {@code upload} (experimental)
     */
    public FlowUpload getUpload() {
        return upload;
    }

    public String getName() {
        return spec.getName();
    }

    /** @return the namespace of the aggregate that owns this flow */
    public String getNamespace() {
        return namespace;
    }

    /** @return the qualified name of this flow, {@code namespace.flow-name} */
    public String getRef() {
        return namespace + "." + spec.getName();
    }

    /** @return the limit on how many flows may be active on one call chain */
    public int getMaxCallDepth() {
        return maxCallDepth;
    }

    public String getDescription() {
        return spec.getDescription();
    }

    public SemanticsSpec getSemantics() {
        return spec.getSemantics();
    }

    public List<InputParameterSpec> getInputParameters() {
        Map<String, InputParameterSpec> params = spec.getInputParameters();
        return params != null ? List.copyOf(params.values()) : List.of();
    }

    public List<OutputParameterSpec> getOutputParameters() {
        return spec.getOutputParameters();
    }

    public ServerCallSpec getCall() {
        return spec.getCall();
    }

    /**
     * Whether this flow is a single {@code call:}, with no {@code steps}: it returns the
     * upstream's error as its result, for its caller to answer (#879), where a failed step throws.
     */
    public boolean isSingleCall() {
        return spec.getCall() != null
                && (spec.getSteps() == null || spec.getSteps().isEmpty());
    }

    public Map<String, Object> getWith() {
        return spec.getWith();
    }

    public Map<String, OperationStepSpec> getSteps() {
        return spec.getSteps();
    }

    public List<StepOutputMappingSpec> getMappings() {
        return spec.getMappings();
    }

    /**
     * The flows active on this thread, outermost first: a step run on a thread of its own, such
     * as a track of a {@code parallel} step, carries them over, so a chain of flow calls through
     * it still counts toward {@code maxCallDepth}.
     */
    public static List<String> callChain() {
        Deque<String> chain = CALL_CHAIN.get();
        return chain == null ? List.of() : List.copyOf(chain);
    }

    /**
     * Runs {@code work} with {@code chain} as the flows active on this thread, then restores
     * the thread's own.
     */
    public static <T> T withCallChain(List<String> chain, Callable<T> work) throws Exception {
        Deque<String> previous = CALL_CHAIN.get();
        if (chain.isEmpty()) {
            CALL_CHAIN.remove();
        } else {
            CALL_CHAIN.set(new ArrayDeque<>(chain));
        }
        try {
            return work.call();
        } finally {
            if (previous == null) {
                CALL_CHAIN.remove();
            } else {
                CALL_CHAIN.set(previous);
            }
        }
    }

    /**
     * Whether this flow passes the result of a consumed operation through unchanged: it has a
     * single {@code call:}, no {@code steps} and no {@code outputParameters} of its own, and its
     * {@code call:} ends at a consumed operation, directly or through flows that pass their own
     * operation's result through the same way. An exposure that references such a flow with
     * {@code ref} answers as for a direct {@code call:} to that operation, so the operation's
     * {@code outputParameters} apply when the exposure declares none (#1321).
     *
     * <p>A {@code call:} that names a flow with {@code steps} does not pass an operation's result
     * through: the called flow's last step result is not the answer of a single call, so it stays
     * unmapped, as it does when that flow is referenced directly.</p>
     *
     * @param capability the capability that resolves a {@code call:} naming a flow; may be
     *                   {@code null}, in which case the call is taken as a consumed operation
     * @return {@code true} when the flow passes a consumed operation's result through
     */
    public boolean passesOperationResultThrough(Capability capability) {
        return passesOperationResultThrough(capability, new HashSet<>());
    }

    private boolean passesOperationResultThrough(Capability capability, Set<String> seen) {
        if (spec.getCall() == null || (spec.getSteps() != null && !spec.getSteps().isEmpty())
                || (spec.getOutputParameters() != null && !spec.getOutputParameters().isEmpty())
                || !seen.add(getRef())) {
            return false;
        }
        QualifiedName target = QualifiedName.parse(spec.getCall().getOperation());
        if (capability == null || target == null || !capability.hasAggregate(target.namespace())
                || isConsumedNamespace(capability, target.namespace())) {
            // A consumed namespace wins over an aggregate one, as when the call is resolved
            return true;
        }
        AggregateFlow called = capability.findFlow(target.namespace(), target.name());
        return called != null && called.passesOperationResultThrough(capability, seen);
    }

    private static boolean isConsumedNamespace(Capability capability, String namespace) {
        return capability.getClientAdapters() != null && capability.getClientAdapters().stream()
                .anyMatch(adapter -> namespace.equals(adapter.getNamespace()));
    }

    /**
     * Execute this aggregate flow with the given parameters.
     *
     * <p>Supports three modes:
     * <ol>
     *   <li><b>Mock</b> — no call, no steps: builds output from {@code outputParameters} values</li>
     *   <li><b>Orchestrated</b> — steps defined: runs step sequence + optional mappings</li>
     *   <li><b>Simple call</b> — call defined: one consumed operation, or another flow</li>
     * </ol>
     *
     * <p>A flow may be called by another flow ({@code call: namespace.flow-name}). The flows
     * active on the current thread form a call chain; when it would exceed
     * {@link #getMaxCallDepth()}, a {@link FlowCallDepthExceededException} naming the chain is
     * thrown before this flow runs.</p>
     *
     * @param parameters resolved input parameters (merged with adapter-level 'with')
     * @return a transport-neutral {@link FlowResult}
     */
    public FlowResult execute(Map<String, Object> parameters) throws Exception {
        String ref = getRef();
        Deque<String> chain = CALL_CHAIN.get();
        if (chain == null) {
            chain = new ArrayDeque<>();
            CALL_CHAIN.set(chain);
        }
        if (chain.size() >= maxCallDepth) {
            List<String> names = new ArrayList<>(chain);
            names.add(ref);
            if (chain.isEmpty()) {
                CALL_CHAIN.remove();
            }
            throw new FlowCallDepthExceededException(names, maxCallDepth);
        }
        chain.addLast(ref);
        Span span = TelemetryBootstrap.get().startAggregateFlowSpan(ref);
        try (Scope scope = span.makeCurrent()) {
            return doExecute(parameters);
        } catch (Exception e) {
            TelemetryBootstrap.recordError(span, e);
            throw e;
        } finally {
            TelemetryBootstrap.endSpan(span);
            chain.removeLast();
            if (chain.isEmpty()) {
                CALL_CHAIN.remove();
            }
        }
    }

    FlowResult doExecute(Map<String, Object> parameters) throws Exception {
        Map<String, Object> merged = new HashMap<>();
        if (parameters != null) {
            merged.putAll(parameters);
        }

        // Use the flow's input defaults for the inputs its caller (an MCP tool, a REST operation
        // or another flow) left out (#979), before the flow's 'with' and templates read them
        merged = InputDefaults.apply(getInputParameters(), merged);

        // A file input of the flow is checked here too (size, type, digest), whatever adapter
        // or step calls the flow: a ref tool or operation that declares its own inputs does not
        // inherit the flow's, so the adapter's check does not see them. The total is left to
        // the adapters (maxInlineBytes, maxBinarySize); a file they already checked passes
        // again unchanged.
        Map<String, Object> checked = FileInputs.check(getInputParameters(), merged,
                Long.MAX_VALUE);
        if (checked != merged) {
            merged = new HashMap<>(checked);
        }

        // A flow that stores its files through presigned URLs stores an inline one too, so its
        // steps always see a stored file ({{report.uploadId}}), however it arrived
        if (upload != null) {
            stageInlineFiles(merged);
        }

        // Merge flow-level 'with' parameters
        OperationStepExecutor.mergeWithParameters(spec.getWith(), merged, namespace);

        boolean hasCall = spec.getCall() != null;
        boolean isOrchestrated = spec.getSteps() != null && !spec.getSteps().isEmpty();

        // Mock mode
        if (!hasCall && !isOrchestrated) {
            JsonNode mockRoot = Resolver.buildMockData(spec.getOutputParameters(), MAPPER, merged);
            return new FlowResult(null, null, mockRoot);
        }

        // The executor is shared by every aggregate flow, so this flow's namespace is passed with
        // each call rather than stored on the executor (#320).

        // Orchestrated mode
        if (isOrchestrated) {
            OperationStepExecutor.StepExecutionResult stepResult =
                    stepExecutor.executeSteps(spec.getSteps(), merged, namespace);

            if (spec.getMappings() != null && !spec.getMappings().isEmpty()) {
                String mapped = stepExecutor.resolveStepMappings(
                        spec.getMappings(), spec.getOutputParameters(), stepResult.stepContext);
                if (mapped != null) {
                    return new FlowResult(stepResult.lastResult, mapped, null);
                }
            }

            return new FlowResult(stepResult.lastResult, null, null);
        }

        // Simple call mode
        ConsumedResult found =
                stepExecutor.execute(spec.getCall(), spec.getSteps(), merged,
                        "Flow '" + spec.getName() + "'", namespace);

        // Apply output parameter mappings if defined on the flow. An upstream error is not
        // mapped: each adapter answers it as for a single call (#879)
        if (spec.getOutputParameters() != null && !spec.getOutputParameters().isEmpty()
                && found != null && found.isSuccessful() && found.hasBody()) {
            String mapped = stepExecutor.mapResult(found,
                    spec.getOutputParameters(), merged);
            if (mapped != null) {
                return new FlowResult(found, mapped, null);
            }
        }

        return new FlowResult(found, null, null);
    }

    /** Stores each file argument that carries inline bytes through the flow's upload target. */
    private void stageInlineFiles(Map<String, Object> arguments) throws Exception {
        Map<String, Object> callArguments = Map.copyOf(withoutNulls(arguments));
        for (InputParameterSpec input : getInputParameters()) {
            if (input.isFile() && arguments.get(input.getName()) instanceof Map<?, ?> file
                    && file.containsKey("data") && !file.containsKey(FileInputs.UPLOAD_ID)) {
                @SuppressWarnings("unchecked")
                Map<String, Object> checked = (Map<String, Object>) file;
                arguments.put(input.getName(), upload.stage(callArguments, input, checked));
            }
        }
    }

    private static Map<String, Object> withoutNulls(Map<String, Object> arguments) {
        Map<String, Object> kept = new HashMap<>();
        arguments.forEach((key, value) -> {
            if (key != null && value != null) {
                kept.put(key, value);
            }
        });
        return kept;
    }

}
