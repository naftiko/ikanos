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
package io.ikanos.engine.exposes.rest;

import org.restlet.Context;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.MediaType;
import org.restlet.data.Status;
import io.ikanos.Capability;
import io.ikanos.engine.consumes.oauth2.OAuth2Retry;
import io.ikanos.engine.aggregates.AggregateFlow;
import io.ikanos.engine.aggregates.FlowResult;
import io.ikanos.engine.consumes.ClientAdapter;
import io.ikanos.engine.consumes.ConsumedInvocation;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.engine.consumes.RestletBackedResult;
import io.ikanos.engine.consumes.http.ConsumedAuthentication;
import io.ikanos.engine.consumes.http.HttpClientAdapter;
import io.ikanos.engine.consumes.http.StandardRequestHeaders;
import io.ikanos.engine.consumes.http.IkanosHttpClientHelper;
import io.ikanos.engine.consumes.oauth2.TokenUnavailableException;
import io.ikanos.engine.execution.Executions;
import io.ikanos.engine.execution.InputDeclinedException;
import io.ikanos.engine.execution.InputRequiredException;
import io.ikanos.engine.exposes.AccessControl;
import io.ikanos.engine.exposes.CallerClaims;
import io.ikanos.engine.exposes.ErrorReference;
import io.ikanos.engine.exposes.mcp.ResourceHandler;
import io.ikanos.engine.exposes.mcp.files.OriginAllowlist;
import io.ikanos.engine.observability.OtelRestletBridge;
import io.ikanos.engine.observability.TelemetryBootstrap;
import io.ikanos.validation.CallerClaimMissingException;
import io.ikanos.validation.DeclaredResponseValidator;
import io.ikanos.engine.util.StepExecutionContext;
import io.ikanos.engine.util.OperationStepExecutor;
import io.ikanos.engine.util.MappedOutputSize;
import io.ikanos.engine.util.OutputSelectionException;
import io.ikanos.engine.util.Resolver;
import io.ikanos.engine.util.Secrets;
import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.OutputParameterSpec;
import io.ikanos.spec.aggregates.RefInputs;
import io.ikanos.spec.consumes.http.ApiKeyAuthenticationSpec;
import io.ikanos.spec.consumes.http.AuthenticationSpec;
import io.ikanos.spec.consumes.http.AwsSigV4AuthenticationSpec;
import io.ikanos.spec.exposes.rest.RestResponseHeaderSpec;
import io.ikanos.spec.exposes.rest.RestResponseSpec;
import io.ikanos.spec.exposes.rest.RestServerForwardSpec;
import io.ikanos.spec.exposes.rest.RestServerOperationSpec;
import io.ikanos.spec.exposes.rest.RestServerResourceSpec;
import io.ikanos.spec.exposes.rest.RestServerSpec;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Scope;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.node.NullNode;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.StringJoiner;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.logging.Level;
import org.restlet.representation.ByteArrayRepresentation;
import org.restlet.representation.Representation;
import io.ikanos.spec.util.IkanosMappers;

/**
 * Restlet that handles calls to an API resource
 */
public class ResourceRestlet extends Restlet {

    /**
     * Shared by every request: a mapper is costly to build, with a cold serializer cache, and a
     * Jackson 3 mapper cannot change once built (#919).
     */
    private static final ObjectMapper MAPPER = IkanosMappers.json();

    /** Reads a text as JSON only when the whole text is one JSON value. */
    private static final ObjectReader STRICT_JSON =
            MAPPER.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private final Capability capability;
    private final RestServerSpec serverSpec;
    private final RestServerResourceSpec resourceSpec;
    private final OperationStepExecutor stepExecutor;
    private final RestInputRequests inputRequests;

    /** Set while an operation runs as a round of input requests: a question ends the round. */
    private static final ThreadLocal<Boolean> IN_ROUND = ThreadLocal.withInitial(() -> false);

    /**
     * The location headers already warned about when forward mode drops them, kept per resource
     * so the set is bounded by the headers, whatever paths the callers send.
     */
    private final Set<String> droppedLocationWarnings = ConcurrentHashMap.newKeySet();

    /**
     * The declared response headers already warned about when not sent (#1546), bounded by the
     * declared headers and the reasons.
     */
    private final Set<String> droppedHeaderWarnings = ConcurrentHashMap.newKeySet();

    /**
     * For each {@code ref} operation that declares no inputs, nor its resource, the flow inputs
     * it accepts, placed in the request (#1039). Operations that inherit none are absent.
     */
    private final Map<RestServerOperationSpec, List<InputParameterSpec>> inheritedInputs;

    /** Where the URLs of {@code download} operations may point, or {@code null} for any. */
    private final OriginAllowlist allowedOrigins;

    public ResourceRestlet(Capability capability, RestServerSpec serverSpec,
            RestServerResourceSpec resourceSpec) {
        this(capability, serverSpec, resourceSpec, null);
    }

    /**
     * @param inputRequests answers the operations that may ask their caller for input, or
     *        {@code null} when they answer {@code 501}
     */
    public ResourceRestlet(Capability capability, RestServerSpec serverSpec,
            RestServerResourceSpec resourceSpec, RestInputRequests inputRequests) {
        this.capability = capability;
        this.serverSpec = serverSpec;
        this.resourceSpec = resourceSpec;
        this.stepExecutor = new OperationStepExecutor(capability, serverSpec.getNamespace());
        this.inputRequests = inputRequests;
        this.inheritedInputs = resolveInheritedInputs(capability, resourceSpec);
        this.allowedOrigins = serverSpec.getFiles() == null ? null
                : OriginAllowlist.of("REST namespace '" + serverSpec.getNamespace() + "'",
                        serverSpec.getFiles().getAllowedOrigins());
    }

    private static Map<RestServerOperationSpec, List<InputParameterSpec>> resolveInheritedInputs(
            Capability capability, RestServerResourceSpec resourceSpec) {
        Map<RestServerOperationSpec, List<InputParameterSpec>> inherited = new HashMap<>();
        for (RestServerOperationSpec op : resourceSpec.getOperations().values()) {
            List<InputParameterSpec> inputs = RefInputs.forRestOperation(resourceSpec, op,
                    () -> capability.lookupFlow(op.getRef()).getInputParameters());
            if (!inputs.isEmpty()) {
                inherited.put(op, inputs);
            }
        }
        return Map.copyOf(inherited);
    }

    /**
     * Return the flow inputs a {@code ref} operation inherits, placed in the request: none when
     * the operation does not use {@code ref}, or when it or its resource declares inputs.
     *
     * @param serverOp the operation
     * @return the inherited inputs, never null
     */
    List<InputParameterSpec> getInheritedInputs(RestServerOperationSpec serverOp) {
        return serverOp != null ? inheritedInputs.getOrDefault(serverOp, List.of()) : List.of();
    }

    @Override
    public void handle(Request request, Response response) {
        // Extract W3C traceparent from inbound headers
        TelemetryBootstrap telemetry = TelemetryBootstrap.get();
        io.opentelemetry.context.Context extractedContext =
                OtelRestletBridge.extractContext(request);

        String operationId = resourceSpec.getPath() + " " + request.getMethod().getName();
        String capabilityName = capability.getSpec().getInfo() != null
                ? capability.getSpec().getInfo().getTitle() : null;
        Span span = telemetry.startServerSpan("rest", operationId, extractedContext,
                request.getMethod().getName(), capabilityName);

        long startNanos = System.nanoTime();
        boolean error = false;
        try (Scope scope = span.makeCurrent()) {
            TelemetryBootstrap.populateMdc(span);
            boolean handled = handleFromOperationSpec(request, response);

            if (!handled && getResourceSpec().getForward() != null) {
                // A forwarded call has no operation: the resource's (else adapter's) authorization
                handled = !AccessControl.enforce(
                        AccessControl.effective(getServerSpec(), getResourceSpec(), null),
                        request, response)
                        || handleFromForwardSpec(request, response);
            }

            if (!handled) {
                response.setStatus(Status.CLIENT_ERROR_NOT_FOUND);
                response.setEntity(
                        "Unable to handle the request. Please check the capability specification.",
                        MediaType.TEXT_PLAIN);
            }
        } catch (Exception e) {
            error = true;
            TelemetryBootstrap.recordError(span, e);
            // UncaughtExceptionFilter answers once this span has ended: keep its trace id
            ErrorReference.rememberTrace(request, span);
            telemetry.getMetrics().recordRequestError("rest", operationId,
                    e.getClass().getSimpleName());
            throw e;
        } finally {
            double durationSec = (System.nanoTime() - startNanos) / 1_000_000_000.0;
            String status = error ? "500"
                    : response.getStatus() != null
                            ? String.valueOf(response.getStatus().getCode()) : "200";
            telemetry.getMetrics().recordRequest("rest", operationId, status, durationSec);
            TelemetryBootstrap.clearMdc();
            TelemetryBootstrap.endSpan(span);
        }
    }

