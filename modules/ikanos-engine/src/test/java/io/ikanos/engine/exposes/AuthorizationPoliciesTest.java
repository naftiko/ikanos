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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import io.ikanos.durable.ExecutionId;
import io.ikanos.durable.NodePath;
import io.ikanos.durable.core.JournaledRunner;
import io.ikanos.durable.store.memory.MemoryStoreProvider;
import io.ikanos.engine.consumes.ConsumedOperationView;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.engine.consumes.Outcome;
import io.ikanos.engine.execution.DurableScope;
import io.ikanos.engine.execution.ExecutionInputs;
import io.ikanos.engine.execution.JsonPayloadCodec;
import io.ikanos.engine.util.OperationStepExecutor;
import io.ikanos.spec.exposes.AuthorizationPolicySpec;
import io.ikanos.spec.exposes.ServerCallSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.OperationStepSpec;

/**
 * {@link AuthorizationPolicies#decide} (#1068): the decision is asked live, outside the guarded
 * call's journal and input rounds, within its timeout, and never without an input it reads.
 */
class AuthorizationPoliciesTest {

    /** What the policy's operation saw when it was called. */
    private record Seen(boolean journaled, Map<NodePath, Object> answers,
            Map<NodePath, Object> carried, Map<String, Object> parameters) {
    }

    /** Answers the policy's call with {@code answer}, recording what it saw. */
    private static final class Answering extends OperationStepExecutor {
        final List<Seen> seen = new CopyOnWriteArrayList<>();
        final String answer;

        Answering(String answer) {
            super(null);
            this.answer = answer;
        }

        @Override
        public ConsumedResult execute(ServerCallSpec call, Map<String, OperationStepSpec> steps,
                Map<String, Object> parameters, String entityLabel) {
            seen.add(new Seen(DurableScope.isJournaled(), ExecutionInputs.answers(),
                    ExecutionInputs.carried(), new HashMap<>(parameters)));
            return json(answer);
        }
    }

    private static AuthorizationPolicySpec policy(Map<String, Object> with) {
        return new AuthorizationPolicySpec("entitlements.can-read", with, "$.allowed == true");
    }

    @Test
    void decideShouldAskLiveOutsideTheJournalAndTheRoundsOfTheGuardedCall() throws Exception {
        Answering executor = new Answering("{\"allowed\":true}");
        JournaledRunner runner = new JournaledRunner(
                MemoryStoreProvider.openStores(Clock.systemUTC()), new JsonPayloadCodec(),
                Clock.systemUTC(), "test");
        Map<NodePath, Object> answers = Map.of(NodePath.of("approve"), "yes");
        Map<NodePath, Object> carried = Map.of(NodePath.of("upstream"), "task-1");

        AuthorizationPolicies.Decision decision = DurableScope.with(runner,
                new ExecutionId("guarded"), () -> ExecutionInputs.replaying(answers, carried, () -> {
                    assertTrue(DurableScope.isJournaled());
                    AuthorizationPolicies.Decision inner = AuthorizationPolicies.decide(
                            policy(null), Map.of("id", "r-1"), executor, "tool 'read'");
                    // The guarded call's context is back once the decision is made
                    assertTrue(DurableScope.isJournaled());
                    assertEquals(answers, ExecutionInputs.answers());
                    return inner;
                }));

        assertTrue(decision.allowed());
        assertEquals(1, executor.seen.size());
        Seen seen = executor.seen.get(0);
        assertFalse(seen.journaled(), "the decision must not be journaled or replayed");
        assertEquals(Map.of(), seen.answers(), "the decision must not see the round's answers");
        assertEquals(Map.of(), seen.carried(), "the decision must not see carried state");
        assertEquals("r-1", seen.parameters().get("id"));
    }

    @Test
    void decideShouldAskAgainOnEveryRoundInsteadOfReplaying() throws Exception {
        Answering executor = new Answering("{\"allowed\":true}");
        JournaledRunner runner = new JournaledRunner(
                MemoryStoreProvider.openStores(Clock.systemUTC()), new JsonPayloadCodec(),
                Clock.systemUTC(), "test");
        for (int round = 0; round < 3; round++) {
            DurableScope.with(runner, new ExecutionId("guarded"),
                    () -> AuthorizationPolicies.decide(policy(null), Map.of(), executor, "x"));
        }
        assertEquals(3, executor.seen.size());
    }

    /** A task's work may run again: only its first run skips the policy. */
    @Test
    void allowedOnceShouldSkipThePolicyOnTheFirstRunOnly() {
        java.util.function.Supplier<Boolean> work = AuthorizationPolicies.allowedOnce(true,
                AuthorizationPolicies::isAllowedAlready);
        assertTrue(work.get());
        assertFalse(work.get());
        assertFalse(work.get());
        assertFalse(AuthorizationPolicies.allowedOnce(false,
                AuthorizationPolicies::isAllowedAlready).get());
    }

