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
package io.ikanos.engine.exposes;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;
import java.util.logging.Level;
import org.restlet.Context;
import org.restlet.Response;
import org.restlet.data.Status;
import tools.jackson.databind.JsonNode;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.engine.util.OperationStepExecutor;
import io.ikanos.spec.exposes.AuthorizationPolicySpec;
import io.ikanos.spec.exposes.AuthorizationSpec;
import io.ikanos.spec.exposes.ServerCallSpec;
import io.ikanos.validation.PolicyExpression;

/**
 * Asks the {@code policy} of an {@code authorization} block whether a call may go through
 * (#1068), once its scopes and claims pass and before any other upstream call.
 *
 * <p>The decision is a consumed operation ({@code call}), called with the request's inputs and
 * the caller's claims ({@code {{auth.claims.*}}}), its {@code with} applied over them. The call
 * goes through only when the operation answers {@code 2xx} with a JSON body that meets
 * {@code allow} ({@link PolicyExpression}). It fails closed: an error, a timeout, a status other
 * than {@code 2xx} or a body {@code allow} cannot read refuses the call too, and is logged under
 * an error reference. Nothing is cached: each call asks again.</p>
 *
 * <p>A refusal is a plain {@code 403}, never the {@code insufficient_scope} challenge, since no
 * other token would change the answer, and never carries the policy's answer.</p>
 */
public final class AuthorizationPolicies {

    /** The body, or JSON-RPC error message, of a call a policy refused. */
    public static final String FORBIDDEN = "Forbidden";

    /**
     * The HTTP response attribute that marks an MCP call its policy refused: the MCP server sets
     * the status from the JSON-RPC error code ({@code -32600} gives {@code 400}) after the
     * handler returns, so the MCP endpoint's filter turns the marked answer into {@code 403}
     * once the reply is written, as the authentication restlets do for a scope denial.
     */
    public static final String REFUSED_ATTRIBUTE = "io.ikanos.policy.refused";

    /** Set while a call its policy already allowed runs: the task of an MCP tool. */
    private static final ThreadLocal<Boolean> ALLOWED = new ThreadLocal<>();

    private AuthorizationPolicies() {}

    /**
     * Runs work for a call whose policy already allowed it, such as the task of an MCP tool
     * whose policy decided before the task was created: its first run does not ask again. A
     * task that runs again, answered with {@code tasks/update} or resumed at startup, asks
     * again, with the claims it runs with (none on a resume, so a policy that reads a claim
     * refuses it).
     */
    public static <T> T runAllowed(Supplier<T> work) {
        Boolean previous = ALLOWED.get();
        ALLOWED.set(Boolean.TRUE);
        try {
            return work.get();
        } finally {
            if (previous == null) {
                ALLOWED.remove();
            } else {
                ALLOWED.set(previous);
            }
        }
    }

    /** @return whether {@link #runAllowed} runs the current work. */
    public static boolean isAllowedAlready() {
        return Boolean.TRUE.equals(ALLOWED.get());
    }

    /** Marks an HTTP response as the answer to a call a policy refused. */
    public static void markRefused(Response http) {
        http.getAttributes().put(REFUSED_ATTRIBUTE, Boolean.TRUE);
    }

    /**
     * Turns the JSON-RPC error the MCP server wrote for a refused call into {@code 403}, without
     * a challenge. Only a {@code 400} answer changes: a reply already streamed keeps its status.
     */
    public static void applyRefusal(Response response) {
        if (Boolean.TRUE.equals(response.getAttributes().get(REFUSED_ATTRIBUTE))
                && Status.CLIENT_ERROR_BAD_REQUEST.equals(response.getStatus())) {
            response.setStatus(Status.CLIENT_ERROR_FORBIDDEN);
        }
    }

    /**
     * What a policy decided.
     *
     * @param allowed whether the call may go through
     * @param reference the error reference of a decision that failed, logged with its cause; or
     *        {@code null} when the policy answered
     */
    public record Decision(boolean allowed, String reference) {

        static final Decision ALLOW = new Decision(true, null);
        static final Decision DENY = new Decision(false, null);

        /**
         * @return the caller-safe message of a refusal: {@value #FORBIDDEN}, with the error
         *         reference when the decision failed
         */
        public String message() {
            return reference == null ? FORBIDDEN : ErrorReference.withReference(FORBIDDEN, reference);
        }
    }

    /**
     * A call that a policy refused, thrown by an MCP tool before it runs: the server answers it
     * with {@code 403} and a JSON-RPC error, as for a call whose token lacks a scope, without the
     * challenge.
     */
    public static final class PolicyDeniedException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        public PolicyDeniedException(Decision decision) {
            super(decision.message(), null, false, false);
        }

        /** @return the refusal among the causes of {@code error}, or {@code null} */
        public static PolicyDeniedException find(Throwable error) {
            for (Throwable cause = error; cause != null; cause = cause.getCause()) {
                if (cause instanceof PolicyDeniedException denied) {
                    return denied;
                }
            }
            return null;
        }
    }

    /** @return the policy of a requirement, or {@code null} when it has none */
    public static AuthorizationPolicySpec of(AuthorizationSpec requirement) {
        return requirement != null ? requirement.getPolicy() : null;
    }

    /**
     * Asks a policy.
     *
     * @param policy the policy, or {@code null} for none, which allows the call
     * @param inputs the request's inputs, with the caller's claims ({@link CallerClaims#putInto});
     *        not changed
     * @param executor the executor of the adapter, which resolves {@code with} and calls the
     *        consumed operation
     * @param where the call, for the log: such as {@code REST operation 'GET /records'}
     * @return the decision, never {@code null}
     */
    public static Decision decide(AuthorizationPolicySpec policy, Map<String, Object> inputs,
            OperationStepExecutor executor, String where) {
        if (policy == null) {
            return Decision.ALLOW;
        }
        String context = "Authorization policy of " + where + " (call '" + policy.getCall()
                + "')";
        ConsumedResult result = null;
        try {
            PolicyExpression rule = PolicyExpression.parse(policy.getAllow());
            Map<String, Object> parameters = new HashMap<>(inputs);
            result = executor.execute(new ServerCallSpec(policy.getCall(), policy.getWith()),
                    null, parameters, context);
            if (result == null || !result.isSuccessful()) {
                int status = result != null ? result.status() : 0;
                Throwable cause = result != null ? result.failureCause() : null;
                return failed(context + " answered status " + status + ": call refused", cause);
            }
            JsonNode answer = result.document();
            if (answer == null) {
                return failed(context + " answered no JSON body: call refused", null);
            }
            if (rule.test(answer)) {
                return Decision.ALLOW;
            }
            Context.getCurrentLogger().fine(context + " refused the call");
            return Decision.DENY;
        } catch (Exception e) {
            return failed(context + " failed: call refused", e);
        } finally {
            if (result != null) {
                result.release();
            }
        }
    }

    private static Decision failed(String context, Throwable cause) {
        return new Decision(false, ErrorReference.record(Level.WARNING, context, cause));
    }
}