    /**
     * Commit an answer of {@code serverOp}, adding {@code Cache-Control} from {@code ttlMs} and
     * {@code cacheScope} first (#1021), so the headers are set before the connector may send them.
     * Only answers produced by the operation come through here; a {@code forward}, including one
     * that a declared operation fell back to, commits without them.
     */
    private void commit(RestServerOperationSpec serverOp, Response response) {
        // An operation that declares download redirects to the file its output names (#1206).
        // In a round of input requests, whose journal keeps only a status and a body, it does
        // not redirect, but files.allowedOrigins still refuses a URL on another origin.
        if (serverOp.getDownload() != null) {
            RestFileDownloads.Outcome outcome = RestFileDownloads.apply(serverOp.getDownload(),
                    resourceSpec.getPath() + " " + serverOp.getMethod(), response,
                    allowedOrigins, !IN_ROUND.get());
            if (outcome == RestFileDownloads.Outcome.REFUSED) {
                sendError(response, Status.SERVER_ERROR_BAD_GATEWAY,
                        "The file is served from an origin that this server does not allow",
                        "Download URL outside files.allowedOrigins", null);
                response.commit();
                return;
            }
            if (outcome == RestFileDownloads.Outcome.REDIRECTED) {
                // A presigned URL expires: no cache may keep the redirect, whatever ttlMs says
                RestCacheControl.noStore(response);
                response.commit();
                return;
            }
        }
        if (response.getRequest() != null) {
            RestCacheControl.apply(response.getRequest(), response, getServerSpec(),
                    getResourceSpec(), serverOp);
        }
        response.commit();
    }

    /**
     * Prepare a client request context by looking for a call configuration in the operation steps.
     * If a valid call configuration is found, constructs a client request context with the
     * corresponding client request and adapter. If an invalid call format is found, sets the
     * response to indicate a bad request and marks the context as handled.
     */
    private boolean handleFromOperationSpec(Request request, Response response) {
        for (RestServerOperationSpec serverOp : getResourceSpec().getOperations().values()) {

            if (serverOp.getMethod().equals(request.getMethod().getName())) {

                // Refuse a token that lacks the operation's scopes or claims before reading any
                // input or calling any upstream (#999)
                if (!AccessControl.enforce(
                        AccessControl.effective(getServerSpec(), getResourceSpec(), serverOp),
                        request, response)) {
                    return true;
                }

                // Build request-scoped input parameter map (server + resource + operation, or
                // the flow's inputs for a ref operation that declares none). A value that does
                // not match its declared type is the caller's error.
                Map<String, Object> inputParameters;
                try {
                    inputParameters = stepExecutor.resolveInputParametersFromRequest(request,
                            getServerSpec(), getResourceSpec(), serverOp,
                            getInheritedInputs(serverOp));
                } catch (IllegalArgumentException e) {
                    sendError(response, Status.CLIENT_ERROR_BAD_REQUEST,
                            "Error resolving request parameters",
                            "Error resolving request parameters", e);
                    return true;
                }

                // The caller's validated claims, for {{auth.claims...}} templates (#998). Set
                // here, from the token, so no request input can supply or replace them.
                CallerClaims.putInto(inputParameters, CallerClaims.of(request));

                // Include operation-level 'with' parameters for template resolution
                try {
                    OperationStepExecutor.mergeWithParameters(serverOp.getWith(), inputParameters,
                            getServerSpec().getNamespace());
                } catch (IllegalArgumentException e) {
                    sendError(response, Status.CLIENT_ERROR_BAD_REQUEST,
                            "Error resolving request parameters",
                            "Error resolving operation 'with' parameters", e);
                    return true;
                }

                // An operation that may ask its caller answers in rounds (202, then answers)
                if (inputRequests != null && inputRequests.applies(serverOp)) {
                    inputRequests.first(this, serverOp, request, response, inputParameters);
                    return true;
                }
                return runOperation(serverOp, request, response, inputParameters);
            }
        }

        return false;
    }

    /**
     * Runs an operation with its resolved input parameters and writes its response: the
     * referenced flow, the singleton call, or the steps.
     */
    boolean runOperation(RestServerOperationSpec serverOp, Request request, Response response,
            Map<String, Object> inputParameters) {
        ConsumedResult found = null;
        // Delegate to aggregate function when ref is set
        if (serverOp.getRef() != null) {
            return executeViaAggregate(serverOp, request, response, inputParameters);
        }

        if (serverOp.getCall() != null) {
            ConsumedInvocation invocation;
            try {
                invocation = stepExecutor.findClientRequestFor(serverOp.getCall(),
                        inputParameters);
            } catch (IllegalArgumentException e) {
                sendError(response, Status.CLIENT_ERROR_BAD_REQUEST,
                        "Error resolving request parameters",
                        "Error resolving request parameters", e);
                return true;
            }

            if (invocation != null) {
                try {
                    // Send the request to the target endpoint
                    found = Executions.invoke(invocation);
                    // An upstream error is answered as in steps: mode, never passed
                    // through (#879); no answer at all too (#873)
                    if (found != null) {
                        OperationStepExecutor.failIfUnsuccessful(
                                serverOp.getCall().getOperation(), found);
                    }
                    response.setStatus(statusOf(found));
                } catch (OperationStepExecutor.StepFailedException e) {
                    sendStepFailed(response, e, "Call failed");
                    return true;
                } catch (InputRequiredException e) {
                    // The target, a flow or a consumed MCP tool that may ask, asked the caller.
                    sendInputRequired(response, e);
                    return true;
                } catch (InputDeclinedException e) {
                    sendError(response, Status.CLIENT_ERROR_CONFLICT,
                            "The caller declined the question", "Caller declined", e);
                    return true;
                } catch (Exception e) {
                    sendError(response, Status.SERVER_ERROR_INTERNAL,
                            "Error while handling a consumed call",
                            "Error while handling consumed call in call mode", e);
                    return true;
                }

                sendResponse(serverOp, response, found, inputParameters, true, null, null);
                return true;
            } else if (canBuildMockResponse(serverOp)) {
                // No HTTP client adapter found, use mock mode with static values
                sendMockResponse(serverOp, response, inputParameters);
                return true;
            } else {
                response.setStatus(Status.CLIENT_ERROR_BAD_REQUEST);
                response.setEntity("Invalid call format: "
                        + (serverOp.getCall() != null ? serverOp.getCall().getOperation()
                                : "null"),
                        MediaType.TEXT_PLAIN);
                return true;
            }
        } else {
            // Orchestrated mode - execute steps in sequence
            OperationStepExecutor.StepExecutionResult stepResult;
            try {
                stepResult = stepExecutor.executeSteps(serverOp.getSteps(), inputParameters);
                found = stepResult.lastResult;

                // Apply step output mappings if defined
                if (serverOp.getMappings() != null
                        && !serverOp.getMappings().isEmpty()) {
                    String mapped = stepExecutor.resolveStepMappings(
                            serverOp.getMappings(), serverOp.getOutputParameters(),
                            stepResult.stepContext);
                    if (mapped != null) {
                        response.setStatus(Status.SUCCESS_OK);
                        response.setEntity(mapped, MediaType.APPLICATION_JSON);
                        commitSelected(serverOp, response, () -> new Answered(
                                stepResult.guardParameters(), readJson(mapped), null,
                                stepResult.stepContext, inputParameters));
                        return true;
                    }
                }
            } catch (OperationStepExecutor.StepFailedException e) {
                sendStepFailed(response, e, "Orchestrated step failed");
                return true;
            } catch (IllegalArgumentException e) {
                sendError(response, Status.CLIENT_ERROR_BAD_REQUEST,
                        "Invalid request", "Invalid argument in orchestrated steps", e);
                return true;
            } catch (InputRequiredException e) {
                sendInputRequired(response, e);
                return true;
            } catch (InputDeclinedException e) {
                sendError(response, Status.CLIENT_ERROR_CONFLICT,
                        "The caller declined the question", "Caller declined", e);
                return true;
            } catch (RuntimeException e) {
                sendError(response, Status.SERVER_ERROR_INTERNAL,
                        "Error while handling a consumed call",
                        "Error while handling orchestrated steps", e);
                return true;
            } catch (IOException e) {
                sendError(response, Status.SERVER_ERROR_INTERNAL,
                        "Error resolving step output mappings",
                        "Error resolving step output mappings", e);
                return true;
            }

            if (found != null) {
                // Return the response based on the last client request
                response.setStatus(statusOf(found));
                sendResponse(serverOp, response, found, inputParameters, false,
                        stepResult::guardParameters, stepResult.stepContext);
                return true;
            } else if (canBuildMockResponse(serverOp)) {
                // No HTTP client adapter found, use mock mode with static values. Without
                // steps, a declared response's header mappings read the mock output, not steps
                boolean hasSteps = serverOp.getSteps() != null && !serverOp.getSteps().isEmpty();
                sendMockResponse(serverOp, response, inputParameters,
                        stepResult::guardParameters, hasSteps ? stepResult.stepContext : null);
                return true;
            }
        }
        return false;
    }

