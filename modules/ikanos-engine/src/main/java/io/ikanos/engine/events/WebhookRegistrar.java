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
package io.ikanos.engine.events;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;

import io.ikanos.durable.ActionFailedException;
import io.ikanos.durable.ActionOutcome;
import io.ikanos.durable.Command;
import io.ikanos.durable.ExecutionId;
import io.ikanos.durable.ExecutionRequest;
import io.ikanos.durable.Failure;
import io.ikanos.durable.Interpreter;
import io.ikanos.durable.NodePath;
import io.ikanos.durable.core.ExecutionBusyException;
import io.ikanos.durable.core.JournaledRunner;
import io.ikanos.durable.store.ExecutionStatus;
import io.ikanos.engine.util.OperationStepExecutor;
import io.ikanos.spec.events.WebhooksSpec;
import io.ikanos.spec.util.OperationStepCallSpec;
import io.ikanos.spec.util.OperationStepSpec;
import io.ikanos.validation.EventExpressions;
import io.ikanos.validation.StepGuard;
import tools.jackson.databind.JsonNode;

/**
 * Registers a webhook endpoint upstream (plan item 12): {@code register.exists}, when declared,
 * asks the upstream whether the endpoint is known ({@code match} over its {@code result} and the
 * {@code publicUrl}), and {@code register} adds it otherwise, with {@code publicUrl} among its
 * parameters.
 *
 * <p>In a durable mode it runs once per capability and endpoint URL, whatever the number of
 * replicas: as an execution whose ID derives from the namespace and the URL, so the replica that
 * creates it runs it, under its lease, and the others find it. A registration that failed is
 * tried again by the next process that starts, as a new execution. Under {@code none} it runs
 * once per start. A failure is logged and never stops the capability: the endpoint still
 * receives what the upstream sends it.</p>
 */
final class WebhookRegistrar {

    static final String EXISTS_STEP = "webhook-exists";
    static final String REGISTER_STEP = "webhook-register";
    static final String LABEL = "webhooks";
    static final int MAX_ATTEMPTS = 1_000;

    private static final Logger LOGGER = Logger.getLogger(WebhookRegistrar.class.getName());
    private static final NodePath REGISTER = NodePath.of("register");

    private static final Interpreter INTERPRETER = view -> {
        Optional<ActionOutcome> outcome = view.outcome(REGISTER);
        if (outcome.isEmpty()) {
            return List.of(new Command.ScheduleAction(REGISTER, REGISTER.value(), null));
        }
        if (outcome.get() instanceof ActionOutcome.Failed failed) {
            return List.of(new Command.Fail(failed.failure()));
        }
        return List.of(new Command.Complete(((ActionOutcome.Succeeded) outcome.get()).value()));
    };

    private final String namespace;
    private final WebhooksSpec.Registration registration;
    private final String publicUrl;
    private final OperationStepExecutor executor;
    private final long evaluationLimit;

    WebhookRegistrar(String namespace, WebhooksSpec.Registration registration, String publicUrl,
            OperationStepExecutor executor, long evaluationLimit) {
        this.namespace = namespace;
        this.registration = registration;
        this.publicUrl = publicUrl;
        this.executor = executor;
        this.evaluationLimit = evaluationLimit;
    }

    /**
     * Registers the endpoint unless it is known upstream or registered already, logging a
     * failure rather than throwing it.
     *
     * @param runner the durable runner, or {@code null} under {@code none}
     */
    void run(JournaledRunner runner) {
        try {
            if (runner == null) {
                register();
            } else {
                runOnce(runner);
            }
        } catch (RuntimeException e) {
            LOGGER.log(Level.WARNING, "The webhook endpoint of consumed adapter '" + namespace
                    + "' could not be registered upstream; it still receives what the upstream"
                    + " sends", e);
        }
    }

    private void runOnce(JournaledRunner runner) {
        String base = "webhooks:" + namespace + ":"
                + TriggeredExecutions.digest(publicUrl);
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            ExecutionId id = new ExecutionId(attempt == 1 ? base : base + "~" + attempt);
            boolean created = runner.start(ExecutionRequest.of(id, null), LABEL,
                    Map.of(LABEL, namespace));
            ExecutionStatus status = runner.status(id).orElse(null);
            if (status == ExecutionStatus.FAILED || status == ExecutionStatus.CANCELLED) {
                continue;
            }
            if (status != ExecutionStatus.RUNNING) {
                return; // registered by this process or another one
            }
            if (!created && runner.isShared()) {
                // Another replica runs it, or ran it and stopped: its lease decides
                try {
                    run(runner, id);
                } catch (ExecutionBusyException e) {
                    // Running elsewhere
                }
                return;
            }
            run(runner, id);
            return;
        }
    }

    private void run(JournaledRunner runner, ExecutionId id) {
        runner.run(ExecutionRequest.of(id, null), INTERPRETER, request -> {
            try {
                return register();
            } catch (RuntimeException e) {
                throw new ActionFailedException(new Failure(e.getClass().getSimpleName(),
                        e.getMessage() == null ? "" : e.getMessage()), e);
            }
        });
    }

    /** Asks whether the endpoint exists upstream, then registers it if not. */
    boolean register() {
        Map<String, Object> parameters = new HashMap<>();
        parameters.put(EventExpressions.PUBLIC_URL, publicUrl);
        WebhooksSpec.Exists exists = registration.getExists();
        if (exists != null && exists.getCall() != null) {
            JsonNode result = call(EXISTS_STEP, exists.getCall(), exists.getWith(), parameters);
            if (exists.getMatch() != null) {
                Map<String, Object> roots = new HashMap<>();
                roots.put(EventExpressions.RESULT, result);
                roots.put(EventExpressions.PUBLIC_URL, publicUrl);
                if (StepGuard.holdsAs("The exists match of the webhooks of consumed adapter '"
                        + namespace + "'", exists.getMatch(), roots, evaluationLimit)) {
                    LOGGER.log(Level.INFO, () -> "The webhook endpoint of consumed adapter '"
                            + namespace + "' is registered upstream already");
                    return false;
                }
            }
        }
        call(REGISTER_STEP, registration.getCall(), registration.getWith(), parameters);
        LOGGER.log(Level.INFO, () -> "Registered the webhook endpoint of consumed adapter '"
                + namespace + "' upstream");
        return true;
    }

    private JsonNode call(String name, String call, Map<String, Object> with,
            Map<String, Object> parameters) {
        Map<String, OperationStepSpec> steps = new LinkedHashMap<>();
        steps.put(name, new OperationStepCallSpec(name, call, with));
        OperationStepExecutor.StepExecutionResult result =
                executor.executeSteps(steps, new HashMap<>(parameters), namespace);
        return result.stepContext.getStepOutput(name);
    }
}
