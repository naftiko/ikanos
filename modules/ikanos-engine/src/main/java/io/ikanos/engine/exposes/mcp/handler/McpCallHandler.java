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
package io.ikanos.engine.exposes.mcp.handler;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.ikanos.engine.exposes.CallerBinding;
import io.ikanos.engine.exposes.mcp.McpServerAdapter;
import io.ikanos.engine.exposes.mcp.model.HandlerResult;
import io.ikanos.engine.exposes.mcp.model.McpHeader;
import io.ikanos.engine.exposes.mcp.model.McpRequestContext;
import io.ikanos.engine.exposes.mcp.processor.DispatchPostProcessor;
import io.ikanos.engine.exposes.mcp.processor.DispatchPreProcessor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import io.ikanos.engine.exposes.mcp.InputRequests;
import tools.jackson.databind.node.ObjectNode;
import io.ikanos.durable.ExecutionId;
import io.ikanos.durable.NodePath;
import io.ikanos.engine.execution.ClientRequests;
import io.ikanos.engine.execution.ExecutionInputs;
import io.ikanos.engine.execution.InputRequiredException;
import io.ikanos.engine.exposes.mcp.McpCallContext;
import io.ikanos.engine.exposes.mcp.McpRequestState;
import io.ikanos.engine.exposes.mcp.InlineRounds;
import io.ikanos.engine.exposes.mcp.McpTaskService;
import io.ikanos.engine.exposes.mcp.model.HandlerFailureResult;
import io.ikanos.engine.exposes.mcp.model.HandlerSuccessResult;
import io.ikanos.engine.exposes.mcp.model.McpResultType;
import io.ikanos.engine.exposes.mcp.model.RequestClientCapabilities;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.OperationStepElicitSpec;

import static io.ikanos.engine.exposes.mcp.model.JsonRpcError.MISSING_REQUIRED_CLIENT_CAPABILITY;
import static io.ikanos.engine.util.JsonRpcResponseBuilder.buildJsonRpcError;

/**
 * A common base class for all MCP handlers.
 */
public abstract class McpCallHandler {

    protected final ObjectMapper MAPPER = IkanosMappers.json();
    protected final McpServerAdapter adapter;
    private final List<McpHeader> requiredHeaders;
    private final List<DispatchPreProcessor> preProcessors;
    private final List<DispatchPostProcessor> postProcessors;

    public McpCallHandler(McpServerAdapter adapter,
                             List<McpHeader> requiredHeaders,
                             List<DispatchPreProcessor> preProcessors,
                             List<DispatchPostProcessor> postProcessors) {
        this.adapter = adapter;
        this.requiredHeaders = requiredHeaders;
        this.preProcessors = preProcessors;
        this.postProcessors = postProcessors;
    }

    /**
     * Handles an MCP call for this handler.
     * @param requestBody the JsonRpc request's body.
     * @return the handler's result.
     */
    public abstract HandlerResult handle(JsonNode requestBody);

    /**
     * Handles an MCP call with what the request asks of the endpoint beyond its body, such as a
     * tag filter on the endpoint URL. Handlers that ignore the context keep the default, which
     * delegates to {@link #handle(JsonNode)}.
     * @param requestBody the JsonRpc request's body.
     * @param context the request's context; {@link McpRequestContext#DEFAULT} when it asks for
     *        nothing.
     * @return the handler's result.
     */
    public HandlerResult handle(JsonNode requestBody, McpRequestContext context) {
        return handle(requestBody);
    }

    /**
     * Get the list of headers that are required by this handler.
     * @return the list of headers required by this handler.
     */
    public List<McpHeader> getRequiredHeaders() {
        return requiredHeaders;
    }

    /**
     * Get the list of pre-processors to apply to incoming requests before invoking
     * the handler.
     * @return the list of pre-processors to run.
     */
    public List<DispatchPreProcessor> getPreProcessors() {
        return preProcessors;
    }

    /**
     * Get the list of post-processors to apply to outgoing responses after invoking
     * the handler.
     * @return the list of post-processors to run.
     */
    public List<DispatchPostProcessor> getPostProcessors() {
        return postProcessors;
    }