    /**
     * Runs an operation as one round of input requests and returns what it answered, as JSON
     * the journal can keep: {@code status}, {@code mediaType} and a text {@code body}. A question
     * ends the round with an {@link InputRequiredException}, propagated to the caller.
     *
     * @throws IllegalStateException when the operation answers with a body that is not text,
     *         which a round cannot keep
     */
    JsonNode runForRounds(RestServerOperationSpec serverOp, Map<String, Object> inputParameters) {
        Request request = new Request();
        Response scratch = new Response(request);
        IN_ROUND.set(true);
        try {
            runOperation(serverOp, request, scratch, inputParameters);
        } finally {
            IN_ROUND.remove();
        }
        tools.jackson.databind.node.ObjectNode outcome =
                MAPPER.createObjectNode();
        outcome.put("status", scratch.getStatus() != null ? scratch.getStatus().getCode() : 200);
        Representation entity = scratch.getEntity();
        if (entity != null && entity.isAvailable()) {
            MediaType type = entity.getMediaType();
            if (type != null && !isText(type)) {
                throw new IllegalStateException("The operation answered with a body that is not "
                        + "text (" + type + "), which an operation that asks cannot keep");
            }
            try {
                outcome.put("body", entity.getText());
            } catch (IOException e) {
                throw new IllegalStateException("Cannot read the operation's response", e);
            }
            outcome.put("mediaType", type != null ? type.toString()
                    : MediaType.APPLICATION_JSON.toString());
        }
        return outcome;
    }

    /** Whether a round can keep this body as text: the types MCP resources read as text. */
    static boolean isText(MediaType type) {
        return !ResourceHandler.isBinaryMime(type.getName());
    }

    /**
     * Execute an operation by delegating to its referenced aggregate flow.
     */
    private boolean executeViaAggregate(RestServerOperationSpec serverOp, Request request,
            Response response, Map<String, Object> inputParameters) {
        try {
            AggregateFlow fn = capability.lookupFlow(serverOp.getRef());
            FlowResult result = fn.execute(inputParameters);

            if (result.isMock()) {
                ObjectMapper mapper = MAPPER;
                if (result.mockOutput != null) {
                    response.setStatus(Status.SUCCESS_OK);
                    response.setEntity(
                            mapper.writerWithDefaultPrettyPrinter()
                                    .writeValueAsString(result.mockOutput),
                            MediaType.APPLICATION_JSON);
                } else {
                    response.setStatus(Status.SUCCESS_NO_CONTENT);
                }
                commitSelected(serverOp, response, () -> new Answered(inputParameters,
                        result.mockOutput, result.mockOutput, null, inputParameters));
                return true;
            }

            if (result.hasMappedOutput()) {
                response.setStatus(Status.SUCCESS_OK);
                response.setEntity(result.mappedOutput, MediaType.APPLICATION_JSON);
                // The flow's output is what a response's own body and headers read
                commitSelected(serverOp, response, () -> {
                    JsonNode output = readJson(result.mappedOutput);
                    return new Answered(inputParameters, output, output, null,
                            inputParameters);
                });
                return true;
            }

            if (result.lastResult != null) {
                // An upstream error is answered as in call: and steps: mode (#879)
                OperationStepExecutor.failIfUnsuccessful(serverOp.getRef(), result.lastResult);
                response.setStatus(statusOf(result.lastResult));
                // A single-call flow that shapes no output passes its operation's result
                // through: the operation's outputParameters then apply (#1321)
                sendResponse(serverOp, response, result.lastResult, inputParameters,
                        fn.passesOperationResultThrough(capability), null, null);
                return true;
            }

            response.setStatus(Status.SERVER_ERROR_INTERNAL);
            response.setEntity("No result from aggregate function: " + serverOp.getRef(),
                    MediaType.TEXT_PLAIN);
            return true;
        } catch (OutputSelectionException e) {
            sendSelectionError(response, e);
            return true;
        } catch (IllegalArgumentException e) {
            sendError(response, Status.CLIENT_ERROR_BAD_REQUEST, "Invalid request",
                    "Error in aggregate function call", e);
            return true;
        } catch (OperationStepExecutor.StepFailedException e) {
            sendStepFailed(response, e, "Aggregate flow step failed");
            return true;
        } catch (InputRequiredException e) {
            sendInputRequired(response, e);
            return true;
        } catch (InputDeclinedException e) {
            sendError(response, Status.CLIENT_ERROR_CONFLICT, "The caller declined the question",
                    "Caller declined", e);
            return true;
        } catch (Exception e) {
            sendError(response, Status.SERVER_ERROR_INTERNAL, "Error in aggregate function call",
                    "Error in aggregate function call", e);
            return true;
        }
    }

    /**
     * Check if an operation can build a mock response using static values from outputParameters.
     * Returns true if the operation has at least one outputParameter with a value.
     */
    boolean canBuildMockResponse(RestServerOperationSpec serverOp) {
        if (serverOp.getOutputParameters() == null || serverOp.getOutputParameters().isEmpty()) {
            return false;
        }

        // Check if at least one output parameter has a static value
        for (OutputParameterSpec param : serverOp.getOutputParameters()) {
            if (param.getValue() != null) {
                return true;
            }
            // Check nested properties for static values
            if (param.getProperties() != null && !param.getProperties().isEmpty()) {
                for (OutputParameterSpec prop : param.getProperties()) {
                    if (hasStaticValue(prop)) {
                        return true;
                    }
                }
            }
            // Check items for static values
            if (param.getItems() != null && hasStaticValue(param.getItems())) {
                return true;
            }
        }

        return false;
    }

    /**
     * Recursively check if a parameter or its nested structure has any static values.
     */
    private boolean hasStaticValue(OutputParameterSpec param) {
        if (param == null) {
            return false;
        }

        if (param.getValue() != null) {
            return true;
        }

        if (param.getProperties() != null) {
            for (OutputParameterSpec prop : param.getProperties()) {
                if (hasStaticValue(prop)) {
                    return true;
                }
            }
        }

        if (param.getItems() != null) {
            return hasStaticValue(param.getItems());
        }

        return false;
    }

    /**
     * Send a mock response using static or templated values from outputParameters.
     */
    void sendMockResponse(RestServerOperationSpec serverOp, Response response,
            Map<String, Object> inputParameters) {
        sendMockResponse(serverOp, response, inputParameters, null, null);
    }

    /**
     * Same, with what a declared response's {@code when} reads besides the output and the
     * inputs, and the step outputs its body and headers read, in an operation with steps.
     */
    private void sendMockResponse(RestServerOperationSpec serverOp, Response response,
            Map<String, Object> inputParameters,
            Supplier<Map<String, Object>> guardParameters, StepExecutionContext stepContext) {
        JsonNode mockRoot;
        try {
            ObjectMapper mapper = MAPPER;

            // Build a JSON response using static/templated values from outputParameters
            mockRoot = Resolver.buildMockData(serverOp.getOutputParameters(), mapper,
                    inputParameters);

            if (mockRoot != null) {
                response.setStatus(Status.SUCCESS_OK);
                response.setEntity(
                        mapper.writerWithDefaultPrettyPrinter().writeValueAsString(mockRoot),
                        MediaType.APPLICATION_JSON);
            } else {
                response.setStatus(Status.SUCCESS_NO_CONTENT);
            }
        } catch (Exception e) {
            sendError(response, Status.SERVER_ERROR_INTERNAL, "Error building mock response",
                    "Error building mock response", e);
            commit(serverOp, response);
            return;
        }

        JsonNode output = mockRoot;
        commitSelected(serverOp, response, () -> new Answered(
                guardParameters != null ? guardParameters.get() : inputParameters, output,
                output, stepContext, inputParameters));
    }

    /**
     * Answers an operation whose steps ask the caller for input ({@code elicit}). The REST adapter
     * cannot ask yet: answering on a {@code 202} execution is not specified. The response is
     * {@code 501 Not Implemented}, naming the step, rather than a generic server error.
     */
    void sendInputRequired(Response response, InputRequiredException e) {
        if (IN_ROUND.get()) {
            throw e;
        }
        String steps = e.questions().stream()
                .map(InputRequiredException.Question::key)
                .collect(java.util.stream.Collectors.joining(", "));
        sendError(response, Status.SERVER_ERROR_NOT_IMPLEMENTED,
                "This operation asks for input (" + steps + "), which the REST adapter cannot "
                        + "request yet; call it through an MCP adapter",
                "Step asked for input over REST", e);
    }

