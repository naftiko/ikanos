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
package io.ikanos.engine.util;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import org.restlet.Request;
import org.restlet.data.Status;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.NullNode;
import tools.jackson.databind.node.ObjectNode;
import io.ikanos.Capability;
import io.ikanos.engine.aggregates.AggregateFlow;
import io.ikanos.engine.aggregates.FlowCallDepthExceededException;
import io.ikanos.engine.aggregates.FlowInvocation;
import io.ikanos.engine.consumes.ClientAdapter;
import io.ikanos.engine.consumes.ConsumedInvocation;
import io.ikanos.engine.consumes.ConsumedOperationView;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.engine.consumes.http.StandardRequestHeaders;
import io.ikanos.engine.execution.ClientRequests;
import io.ikanos.engine.execution.Elicitation;
import io.ikanos.engine.execution.ExecutionTree;
import io.ikanos.engine.execution.Executions;
import io.ikanos.engine.execution.InputDeclinedException;
import io.ikanos.engine.execution.InputRequiredException;
import io.ikanos.engine.execution.InteractionPendingException;
import io.ikanos.engine.execution.ChoiceRunner;
import io.ikanos.engine.execution.NodeRunner;
import io.ikanos.engine.execution.ForEachRunner;
import io.ikanos.engine.execution.ParallelTracks;
import io.ikanos.validation.StepGuard;
import io.ikanos.engine.execution.StepNode;
import io.ikanos.engine.execution.StepOutcomes;
import io.ikanos.engine.execution.StepRun;
import io.ikanos.engine.observability.TelemetryBootstrap;
import io.ikanos.engine.scripting.ScriptStepExecutor;
import io.ikanos.engine.step.StepHandlerRegistry;
import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.OutputParameterSpec;
import io.ikanos.spec.exposes.ServerCallSpec;
import io.ikanos.spec.exposes.control.ScriptingManagementSpec;
import io.ikanos.spec.exposes.rest.RestServerOperationSpec;
import io.ikanos.spec.exposes.rest.RestServerResourceSpec;
import io.ikanos.spec.exposes.rest.RestServerSpec;
import io.ikanos.spec.util.OperationStepSpec;
import io.ikanos.spec.util.OperationStepCallSpec;
import io.ikanos.spec.util.OperationStepChoiceSpec;
import io.ikanos.spec.util.OperationStepForEachSpec;
import io.ikanos.spec.util.OperationStepParallelSpec;
import io.ikanos.spec.util.OperationStepElicitSpec;
import io.ikanos.spec.util.OperationStepRootsSpec;
import io.ikanos.spec.util.OperationStepSampleSpec;
import io.ikanos.spec.util.OperationStepLookupSpec;
import io.ikanos.spec.scripting.OperationStepScriptSpec;
import io.ikanos.spec.util.StepOutputMappingSpec;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Scope;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.exposes.control.GuardManagementSpec;

import io.ikanos.validation.InputDefaults;
import io.ikanos.validation.FileInputs;
import io.ikanos.validation.QualifiedName;
import io.ikanos.validation.BinarySize;
/**
 * Executor for orchestrated operation steps.
 * 
 * Handles the common logic of executing a sequence of operation steps:
 * - Resolving and merging parameters at each step
 * - Finding the appropriate client adapter and operation
 * - Executing the client request
 * 
 * Used by both RestResourceRestlet and McpToolHandler to avoid duplication.
 */
public class OperationStepExecutor {

    private static final Logger logger = LoggerFactory.getLogger(OperationStepExecutor.class);

    private final Capability capability;
    private final ObjectMapper mapper;
    /**
     * The control adapter's {@code management.scripting}, or {@code null} when none declares it:
     * script steps then run with the engine defaults (#1148).
     */
    private final ScriptingManagementSpec scriptingSpec;
    /**
     * Runs script steps. Created on the first script step, not here: the script runtimes are
     * optional ikanos-script-* modules (#748), loaded only when a capability uses them.
     */
    private final AtomicReference<ScriptStepExecutor> scriptExecutor = new AtomicReference<>();
    /**
     * Namespace used to resolve {@code namespace.param} references in {@code with:} when a caller
     * does not pass one explicitly. Fixed at construction: an executor shared by several aggregate
     * flows receives each flow's namespace as a method argument instead (#320).
     */
    private final String exposeNamespace;

    public OperationStepExecutor(Capability capability) {
        this(capability, null);
    }

    public OperationStepExecutor(Capability capability, String exposeNamespace) {
        this.capability = capability;
        this.mapper = IkanosMappers.json();
        this.exposeNamespace = exposeNamespace;
        this.scriptingSpec = (capability != null) ? capability.getScriptingSpec() : null;
    }

    /**
     * Returns the script executor, creating it on first use with the capability's scripting
     * spec, or with the engine defaults when it has none.
     */
    ScriptStepExecutor getScriptExecutor() {
        ScriptStepExecutor executor = scriptExecutor.get();
        if (executor == null) {
            // Under a lock, so that concurrent first script steps build a single executor
            synchronized (scriptExecutor) {
                executor = scriptExecutor.get();
                if (executor == null) {
                    executor = new ScriptStepExecutor();
                    executor.setScriptingSpec(scriptingSpec);
                    scriptExecutor.set(executor);
                }
            }
        }
        return executor;
    }

    /** Whether the script executor exists yet, without creating it. */
    boolean isScriptExecutorCreated() {
        return scriptExecutor.get() != null;
    }

    /**
     * Build a map of input parameter values for a given request and operation by evaluating
     * server-level, resource-level and operation-level InputParameterSpec entries.
     */
    public Map<String, Object> resolveInputParametersFromRequest(Request request,
            RestServerSpec serverSpec, RestServerResourceSpec resourceSpec,
            RestServerOperationSpec serverOp) {
        return resolveInputParametersFromRequest(request, serverSpec, resourceSpec, serverOp,
                List.of());
    }

    /**
     * Same as {@link #resolveInputParametersFromRequest(Request, RestServerSpec,
     * RestServerResourceSpec, RestServerOperationSpec)}, plus the inputs a {@code ref} operation
     * inherits from its aggregate flow, already placed in the request
     * ({@link io.ikanos.spec.aggregates.RefInputs#forRestOperation}). They are resolved last.
     */
    public Map<String, Object> resolveInputParametersFromRequest(Request request,
            RestServerSpec serverSpec, RestServerResourceSpec resourceSpec,
            RestServerOperationSpec serverOp, List<InputParameterSpec> inheritedInputs) {
        Map<String, Object> params = new HashMap<>();
        JsonNode tmpRoot = null;

        // Files (experimental): an operation whose flow takes a file reads its body inputs from
        // a multipart/form-data body too, each file a part. Its files are bounded by the
        // adapter's maxBinarySize.
        boolean takesFiles = FileInputs.takesFiles(inheritedInputs);
        long maxFileBytes = takesFiles ? BinarySize.parseOrDefault(
                serverSpec != null ? serverSpec.getMaxBinarySize() : null) : 0;

        // Read request body once (may be null). A request with no Content-Length and
        // "Connection: close" gets an empty entity of unknown size, so not isEmpty(), whose reader
        // is null: that is no body either (issue #897).
        if (takesFiles && MultipartFormReader.isMultipartForm(request.getEntity())) {
            tmpRoot = MultipartFormReader.read(request.getEntity(), maxFileBytes);
        } else {
            try {
                Reader body = (request.getEntity() != null) && !request.getEntity().isEmpty()
                        ? request.getEntity().getReader() : null;
                if (body != null) {
                    tmpRoot = mapper.readTree(body);
                }
            } catch (JacksonException | IOException e) {
                logger.debug("Request body is not valid JSON; treating as absent", e);
                tmpRoot = null;
            }
        }

        final JsonNode root = tmpRoot;

        // Server-level input parameters
        if (serverSpec != null && serverSpec.getInputParameters() != null) {
            for (InputParameterSpec spec : serverSpec.getInputParameters()) {
                Object val = Resolver.resolveInputParameterFromRequest(spec, request, root, mapper);

                if (val != null) {
                    params.put(spec.getName(), val);
                }
            }
        }

        // Resource-level input parameters, except those the operation declares again: the
        // operation's declaration wins, as in the OpenAPI export, so a value is never checked
        // against a type the operation replaced
        if (resourceSpec != null && resourceSpec.getInputParameters() != null) {
            for (InputParameterSpec spec : resourceSpec.getInputParameters()) {
                if (redeclares(serverOp, spec)) {
                    continue;
                }
                Object v = Resolver.resolveInputParameterFromRequest(spec, request, root, mapper);
                if (v != null) {
                    params.put(spec.getName(), v);
                }
            }
        }

        // Operation-level input parameters override resource-level
        if (serverOp != null && serverOp.getInputParameters() != null) {
            for (InputParameterSpec spec : serverOp.getInputParameters()) {
                Object v = Resolver.resolveInputParameterFromRequest(spec, request, root, mapper);
                if (v != null) {
                    params.put(spec.getName(), v);
                }
            }
        }

        // Inputs inherited from the aggregate flow, when the operation and its resource declare
        // none (#1039)
        if (inheritedInputs != null) {
            for (InputParameterSpec spec : inheritedInputs) {
                Object v = Resolver.resolveInputParameterFromRequest(spec, request, root, mapper);
                if (v != null) {
                    params.put(spec.getName(), v);
                }
            }
            // Their defaults apply now, as for an MCP tool's arguments, so that the operation's
            // with mappings read them too
            params = InputDefaults.apply(inheritedInputs, params);
            // A file is checked (size, type, digest) before the flow runs, as over MCP
            params = FileInputs.check(inheritedInputs, params, maxFileBytes);
        }

        // A ref operation that declares its own inputs inherits none, but still sends its
        // flow's file inputs: the adapter's maxBinarySize bounds them too
        if (!takesFiles && serverOp != null && serverOp.getRef() != null && capability != null) {
            params = FileInputs.check(capability.lookupFlow(serverOp.getRef())
                    .getInputParameters(), params, BinarySize.parseOrDefault(
                            serverSpec != null ? serverSpec.getMaxBinarySize() : null));
        }

        return params;
    }