    /**
     * Runs one round of a multi round-trip request (MCP {@code 2026-07-28}). Answers collected in
     * earlier rounds travel in the sealed {@code requestState}, this round's in
     * {@code inputResponses}; both are made available to {@code elicit} steps while {@code run}
     * executes. When a step still asks for input, the result is an {@code InputRequiredResult},
     * or a {@code -32021} error when the request did not declare the elicitation capability.
     *
     * @param label     what is asked for, for the error message (e.g. {@code "Tool 'x'"})
     * @param name      the tool name or resource URI, bound into the request state
     * @param arguments the request arguments, bound into the request state; may be {@code null}
     * @throws IllegalArgumentException when the presented request state fails verification
     * @throws Exception what {@code run} throws, other than a request for input
     */
    protected HandlerResult inRounds(JsonNode idNode, JsonNode params, String label, String name,
            JsonNode arguments, Supplier<ObjectNode> run) throws Exception {
        String principal = McpCallContext.binding(bindsToToken(name));
        String digest = McpRequestState.digest(getMethodName(), name, arguments);
        McpTaskService journal = adapter.getTaskService();
        if (journal != null && mayAsk(name)) {
            // Durable: resume a journaled execution instead of replaying the steps (§7.9).
            return inJournaledRounds(journal, idNode, params, label, name, arguments, run,
                    principal, digest);
        }
        McpRequestState.Content state = openState(params, digest);
        if (state != null) {
            // An answer that comes with more scopes raises what the call is bound to
            principal = CallerBinding.raise(state.principal(), McpCallContext.presented());
        }
        ObjectNode answers = collectAnswers(params, state);
        ObjectNode carried = state != null ? state.carried().deepCopy()
                : MAPPER.createObjectNode();
        Set<String> addressed = ConcurrentHashMap.newKeySet();
        try {
            return new HandlerSuccessResult(ExecutionInputs.replaying(byPath(answers),
                    byPath(carried), addressed, run::get));
        } catch (InputRequiredException e) {
            if (state == null) {
                // A first call seals only the early answers an elicit step of a run that started
                // could take, as a journal keeps them (#1320): an entry for a flow called later,
                // an upstream's key or a URL mode step is dropped, never answered on a retry.
                answers.retain(addressed);
            }
            // Only a mode the client declared may be sent, whoever asks: a step or an upstream.
            HandlerResult missing = missingElicitationModes(idNode, params, label, e.modes());
            if (missing != null) {
                return missing;
            }
            return new HandlerSuccessResult(
                    inputRequired(e, answers, carried, principal, digest));
        }
    }

    /**
     * Whether what a call of the entry named {@code name} leaves behind is bound to its caller's
     * token, not to its owner only: it reaches a consumed adapter with
     * {@code propagation: exchange} (#1631).
     */
    protected boolean bindsToToken(String name) {
        return false;
    }

    /**
     * Whether the entry named {@code name} may ask its caller for input. Only such entries run
     * journal-backed in a durable mode, so a call that never asks costs no execution.
     */
    protected boolean mayAsk(String name) {
        return false;
    }

    /**
     * The elicitation modes the entry named {@code name} may ask its caller in, {@code form}
     * and {@code url}; empty when it cannot ask.
     */
    protected Set<String> askModes(String name) {
        return Set.of();
    }