    /**
     * Answers a {@code select: single} output that matched no element with {@code 404}, and one
     * that matched several with a server error under a reference: the data the operation reads
     * holds more than the one element it promises (#1104).
     */
    void sendSelectionError(Response response, OutputSelectionException e) {
        if (e.getMatches() == 0) {
            response.setStatus(Status.CLIENT_ERROR_NOT_FOUND);
            response.setEntity(e.getMessage(), MediaType.TEXT_PLAIN);
        } else {
            sendError(response, Status.SERVER_ERROR_INTERNAL, "Failed to map output parameters",
                    "Failed to map output parameters", e);
        }
    }

    /**
     * Answers a failed step. A failure whose adapter chose its status as one the caller can act
     * on, such as a SQL call that broke a constraint ({@code 409}) or timed out ({@code 504}),
     * keeps that status, with the adapter's generic reason as the message (#1546); any other
     * failure, an upstream HTTP error included, is {@code 502} (#879). Either way the body is the
     * engine's error answer with a reference: never the upstream body or the driver message.
     */
    void sendStepFailed(Response response, OperationStepExecutor.StepFailedException e,
            String logContext) {
        if (e.isCallerFacing() && e.getPublicReason() != null && e.getStatusCode() >= 400
                && e.getStatusCode() <= 599) {
            Status status = Status.valueOf(e.getStatusCode());
            sendError(response, status, e.getPublicReason(), logContext, e,
                    status.isClientError() ? Level.INFO : Level.WARNING);
            return;
        }
        sendError(response, Status.SERVER_ERROR_BAD_GATEWAY, "An upstream call failed",
                logContext, e);
    }

    /**
     * Answer a failed request without disclosing internal detail: the caller receives a generic
     * message and a correlation identifier, the full exception goes to the log under the same
     * identifier. See {@link ErrorReference}. Package-private so it can be unit-tested directly.
     */
    void sendError(Response response, Status status, String publicMessage, String logContext,
            Throwable cause) {
        sendError(response, status, publicMessage, logContext, cause, Level.WARNING);
    }

    /**
     * Same as {@link #sendError(Response, Status, String, String, Throwable)}, logging the cause
     * at {@code level}.
     */
    void sendError(Response response, Status status, String publicMessage, String logContext,
            Throwable cause, Level level) {
        // A consumed oauth2 adapter could not get an access token (#260): the API was never
        // called, so it is an outage to retry later, not an upstream failure
        TokenUnavailableException unavailable = TokenUnavailableException.find(cause);
        if (unavailable != null && IN_ROUND.get()) {
            // Inside a round, a 503 would be journaled as the operation's result and replayed
            // to every retry: fail the round instead, and RestInputRequests answers the 503
            throw unavailable;
        }
        if (unavailable != null) {
            String reference = ErrorReference.record(Level.WARNING, logContext, unavailable);
            response.setStatus(Status.SERVER_ERROR_SERVICE_UNAVAILABLE);
            response.setRetryAfter(new Date(System.currentTimeMillis()
                    + unavailable.getRetryAfterSeconds() * 1000L));
            response.setEntity(ErrorReference.withReference(unavailable.getMessage(), reference),
                    MediaType.TEXT_PLAIN);
            return;
        }
        // A template read a claim the caller's token does not carry (#998): the token falls
        // short, whatever the step that found it, so it is a refusal and not a server error.
        CallerClaimMissingException missing = CallerClaimMissingException.find(cause);
        if (missing != null) {
            String reference = ErrorReference.record(Level.INFO, logContext, missing);
            response.setStatus(Status.CLIENT_ERROR_FORBIDDEN);
            response.setEntity(ErrorReference.withReference(missing.getMessage(), reference),
                    MediaType.TEXT_PLAIN);
            return;
        }
        String correlationId = ErrorReference.record(level, logContext, cause);
        response.setStatus(status);
        response.setEntity(ErrorReference.withReference(publicMessage, correlationId),
                MediaType.TEXT_PLAIN);
    }

    /**
     * A forwarded call got no HTTP answer (a connector code such as 1001, or none): answer
     * {@code 502} with an error reference, as a failed step does, rather than forwarding a code
     * that isn't an HTTP status (#873). The failure cause goes to the log line under the
     * reference, so an operator can tell a refused connection from a timeout. An HTTP error from
     * the upstream is still passed through: {@code forward} is a proxy.
     */
    private boolean sendUpstreamUnreachable(Response response, int status, String what,
            Throwable cause) {
        sendError(response, Status.SERVER_ERROR_BAD_GATEWAY, "An upstream call failed",
                what + " got no response (status " + status + ")", cause);
        return true;
    }

    void sendResponse(RestServerOperationSpec serverOp, Response response,
            ConsumedResult found) {
        sendResponse(serverOp, response, found, null, false);
    }

    /**
     * Writes the response of a consumed result, mapped by the operation's outputs.
     *
     * @param inputParameters the operation's inputs, which the placeholders of its output
     *        mappings read (may be {@code null})
     */
    void sendResponse(RestServerOperationSpec serverOp, Response response,
            ConsumedResult found, Map<String, Object> inputParameters) {
        sendResponse(serverOp, response, found, inputParameters, false);
    }

    /**
     * Send the consumed result as the REST response.
     *
     * <p>The operation's own {@code outputParameters} win. Without them, a direct call
     * ({@code directCall}) sends the consumed operation's {@code outputParameters} applied to
     * the upstream document, as a step would get them (#1321). Otherwise the raw entity is
     * forwarded.</p>
     *
     * @param directCall whether {@code found} is the result of a single direct {@code call:},
     *                   rather than the last result of a sequence of steps
     */
    void sendResponse(RestServerOperationSpec serverOp, Response response,
            ConsumedResult found, Map<String, Object> inputParameters, boolean directCall) {
        sendResponse(serverOp, response, found, inputParameters, directCall, null, null);
    }

    /**
     * Same, then selects the operation's declared response (#1546).
     *
     * @param guardParameters what a {@code when} reads besides the output, in an operation with
     *        steps; {@code null} for the inputs
     * @param stepContext the step outputs a response's body and headers read, in an operation
     *        with steps; {@code null} otherwise, where they read the consumed document
     */
    private void sendResponse(RestServerOperationSpec serverOp, Response response,
            ConsumedResult found, Map<String, Object> inputParameters, boolean directCall,
            Supplier<Map<String, Object>> guardParameters, StepExecutionContext stepContext) {
        // Binary path: the consumed operation declared `outputRawFormat: binary`. Stream (or
        // buffer) the raw bytes under the size cap, return them with the resolved Content-Type,
        // and skip output mappings (they are nonsensical for raw bytes). See
        // capability-binary-content.md §7.5 and #1206.
        if (found.operation().isBinary() && sendBinaryResponse(serverOp, response, found)) {
            return;
        }

        // The output a declared response's when reads: the mapped body, or the document
        // forwarded as is, read before its entity is set so a stream is not consumed twice
        boolean selects = ResponseSelection.applies(serverOp);
        String mapped = null;
        JsonNode rawOutput = null;
        // Apply output mappings if present or forward the raw entity
        if (serverOp.getOutputParameters() != null && !serverOp.getOutputParameters().isEmpty()) {
            try {
                mapped = mapOutputParameters(serverOp, found, inputParameters);

                if (mapped != null) {
                    response.setEntity(mapped, MediaType.APPLICATION_JSON);
                } else {
                    rawOutput = selects ? documentOf(found) : null;
                    response.setEntity(rawEntityOf(found));
                }
            } catch (OutputSelectionException e) {
                sendSelectionError(response, e);
                commit(serverOp, response);
                return;
            } catch (Exception e) {
                sendError(response, Status.SERVER_ERROR_INTERNAL, "Failed to map output parameters",
                        "Failed to map output parameters", e);
                commit(serverOp, response);
                return;
            }
        } else {
            mapped = directCall ? stepExecutor.mapOperationOutput(found) : null;
            if (mapped != null) {
                response.setEntity(mapped, MediaType.APPLICATION_JSON);
            } else {
                rawOutput = selects ? documentOf(found) : null;
                response.setEntity(rawEntityOf(found));
            }
        }

        String body = mapped;
        JsonNode raw = rawOutput;
        commitSelected(serverOp, response, () -> new Answered(
                guardParameters != null ? guardParameters.get() : inputParameters,
                body != null ? readJson(body) : raw, documentOf(found), stepContext,
                inputParameters));
    }

