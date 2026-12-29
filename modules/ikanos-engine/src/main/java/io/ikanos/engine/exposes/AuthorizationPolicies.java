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
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.logging.Level;
import org.restlet.Context;
import org.restlet.Response;
import org.restlet.data.Status;
import tools.jackson.databind.JsonNode;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.engine.execution.DurableScope;
import io.ikanos.engine.execution.ExecutionInputs;
import io.ikanos.engine.util.OperationStepExecutor;
import io.ikanos.engine.util.Resolver;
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

    /**
     * Work that runs under {@link #runAllowed} the first time only, when {@code allowed}: a
     * task's work may run more than once (an answer, a replica that takes over while this one
     * holds the lease), and each later run asks the policy again (#1068).
     */
    public static <T> Supplier<T> allowedOnce(boolean allowed, Supplier<T> work) {
        AtomicBoolean first = new AtomicBoolean(allowed);
        return () -> first.getAndSet(false) ? runAllowed(work) : work.get();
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
            String absent = absentInput(policy, parameters, executor.getExposeNamespace());
            if (absent != null) {
                // A 'with' value whose input is absent would be dropped, and the policy asked
                // without it, as a general check: refuse instead, as for a missing claim
                return failed(context + " reads, in 'with." + absent + "', an input the call"
                        + " does not carry: call refused", null);
            }
            int timeout = policy.getTimeoutMs() != null ? policy.getTimeoutMs()
                    : DEFAULT_TIMEOUT_MS;
            try {
                result = askBounded(policy, executor, parameters, context, timeout);
            } catch (TimeoutException e) {
                return failed(context + " did not answer within " + timeout + " ms: call"
                        + " refused", null);
            }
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

    /** How long a decision may take when its policy sets no {@code timeoutMs}. */
    static final int DEFAULT_TIMEOUT_MS = 5000;

    /**
     * Calls the policy's operation on a thread of its own, waiting at most {@code timeoutMs}: a
     * consumed HTTP call has no timeout of its own, so a policy server that never answers would
     * hold the call forever. The thread starts with none of the guarded call's execution context
     * (and the decision runs outside it explicitly as well): no recorded decision is replayed,
     * no execution ID is taken from the call's journal, and no answer or carried upstream state
     * of its rounds reaches the policy. The caller's claims travel in {@code parameters}.
     */
    private static ConsumedResult askBounded(AuthorizationPolicySpec policy,
            OperationStepExecutor executor, Map<String, Object> parameters, String context,
            int timeoutMs) throws Exception {
        AtomicBoolean abandoned = new AtomicBoolean();
        Callable<ConsumedResult> ask = io.opentelemetry.context.Context.current().wrap(() -> {
            ConsumedResult answer = DurableScope.outside(() -> ExecutionInputs.outside(
                    () -> executor.execute(new ServerCallSpec(policy.getCall(),
                            policy.getWith()), null, parameters, context)));
            if (abandoned.get() && answer != null) {
                // Answered after the call was refused: nobody reads it
                answer.release();
            }
            return answer;
        });
        FutureTask<ConsumedResult> task = new FutureTask<>(ask);
        Thread.ofVirtual().name("ikanos-policy").start(task);
        try {
            return task.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            abandoned.set(true);
            if (!task.cancel(true)) {
                // It answered between the timeout and now: release what nobody will read
                try {
                    ConsumedResult late = task.get();
                    if (late != null) {
                        late.release();
                    }
                } catch (ExecutionException | java.util.concurrent.CancellationException late) {
                    // Nothing to release
                }
            }
            throw e;
        } catch (ExecutionException e) {
            throw e.getCause() instanceof Exception cause ? cause : e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            task.cancel(true);
            throw e;
        }
    }

    /**
     * The first {@code with} key of the policy that comes out absent once {@code with} is merged
     * over {@code parameters}, exactly as the decision call will merge it, or {@code null}. A
     * key resolves to nothing when the input it reads, in any form the call accepts
     * ({@code {{name}}}, {@code {{&name}}}, {@code {{doc.field}}}, {@code namespace.name}),
     * is missing: the call would drop it and ask the policy without it, as a general check.
     * A placeholder inside a longer template ({@code rec-{{id}}}) counts too: it would render
     * as empty text. A claim ({@code auth.*}) refuses the call on its own.
     */
    static String absentInput(AuthorizationPolicySpec policy, Map<String, Object> parameters,
            String namespace) {
        if (policy.getWith() == null || policy.getWith().isEmpty()) {
            return null;
        }
        // A section or a delimiter change renders an absent input as text: refuse it whole,
        // before rendering anything (a partial would not even render)
        for (Map.Entry<String, Object> entry : policy.getWith().entrySet()) {
            if (entry.getValue() instanceof String text && UNSUPPORTED_TAG.matcher(text).find()) {
                return entry.getKey();
            }
        }
        Map<String, Object> merged = new HashMap<>(parameters);
        OperationStepExecutor.mergeWithParameters(policy.getWith(), merged, namespace);
        for (Map.Entry<String, Object> entry : policy.getWith().entrySet()) {
            if (entry.getValue() != null && merged.get(entry.getKey()) == null) {
                return entry.getKey();
            }
            // A placeholder inside a longer template renders as empty text: 'rec-' is no record
            if (entry.getValue() instanceof String text) {
                Matcher placeholder = PLACEHOLDER.matcher(text);
                while (placeholder.find()) {
                    String path = placeholder.group(1);
                    boolean claim = path.equals(Resolver.CALLER_ROOT)
                            || path.startsWith(Resolver.CALLER_ROOT + ".");
                    if (!claim && Resolver.resolveValue("{{" + path + "}}", parameters) == null) {
                        return entry.getKey();
                    }
                }
            }
        }
        return null;
    }

    /**
     * A section, inverted section, closing, partial or set-delimiter tag, or {@code {{.}}}: a
     * policy's {@code with} takes plain placeholders only, which the load and the ruleset
     * check too ({@code AuthorizationRules.validatePolicy}).
     */
    private static final Pattern UNSUPPORTED_TAG =
            Pattern.compile("\\{\\{\\s*(?:[#^/=>]|\\.\\s*}})");

    /** A {@code {{path}}}, {@code {{{path}}}} or {@code {{&path}}} placeholder. */
    private static final Pattern PLACEHOLDER =
            Pattern.compile("\\{\\{\\{?\\s*&?\\s*([A-Za-z0-9_-][A-Za-z0-9_.-]*)\\s*}?}}");

    private static Decision failed(String context, Throwable cause) {
        return new Decision(false, ErrorReference.record(Level.WARNING, context, cause));
    }
}