    /**
     * A {@code -32021} error when the request does not declare everything in {@code modes}, or
     * {@code null} when it does: each elicitation mode ({@code form}, {@code url}), and the
     * {@code sampling} and {@code roots} capabilities ({@link ClientRequests#SAMPLING},
     * {@link ClientRequests#ROOTS}). A server must not send a client a request it did not
     * declare, and an empty {@code elicitation: {}} declares form only. The error names what is
     * missing in {@code requiredCapabilities}: the elicitation modes as an empty
     * {@code elicitation} when only form is and the client declares no elicitation at all, as
     * before, and by name otherwise, so a client that declares only {@code url} reads that it
     * lacks {@code form}; {@code sampling: {}} and {@code roots: {}} for those.
     *
     * @param modes what is to be asked for; when empty, form, the mode of any question
     */
    protected HandlerResult missingElicitationModes(JsonNode idNode, JsonNode params,
            String label, Set<String> modes) {
        RequestClientCapabilities capabilities = RequestClientCapabilities.from(params);
        Set<String> asked = modes.isEmpty() ? Set.of(OperationStepElicitSpec.FORM) : modes;
        Set<String> missing = new TreeSet<>();
        for (String mode : asked) {
            if (!ClientRequests.SAMPLING.equals(mode) && !ClientRequests.ROOTS.equals(mode)
                    && !capabilities.supportsElicitation(mode)) {
                missing.add(mode);
            }
        }
        boolean noSampling = asked.contains(ClientRequests.SAMPLING)
                && !capabilities.supportsSampling();
        boolean noRoots = asked.contains(ClientRequests.ROOTS) && !capabilities.supportsRoots();
        if (missing.isEmpty() && !noSampling && !noRoots) {
            return null;
        }
        ObjectNode required = MAPPER.createObjectNode();
        List<String> needs = new ArrayList<>();
        if (!missing.isEmpty()) {
            ObjectNode elicitation = required.putObject("elicitation");
            boolean formOnly = missing.equals(Set.of(OperationStepElicitSpec.FORM));
            if (!formOnly || capabilities.supportsElicitation()) {
                missing.forEach(elicitation::putObject);
            }
            if (missing.contains(OperationStepElicitSpec.URL)) {
                needs.add("asks for input in URL mode; it needs the elicitation capability"
                        + " with url");
            } else if (capabilities.supportsElicitation()) {
                needs.add("asks for input in form mode; it needs the elicitation capability"
                        + " with form");
            } else {
                needs.add("asks for input; it needs the elicitation capability");
            }
        }
        if (noSampling) {
            required.putObject("sampling");
            needs.add("asks the client's model for a completion; it needs the sampling"
                    + " capability");
        }
        if (noRoots) {
            required.putObject("roots");
            needs.add("asks for the client's roots; it needs the roots capability");
        }
        return missingCapability(idNode, label + " " + String.join(", and ", needs), required);
    }

    /**
     * One round of a journal-backed multi round-trip request: the first round starts a hidden
     * execution, and the sealed {@code requestState} names it, so each retry delivers its
     * {@code inputResponses} and resumes it. Steps already journaled, a write before the question
     * included, are restored, not run again.
     */
    private HandlerResult inJournaledRounds(McpTaskService journal, JsonNode idNode,
            JsonNode params, String label, String name, JsonNode arguments,
            Supplier<ObjectNode> run, String principal, String digest) throws Exception {
        // Checked before any step runs, as for a task: a -32021 carries no state, so a write
        // before the question would be journaled under an execution no retry could name, and
        // run again by the retry that declares the capability. Every mode the entry may ask in
        // is required.
        HandlerResult missing = missingElicitationModes(idNode, params, label, askModes(name));
        if (missing != null) {
            return missing;
        }
        ExecutionId executionId = null;
        int round = 0;
        String token = params.path("requestState").asString(null);
        if (token != null && !token.isEmpty()) {
            McpRequestState.Content state =
                    adapter.getRequestState().open(token, McpCallContext.presented(), digest);
            principal = state.principal();
            if (state.executionId() == null) {
                throw new IllegalArgumentException(
                        "requestState belongs to a call that replays its steps");
            }
            executionId = new ExecutionId(state.executionId());
            round = state.round();
        }
        String entry = "mrtr:" + adapter.getMcpServerSpec().getNamespace() + "/"
                + getMethodName() + "/" + name;
        InlineRounds.Round outcome = journal.inRounds(entry, principal,
                McpCallContext.presented(), arguments, executionId, round, params.get("inputResponses"), run::get);
        if (outcome.result() != null) {
            return new HandlerSuccessResult(outcome.result());
        }
        ObjectNode result = MAPPER.createObjectNode();
        result.put(McpResultType.FIELD, McpResultType.INPUT_REQUIRED.wireValue());
        result.set("inputRequests", outcome.questions());
        List<String> pending = new ArrayList<>();
        outcome.questions().propertyNames().forEach(pending::add);
        result.put("requestState", adapter.getRequestState().seal(outcome.binding(), digest,
                MAPPER.createObjectNode(), pending, outcome.executionId().value(),
                outcome.round(), null, outcome.expiresAt()));
        return new HandlerSuccessResult(result);
    }