    /**
     * What a declared response reads once an operation succeeded (#1546).
     *
     * @param variables what its {@code when} reads besides {@code output}: the inputs, and in an
     *        operation with steps the step outputs and outcomes
     * @param output the operation's output: its mapped body, or the document it forwards
     * @param document what its own body and header mappings read without steps: the consumed
     *        document, or a flow's output
     * @param stepContext the step outputs its body and header mappings read, with steps
     * @param inputParameters the inputs the placeholders of its body mappings read
     */
    private record Answered(Map<String, Object> variables, JsonNode output, JsonNode document,
            StepExecutionContext stepContext, Map<String, Object> inputParameters) {
    }

    /**
     * Commit a successful answer of {@code serverOp}, after selecting its declared response when
     * it declares any (#1546). An operation that selects nothing commits as before, and
     * {@code answered} is never called.
     */
    private void commitSelected(RestServerOperationSpec serverOp, Response response,
            Supplier<Answered> answered) {
        if (ResponseSelection.applies(serverOp)) {
            selectResponse(serverOp, response, answered);
        }
        commit(serverOp, response);
    }

    /**
     * Select the declared response that answers, and set its status, its own body and its
     * headers. A {@code when} that cannot be evaluated, or a body that cannot be built, fails
     * the request with {@code 500} and a reference, as a failing guard does.
     */
    private void selectResponse(RestServerOperationSpec serverOp, Response response,
            Supplier<Answered> answered) {
        String where = resourceSpec.getPath() + " " + serverOp.getMethod();
        try {
            Answered answer = answered.get();
            Map<String, Object> variables = answer.variables() != null
                    ? new HashMap<>(answer.variables()) : new HashMap<>();
            // The output wins over an input or a step of the same name
            variables.put(ResponseSelection.OUTPUT,
                    answer.output() != null ? answer.output() : NullNode.getInstance());
            ResponseSelection.Selected selected = ResponseSelection.select(serverOp, variables,
                    capability.getGuardEvaluationLimit());
            if (selected == null) {
                return;
            }
            RestResponseSpec declared = selected.response();
            if (declared.declaresBody()) {
                String body = answer.stepContext() != null
                        ? stepExecutor.resolveStepMappings(declared.getMappings(),
                                declared.getOutputParameters(), answer.stepContext())
                        // An answer without a body still gets the response's own values:
                        // its mappings find nothing in a null document
                        : mapBody(declared.getOutputParameters(),
                                answer.document() != null ? answer.document()
                                        : NullNode.getInstance(),
                                answer.inputParameters());
                response.setEntity(body != null ? body : "null", MediaType.APPLICATION_JSON);
            }
            response.setStatus(Status.valueOf(selected.status()));
            setDeclaredHeaders(where, selected, answer, response);
        } catch (OutputSelectionException e) {
            sendSelectionError(response, e);
        } catch (Exception e) {
            sendError(response, Status.SERVER_ERROR_INTERNAL, "Failed to select the response",
                    "Failed to select a declared response of REST operation '" + where + "'", e);
        }
    }

    /**
     * Set the {@code Retry-After} and {@code Location} headers of the selected response. A value
     * that is missing or cannot be sent is not sent, with a warning once per operation, header
     * and reason that never carries the value: see {@link ResponseSelection#retryAfter} and
     * {@link ResponseSelection#location}.
     */
    private void setDeclaredHeaders(String where, ResponseSelection.Selected selected,
            Answered answer, Response response) {
        RestResponseSpec declared = selected.response();
        if (!declared.declaresHeaders()) {
            return;
        }
        for (Map.Entry<String, RestResponseHeaderSpec> entry : declared.getHeaders().entrySet()) {
            String name = entry.getKey();
            RestResponseHeaderSpec header = entry.getValue();
            if (header == null) {
                continue;
            }
            Object value = header.getValue() != null ? header.getValue()
                    : ResponseSelection.scalar(stepExecutor.readMapping(header.getMapping(),
                            answer.document(), answer.stepContext()));
            if (value == null) {
                warnDroppedHeader(where, selected.code(), name, "its mapping found no value");
            } else if (DeclaredResponseValidator.RETRY_AFTER.equals(name)) {
                Date date = ResponseSelection.retryAfter(value, System.currentTimeMillis());
                if (date != null) {
                    response.setRetryAfter(date);
                } else {
                    warnDroppedHeader(where, selected.code(), name,
                            "its value is neither a number of seconds nor an HTTP date");
                }
            } else if (DeclaredResponseValidator.LOCATION.equals(name)) {
                String location = ResponseSelection.location(value,
                        response.getRequest() != null ? response.getRequest().getResourceRef()
                                : null);
                if (location != null) {
                    response.setLocationRef(ForwardResponseHeaders.verbatim(location));
                } else {
                    warnDroppedHeader(where, selected.code(), name, "its value is neither a"
                            + " relative reference nor a URL on the origin the request reached");
                }
            }
        }
    }

    private void warnDroppedHeader(String where, String code, String name, String reason) {
        if (droppedHeaderWarnings.add(where + "|" + code + "|" + name + "|" + reason)) {
            Context.getCurrentLogger().warning("REST operation '" + where + "', response '"
                    + code + "': header " + name + " is not sent, since " + reason + ".");
        }
    }