    /**
     * Whether an operation declares an input of the same name and location as a resource input,
     * which it then replaces. An input without {@code in} is read from the query.
     */
    private static boolean redeclares(RestServerOperationSpec serverOp,
            InputParameterSpec resourceInput) {
        if (serverOp == null || serverOp.getInputParameters() == null) {
            return false;
        }
        String in = locationOf(resourceInput);
        for (InputParameterSpec own : serverOp.getInputParameters()) {
            if (own.getName() != null && own.getName().equals(resourceInput.getName())
                    && locationOf(own).equals(in)) {
                return true;
            }
        }
        return false;
    }

    private static String locationOf(InputParameterSpec input) {
        return input.getIn() != null ? input.getIn() : "query";
    }

    /**
     * Execute a sequence of orchestrated operation steps.
     *
     * @param steps the named map of operation steps to execute (insertion order is preserved)
     * @param baseParameters the base parameters for template resolution
     * @return the result of the last executed call step (may be null) and the step context
     * @throws IllegalArgumentException if step execution fails
     */
    public StepExecutionResult executeSteps(Map<String, OperationStepSpec> steps,
            Map<String, Object> baseParameters) {
        return executeSteps(steps, baseParameters, exposeNamespace);
    }

    /**
     * Execute a sequence of orchestrated operation steps on behalf of the given namespace.
     *
     * <p>{@code namespace} resolves {@code namespace.param} references in each step's
     * {@code with:} and labels step telemetry. Passing it per call, rather than storing it on
     * the executor, keeps an executor shared by flows of different namespaces safe under
     * concurrent and nested execution (#320).</p>
     *
     * @param steps the named map of operation steps to execute (insertion order is preserved)
     * @param baseParameters the base parameters for template resolution
     * @param namespace the namespace of the unit that owns the steps; may be {@code null}
     * @return the result of the last executed call step (may be null) and the step context
     * @throws IllegalArgumentException if step execution fails
     */
    public StepExecutionResult executeSteps(Map<String, OperationStepSpec> steps,
            Map<String, Object> baseParameters, String namespace) {
        StepRun run = new StepRun(baseParameters);
        if (steps == null || steps.isEmpty()) {
            return new StepExecutionResult(null, run.stepContext(), run);
        }

        StepHandlerRegistry registry = capability != null
            ? capability.getStepHandlerRegistry() : null;

        // The steps compile to an execution tree, walked by the Interpreter: the same path every
        // flow and exposed operation takes, whatever its durability mode.
        Executions.runSteps(ExecutionTree.compile(steps, registry), run,
                nodeRunner(namespace, registry));
        return new StepExecutionResult(run.lastResult(), run.stepContext(), run);
    }

    /**
     * The runner of the steps of a unit, and of the tracks of its parallel steps: each guard is
     * bounded by the capability's {@code management.guards.evaluationLimit}.
     */
    NodeRunner nodeRunner(String namespace, StepHandlerRegistry registry) {
        long guardLimit = capability != null ? capability.getGuardEvaluationLimit()
                : GuardManagementSpec.DEFAULT_EVALUATION_LIMIT;
        return new NodeRunner() {
            @Override
            public Object run(StepNode node, StepRun current) {
                return runStep(node, current, namespace, registry);
            }

            @Override
            public long guardEvaluationLimit() {
                return guardLimit;
            }
        };
    }

