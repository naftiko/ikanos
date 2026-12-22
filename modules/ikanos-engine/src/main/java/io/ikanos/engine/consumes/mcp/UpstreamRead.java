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
package io.ikanos.engine.consumes.mcp;

import java.util.List;
import java.util.Map;
import io.ikanos.durable.ActionFailedException;
import io.ikanos.durable.ActionOutcome;
import io.ikanos.durable.Command;
import io.ikanos.durable.ExecutionResult;
import io.ikanos.durable.Failure;
import io.ikanos.durable.Interpreter;
import io.ikanos.durable.NodePath;
import io.ikanos.engine.consumes.oauth2.TokenUnavailableException;
import io.ikanos.engine.execution.DurableScope;
import io.ikanos.engine.execution.StepOutcomes;
import io.ikanos.engine.exposes.mcp.model.McpResultType;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * One {@code resources/read} (of a resource, or of a skill's {@code SKILL.md}) or
 * {@code prompts/get} to an upstream MCP server, the sibling of
 * {@link UpstreamCall} for what is read rather than called.
 *
 * <p>Inside a journaled run, the request is one action of a small journaled run of its own,
 * {@code read}: a restart restores what it recorded, so the upstream is not asked twice and the
 * run gets the same content. Without a journal, the request is sent directly. Either way it is sent
 * once: an upstream that answers with a question, which no read or get declares it may ask
 * ({@code mayElicit} is a tool's), fails it. A resource the upstream says does not exist fails it
 * with the {@code not-found} outcome, which a step's success criteria may accept.</p>
 */
final class UpstreamRead {

    /** Error class, in the journal, of a read of a resource that does not exist. */
    static final String NOT_FOUND_CLASS = "upstream-not-found";

    private static final NodePath READ = NodePath.of("read");
    private static final ObjectMapper JSON = IkanosMappers.json();

    private final McpClientAdapter adapter;
    private final RestletUpstreamTransport transport;
    private final String method;
    private final String target;
    private final ObjectNode params;
    private final Map<String, Object> templates;

    /**
     * @param method {@code resources/read} or {@code prompts/get}
     * @param target the consumed resource's, prompt's or skill's local name, which failures name
     * @param params the request's params: {@code uri}, or {@code name} and {@code arguments}
     */
    UpstreamRead(McpClientAdapter adapter, RestletUpstreamTransport transport, String method,
            String target, ObjectNode params, Map<String, Object> templates) {
        this.adapter = adapter;
        this.transport = transport;
        this.method = method;
        this.target = target;
        this.params = params;
        this.templates = templates;
    }

    /** Sends the request, or restores what a journaled run recorded of it, and returns the result. */
    JsonNode run() {
        if (!DurableScope.isJournaled()) {
            return send();
        }
        ExecutionResult result = DurableScope.runJournaled(interpreter(), action -> {
            try {
                return send();
            } catch (InsufficientScopeException e) {
                throw new ActionFailedException(new Failure(
                        InsufficientScopeException.FAILURE_CLASS, e.toRecord()), e);
            } catch (TokenUnavailableException e) {
                throw new ActionFailedException(new Failure(TokenUnavailableException.FAILURE_CLASS,
                        e.toRecord()), e);
            } catch (McpClientException e) {
                throw new ActionFailedException(new Failure(
                        StepOutcomes.NOT_FOUND.equals(e.stepOutcome()) ? NOT_FOUND_CLASS
                                : "upstream", e.getMessage()), e);
            }
        }).orElseThrow();
        if (result instanceof ExecutionResult.Completed completed) {
            return (JsonNode) completed.result();
        }
        if (!(result instanceof ExecutionResult.Failed failed)) {
            throw new McpClientException(describe() + " did not complete");
        }
        Failure failure = failed.failure();
        if (TokenUnavailableException.FAILURE_CLASS.equals(failure.errorClass())) {
            throw TokenUnavailableException.fromRecord(failure.message());
        }
        if (InsufficientScopeException.FAILURE_CLASS.equals(failure.errorClass())) {
            throw InsufficientScopeException.fromRecord(failure.message());
        }
        throw new McpClientException(failure.message(),
                NOT_FOUND_CLASS.equals(failure.errorClass()) ? StepOutcomes.NOT_FOUND
                        : StepOutcomes.FAILURE);
    }

    /** The sub-run's Interpreter: one action, whose outcome ends the run. */
    private static Interpreter interpreter() {
        return view -> {
            var outcome = view.outcome(READ);
            if (outcome.isEmpty()) {
                return List.of(new Command.ScheduleAction(READ, JSON.createObjectNode(), null));
            }
            if (outcome.get() instanceof ActionOutcome.Failed failed) {
                return List.of(new Command.Fail(failed.failure()));
            }
            return List.of(new Command.Complete(((ActionOutcome.Succeeded) outcome.get()).value()));
        };
    }

    /** Sends the request once, and refuses any answer but a complete result. */
    private JsonNode send() {
        JsonNode result = transport.call(method, target, params, templates);
        String type = result.path(McpResultType.FIELD)
                .asString(McpResultType.COMPLETE.wireValue());
        if (McpResultType.INPUT_REQUIRED.wireValue().equals(type)) {
            throw new McpClientException(describe() + " asked for input, which only a consumed"
                    + " tool may do (mayElicit)");
        }
        if (!McpResultType.COMPLETE.wireValue().equals(type)) {
            throw new McpClientException(describe() + " answered '" + type
                    + "', which is not a result type Ikanos handles");
        }
        return result;
    }

    private String describe() {
        String kind = UpstreamMethods.PROMPTS_GET.equals(method) ? "prompt "
                : adapter.getMcpClientSpec().getSkills().containsKey(target) ? "skill "
                : "resource ";
        return "Upstream MCP " + kind + adapter.getNamespace() + "." + target;
    }
}