    /**
     * The body of a consumed result as a tree: its JSON document, else its text as a string;
     * {@code null} when it has no body or cannot be read.
     */
    private static JsonNode documentOf(ConsumedResult found) {
        if (found == null || !found.hasBody()) {
            return null;
        }
        try {
            JsonNode document = found.document();
            if (document != null && !document.isMissingNode()) {
                return document;
            }
        } catch (IOException | RuntimeException e) {
            // Not a document: read as text below
        }
        try {
            String text = found.text();
            return text != null ? MAPPER.getNodeFactory().stringNode(text) : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * A JSON text as a tree, or as a string when it is not one complete JSON value: text such as
     * {@code 2 rows deleted} is that string, never the number {@code 2}.
     */
    static JsonNode readJson(String text) {
        if (text == null) {
            return null;
        }
        try {
            JsonNode tree = STRICT_JSON.readTree(text);
            if (tree != null && !tree.isMissingNode()) {
                return tree;
            }
        } catch (RuntimeException e) {
            // Not one JSON value: read as text below
        }
        return MAPPER.getNodeFactory().stringNode(text);
    }

    /**
     * Status to put on the REST response for a consumed result. A Restlet-backed result keeps the
     * upstream status object as received; any other result maps its HTTP-equivalent code.
     */
    static Status statusOf(ConsumedResult result) {
        if (result instanceof RestletBackedResult restlet && restlet.restletStatus() != null) {
            return restlet.restletStatus();
        }
        return Status.valueOf(result.status());
    }

    /**
     * Unmapped body to forward on the REST response. A Restlet-backed result forwards its entity
     * byte for byte; any other result forwards its text with its media type.
     */
    static Representation rawEntityOf(ConsumedResult result) {
        if (result instanceof RestletBackedResult restlet) {
            return restlet.restletEntity();
        }
        try {
            String text = result.text();
            if (text == null) {
                return null;
            }
            String mediaType = result.mediaType();
            return new org.restlet.representation.StringRepresentation(text,
                    mediaType != null ? MediaType.valueOf(mediaType) : MediaType.APPLICATION_JSON);
        } catch (IOException e) {
            throw new IllegalStateException("Unable to read consumed result body", e);
        }
    }

    /**
     * Return the binary entity of a REST operation whose consumed operation declares
     * {@code outputRawFormat: binary} (§7.5). An upstream body that nothing read yet is streamed
     * on as it arrives (#1206, {@link RestletBackedResult#restletStream}), including the result a
     * {@code ref} flow passes on. A body that a step or a mapping already read is buffered, and so
     * is any answer in a round of input requests; a durable task refuses a binary call step.
     *
     * <p>The size cap is the per-operation {@code maxBinarySize} when declared, otherwise the REST
     * adapter-level {@code maxBinarySize} ({@code exposes.<name>.maxBinarySize}), otherwise the
     * engine default (§4.7): an advertised size above it is a {@code 500} before anything is
     * sent, and a streamed body that grows past it aborts the answer. The {@code Content-Type}
     * follows the precedence in §4.3.1: a declared {@code outputMediaType} on the consumed
     * operation wins (resolved inside {@link ConsumedResult#mediaType()}); otherwise the REST
     * response contract's declared binary media type is used; otherwise the resolved upstream
     * type; otherwise {@code application/octet-stream}. {@code outputParameters} mappings are
     * skipped with an INFO log (§4.6).</p>
     *
     * @return {@code true} when the binary entity was written (response committed); {@code false}
     *         when there were no bytes to return, so the caller falls back to the text path
     */
    private boolean sendBinaryResponse(RestServerOperationSpec serverOp, Response response,
            ConsumedResult found) {
        try {
            long maxBytes = found.operation().maxBinaryBytes(serverSpec.getMaxBinarySize());
            // Stream an upstream body not read yet, without buffering it (#1206); a body already
            // read, or a result that cannot stream, is buffered under the same cap. Not in a round
            // of input requests, which reads the answer back and refuses a binary one: a stream
            // left unread there would hold the upstream connection open.
            Representation streamed = !IN_ROUND.get()
                    && found instanceof RestletBackedResult restlet
                    ? restlet.restletStream(maxBytes) : null;
            byte[] bytes = null;
            if (streamed == null) {
                bytes = found.bytes(maxBytes);
                if (bytes == null) {
                    return false;
                }
            }

            if (serverOp.getOutputParameters() != null
                    && !serverOp.getOutputParameters().isEmpty()) {
                Context.getCurrentLogger().info(
                        "Skipping outputParameters mappings for REST operation '"
                                + resourceSpec.getPath() + " " + serverOp.getMethod()
                                + "': response is binary (" + found.mediaType() + ")");
            }

            MediaType mediaType = MediaType.valueOf(binaryMediaType(serverOp, found));
            if (streamed != null) {
                streamed.setMediaType(mediaType);
                response.setEntity(streamed);
            } else {
                // With its length: Restlet leaves it unknown otherwise, and answers chunked
                response.setEntity(new ByteArrayRepresentation(bytes, mediaType, bytes.length));
            }
            commit(serverOp, response);
            return true;
        } catch (OperationStepExecutor.BinarySizeExceededException e) {
            Context.getCurrentLogger().warning("Binary response exceeded maxBinarySize: " + e);
            response.setStatus(Status.SERVER_ERROR_INTERNAL);
            response.setEntity(
                    "Upstream response exceeded maxBinarySize (limit=" + e.getMaxBytes()
                            + " bytes)",
                    MediaType.TEXT_PLAIN);
            commit(serverOp, response);
            return true;
        } catch (IOException e) {
            sendError(response, Status.SERVER_ERROR_INTERNAL, "Error buffering binary response",
                    "Error buffering binary response", e);
            commit(serverOp, response);
            return true;
        }
    }

    /**
     * The media type of a binary answer (§4.3.1): the consumed operation's declared
     * {@code outputMediaType} (already applied by {@link ConsumedResult#mediaType()}) wins; else
     * the REST response contract's declared binary media type; else the upstream's; else
     * {@code application/octet-stream}.
     */
    private static String binaryMediaType(RestServerOperationSpec serverOp,
            ConsumedResult found) {
        String mediaType = found.mediaType();
        Optional<String> declaredRestType = serverOp.findBinaryResponseMediaType();
        String declaredUpstreamType = found.operation().outputMediaType();
        boolean hasDeclaredUpstreamType = declaredUpstreamType != null
                && !declaredUpstreamType.isBlank();
        if (!hasDeclaredUpstreamType && declaredRestType.isPresent()) {
            mediaType = declaredRestType.get();
        }
        if (mediaType == null || mediaType.isBlank()) {
            mediaType = MediaType.APPLICATION_OCTET_STREAM.getName();
        }
        return mediaType;
    }

    /**
     * Sets the {@code forward.identityHeaders} of the resource on a forwarded request, from the
     * caller's validated claims (#998). Any copy of such a header the client sent is removed first,
     * whatever its case and even when the header is in {@code trustedHeaders}, so the upstream
     * only ever receives the engine's value.
     *
     * @throws CallerClaimMissingException when a header without {@code ifMissing: omit} has no
     *         usable claim value
     */
    static void setIdentityHeaders(Request clientRequest, RestServerForwardSpec forwardSpec,
            Map<String, Object> caller) {
        List<String> missing = new ArrayList<>();
        forwardSpec.getIdentityHeaders().forEach((header, identity) -> {
            clientRequest.getHeaders().removeAll(header, true);
            String value = CallerClaims.claim(caller, identity.getClaim());
            if (value != null) {
                clientRequest.getHeaders().add(header, value);
            } else if (!identity.omitsWhenMissing()) {
                missing.add(Resolver.CALLER_ROOT + "." + CallerClaims.CLAIMS + "."
                        + identity.getClaim());
            }
        });
        if (!missing.isEmpty()) {
            throw new CallerClaimMissingException(missing);
        }
    }

    /**
     * Prepare a client request context based on a forward specification. This is used for direct
     * calls to the resource that should be forwarded to a target endpoint without going through the
     * operation steps.
     */
    boolean handleFromForwardSpec(Request request, Response response) {
        for (ClientAdapter adapter : getCapability().getClientAdapters()) {
            if (adapter instanceof HttpClientAdapter) {
                HttpClientAdapter httpAdapter = (HttpClientAdapter) adapter;
                RestServerForwardSpec forwardSpec = getResourceSpec().getForward();

                if (httpAdapter.getHttpClientSpec().getNamespace()
                        .equals(forwardSpec.getTargetNamespace())) {
                    try {
                        // Prepare the HTTP client request
                        String path = (String) request.getAttributes().get("path");
                        String normalizedPath = (path == null || path.isEmpty()) ? "" : "/" + path;
                        String baseRef = forwardTargetRef(httpAdapter.getBaseUri(),
                                normalizedPath, null);
                        Request clientRequest = new Request(request.getMethod(), baseRef);
                        clientRequest.setEntity(sized(request));
                        // The caller gets the upstream redirect, with its Location relayed by
                        // the forward rules, rather than the gateway following it (#1002)
                        clientRequest.getAttributes().put(IkanosHttpClientHelper.NO_REDIRECTS,
                                Boolean.TRUE);

                        // Copy trusted headers from the original request to the client request
                        copyTrustedHeaders(request, clientRequest,
                                getResourceSpec().getForward().getTrustedHeaders());

                        // Prepare parameters map for template resolution, with the caller's
                        // validated claims for {{auth.claims...}} templates (#998)
                        Map<String, Object> parameters = new ConcurrentHashMap<>();
                        Map<String, Object> caller = CallerClaims.of(request);
                        CallerClaims.putInto(parameters, caller);

                        // Resolve client input parameters first so authentication templates
                        // (e.g. bearer token from environment) can be resolved correctly
                        Resolver.resolveInputParametersToRequest(clientRequest,
                                httpAdapter.getHttpClientSpec().getInputParameters(), parameters);

                        // The caller's query, filtered with the same inputs and bindings that
                        // authentication renders the consumed API key name with, goes before
                        // the adapter's own query parameters
                        String resolvedRef = clientRequest.getResourceRef().toString();
                        String query = filterForwardedQuery(request.getResourceRef().getQuery(),
                                forwardExcludedQueryNames(httpAdapter, parameters,
                                        appendedQuery(baseRef, resolvedRef)));
                        if (query != null && !query.isEmpty() && signsWithAwsSigV4(
                                httpAdapter.getHttpClientSpec().getAuthentication())) {
                            return refuseCallerQuery(response, forwardSpec.getTargetNamespace());
                        }
                        clientRequest.setResourceRef(withCallerQuery(httpAdapter.getBaseUri(),
                                normalizedPath, baseRef, resolvedRef, query));

                        // Set any authentication needed on the client request
                        Response firstResponse = new Response(clientRequest);
                        // The caller's credential is forwarded only when Authorization is a
                        // trusted header: when the target declares no authentication,
                        // ConsumedAuthentication copies the inbound challenge response (#1010)
                        Request credentialSource = isTrustedHeader(
                                forwardSpec.getTrustedHeaders(), "Authorization") ? request : null;
                        httpAdapter.setChallengeResponse(credentialSource, clientRequest,
                                clientRequest.getResourceRef().toString(), parameters);

                        // Identity headers last, so no client copy survives, trusted or not
                        setIdentityHeaders(clientRequest, forwardSpec, caller);

                        // Send the request to the target endpoint
                        // With oauth2, a 401 renews the token and sends the request once
                        // more, unless its body is streamed from the caller (#1218)
                        Response clientResponse = OAuth2Retry.handle(
                                httpAdapter.getHttpClient(), clientRequest, firstResponse,
                                httpAdapter.getTokenManager());
                        int forwardedStatus = clientResponse.getStatus().getCode();
                        if (ConsumedResult.noResponseReceived(forwardedStatus)) {
                            clientResponse.release();
                            return sendUpstreamUnreachable(response, forwardedStatus,
                                    "Forward to '" + forwardSpec.getTargetNamespace() + "'",
                                    clientResponse.getStatus().getThrowable());
                        }
                        // With an `authentication` on the consumed adapter, the upstream judged
                        // Ikanos' own credential, not the caller's: a 401 then means that
                        // credential is broken, which the caller can neither fix nor needs to
                        // know, so it gets a 502 and the upstream's challenge is never relayed.
                        boolean ownCredential =
                                httpAdapter.getHttpClientSpec().getAuthentication() != null;
                        if (ownCredential && forwardedStatus == Status.CLIENT_ERROR_UNAUTHORIZED
                                .getCode()) {
                            clientResponse.release();
                            sendError(response, Status.SERVER_ERROR_BAD_GATEWAY,
                                    "An upstream call failed", "Forward to '"
                                            + forwardSpec.getTargetNamespace()
                                            + "' was refused the consumed adapter's credential "
                                            + "(HTTP 401)",
                                    null);
                            return true;
                        }
                        response.setStatus(clientResponse.getStatus());
                        response.setEntity(clientResponse.getEntity());
                        ForwardResponseHeaders.relay(clientResponse, response,
                                forwardSpec.getTrustedResponseHeaders(), httpAdapter.getBaseUri(),
                                !ownCredential, droppedLocationWarnings,
                                new ForwardResponseHeaders.Exposure(getResourceSpec().getPath(),
                                        ForwardResponseHeaders.injectedQueryNames(
                                                clientRequest.getResourceRef().getQuery(),
                                                request.getResourceRef().getQuery()),
                                        getServerSpec().getAuthentication() != null,
                                        httpAdapter.getHttpClientSpec().getAuthentication()
                                                instanceof AwsSigV4AuthenticationSpec));
                        response.commit();
                        return true;
                    } catch (StandardRequestHeaders.InvalidPreconditionException e) {
                        // A write whose precondition cannot be parsed is refused, whether it
                        // comes from a trusted header or an adapter header input (#1001)
                        sendError(response, Status.CLIENT_ERROR_BAD_REQUEST, e.getMessage(),
                                "Invalid precondition in forward mode", e);
                        return true;
                    } catch (Exception e) {
                        sendError(response, Status.SERVER_ERROR_INTERNAL,
                                "Error while handling an HTTP client call",
                                "Error while handling HTTP client call in forward mode", e);
                        return true;
                    }
                }
            }
        }

        return false;
    }

    /**
     * @return {@code true} when a consumed adapter with this authentication signs its calls with
     *         {@code awsSigV4}
     */
    static boolean signsWithAwsSigV4(AuthenticationSpec authentication) {
        return authentication instanceof AwsSigV4AuthenticationSpec;
    }

    /**
     * Answers {@code 400} to a forwarded request that carries a query parameter for a target that
     * signs with {@code awsSigV4}. The signature would cover the caller's query with the
     * operator's credentials, and S3 reads a query name such as {@code acl}, {@code tagging} or
     * {@code versionId} as part of the operation, so a caller could turn a forwarded read or
     * write into another one. The adapter's own query input parameters and the query of its
     * {@code baseUri} are not the caller's, and still go out; the parameters the forward drops
     * anyway, such as the exposed API key, don't count.
     */
    private boolean refuseCallerQuery(Response response, String targetNamespace) {
        response.setStatus(Status.CLIENT_ERROR_BAD_REQUEST);
        response.setEntity("A forward to '" + targetNamespace + "' takes no query parameter: the"
                + " target signs with awsSigV4, so the query would be signed with the operator's"
                + " credentials.", MediaType.TEXT_PLAIN);
        return true;
    }

    /**
     * @return {@code true} when {@code name} is listed in {@code trustedHeaders}, ignoring case
     */
    static boolean isTrustedHeader(Iterable<String> trustedHeaders, String name) {
        if (trustedHeaders == null) {
            return false;
        }
        for (String trustedHeader : trustedHeaders) {
            if (name.equalsIgnoreCase(trustedHeader)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The inbound entity, with the size its {@code Content-Length} header gives when Restlet left
     * it unknown, so that the forward sends it with that {@code Content-Length} rather than
     * chunked: S3 and MinIO refuse an unsized body that isn't aws-chunked (#954).
     */
    static Representation sized(Request request) {
        Representation entity = request.getEntity();
        if (entity != null && entity.getSize() == Representation.UNKNOWN_SIZE) {
            String length = request.getHeaders().getFirstValue("Content-Length", true);
            if (length != null) {
                try {
                    long size = Long.parseLong(length.trim());
                    if (size >= 0) {
                        entity.setSize(size);
                    }
                } catch (NumberFormatException e) {
                    // Left unknown: the entity is sent chunked
                }
            }
        }
        return entity;
    }

    /**
     * Target of a forwarded request: the consumed adapter's base URI, the captured path, and the
     * incoming query string as received, neither decoded nor re-encoded, so that the upstream sees
     * what the caller sent (#953), once {@link #filterForwardedQuery} has removed the names of
     * {@link #forwardExcludedQueryNames}. When the base URI already has a query, the captured
     * path goes before it and the incoming query is joined to it with {@code &}. Query input
     * parameters of the adapter are appended after it.
     */
    static String forwardTargetRef(String baseUri, String normalizedPath, String rawQuery) {
        int queryStart = baseUri.indexOf('?');
        String basePath = queryStart < 0 ? baseUri : baseUri.substring(0, queryStart);
        String baseQuery = queryStart < 0 ? "" : baseUri.substring(queryStart + 1);

        String query = baseQuery;
        if (rawQuery != null && !rawQuery.isEmpty()) {
            query = query.isEmpty() ? rawQuery : query + '&' + rawQuery;
        }
        String targetRef = basePath + normalizedPath;
        return query.isEmpty() ? targetRef : targetRef + '?' + query;
    }

    /**
     * The forwarded target once the adapter's query input parameters are appended to
     * {@code baseRef}: the caller's filtered query goes between the base URI's query and those
     * parameters, as {@link #forwardTargetRef} places it.
     *
     * @param resolvedRef {@code baseRef} with the adapter's query parameters appended
     */
    static String withCallerQuery(String baseUri, String normalizedPath, String baseRef,
            String resolvedRef, String callerQuery) {
        if (callerQuery == null || callerQuery.isEmpty()) {
            return resolvedRef;
        }
        String adapterQuery = appendedQuery(baseRef, resolvedRef);
        return forwardTargetRef(baseUri, normalizedPath,
                adapterQuery.isEmpty() ? callerQuery : callerQuery + '&' + adapterQuery);
    }

    /**
     * The query that the adapter's query input parameters appended to {@code baseRef}.
     *
     * @param resolvedRef {@code baseRef} with the adapter's query parameters appended
     * @return that query, empty when no parameter was appended
     */
    static String appendedQuery(String baseRef, String resolvedRef) {
        return resolvedRef.startsWith(baseRef) && resolvedRef.length() > baseRef.length()
                ? resolvedRef.substring(baseRef.length() + 1) : "";
    }

    /**
     * Names of the query parameters a forwarded request must not take from the caller: the
     * exposed adapter's API key when its placement is {@code query}, which must not reach the
     * upstream, and the parameters the consumed adapter sets itself, the names in the query of its
     * {@code baseUri}, the wire names of its {@code in: query} input parameters that declare a
     * {@code value} or a {@code template}, which the operator owns even when they resolve to
     * nothing, the names that its other {@code in: query} input parameters actually sent (one
     * that resolved to no value sends nothing, so the caller's value of that name is kept) and its
     * API key when its placement is {@code query}, which the caller must not repeat or override.
     * The exposed API key name is rendered with the capability bindings; the consumed one with the
     * resolved adapter inputs and the bindings, as authentication renders it.
     *
     * @param parameters the adapter's resolved input parameters
     * @param adapterQuery the query the adapter's input parameters appended, as
     *        {@link #appendedQuery} returns it
     */
    Set<String> forwardExcludedQueryNames(HttpClientAdapter httpAdapter,
            Map<String, Object> parameters, String adapterQuery) {
        Map<String, Object> bindings = getCapability().getBindings() != null
                ? getCapability().getBindings() : Map.of();
        Set<String> names = new HashSet<>(baseUriQueryNames(httpAdapter.getBaseUri()));
        names.addAll(queryNames(adapterQuery));
        names.addAll(
                templatedQueryInputNames(httpAdapter.getHttpClientSpec().getInputParameters()));
        addQueryApiKeyName(getServerSpec().getAuthentication(), bindings, names);
        addQueryApiKeyName(httpAdapter.getHttpClientSpec().getAuthentication(),
                ConsumedAuthentication.withBindings(parameters, bindings), names);
        return names;
    }

    /**
     * Wire names of the {@code in: query} input parameters that declare a {@code value} or a
     * {@code template}. The operator owns such a parameter whether or not it resolves to a value,
     * so the caller can never supply it in its place.
     *
     * @return the names, empty when {@code specs} is null
     */
    static Set<String> templatedQueryInputNames(List<InputParameterSpec> specs) {
        Set<String> names = new HashSet<>();
        if (specs == null) {
            return names;
        }
        for (InputParameterSpec spec : specs) {
            if ("query".equalsIgnoreCase(spec.getIn())
                    && (spec.getValue() != null || spec.getTemplate() != null)) {
                names.add(spec.getWireName() != null && !spec.getWireName().isBlank()
                        ? spec.getWireName() : spec.getName());
            }
        }
        return names;
    }

    /**
     * Names of the query parameters pinned in a base URI, percent-decoded the way
     * {@link #filterForwardedQuery} decodes the caller's names, so a caller cannot repeat them
     * (an upstream that takes the last value would then use the caller's).
     *
     * @return the names, empty when the base URI is null or has no query
     */
    static Set<String> baseUriQueryNames(String baseUri) {
        int queryStart = baseUri == null ? -1 : baseUri.indexOf('?');
        return queryStart < 0 ? new HashSet<>() : queryNames(baseUri.substring(queryStart + 1));
    }

    /**
     * Names of the pairs of a raw query string, percent-decoded the way
     * {@link #filterForwardedQuery} decodes the caller's names.
     *
     * @return the names, empty when the query is null or empty
     */
    static Set<String> queryNames(String rawQuery) {
        Set<String> names = new HashSet<>();
        if (rawQuery == null || rawQuery.isEmpty()) {
            return names;
        }
        for (String pair : rawQuery.split("&")) {
            int equals = pair.indexOf('=');
            String rawName = equals < 0 ? pair : pair.substring(0, equals);
            if (!rawName.isEmpty()) {
                names.add(decodeQueryName(rawName));
            }
        }
        return names;
    }

    private static void addQueryApiKeyName(AuthenticationSpec authentication,
            Map<String, Object> bindings, Set<String> names) {
        if (authentication instanceof ApiKeyAuthenticationSpec apiKey && apiKey.isQueryPlacement()
                && apiKey.getKey() != null) {
            names.add(Secrets.resolve(apiKey.getKey(), bindings));
        }
    }

    /**
     * Removes from a raw query string every pair whose name is in {@code excludedNames}. A name is
     * compared once percent-decoded as UTF-8, with {@code +} read as a space, the way the server
     * side reads the query when it checks an API key, so {@code api%5Fkey} matches
     * {@code api_key}; the comparison is case-sensitive. The pairs that remain are forwarded as
     * received, neither decoded nor re-encoded, in their order. A name that cannot be decoded is
     * compared as received.
     *
     * @return the filtered query, empty when every pair is removed, or {@code null} if
     *         {@code rawQuery} is null
     */
    static String filterForwardedQuery(String rawQuery, Set<String> excludedNames) {
        if (rawQuery == null || rawQuery.isEmpty() || excludedNames.isEmpty()) {
            return rawQuery;
        }
        StringJoiner kept = new StringJoiner("&");
        for (String pair : rawQuery.split("&", -1)) {
            int equals = pair.indexOf('=');
            String rawName = equals < 0 ? pair : pair.substring(0, equals);
            if (!excludedNames.contains(decodeQueryName(rawName))) {
                kept.add(pair);
            }
        }
        return kept.toString();
    }

    private static String decodeQueryName(String rawName) {
        try {
            return URLDecoder.decode(rawName, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return rawName;
        }
    }

    /**
     * Copy a set of trusted headers from one request to another. A standard header (If-None-Match,
     * Accept, …) is set through the Restlet property the connector writes it from, since Restlet
     * drops it when added as a raw header (#1001). When the caller sent a header on several lines,
     * a list-valued standard header is forwarded with its lines joined ({@code ", "}, or
     * {@code "; "} for Cookie), a single-valued one (Authorization, Range, a date, …) with its
     * first line, and any other header line by line, as sent. A header that describes the body
     * (Content-Type, …) is already forwarded with the entity.
     *
     * <p>A value that cannot be parsed is not forwarded, with a warning that names the header but
     * not the value, and a Range is not forwarded either when its If-Range is dropped. For a
     * precondition (If-Match, If-None-Match, If-Unmodified-Since, If-Range) on a method that is
     * not safe, the call fails instead: forwarding the write without its precondition would turn
     * it into an unconditional write.</p>
     *
     * @throws StandardRequestHeaders.InvalidPreconditionException when a precondition of an
     *         unsafe request cannot be parsed
     */
    void copyTrustedHeaders(Request from, Request to, Iterable<String> trustedHeaders) {
        if (trustedHeaders == null) {
            return;
        }

        for (String trustedHeader : trustedHeaders) {
            String[] lines = from.getHeaders().getValuesArray(trustedHeader, true);

            if (lines.length == 0 || StandardRequestHeaders.isEntityHeader(trustedHeader)) {
                continue;
            }
            if (!StandardRequestHeaders.isSetThroughProperty(trustedHeader)) {
                for (String line : lines) {
                    to.getHeaders().add(trustedHeader, line);
                }
                continue;
            }
            String headerValue = StandardRequestHeaders.isListValued(trustedHeader)
                    ? String.join("Cookie".equalsIgnoreCase(trustedHeader) ? "; " : ", ", lines)
                    : lines[0];
            // A refused If-Range also removes the Range, set before or after it, by any
            // source (StandardRequestHeaders.IF_RANGE_REFUSED)
            if (!StandardRequestHeaders.setOrDrop(to, trustedHeader, headerValue)) {
                Context.getCurrentLogger().warning("Trusted header '" + trustedHeader
                        + "' was not forwarded: its value cannot be parsed");
            }
        }
    }

    /**
     * Map client response to the operation's declared outputParameters and return a JSON string to
     * send to the client. Returns {@code "null"} when the declared body mappings find nothing in
     * the document (#1547), and null when there is no JSON document or no body mapping, where the
     * caller falls back to the raw entity.
     * 
     * Handles conversion to JSON if outputRawFormat is specified.
     */
    String mapOutputParameters(RestServerOperationSpec serverOp,
            ConsumedResult found) throws IOException {
        return mapOutputParameters(serverOp, found, null);
    }

    /**
     * Same as {@link #mapOutputParameters(RestServerOperationSpec, ConsumedResult)}, with the
     * operation's inputs, which the {@code {{name}}} placeholders of its mappings read (#1104).
     *
     * @throws OutputSelectionException when a {@code select: single} mapping matches no element,
     *         or several
     */
    String mapOutputParameters(RestServerOperationSpec serverOp,
            ConsumedResult found, Map<String, Object> inputParameters) throws IOException {
        if (found == null || !found.hasBody()) {
            return null;
        }

        return mapBody(serverOp.getOutputParameters(), found.document(), inputParameters);
    }

    /**
     * Map {@code root} by mapped output parameters, as an operation's {@code outputParameters}
     * map its consumed document: the first body parameter that finds a value wins.
     *
     * @return the JSON text, {@code "null"} when the declared body mappings find nothing in a
     *         JSON document (#1547), or {@code null} when there is no document or no body mapping
     */
    String mapBody(List<OutputParameterSpec> outputParameters, JsonNode root,
            Map<String, Object> inputParameters) throws IOException {
        if (root == null || outputParameters == null) {
            return null;
        }

        boolean declared = false;
        for (OutputParameterSpec outputParameter : outputParameters) {
            if ("body".equalsIgnoreCase(inOrDefault(outputParameter))) {
                declared |= OperationStepExecutor.declaresMapping(outputParameter);
                ObjectMapper mapper = MAPPER;
                JsonNode mapped;
                try {
                    // Charged as each value is placed, past the bound the call fails
                    mapped = Resolver.resolveExposedOutputMappings(outputParameter, root,
                            mapper, inputParameters);
                } catch (MappedOutputSize.TooLargeException e) {
                    throw e.getCause();
                }

                if (mapped != null && !(mapped instanceof NullNode)) {
                    return mapper.writeValueAsString(mapped);
                }
            }
        }

        // A declared body mapping that finds nothing is null, never the raw document it read:
        // a selection that keeps nothing (#1104), and any other mapping, such as $.rows[0].body
        // on a statement that found no row (#1547). A scalar document still falls back to the
        // raw body, as in OperationStepExecutor
        return declared && root.isContainer() ? "null" : null;
    }

    /**
     * Return the `in` value for a spec, defaulting to "body" when missing.
     */
    String inOrDefault(OutputParameterSpec spec) {
        if (spec == null)
            return "body";
        String in = spec.getIn();
        return in == null ? "body" : in;
    }

    public Capability getCapability() {
        return capability;
    }

    public RestServerSpec getServerSpec() {
        return serverSpec;
    }

    public RestServerResourceSpec getResourceSpec() {
        return resourceSpec;
    }

}