    /**
     * Run one step of a sequence and record its output in {@code run}.
     *
     * @return the step's JSON output, or {@code null} when it has none
     */
    JsonNode runStep(StepNode node, StepRun run, String namespace, StepHandlerRegistry registry) {
        OperationStepSpec step = node.step();
        int stepIndex = node.index();
        Map<String, Object> runtimeParameters = run.runtimeParameters();
        StepExecutionContext stepContext = run.stepContext();

        if (node.kind() == StepNode.Kind.HANDLER) {
            TelemetryBootstrap telemetry = TelemetryBootstrap.get();
            Span stepSpan = telemetry.startStepCallSpan(
                    stepIndex, "handler:" + step.getName(), namespace);
            long handlerStartNanos = System.nanoTime();
            try (Scope stepScope = stepSpan.makeCurrent()) {
                // The handler sees the parameters the step it replaces would have received, its
                // own copy, so its 'with' values do not become parameters of later steps (#1149).
                Map<String, Object> handlerParameters = new HashMap<>(runtimeParameters);
                Map<String, Object> withValues =
                        resolveHandlerWith(step, handlerParameters, stepContext, namespace);
                JsonNode handlerResult = registry.executeHandler(
                        step.getName(), handlerParameters, stepContext, withValues);
                if (handlerResult != null) {
                    stepContext.storeStepOutput(step.getName(), handlerResult);
                    addStepOutputToParameters(
                            runtimeParameters, step.getName(), handlerResult);
                }
                return handlerResult;
            } catch (Exception e) {
                TelemetryBootstrap.recordError(stepSpan, e);
                throw e instanceof IllegalStateException
                        ? (IllegalStateException) e
                        : new IllegalStateException(
                                "Step handler failed for step: " + step.getName(), e);
            } finally {
                double handlerDurationSec =
                        (System.nanoTime() - handlerStartNanos) / 1_000_000_000.0;
                telemetry.getMetrics().recordStep(
                        "handler", namespace, handlerDurationSec);
                TelemetryBootstrap.endSpan(stepSpan);
            }
        }

        switch (step) {
            case OperationStepCallSpec callStep -> {
                TelemetryBootstrap telemetry = TelemetryBootstrap.get();
                Span stepSpan = telemetry
                        .startStepCallSpan(stepIndex, callStep.getCall(), namespace);
                long stepStartNanos = System.nanoTime();
                try (Scope stepScope = stepSpan.makeCurrent()) {
                    // The previous call step's result is replaced here and nothing reads it
                    // afterwards: its JSON output, if any, is already in the step context.
                    // A binary body was never read, so release it explicitly rather than
                    // leaving the upstream entity open. Harmless for an already-read body.
                    if (run.lastResult() != null) {
                        run.lastResult().release();
                        run.setLastResult(null);
                    }

                    ConsumedInvocation invocation =
                            executeCallStep(callStep, runtimeParameters, namespace);

                    if (invocation == null) {
                        throw new IllegalArgumentException("Invalid call format: "
                                + (callStep.getCall() != null ? callStep.getCall() : "null"));
                    }

                    ConsumedResult lastResult;
                    try {
                        lastResult = invocation.invoke();
                    } catch (StepFailedException e) {
                        // A step failed inside a called flow: fail this step too, naming
                        // the chain so the error says where the failure came from.
                        throw e.calledFrom(callStep.getName(), callStep.getCall());
                    } catch (FlowCallDepthExceededException | InputRequiredException
                            | InputDeclinedException e) {
                        // A called flow that pauses on its caller pauses this flow too, and a
                        // question its caller declined ends this flow as declined.
                        throw e;
                    } catch (StandardRequestHeaders.InvalidPreconditionException e) {
                        // Bad input raised inside a called flow stays bad input (#1001)
                        throw e;
                    } catch (IllegalArgumentException e) {
                        // A called flow prepares its own calls inside invoke(), so a missing or
                        // invalid argument there is the caller's bad input, as it is when this
                        // step calls the operation directly (#829). A consumed operation was
                        // prepared before invoke(): what it raises stays a server error.
                        if (invocation instanceof FlowInvocation) {
                            throw e;
                        }
                        throw new IllegalStateException(
                                "Error while handling a consumed call", e);
                    } catch (Exception e) {
                        // An adapter that ends the call with an exception, such as a consumed
                        // MCP tool reporting an error, may still say its outcome: a step with
                        // success criteria records it and reads them before failing. A called
                        // flow reports no outcome when it fails: the one in its cause chain is
                        // that of a step inside it, not of the flow.
                        String reported = invocation instanceof FlowInvocation ? null
                                : StepOutcomes.reportedBy(e);
                        List<String> criteria = callStep.getSuccessCriteria();
                        if (reported != null && criteria != null && !criteria.isEmpty()) {
                            StepOutcomes.put(runtimeParameters, callStep.getName(), reported);
                            if (StepGuard.anyHolds(callStep.getName(), criteria,
                                    Elicitation.parameters(run), capability != null
                                            ? capability.getGuardEvaluationLimit()
                                            : GuardManagementSpec.DEFAULT_EVALUATION_LIMIT)) {
                                // Accepted, as a non-2xx answer is: no output, no content
                                run.setLastResult(StepOutcomes.accepted());
                                return null;
                            }
                        }
                        throw new IllegalStateException(
                                "Error while handling a consumed call", e);
                    }
                    run.setLastResult(lastResult);
                    // The protocol-neutral outcome later guards and criteria read (#1168)
                    StepOutcomes.put(runtimeParameters, callStep.getName(),
                            StepOutcomes.of(lastResult));

                    List<String> criteria = callStep.getSuccessCriteria();
                    if (criteria == null || criteria.isEmpty()) {
                        // #739: a non-2xx response fails the whole sequence. Without this, the
                        // error body became the step output and later steps ran with it.
                        failIfUnsuccessful(callStep.getName(), lastResult);
                        return storeCallOutput(callStep, lastResult, run);
                    }
                    JsonNode stepOutput = lastResult.isSuccessful()
                            ? storeCallOutput(callStep, lastResult, run) : null;
                    if (!StepGuard.anyHolds(callStep.getName(), criteria,
                            Elicitation.parameters(run), capability != null
                                    ? capability.getGuardEvaluationLimit()
                                    : GuardManagementSpec.DEFAULT_EVALUATION_LIMIT)) {
                        failIfUnsuccessful(callStep.getName(), lastResult);
                        throw new StepFailedException(callStep.getName(), lastResult.status(),
                                "Step '" + callStep.getName() + "' succeeded, but its result"
                                        + " meets none of its success criteria",
                                null, null);
                    }
                    if (!lastResult.isSuccessful()) {
                        // Accepted by a criterion, such as a 'not-found': the step succeeded
                        // with no output. Its unread body is neither passed through nor
                        // journaled, and the run keeps a success with no content.
                        lastResult.release();
                        run.setLastResult(StepOutcomes.accepted());
                    }
                    return stepOutput;
                } catch (Exception e) {
                    TelemetryBootstrap.recordError(stepSpan, e);
                    throw e;
                } finally {
                    double stepDurationSec =
                            (System.nanoTime() - stepStartNanos) / 1_000_000_000.0;
                    telemetry.getMetrics().recordStep(
                            "call", namespace, stepDurationSec);
                    TelemetryBootstrap.endSpan(stepSpan);
                }
            }
            case OperationStepLookupSpec lookupStep -> {
                TelemetryBootstrap lookupTelemetry = TelemetryBootstrap.get();
                Span stepSpan = lookupTelemetry
                        .startStepLookupSpan(stepIndex, lookupStep.getMatch());
                long lookupStartNanos = System.nanoTime();
                try (Scope stepScope = stepSpan.makeCurrent()) {
                    JsonNode indexData = stepContext.getStepOutput(lookupStep.getIndex());

                    if (indexData == null) {
                        throw new IllegalArgumentException(
                                "Lookup step references non-existent step: "
                                        + lookupStep.getIndex());
                    }

                    String resolvedLookupValue = Resolver.resolveMustacheTemplate(
                            lookupStep.getLookupValue(), runtimeParameters);

                    // Resolve lookup value from step context (JsonPath) when applicable
                    JsonNode lookupValueNode = resolveJsonPathFromStepContext(
                            lookupStep.getLookupValue(), stepContext);

                    JsonNode lookupResult;
                    if (lookupValueNode != null && lookupValueNode.isArray()) {
                        // Multi-value lookup: collect results into an array
                        ArrayNode resultArray = mapper.createArrayNode();
                        for (JsonNode item : lookupValueNode) {
                            JsonNode match = LookupExecutor.executeLookup(indexData,
                                    lookupStep.getMatch(), item.asString(),
                                    lookupStep.getOutputParameters());
                            if (match != null) {
                                resultArray.add(match);
                            }
                        }
                        lookupResult = resultArray.isEmpty() ? null : resultArray;
                    } else if (lookupValueNode != null) {
                        lookupResult = LookupExecutor.executeLookup(indexData,
                                lookupStep.getMatch(), lookupValueNode.asString(),
                                lookupStep.getOutputParameters());
                    } else {
                        lookupResult = LookupExecutor.executeLookup(indexData,
                                lookupStep.getMatch(), resolvedLookupValue,
                                lookupStep.getOutputParameters());
                    }

                    if (lookupResult != null) {
                        stepContext.storeStepOutput(lookupStep.getName(), lookupResult);
                    }
                    return lookupResult;
                } catch (Exception e) {
                    TelemetryBootstrap.recordError(stepSpan, e);
                    throw e;
                } finally {
                    double lookupDurationSec =
                            (System.nanoTime() - lookupStartNanos) / 1_000_000_000.0;
                    lookupTelemetry.getMetrics().recordStep(
                            "lookup", namespace, lookupDurationSec);
                    TelemetryBootstrap.endSpan(stepSpan);
                }
            }
            case OperationStepScriptSpec scriptStep -> {
                ScriptStepExecutor.requireScriptingPermitted(
                        scriptStep.getName(), scriptingSpec);
                TelemetryBootstrap scriptTelemetry = TelemetryBootstrap.get();
                String effectiveScriptLanguage = scriptStep.getLanguage();
                if ((effectiveScriptLanguage == null
                        || effectiveScriptLanguage.isBlank())
                        && scriptingSpec != null) {
                    effectiveScriptLanguage = scriptingSpec.getDefaultLanguage();
                }
                Span stepSpan = scriptTelemetry.startStepScriptSpan(
                        stepIndex, scriptStep.getFile(),
                        effectiveScriptLanguage == null
                                || effectiveScriptLanguage.isBlank()
                                        ? "unknown"
                                        : effectiveScriptLanguage);
                long scriptStartNanos = System.nanoTime();
                try (Scope stepScope = stepSpan.makeCurrent()) {
                    JsonNode scriptResult = getScriptExecutor().execute(
                            scriptStep, runtimeParameters, stepContext);
                    if (scriptResult != null) {
                        stepContext.storeStepOutput(scriptStep.getName(), scriptResult);
                        addStepOutputToParameters(
                                runtimeParameters, scriptStep.getName(), scriptResult);
                    }
                    return scriptResult;
                } catch (Exception e) {
                    TelemetryBootstrap.recordError(stepSpan, e);
                    throw e;
                } finally {
                    double scriptDurationSec =
                            (System.nanoTime() - scriptStartNanos) / 1_000_000_000.0;
                    scriptTelemetry.getMetrics().recordStep(
                            "script", namespace, scriptDurationSec);
                    TelemetryBootstrap.endSpan(stepSpan);
                }
            }
            case OperationStepElicitSpec elicitStep -> {
                if (elicitStep.isUrlMode()) {
                    return applyUrlAnswer(elicitStep, run.answer(node.path()), node, run,
                            namespace);
                }
                return applyAnswer(elicitStep, run.answer(node.path()), run);
            }
            case OperationStepChoiceSpec choiceStep -> {
                // The path runs its steps through this same method.
                return ChoiceRunner.run(choiceStep, stepIndex, run, registry,
                        nodeRunner(namespace, registry));
            }
            case OperationStepForEachSpec forEachStep -> {
                // Each item runs its steps through this same method, in order.
                return ForEachRunner.run(forEachStep, stepIndex, run, registry,
                        nodeRunner(namespace, registry));
            }
            case OperationStepParallelSpec parallelStep -> {
                // Each track runs its steps through this same method, on a thread of its own.
                return ParallelTracks.run(parallelStep, stepIndex, run, registry,
                        nodeRunner(namespace, registry));
            }
            case OperationStepSampleSpec sampleStep -> {
                // The client's completion, checked; only the members of its shape are kept.
                return storeOutput(sampleStep.getName(),
                        ClientRequests.sampleOutput(sampleStep, run.answer(node.path())), run);
            }
            case OperationStepRootsSpec rootsStep -> {
                return storeOutput(rootsStep.getName(),
                        ClientRequests.rootsOutput(rootsStep, run.answer(node.path())), run);
            }
            default -> {
                // Ignore unsupported step types
                return null;
            }
        }
    }

    /**
     * Apply the caller's answer to an {@code elicit} step: an accepted answer's {@code content}
     * becomes the step output; a declined or cancelled one fails the step.
     */
    JsonNode applyAnswer(OperationStepElicitSpec step, Object answer, StepRun run) {
        JsonNode result = requireAccepted(step, answer);
        JsonNode content = result.path("content").isObject() ? result.get("content")
                : mapper.createObjectNode();
        return storeAnswer(step, content, run);
    }