    /**
     * Answers carried by the sealed {@code requestState}, plus this round's {@code inputResponses}
     * for keys that are outstanding. Responses to other keys are ignored, as MRTR requires. A
     * first call, without a state, takes the responses it sends before any question, those that
     * accept a form ({@link InlineRounds#earlyAnswers}): a step it reaches is answered by the
     * one under its key, and the others are ignored (SEP-2322, #1320). If the call asks, only
     * those an elicit step of a run that started could take are sealed ({@link #inRounds}).
     *
     * @throws IllegalArgumentException when the state fails verification
     */
    ObjectNode collectAnswers(JsonNode params, McpRequestState.Content state) {
        if (state == null) {
            return InlineRounds.earlyAnswers(params.get("inputResponses"));
        }
        ObjectNode answers = state.answers().deepCopy();
        JsonNode responses = params.path("inputResponses");
        for (String key : state.pending()) {
            if (responses.has(key)) {
                answers.set(key, responses.get(key));
            }
        }
        return answers;
    }

    /**
     * The sealed {@code requestState} the request presents, or {@code null} without one.
     *
     * @throws IllegalArgumentException when the state fails verification
     */
    private McpRequestState.Content openState(JsonNode params, String digest) {
        String token = params.path("requestState").asString(null);
        return token == null || token.isEmpty() ? null
                : adapter.getRequestState().open(token, McpCallContext.presented(), digest);
    }

    private static Map<NodePath, Object> byPath(ObjectNode values) {
        Map<NodePath, Object> byPath = new LinkedHashMap<>();
        values.properties().forEach(e -> byPath.put(new NodePath(e.getKey()), e.getValue()));
        return byPath;
    }

    /** The {@code InputRequiredResult} for the questions a run stopped at. */
    ObjectNode inputRequired(InputRequiredException e, ObjectNode answers, ObjectNode carried,
            String principal, String digest) {
        ObjectNode result = MAPPER.createObjectNode();
        result.put(McpResultType.FIELD, McpResultType.INPUT_REQUIRED.wireValue());
        result.set("inputRequests", InputRequests.of(e));
        List<String> pending = new ArrayList<>();
        for (InputRequiredException.Question question : e.questions()) {
            pending.add(question.key());
        }
        // A key asked again, as by an upstream that rejected its answer, is open again: its old
        // answer is dropped, so a retry without a new one never replays it for the new question.
        answers.remove(pending);
        // A URL mode step asked again keeps only its latest answer, so the state does not grow
        // with each round.
        answers.remove(e.droppedAnswers());
        // State a replay needs, such as an upstream's requestState, travels apart from the
        // answers: an upstream question keyed like it never overwrites it.
        e.carry().forEach(carried::set);
        result.put("requestState", adapter.getRequestState().sealReplay(principal, digest,
                answers, carried, pending, null));
        return result;
    }

    /** A {@code -32021} error naming the client capabilities this request needs. */
    protected HandlerResult missingCapability(JsonNode idNode, String message,
            ObjectNode required) {
        ObjectNode data = MAPPER.createObjectNode();
        data.set("requiredCapabilities", required);
        return new HandlerFailureResult(MISSING_REQUIRED_CLIENT_CAPABILITY,
                buildJsonRpcError(idNode, MISSING_REQUIRED_CLIENT_CAPABILITY.getCode(), message,
                        data));
    }

    /**
     * Get the handler's method name.
     * @return the handler's method name.
     */
    public abstract String getMethodName();
}