    @Test
    void decideShouldRefuseWithAReferenceWhenThePolicyDoesNotAnswerInTime() {
        CountDownLatch never = new CountDownLatch(1);
        AtomicInteger interrupted = new AtomicInteger();
        OperationStepExecutor hanging = new OperationStepExecutor(null) {
            @Override
            public ConsumedResult execute(ServerCallSpec call,
                    Map<String, OperationStepSpec> steps, Map<String, Object> parameters,
                    String entityLabel) {
                try {
                    never.await();
                } catch (InterruptedException e) {
                    interrupted.incrementAndGet();
                }
                return json("{\"allowed\":true}");
            }
        };
        AuthorizationPolicySpec policy = policy(null);
        policy.setTimeoutMs(200);

        long start = System.nanoTime();
        AuthorizationPolicies.Decision decision =
                AuthorizationPolicies.decide(policy, Map.of(), hanging, "tool 'read'");
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertFalse(decision.allowed());
        assertNotNull(decision.reference(), "a refusal on timeout must carry an error reference");
        // Bounded, with room for a loaded machine: without a timeout it would wait forever
        assertTrue(elapsedMs < 30_000, "refused after " + elapsedMs + " ms");
        never.countDown();
    }

    @Test
    void decideShouldRefuseWithoutAskingWhenAWithValueReadsAnAbsentInput() {
        Answering executor = new Answering("{\"allowed\":true}");
        AuthorizationPolicySpec policy = policy(Map.of("record", "{{id}}"));

        AuthorizationPolicies.Decision decision =
                AuthorizationPolicies.decide(policy, Map.of(), executor, "tool 'read'");

        assertFalse(decision.allowed());
        assertNotNull(decision.reference());
        assertEquals(0, executor.seen.size(), "the policy must not be asked without its input");
    }

    @Test
    void decideShouldAskWhenEveryInputItReadsIsPresent() {
        Answering executor = new Answering("{\"allowed\":true}");
        AuthorizationPolicySpec policy =
                policy(Map.of("record", "rec-{{ id }}", "user", "{{auth.claims.sub}}"));

        Map<String, Object> inputs = new HashMap<>(Map.of("id", "7"));
        CallerClaims.putInto(inputs, CallerClaims.of(Map.of("sub", "alice")));
        assertTrue(AuthorizationPolicies.decide(policy, inputs, executor, "x").allowed());
        assertEquals("7", executor.seen.get(0).parameters().get("id"));
    }

    /** Every form the decision call resolves, and drops when absent, counts (#1068). */
    @Test
    void absentInputShouldCatchEveryFormTheCallResolves() {
        for (String form : List.of("{{id}}", "{{{id}}}", "{{&id}}", "app.id", "rec-{{id}}")) {
            AuthorizationPolicySpec policy = policy(Map.of("record", form));
            assertEquals("record", AuthorizationPolicies.absentInput(policy, Map.of(), "app"),
                    form);
            assertNull(AuthorizationPolicies.absentInput(policy, Map.of("id", "7"), "app"),
                    form);
        }
    }

    /** A section or a delimiter change would render an absent input as text: refused. */
    @Test
    void absentInputShouldRefuseSectionsPartialsAndDelimiterChanges() {
        for (String form : List.of("{{#ids}}{{.}},{{/ids}}", "{{^id}}*{{/id}}",
                "{{ # ids}}x{{/ids}}", "{{=<% %>=}}<%id%>", "{{> part}}", "{{.}}")) {
            AuthorizationPolicySpec policy = policy(Map.of("records", form));
            assertEquals("records", AuthorizationPolicies.absentInput(policy,
                    Map.of("ids", List.of("1"), "id", "1"), null), form);
        }
        Answering executor = new Answering("{\"allowed\":true}");
        AuthorizationPolicies.Decision decision = AuthorizationPolicies.decide(
                policy(Map.of("records", "{{#ids}}{{.}},{{/ids}}")), Map.of(), executor, "x");
        assertFalse(decision.allowed());
        assertEquals(0, executor.seen.size());
    }

    @Test
    void absentInputShouldCatchAMissingFieldOfAPresentInput() {
        AuthorizationPolicySpec policy = policy(Map.of("owner", "{{doc.owner}}"));
        AuthorizationPolicySpec nested = policy(Map.of("owner", "user-{{doc.owner}}"));
        assertEquals("owner",
                AuthorizationPolicies.absentInput(nested, Map.of("doc", Map.of()), null));
        assertEquals("owner",
                AuthorizationPolicies.absentInput(policy, Map.of("doc", Map.of()), null));
        assertNull(AuthorizationPolicies.absentInput(policy,
                Map.of("doc", Map.of("owner", "alice")), null));
    }

    @Test
    void absentInputShouldNotCountAnInputOfTheSameNameAsTheValue() {
        AuthorizationPolicySpec policy = policy(Map.of("record", "{{other}}", "level", 3));
        assertEquals("record",
                AuthorizationPolicies.absentInput(policy, Map.of("record", "42"), null));
        assertNull(AuthorizationPolicies.absentInput(policy(Map.of("level", 3)), Map.of(), null));
    }

    private static ConsumedResult json(String body) {
        JsonNode document = IkanosMappers.json().readTree(body);
        return new ConsumedResult() {
            @Override
            public Outcome outcome() {
                return Outcome.SUCCESS;
            }

            @Override
            public int status() {
                return 200;
            }

            @Override
            public String reason() {
                return null;
            }

            @Override
            public boolean hasBody() {
                return true;
            }

            @Override
            public String mediaType() {
                return "application/json";
            }

            @Override
            public String text() {
                return body;
            }

            @Override
            public JsonNode document() {
                return document;
            }

            @Override
            public byte[] bytes(long maxBytes) {
                return body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            }

            @Override
            public ConsumedOperationView operation() {
                return null;
            }
        };
    }
}