    /**
     * Apply the caller's answer to a URL mode {@code elicit} step. The caller's {@code accept}
     * only means consent: the step's {@code check} runs, with the question's
     * {@code elicitation.id}, and the step is done when the check's output has a value for every
     * declared output parameter, which then make up the step output. A declined or cancelled
     * answer fails the step, as in form mode.
     *
     * @throws InteractionPendingException when the check says the interaction is not done yet:
     *         the caller is asked again, with the same URL
     */
    JsonNode applyUrlAnswer(OperationStepElicitSpec step, Object answer, StepNode node,
            StepRun run, String namespace) {
        requireAccepted(step, answer);
        JsonNode finished = Elicitation.finishedOutput(node);
        if (finished != null) {
            // Found done by an earlier round: restored, never decided again.
            return storeAnswer(step, finished, run);
        }
        OperationStepCallSpec check = step.getCheck();
        if (check == null || check.getCall() == null) {
            throw new IllegalStateException(
                    "Step '" + step.getName() + "': a URL mode elicit step needs a check");
        }
        if (step.getOutputParameters() == null || step.getOutputParameters().isEmpty()) {
            throw new IllegalStateException("Step '" + step.getName()
                    + "': a URL mode elicit step needs outputParameters");
        }
        TelemetryBootstrap telemetry = TelemetryBootstrap.get();
        Span span = telemetry.startStepCallSpan(node.index(), check.getCall(), namespace);
        long startNanos = System.nanoTime();
        try (Scope scope = span.makeCurrent()) {
            JsonNode output = checkOutput(step, check,
                    Elicitation.checkParameters(node, run), namespace);
            ObjectNode content = mapper.createObjectNode();
            List<String> missing = new java.util.ArrayList<>();
            for (String name : step.getOutputParameters().keySet()) {
                JsonNode value = output != null && output.isObject() ? output.get(name) : null;
                if (value == null || value.isNull()) {
                    missing.add(name);
                } else {
                    content.set(name, value);
                }
            }
            if (!missing.isEmpty()) {
                throw new InteractionPendingException("Step '" + step.getName()
                        + "': the check has no value yet for " + String.join(", ", missing));
            }
            Elicitation.recordFinished(node, run, content);
            return storeAnswer(step, content, run);
        } catch (InteractionPendingException e) {
            throw e;
        } catch (RuntimeException e) {
            TelemetryBootstrap.recordError(span, e);
            throw e;
        } finally {
            telemetry.getMetrics().recordStep("call", namespace,
                    (System.nanoTime() - startNanos) / 1_000_000_000.0);
            TelemetryBootstrap.endSpan(span);
        }
    }

    /**
     * Runs a URL mode step's check and returns its JSON output, or {@code null} when it has
     * none. A check that fails fails the step; one that asks its caller for input is refused.
     */
    private JsonNode checkOutput(OperationStepElicitSpec step, OperationStepCallSpec check,
            Map<String, Object> parameters, String namespace) {
        ConsumedInvocation invocation = executeCallStep(check, parameters, namespace);
        if (invocation == null) {
            throw new IllegalArgumentException("Invalid call format: " + check.getCall());
        }
        ConsumedResult result;
        try {
            result = invocation.invoke();
        } catch (StepFailedException e) {
            throw e.calledFrom(step.getName(), check.getCall());
        } catch (InputRequiredException | InputDeclinedException e) {
            throw new IllegalStateException("Step '" + step.getName() + "': its check "
                    + check.getCall() + " asks its caller for input, which a check must not do");
        } catch (FlowCallDepthExceededException
                | StandardRequestHeaders.InvalidPreconditionException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Error while handling a consumed call", e);
        }
        try {
            failIfUnsuccessful(step.getName(), result);
            if (!result.hasBody() || result.operation().isBinary()) {
                return null;
            }
            JsonNode raw = stepDocument(result);
            return raw != null ? resolveStepOutput(result.operation(), raw) : null;
        } catch (JacksonException | IOException e) {
            throw new IllegalStateException("Step '" + step.getName() + "': the output of its "
                    + "check " + check.getCall() + " is not JSON", e);
        } finally {
            result.release();
        }
    }

    /**
     * Fails the step unless the caller accepted it.
     *
     * @return the answer as a tree
     */
    private JsonNode requireAccepted(OperationStepElicitSpec step, Object answer) {
        JsonNode result = answer instanceof JsonNode node ? node : mapper.valueToTree(answer);
        String action = result != null ? result.path("action").asString("") : "";
        if (!"accept".equals(action)) {
            throw new InputDeclinedException("Step '" + step.getName()
                    + "': the caller did not accept the request (" + (action.isEmpty()
                            ? "no answer" : action) + ")");
        }
        return result;
    }

    private JsonNode storeAnswer(OperationStepElicitSpec step, JsonNode content, StepRun run) {
        return storeOutput(step.getName(), content, run);
    }

    /** Records the output of a step that asked its caller, under the step's name. */
    private JsonNode storeOutput(String name, JsonNode content, StepRun run) {
        run.stepContext().storeStepOutput(name, content);
        addStepOutputToParameters(run.runtimeParameters(), name, content);
        return content;
    }

    /**
     * Merges 'with' parameters into a target map, resolving values against the current state of
     * the target map. Handles two value syntaxes:
     * <ul>
     *   <li>Mustache template — resolved by {@link Resolver#resolveValue}: a whole-value
     *       placeholder ({@code {{paramName}}}) passes the value with its type.</li>
     *   <li>Namespace-qualified reference ({@code namespace.paramName}) — resolved by looking up
     *       {@code paramName} in the target map when a matching namespace prefix is provided.</li>
     * </ul>
     * When the value is absent, the key is removed from the target, so 'with' keeps precedence
     * over a value of the same name already there (for example a caller argument).
     *
     * @param with      the 'with' map from a spec; may be null (no-op)
     * @param target    the map to merge into; resolution uses its current state
     * @param namespace the expose namespace used to detect qualified references (e.g.
     *                  {@code "shipyard-api"}); may be null to skip namespace resolution
     */
    public static void mergeWithParameters(Map<String, Object> with, Map<String, Object> target,
            String namespace) {
        if (with == null) {
            return;
        }
        for (Map.Entry<String, Object> entry : with.entrySet()) {
            Object rawValue = entry.getValue();
            if (rawValue instanceof String rawStringValue) {
                if (namespace != null && rawStringValue.startsWith(namespace + ".")) {
                    String paramName = rawStringValue.substring(namespace.length() + 1);
                    Object value = target.get(paramName);
                    // An alias of the caller root would let {{alias}} send it whole (#998)
                    Resolver.requireNoCallerRoot(value);
                    putOrRemove(target, entry.getKey(), value);
                } else {
                    putOrRemove(target, entry.getKey(),
                            Resolver.resolveValue(rawStringValue, target));
                }
            } else {
                target.put(entry.getKey(), rawValue);
            }
        }
    }

    /**
     * Resolves the {@code with} block of a step replaced by a handler, as the step itself would
     * have: a call step's as for its request, a script step's as for its bindings, which also hold
     * the outputs of earlier steps, lookups included. The resolved values are also written into
     * {@code parameters}, the handler's copy of the step parameters.
     *
     * @param stepContext the outputs of earlier steps; may be null
     * @return the resolved values by {@code with} key, or {@code null} when the step has no
     *         {@code with} block; a call step's key whose value is absent is left out
     */
    static Map<String, Object> resolveHandlerWith(OperationStepSpec step,
            Map<String, Object> parameters, StepExecutionContext stepContext, String namespace) {
        Map<String, Object> with;
        if (step instanceof OperationStepCallSpec callSpec) {
            with = callSpec.getWith();
            mergeWithParameters(with, parameters, namespace);
        } else if (step instanceof OperationStepScriptSpec scriptSpec) {
            with = scriptSpec.getWith();
            if (with != null) {
                Map<String, Object> bindings = new LinkedHashMap<>(parameters);
                ScriptStepExecutor.putStepOutputs(bindings, stepContext);
                ScriptStepExecutor.applyWith(with, bindings);
                for (String key : with.keySet()) {
                    parameters.put(key, bindings.get(key));
                }
            }
        } else {
            return null;
        }
        if (with == null) {
            return null;
        }
        Map<String, Object> resolved = new LinkedHashMap<>();
        for (String key : with.keySet()) {
            if (parameters.containsKey(key)) {
                resolved.put(key, parameters.get(key));
            }
        }
        return resolved;
    }

    private static void putOrRemove(Map<String, Object> target, String key, Object value) {
        if (value != null) {
            target.put(key, value);
        } else {
            target.remove(key);
        }
    }

    /**
     * Execute a single call step.
     */
    private ConsumedInvocation executeCallStep(OperationStepCallSpec callStep,
            Map<String, Object> baseParameters, String namespace) {
        // Merge step-level 'with' parameters with base parameters
        Map<String, Object> stepParams = new HashMap<>(baseParameters);

        mergeWithParameters(callStep.getWith(), stepParams, namespace);

        QualifiedName target = QualifiedName.parse(callStep.getCall());
        if (target == null) {
            return null;
        }
        try {
            return findClientRequestFor(target.namespace(), target.name(), stepParams);
        } catch (StandardRequestHeaders.InvalidPreconditionException e) {
            // Kept as is, so a step calling a flow whose own call step raised it can still tell
            // bad input (400) from a server error (#1001)
            throw e;
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "Error resolving request parameters: " + e.getMessage(), e);
        }
    }

    /** @return the body of a call step's result as a tree, or {@code null} when it has none */
    private JsonNode stepDocument(ConsumedResult result) throws IOException {
        if (result.nativeDocument()) {
            return result.document();
        }
        String responseText = result.text();
        return responseText != null ? mapper.readTree(responseText) : null;
    }

    /**
     * Expose each step JSON output under the step name so downstream templates can reference
     * fields with syntax like {{step-name.field}}.
     */
    public void addStepOutputToParameters(Map<String, Object> runtimeParameters, String stepName,
            JsonNode stepOutput) {
        if (runtimeParameters == null || stepName == null || stepOutput == null) {
            return;
        }

        Object converted = mapper.convertValue(stepOutput, Object.class);
        runtimeParameters.put(stepName, converted);
    }

    /**
     * Resolve the output visible to subsequent steps.
     *
     * When consumed operation output parameters are defined, expose the projected object so
     * templates can reference declared names like {{step-name.userid}}.
     */
    public JsonNode resolveStepOutput(ConsumedOperationView operation, JsonNode rawOutput) {
        if (rawOutput == null) {
            return NullNode.instance;
        }

        List<OutputParameterSpec> outputParameters =
                operation != null ? operation.outputParameters() : null;
        if (outputParameters == null || outputParameters.isEmpty()) {
            return rawOutput;
        }

        // When the raw output is an array, augment each element with projected fields
        // instead of applying the mapping to the array root (which would collapse it).
        // One budget for the whole projection: later steps convert it whole into the run's
        // parameters, and each mapping places a copy of what it selects
        MappedOutputSize.Budget budget =
                MappedOutputSize.budget("The projected output of the step", rawOutput);
        if (rawOutput.isArray()) {
            ArrayNode resultArray = mapper.createArrayNode();
            for (JsonNode element : rawOutput) {
                budget.charge(element);
                ObjectNode augmented =
                        element.isObject() ? ((ObjectNode) element).deepCopy()
                                : mapper.createObjectNode();
                for (OutputParameterSpec outputParameter : outputParameters) {
                    if (outputParameter.getName() != null
                            && !outputParameter.getName().isBlank()) {
                        JsonNode mapped = Resolver.resolveChargedOutputMappings(outputParameter,
                                element, mapper, budget);
                        if (mapped != null) {
                            augmented.set(outputParameter.getName(), mapped);
                        }
                    }
                }
                resultArray.add(augmented);
            }
            return resultArray;
        }

        ObjectNode projected = mapper.createObjectNode();
        JsonNode unnamed = null;

        for (OutputParameterSpec outputParameter : outputParameters) {
            JsonNode mapped =
                    Resolver.resolveChargedOutputMappings(outputParameter, rawOutput, mapper,
                            budget);

            if (mapped == null) {
                mapped = NullNode.instance;
            }

            if (outputParameter.getName() != null && !outputParameter.getName().isBlank()) {
                projected.set(outputParameter.getName(), mapped);
            } else if (unnamed == null) {
                unnamed = mapped;
            }
        }

        if (!projected.isEmpty()) {
            return projected;
        }

        return unnamed != null ? unnamed : rawOutput;
    }

    /**
     * Apply the consumed operation's own {@code outputParameters} to the result of a direct
     * {@code call:}, with the same mapping a step gets ({@link #resolveStepOutput}) (#1321).
     *
     * <p>An exposure calls this only when it declares no {@code outputParameters} of its own:
     * those win. Nothing is mapped, so the caller returns the raw document as before, when the
     * operation declares no {@code outputParameters}, when the call failed (an error body is not
     * the document the operation describes), when there is no body, when the body is binary, or
     * when it cannot be read as a document, or when its root is an array with an element that is
     * not an object (the projection adds fields to each element, and a scalar cannot take them).</p>
     *
     * @param result the consumed result of the direct call (may be {@code null})
     * @return the mapped JSON text, or {@code null} when nothing was mapped
     */
    public String mapOperationOutput(ConsumedResult result) {
        if (result == null || !result.isSuccessful() || !result.hasBody()) {
            return null;
        }
        ConsumedOperationView operation = result.operation();
        if (operation == null || operation.isBinary() || operation.outputParameters() == null
                || operation.outputParameters().isEmpty()) {
            return null;
        }
        try {
            // document() rather than the step's text parse: it is the same tree for JSON and
            // native results, and it also honours the operation's outputRawFormat
            JsonNode rawOutput = result.document();
            if (rawOutput == null || rawOutput.isMissingNode()) {
                return null;
            }
            if (hasScalarElement(rawOutput)) {
                // A projection adds the named fields to each element: a scalar element has none
                // to add them to, so the array goes out as it came rather than as empty objects
                return null;
            }
            JsonNode mapped = resolveStepOutput(operation, rawOutput);
            return mapped == rawOutput ? null : mapper.writeValueAsString(mapped);
        } catch (JacksonException | IOException e) {
            logger.debug("Output of operation '" + operation.name()
                    + "' is not a document; returning it unmapped", e);
            return null;
        }
    }

    private static boolean hasScalarElement(JsonNode rawOutput) {
        if (!rawOutput.isArray()) {
            return false;
        }
        for (JsonNode element : rawOutput) {
            if (!element.isObject()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Prepare an invocation for a call specification ({@code namespace.operation}).
     *
     * @return the prepared invocation, or {@code null} when the call is absent, malformed, or
     *         names a namespace that no consumed adapter declares
     * @throws IllegalArgumentException when the namespace exists but declares no such operation,
     *         or when templates cannot be resolved
     */
    public ConsumedInvocation findClientRequestFor(ServerCallSpec call,
            Map<String, Object> requestParams) {
        return findClientRequestFor(call, requestParams, exposeNamespace);
    }

    /**
     * Prepare an invocation for a call specification on behalf of the given namespace.
     *
     * @param call          the call specification
     * @param requestParams the resolved request parameters
     * @param namespace     the namespace used to resolve {@code namespace.param} references in
     *                      {@code with:}; may be {@code null}
     * @return the prepared invocation, or {@code null} when the call is absent, malformed, or
     *         names a namespace that neither a consumed adapter nor an aggregate declares
     */
    public ConsumedInvocation findClientRequestFor(ServerCallSpec call,
            Map<String, Object> requestParams, String namespace) {

        if (call == null) {
            return null;
        }

        Map<String, Object> merged = new HashMap<>();

        if (requestParams != null) {
            merged.putAll(requestParams);
        }

        mergeWithParameters(call.getWith(), merged, namespace);

        QualifiedName target = QualifiedName.parse(call.getOperation());
        if (target == null) {
            return null;
        }
        return findClientRequestFor(target.namespace(), target.name(), merged);
    }

    /**
     * Prepare an invocation for a consumed operation, whatever the protocol of its adapter.
     *
     * <p>The adapter is matched on namespace only; protocol-specific request building happens in
     * {@link ClientAdapter#prepare(String, Map)}.</p>
     *
     * <p>When no consumed adapter declares {@code clientNamespace}, the name is looked up among
     * aggregate flows, so a call can target another flow ({@code call: payments.charge}). The
     * capability rejects a namespace used by both a consumed adapter and an aggregate at load
     * time, so at most one of the two can match and the order is not a precedence rule.</p>
     *
     * @return the prepared invocation, or {@code null} when neither a consumed adapter nor an
     *         aggregate declares {@code clientNamespace}
     * @throws IllegalArgumentException when the namespace exists but declares no such operation
     *         or flow (normally rejected at load time by {@code ConsumedReferenceValidator} and
     *         {@code FlowCallValidator}), or when templates cannot be resolved
     */
    public ConsumedInvocation findClientRequestFor(String clientNamespace, String clientOpName,
            Map<String, Object> parameters) {
        if (capability == null) {
            return null;
        }

        if (capability.getClientAdapters() != null) {
            for (ClientAdapter adapter : capability.getClientAdapters()) {
                if (clientNamespace != null && clientNamespace.equals(adapter.getNamespace())) {
                    ConsumedInvocation invocation = adapter.prepare(clientOpName, parameters);
                    if (invocation == null) {
                        throw new IllegalArgumentException("Consumed namespace '"
                                + clientNamespace + "' has no operation '" + clientOpName + "'");
                    }
                    return invocation;
                }
            }
        }

        if (capability.hasAggregate(clientNamespace)) {
            AggregateFlow flow = capability.findFlow(clientNamespace, clientOpName);
            if (flow == null) {
                throw new IllegalArgumentException("Aggregate namespace '" + clientNamespace
                        + "' has no flow '" + clientOpName + "'");
            }
            return new FlowInvocation(flow, parameters);
        }

        return null;
    }

    /**
     * Execute either a simple call or a sequence of steps, returning the last result.
     *
     * <p>When {@code call} is non-null the matching client adapter is located, the invocation is
     * prepared and {@link ConsumedInvocation#invoke()} is called. When {@code steps} is non-empty the
     * full step-orchestration path runs instead. Throws {@link IllegalArgumentException} when the
     * call reference cannot be resolved or neither {@code call} nor {@code steps} is defined.</p>
     *
     * @param call        the simple call spec, or {@code null}
     * @param steps       the step list, or {@code null}/empty
     * @param parameters  resolved parameters available for template substitution
     * @param entityLabel human-readable label used in error messages (e.g. {@code "Tool 'my-tool'"})
     * @return the result of the call, or of the last call step (may be {@code null} in steps mode)
     * @throws IllegalArgumentException when the call reference is invalid or neither mode is
     *         defined
     * @throws Exception when the underlying consumed call fails
     */
    public ConsumedResult execute(ServerCallSpec call, Map<String, OperationStepSpec> steps,
            Map<String, Object> parameters, String entityLabel) throws Exception {
        return execute(call, steps, parameters, entityLabel, exposeNamespace);
    }

    /**
     * Execute either a simple call or a sequence of steps on behalf of the given namespace.
     *
     * @see #execute(ServerCallSpec, Map, Map, String)
     * @param namespace the namespace used to resolve {@code namespace.param} references in
     *                  {@code with:}; may be {@code null}
     */
    public ConsumedResult execute(ServerCallSpec call, Map<String, OperationStepSpec> steps,
            Map<String, Object> parameters, String entityLabel, String namespace)
            throws Exception {
        if (call != null) {
            ConsumedInvocation found = findClientRequestFor(call, parameters, namespace);
            if (found == null) {
                throw new IllegalArgumentException(
                        "Invalid call for " + entityLabel + ": " + call.getOperation());
            }
            return Executions.invoke(found);
        } else if (steps != null && !steps.isEmpty()) {
            return executeSteps(steps, parameters, namespace).lastResult;
        } else {
            throw new IllegalArgumentException(
                    entityLabel + " has neither call nor steps defined");
        }
    }

    /**
     * Resolve step output mappings into a composite JSON object.
     *
     * <p>Each mapping references a step output via a {@code $.<step-name>.<field-path>}
     * expression. The resolved values are assembled into a single JSON object keyed by
     * {@code target}.</p>
     *
     * @param mappings    the list of step output mappings to apply
     * @param stepContext the execution context containing step outputs
     * @return the composite JSON string, or {@code null} when no mapping resolved
     */
    public String resolveStepMappings(List<StepOutputMappingSpec> mappings,
            StepExecutionContext stepContext) throws IOException {
        return resolveStepMappings(mappings, null, stepContext);
    }

    /**
     * Resolve step output mappings into a composite JSON object shaped by the declared
     * orchestrated {@code outputParameters}.
     *
     * <p>Values are first assembled from {@code mappings} exactly as
     * {@link #resolveStepMappings(List, StepExecutionContext)} does; the result is then shaped by
     * {@link Resolver#shapeStepOutput}: every declared parameter is present ({@code null} when
     * unresolved), nested objects and array items follow their declarations, and leaf values are
     * coerced to their declared type. This is what makes the advertised MCP {@code outputSchema}
     * of an orchestrated tool hold.</p>
     *
     * <p>When no mapping resolves (the steps that produce them were skipped by their guard, or
     * found nothing), the answer is still that shape, with every declared parameter
     * {@code null}, as long as a named output parameter is declared: the unit advertises that
     * shape (an MCP {@code outputSchema}, a REST response), so it is a normal result, not the
     * fallback to the last result that ran.</p>
     *
     * @param mappings         the list of step output mappings to apply
     * @param outputParameters the declared orchestrated output parameters (may be {@code null})
     * @param stepContext      the execution context containing step outputs
     * @return the composite JSON string, or {@code null} when no mapping resolved and no named
     *         output parameter is declared
     */
    public String resolveStepMappings(List<StepOutputMappingSpec> mappings,
            List<OutputParameterSpec> outputParameters, StepExecutionContext stepContext)
            throws IOException {
        if (mappings == null || mappings.isEmpty() || stepContext == null) {
            return null;
        }

        ObjectNode result = mapper.createObjectNode();
        // Each entry is charged as it is placed, before the next one is resolved: entries
        // (paths times uses of mapping sets) can place one value, or copies of it, under many
        // targets, and shaping then copies the result and serializing writes it out
        MappedOutputSize.Budget budget =
                MappedOutputSize.budget("The result of the step mappings");

        try {
            for (StepOutputMappingSpec mapping : mappings) {
                budget.read(stepOutputRead(mapping.getValue(), stepContext));
                JsonNode resolved =
                        resolveJsonPathFromStepContext(mapping.getValue(), stepContext);
                if (resolved != null) {
                    String target = mapping.getTarget();
                    budget.charge((target == null ? 0 : target.length()) + 4L);
                    budget.charge(resolved);
                    setNestedField(result, target, resolved);
                }
            }
        } catch (MappedOutputSize.TooLargeException e) {
            throw e.getCause();
        }

        if (result.isEmpty() && !declaresNamedOutput(outputParameters)) {
            return null;
        }

        return mapper.writeValueAsString(
                Resolver.shapeStepOutput(outputParameters, result, mapper));
    }

    private static boolean declaresNamedOutput(List<OutputParameterSpec> outputParameters) {
        return outputParameters != null && outputParameters.stream()
                .anyMatch(param -> param != null && param.getName() != null);
    }

    /**
     * Set a potentially nested field on an ObjectNode using dot-notation.
     *
     * <p>For example, {@code "route.from"} creates {@code {"route":{"from": value}}}.</p>
     */
    private void setNestedField(ObjectNode root, String path, JsonNode value) {
        if (path == null || path.isEmpty()) {
            return;
        }

        int dotIndex = path.indexOf('.');
        if (dotIndex == -1) {
            root.set(path, value);
            return;
        }

        String head = path.substring(0, dotIndex);
        String tail = path.substring(dotIndex + 1);

        JsonNode existing = root.get(head);
        ObjectNode child;
        if (existing != null && existing.isObject()) {
            child = (ObjectNode) existing;
        } else {
            child = mapper.createObjectNode();
            root.set(head, child);
        }

        setNestedField(child, tail, value);
    }

    /**
     * Resolve a {@code $.<step-name><json-path>} expression against the step context.
     *
     * <p>The step name ends at the first {@code .} or {@code [}; the remainder is evaluated as
     * JSONPath against that step's output with {@link Converter#jsonPathFind}, the engine behind
     * {@code outputParameters[].mapping}, so array indexing, slices, wildcards and filters
     * work (e.g. {@code $.list-records.records[0].id}). As with that engine, a wildcard or filter
     * that matches nothing yields an empty array.</p>
     *
     * @param value       the path expression (e.g. {@code "$.get-ship.imo_number"})
     * @param stepContext the execution context containing step outputs
     * @return the resolved {@link JsonNode} (a {@link NullNode} for an explicit JSON
     *         {@code null}), or {@code null} when the path cannot be resolved
     */
    JsonNode resolveJsonPathFromStepContext(String value, StepExecutionContext stepContext) {
        if (value == null || !value.startsWith("$.") || stepContext == null) {
            return null;
        }

        String path = value.substring(2);
        int stepNameEnd = stepNameEnd(path);

        JsonNode stepOutput = stepContext.getStepOutput(path.substring(0, stepNameEnd));
        if (stepOutput == null) {
            return null;
        }

        JsonNode resolved = Converter.jsonPathFind(stepOutput, "$" + path.substring(stepNameEnd));
        if (resolved == null) {
            return NullNode.instance;
        }
        return resolved.isMissingNode() ? null : resolved;
    }

    /**
     * Read a JSONPath {@code mapping} as a declared REST response reads it (#1546): in an
     * operation with steps, {@code $.<step-name>...} against the step outputs, as
     * {@code mappings} do; otherwise against {@code document}, as an operation's
     * {@code outputParameters} mapping does.
     *
     * @param mapping the JSONPath
     * @param document the document read without steps (may be {@code null})
     * @param stepContext the step outputs, or {@code null} without steps
     * @return the value found, or {@code null} when the path finds nothing
     */
    public JsonNode readMapping(String mapping, JsonNode document,
            StepExecutionContext stepContext) {
        if (stepContext != null) {
            return resolveJsonPathFromStepContext(mapping, stepContext);
        }
        if (document == null || mapping == null) {
            return null;
        }
        JsonNode found = Converter.jsonPathFind(document, mapping);
        return found == null || found.isMissingNode() ? null : found;
    }

    /** The end of the step name at the start of {@code path} (a value without its {@code $.}). */
    private static int stepNameEnd(String path) {
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c == '.' || c == '[') {
                return i;
            }
        }
        return path.length();
    }

    /**
     * The step output a {@code $.<step-name>...} value reads, or {@code null} when it reads none.
     */
    private static JsonNode stepOutputRead(String value, StepExecutionContext stepContext) {
        if (value == null || !value.startsWith("$.")) {
            return null;
        }
        String path = value.substring(2);
        return stepContext.getStepOutput(path.substring(0, stepNameEnd(path)));
    }

    /**
     * Apply output parameter mappings to a JSON response string.
     *
     * <p>Parses {@code responseText} as JSON and evaluates each {@link OutputParameterSpec} in
     * order, returning the first non-null mapped value serialised back to JSON. Returns
     * {@code "null"} when no mapping finds anything in the document (#1547), and {@code null}
     * when there is no body or no mapping (callers then fall back to the raw response).</p>
     *
     * @param responseText     the raw HTTP response body
     * @param outputParameters the list of output parameter specs to try
     * @return the first mapped JSON string, {@code "null"} if no mapping found anything, or
     *         {@code null} when there is no body or no mapping
     */
    public String applyOutputMappings(String responseText,
            List<OutputParameterSpec> outputParameters) throws IOException {
        return applyOutputMappings(responseText, outputParameters, null, null);
    }

    /**
     * Apply output parameter mappings, converting the response from the declared format first.
     *
     * <p>When {@code outputRawFormat} is non-null (e.g. {@code "xml"}), the response text
     * is converted to a JSON tree via {@link Converter#convertToJson(String, String, String)}
     * before mappings are applied. When {@code null}, the text is parsed as JSON directly.</p>
     *
     * @param responseText     the raw HTTP response body
     * @param outputParameters the list of output parameter specs to try
     * @param outputRawFormat  the declared format (may be {@code null} for JSON)
     * @param outputSchema     the declared schema (used by HTML/Markdown selectors)
     * @return the first mapped JSON string, {@code "null"} if no mapping found anything, or
     *         {@code null} when there is no body or no mapping
     */
    public String applyOutputMappings(String responseText,
            List<OutputParameterSpec> outputParameters,
            String outputRawFormat, String outputSchema) throws IOException {
        if (responseText == null || responseText.isEmpty()) {
            return null;
        }
        if (outputParameters == null || outputParameters.isEmpty()) {
            return null;
        }
        JsonNode root = Converter.convertToJson(outputRawFormat, outputSchema, responseText);
        return firstMapped(root, outputParameters, null);
    }

    /**
     * Apply output parameter mappings to the body of a consumed result.
     *
     * <p>The body is obtained as a JSON tree from {@link ConsumedResult#document()}, so each
     * adapter controls the conversion: the HTTP adapter applies the operation's
     * {@code outputRawFormat}; adapters whose native result is already JSON skip parsing.</p>
     *
     * @param result           the consumed result (may be {@code null})
     * @param outputParameters the list of output parameter specs to try
     * @return the first mapped JSON string, {@code "null"} if no mapping found anything in the
     *         document (#1547), or {@code null} when there is no document or no mapping
     */
    public String mapResult(ConsumedResult result,
            List<OutputParameterSpec> outputParameters) throws IOException {
        return mapResult(result, outputParameters, null);
    }

    /**
     * Same as {@link #mapResult(ConsumedResult, List)}, with the caller's inputs, which the
     * {@code {{name}}} placeholders in the filters of a mapping read (#1104).
     *
     * @param parameters the caller's inputs (may be {@code null})
     * @throws OutputSelectionException when a {@code select: single} mapping matches no element,
     *         or several
     */
    public String mapResult(ConsumedResult result, List<OutputParameterSpec> outputParameters,
            Map<String, Object> parameters) throws IOException {
        if (result == null || outputParameters == null || outputParameters.isEmpty()) {
            return null;
        }
        JsonNode root = result.document();
        if (root == null || root.isMissingNode()) {
            return null;
        }
        return firstMapped(root, outputParameters, parameters);
    }

    private String firstMapped(JsonNode root, List<OutputParameterSpec> outputParameters,
            Map<String, Object> parameters) throws IOException {
        if (root == null || root.isMissingNode()) {
            return null;
        }
        boolean declared = false;
        for (OutputParameterSpec outputParam : outputParameters) {
            declared |= declaresMapping(outputParam);
            JsonNode mapped;
            try {
                // Charged as each value is placed, so it fails before the result grows past
                // the bound
                mapped = Resolver.resolveExposedOutputMappings(outputParam, root, mapper,
                        parameters);
            } catch (MappedOutputSize.TooLargeException e) {
                throw e.getCause();
            }
            if (mapped != null && !(mapped instanceof NullNode)) {
                return mapper.writeValueAsString(mapped);
            }
        }
        // A declared mapping that finds nothing in a JSON document is null, never the raw
        // document it read: a selection that keeps nothing (#1104), and any other mapping, such
        // as $.rows[0].body on a statement that found no row (#1547). A named output without a
        // mapping, as a steps-mode unit declares, maps nothing: the caller falls back as before.
        // So does a scalar document, such as the text of an MCP tool result that is not JSON:
        // the caller still reads that text
        return declared && root.isContainer() ? "null" : null;
    }

    /**
     * Whether an output reads the document through its own {@code mapping}: a steps-mode
     * unit's named outputs carry none, and their unit answers its last result when it declares
     * no {@code mappings}.
     */
    public static boolean declaresMapping(OutputParameterSpec output) {
        return output != null && output.getMapping() != null && !output.getMapping().isBlank();
    }

    /**
     * Stores a successful call step's output for lookups, templates and mappings, when its
     * response is JSON, and returns it; {@code null} when it has none.
     *
     * <p>text() memoizes the body so exposers can still read or forward it. Binary bodies are
     * never JSON, and reading them as text would replace the original bytes with a decoded
     * string, so they are skipped. A native tree (SQL rows) is read as is: reparsing its text
     * would round its decimals.</p>
     */
    private JsonNode storeCallOutput(OperationStepCallSpec callStep, ConsumedResult result,
            StepRun run) {
        if (result.hasBody() && !result.operation().isBinary()) {
            try {
                JsonNode rawOutput = stepDocument(result);
                if (rawOutput != null) {
                    JsonNode stepOutput = resolveStepOutput(result.operation(), rawOutput);
                    run.stepContext().storeStepOutput(callStep.getName(), stepOutput);
                    addStepOutputToParameters(run.runtimeParameters(), callStep.getName(),
                            stepOutput);
                    return stepOutput;
                }
            } catch (JacksonException | IOException ignoreJsonParseError) {
                logger.debug("Step output is not JSON; skipping lookup index update",
                        ignoreJsonParseError);
            }
        }
        return null;
    }

    /**
     * Throw {@link StepFailedException} when a call step's consumed result is not 2xx.
     * A missing result or status (connection failure) counts as a failure too.
     *
     * <p>The rule is strictly 2xx, not "below 400", and is tested with
     * {@link ConsumedResult#isSuccessful()} rather than {@link ConsumedResult#outcome()}, whose
     * {@code SUCCESS} only means "not an error". The HTTP client follows redirects by default
     * (Restlet {@code followRedirects=true}), so a 3xx only reaches this check when it was not
     * followed: 304 Not Modified, 300 Multiple Choices, or a redirect without a usable
     * {@code Location}. None of these carries the step output, so the sequence fails rather
     * than letting later steps read an empty or unrelated body.</p>
     */
    public static void failIfUnsuccessful(String stepName, ConsumedResult result) {
        if (result != null && result.isSuccessful()) {
            return;
        }
        int code = result != null ? result.status() : 0;
        Throwable cause = null;
        String body = null;
        String publicReason = null;
        boolean callerFacing = false;
        if (result != null) {
            cause = result.failureCause();
            publicReason = result.publicReason();
            callerFacing = result.callerFacing();
            // Only an MCP tool returns the body: everywhere else it is released unread, so a
            // large or endless error body is never buffered just to answer 502.
            if (Boolean.TRUE.equals(KEEP_UPSTREAM_ERROR_BODY.get())) {
                body = upstreamBody(result);
            }
            result.release();
        }
        String message = StepFailedException.message(stepName, code);
        if (callerFacing && publicReason != null) {
            // The reason is generic and safe to log; a journal keeps the message, so a run
            // restored after a restart still answers the status the adapter chose
            message += ": " + publicReason;
        }
        throw new StepFailedException(stepName, code, message, cause, body, publicReason,
                callerFacing);
    }

    /**
     * The most of an upstream error body an MCP tool returns to the agent. A larger body is left
     * out, never buffered whole.
     */
    static final int MAX_UPSTREAM_ERROR_BODY_BYTES = 64 * 1024;

    /** Set while an MCP tool runs: only then does a failed step keep the upstream error body. */
    private static final ThreadLocal<Boolean> KEEP_UPSTREAM_ERROR_BODY = new ThreadLocal<>();

    /**
     * Keep the upstream error body on the {@link StepFailedException}s thrown on this thread
     * until the returned scope is closed, for an MCP tool, which returns it to the agent (#925,
     * #879). Flows called by the tool run on the same thread, so their failures keep it too.
     *
     * @return the scope, to close in a try-with-resources; it restores the previous setting
     */
    public static UpstreamErrorBodies keepUpstreamErrorBodies() {
        Boolean previous = KEEP_UPSTREAM_ERROR_BODY.get();
        KEEP_UPSTREAM_ERROR_BODY.set(Boolean.TRUE);
        return () -> {
            if (previous == null) {
                KEEP_UPSTREAM_ERROR_BODY.remove();
            } else {
                KEEP_UPSTREAM_ERROR_BODY.set(previous);
            }
        };
    }

    /**
     * Whether the failed steps of this thread keep the upstream error body: a step run on a
     * thread of its own, such as a track of a {@code parallel} step, carries it over.
     */
    public static boolean keepsUpstreamErrorBodies() {
        return Boolean.TRUE.equals(KEEP_UPSTREAM_ERROR_BODY.get());
    }

    /** The scope returned by {@link #keepUpstreamErrorBodies()}. */
    @FunctionalInterface
    public interface UpstreamErrorBodies extends AutoCloseable {
        @Override
        void close();
    }

    /**
     * The body of an upstream HTTP error, read up to {@link #MAX_UPSTREAM_ERROR_BODY_BYTES} as
     * UTF-8 (JSON's encoding), or {@code null} when there is none to keep.
     */
    private static String upstreamBody(ConsumedResult result) {
        if (result.noResponseReceived() || !result.hasBody()) {
            return null;
        }
        try {
            byte[] bytes = result.bytes(MAX_UPSTREAM_ERROR_BODY_BYTES);
            return bytes == null ? null : new String(bytes, StandardCharsets.UTF_8);
        } catch (BinarySizeExceededException e) {
            return "The upstream error body was left out: it is larger than "
                    + MAX_UPSTREAM_ERROR_BODY_BYTES + " bytes.";
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * Thrown when a call step in an orchestrated sequence receives a non-2xx response (or no
     * response at all). The remaining steps are not executed (#739).
     *
     * <p>The message names the step and the HTTP status, never the upstream body. The body of an
     * upstream HTTP error is kept in {@link #getUpstreamBody()} for MCP tools, which return it to
     * the agent as a {@code call:} does (#925, #879); REST never returns it.</p>
     */
    public static class StepFailedException extends IllegalStateException {

        private static final long serialVersionUID = 1L;

        private final String stepName;
        private final int statusCode;
        private final transient String upstreamBody;
        private final String publicReason;
        private final boolean callerFacing;

        StepFailedException(String stepName, int statusCode) {
            this(stepName, statusCode, (Throwable) null);
        }

        /**
         * @param cause why no response came back (e.g. a refused connection), or {@code null};
         *        logged under the error reference, never returned to the caller
         */
        StepFailedException(String stepName, int statusCode, Throwable cause) {
            this(stepName, statusCode, cause, null);
        }

        StepFailedException(String stepName, int statusCode, Throwable cause,
                String upstreamBody) {
            this(stepName, statusCode, message(stepName, statusCode), cause, upstreamBody);
        }

        StepFailedException(String stepName, int statusCode, String message,
                Throwable cause, String upstreamBody) {
            this(stepName, statusCode, message, cause, upstreamBody, null, false);
        }

        /**
         * @param publicReason the adapter's generic reason for the failure
         *        ({@link ConsumedResult#publicReason()}), or {@code null}
         * @param callerFacing whether the adapter chose the status as one the caller can act on
         *        ({@link ConsumedResult#callerFacing()})
         */
        StepFailedException(String stepName, int statusCode, String message,
                Throwable cause, String upstreamBody, String publicReason, boolean callerFacing) {
            super(message, cause);
            this.stepName = stepName;
            this.statusCode = statusCode;
            this.upstreamBody = upstreamBody;
            this.publicReason = publicReason;
            this.callerFacing = callerFacing;
        }

        /**
         * Wrap a failure raised inside a called flow so that it names the calling step too.
         * The status code and the upstream body of the innermost failure are kept.
         *
         * @param callerStep the name of the step that called the flow
         * @param target     the qualified name of the called flow
         * @return a new exception for the calling step, caused by this one
         */
        public StepFailedException calledFrom(String callerStep, String target) {
            return new StepFailedException(callerStep, statusCode,
                    "Step '" + callerStep + "' failed calling '" + target + "': " + getMessage(),
                    this, upstreamBody, publicReason, callerFacing);
        }

        /**
         * The step and status in a message made by {@link #message}, and the reason of a
         * caller-facing failure, which {@link OperationStepExecutor#failIfUnsuccessful} appends.
         */
        private static final java.util.regex.Pattern RECORDED = java.util.regex.Pattern.compile(
                "^Step '([^']*)'.*?(?:with HTTP|connector error) ([0-9]+)");

        /**
         * The failure an earlier run journaled, from its message alone: a journal keeps a
         * failure's class and message, so a run restored after a restart still answers it as an
         * upstream failure. The step and status are read back from the message when it names
         * them, and so is the reason of a caller-facing failure, so a REST operation still
         * answers its status (#1546); the upstream body is not journaled.
         */
        public static StepFailedException restored(String message) {
            String step = null;
            int status = 0;
            String reason = null;
            java.util.regex.Matcher matcher = RECORDED.matcher(message != null ? message : "");
            if (matcher.find()) {
                step = matcher.group(1);
                status = Integer.parseInt(matcher.group(2));
                String rest = message.substring(matcher.end());
                if (rest.startsWith(": ") && rest.length() > 2) {
                    reason = rest.substring(2);
                }
            }
            return new StepFailedException(step, status, message, null, null, reason,
                    reason != null);
        }

        static String message(String stepName, int statusCode) {
            if (statusCode <= 0) {
                return "Step '" + stepName + "' failed: no response received";
            }
            // Restlet reports a connection failure with a connector code (1000-1099), not an
            // HTTP status.
            if (Status.isConnectorError(statusCode)) {
                return "Step '" + stepName + "' failed: connector error " + statusCode;
            }
            return "Step '" + stepName + "' failed with HTTP " + statusCode;
        }

        /**
         * @return the name of the step that failed; for a failure inside a called flow, the
         *         name of the calling step (the innermost step is in the cause chain)
         */
        public String getStepName() {
            return stepName;
        }

        /**
         * @return the upstream HTTP status, a Restlet connector error code (1000-1099) when the
         *         connection failed, or 0 when no response was received
         */
        public int getStatusCode() {
            return statusCode;
        }

        /**
         * @return the body of the upstream HTTP error, or {@code null}; for MCP tools only, never
         *         for a REST answer or a log line
         */
        public String getUpstreamBody() {
            return upstreamBody;
        }

        /**
         * @return the adapter's generic reason for the failure, safe to show a caller, or
         *         {@code null}; see {@link ConsumedResult#publicReason()}
         */
        public String getPublicReason() {
            return publicReason;
        }

        /**
         * @return whether the adapter chose {@link #getStatusCode()} as one the caller can act
         *         on, which a REST operation then answers rather than {@code 502} (#1546); see
         *         {@link ConsumedResult#callerFacing()}
         */
        public boolean isCallerFacing() {
            return callerFacing;
        }
    }

    /**
     * Thrown when a buffered binary response exceeds the configured {@code maxBinarySize} cap.
     *
     * <p>The message carries the offending size (or, when known, the upstream-advertised size) and
     * the cap so adapters can surface an actionable error to the caller instead of silently
     * truncating or risking an {@link OutOfMemoryError} (blueprint §4.7 / Key Design Decision&nbsp;6
     * and the memory-pressure risk in §1).</p>
     */
    public static class BinarySizeExceededException extends IOException {

        private static final long serialVersionUID = 1L;

        private final long sizeBytes;
        private final long maxBytes;

        public BinarySizeExceededException(long sizeBytes, long maxBytes) {
            super("Binary response of " + sizeBytes + " bytes exceeds the maxBinarySize cap of "
                    + maxBytes + " bytes");
            this.sizeBytes = sizeBytes;
            this.maxBytes = maxBytes;
        }

        /** @return the observed (or upstream-advertised) response size in bytes */
        public long getSizeBytes() {
            return sizeBytes;
        }

        /** @return the configured cap in bytes */
        public long getMaxBytes() {
            return maxBytes;
        }
    }

    /**
     * Result of a full step execution sequence.
     */
    public static class StepExecutionResult {
        /** Result of the last executed call step, or {@code null} when no call step ran. */
        public final ConsumedResult lastResult;
        public final StepExecutionContext stepContext;
        /** The run, for {@link #guardParameters()}; {@code null} when built without one. */
        private final StepRun run;

        public StepExecutionResult(ConsumedResult lastResult, StepExecutionContext stepContext) {
            this(lastResult, stepContext, null);
        }

        StepExecutionResult(ConsumedResult lastResult, StepExecutionContext stepContext,
                StepRun run) {
            this.lastResult = lastResult;
            this.stepContext = stepContext;
            this.run = run;
        }

        /**
         * The values a guard read once the steps ran, as a step's {@code onlyIf} reads them: the
         * inputs, the {@code with} values, the step outputs and {@code outcome.<step>}. Built on
         * each call, for the declared responses of a REST operation (#1546).
         *
         * @return the values, or an empty map when the result was built without its run
         */
        public Map<String, Object> guardParameters() {
            return run != null ? Elicitation.parameters(run) : new HashMap<>();
        }
    }
}
