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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import io.ikanos.durable.core.JournaledRunner;
import io.ikanos.durable.store.ExecutionRecord;
import io.ikanos.durable.store.ScheduleStore;
import io.ikanos.durable.store.StoreFeature;
import io.ikanos.durable.store.StoredSchedule;
import io.ikanos.durable.store.Stores;
import io.ikanos.durable.store.jdbc.H2StoreProvider;
import io.ikanos.engine.exposes.ScheduleOwners;
import io.ikanos.engine.events.AgentSchedules.Principal;
import io.ikanos.engine.events.AgentSchedules.RefusedException;
import io.ikanos.engine.execution.JsonPayloadCodec;
import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.events.SchedulableSpec;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The schedules callers create at run time ({@link AgentSchedules}), on the JDBC store of the
 * {@code local} mode: the bounds a request is held to, who sees and cancels what, and the firing
 * of the times that come due, on one replica and on two. The clock is set by each test and the
 * reads are called directly: nothing sleeps.
 */
class AgentSchedulesTest {

    private static final String FLOW = "sales.check-quote-reply";
    private static final String OTHER_FLOW = "sales.remind-quote";
    private static final long HOUR = 3_600_000L;
    private static final long DAY = 24 * HOUR;
    private static final Principal ALICE = new Principal("[\"sales-agent\",\"sub\",\"https://idp\","
            + "\"alice\"]", "alice", "desk");
    private static final Principal BOB = new Principal("[\"sales-agent\",\"sub\",\"https://idp\","
            + "\"bob\"]", "bob", "desk");

    @TempDir
    Path folder;

    private final Ticking clock = new Ticking("2026-12-24T10:00:00Z");
    private final SecretKey key = new SecretKeySpec(new byte[16], "AES");
    private final List<String> audit = new ArrayList<>();
    private final Handler auditHandler = new Handler() {
        @Override
        public void publish(LogRecord record) {
            audit.add(record.getMessage());
        }

        @Override
        public void flush() {
            // Nothing is buffered
        }

        @Override
        public void close() {
            // Nothing to release
        }
    };
    private Stores stores;
    private Replica replica;

    @BeforeEach
    void open() {
        stores = H2StoreProvider.openStores(folder.resolve("store"), clock);
        replica = replica("a", stores.schedules(), key);
        AgentSchedules.AUDIT.addHandler(auditHandler);
    }

    @AfterEach
    void close() {
        AgentSchedules.AUDIT.removeHandler(auditHandler);
        if (stores != null) {
            stores.close();
        }
    }

    /** A clock the test sets. */
    private static final class Ticking extends Clock {
        private Instant now;

        Ticking(String now) {
            this.now = Instant.parse(now);
        }

        void plus(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }

    /** An executor that keeps the runs it is given, so a test decides when one ends. */
    private static final class Capturing extends AbstractExecutorService {
        final List<Runnable> tasks = new ArrayList<>();

        @Override
        public void execute(Runnable task) {
            tasks.add(task);
        }

        @Override
        public void shutdown() {
            // Nothing runs
        }

        @Override
        public List<Runnable> shutdownNow() {
            return List.of();
        }

        @Override
        public boolean isShutdown() {
            return false;
        }

        @Override
        public boolean isTerminated() {
            return false;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return true;
        }
    }

    /** One replica of the capability: its runner, its executions and its schedules. */
    private final class Replica {
        final Capturing workers = new Capturing();
        final List<EventEnvelope> started = new ArrayList<>();
        final List<Map<String, Object>> inputs = new ArrayList<>();
        final JournaledRunner runner;
        final TriggeredExecutions executions;
        final AgentSchedules schedules;

        Replica(String owner, ScheduleStore store, SecretKey sealing) {
            this.runner = new JournaledRunner(stores, new JsonPayloadCodec(), clock,
                    "test", owner, Duration.ofSeconds(30));
            FlowTrigger check = trigger(FLOW);
            FlowTrigger remind = trigger(OTHER_FLOW);
            this.executions = new TriggeredExecutions(runner, clock,
                    Map.of(FLOW, check, OTHER_FLOW, remind), Map.of(),
                    new DeadLetters(runner, clock, Set.of()), workers);
            SchedulableSpec reminders = bounds(List.of("everyMs"), DAY, 1, 30 * DAY);
            this.schedules = new AgentSchedules(store, new JsonPayloadCodec(), sealing, clock,
                    List.of(new AgentSchedules.Target(FLOW, bounds(List.of("at", "cron",
                            "everyMs"), HOUR, 2, 90 * DAY), check, inputsOf()),
                            new AgentSchedules.Target(OTHER_FLOW, reminders, remind,
                                    inputsOf())),
                    new AgentSchedules.Starter() {
                        @Override
                        public boolean start(FlowTrigger trigger, EventEnvelope event,
                                Map<String, Object> given) {
                            boolean begun = executions.startScheduled(trigger, event, given);
                            if (begun) {
                                started.add(event);
                                inputs.add(given);
                            }
                            return begun;
                        }

                        @Override
                        public boolean wasStarted(FlowTrigger trigger, String eventId) {
                            return executions.wasStarted(trigger, eventId);
                        }

                        @Override
                        public boolean isRunning(String scheduleId) {
                            return executions.isScheduleRunning(scheduleId);
                        }
                    });
        }

        /** Ends the runs started so far: each fails for want of a flow, which ends it. */
        void endRuns() {
            List<Runnable> pending = new ArrayList<>(workers.tasks);
            workers.tasks.clear();
            pending.forEach(Runnable::run);
        }
    }

    private Replica replica(String owner, ScheduleStore store, SecretKey sealing) {
        return new Replica(owner, store, sealing);
    }

    /** The trigger of a schedulable flow whose {@code with} binds {@code owner}. */
    private static FlowTrigger trigger(String ref) {
        FlowTrigger trigger = Mockito.mock(FlowTrigger.class);
        Mockito.when(trigger.ref()).thenReturn(ref);
        Mockito.when(trigger.keyTtl(Mockito.anyBoolean())).thenReturn(Duration.ofDays(91));
        Mockito.when(trigger.key(Mockito.any()))
                .thenAnswer(call -> ((EventEnvelope) call.getArgument(0)).eventId());
        Mockito.when(trigger.inputs(Mockito.any())).thenAnswer(call -> {
            JsonNode subject = ((EventEnvelope) call.getArgument(0)).data().path("principal")
                    .path("subject");
            Map<String, Object> bound = new LinkedHashMap<>();
            if (subject.isString()) {
                bound.put("owner", subject.asString());
            }
            return bound;
        });
        return trigger;
    }

    private static SchedulableSpec bounds(List<String> forms, long minIntervalMs,
            int maxPerPrincipal, long maxLifetimeMs) {
        SchedulableSpec spec = new SchedulableSpec();
        spec.setForms(forms);
        spec.setMinIntervalMs(minIntervalMs);
        spec.setMaxPerPrincipal(maxPerPrincipal);
        spec.setMaxLifetimeMs(maxLifetimeMs);
        spec.setWith(Map.of("owner", "$.data.principal.subject"));
        return spec;
    }

    private static List<InputParameterSpec> inputsOf() {
        InputParameterSpec quote = new InputParameterSpec();
        quote.setName("quoteId");
        quote.setType("string");
        quote.setRequired(true);
        InputParameterSpec channel = new InputParameterSpec();
        channel.setName("channel");
        channel.setType("string");
        channel.getEnumeration().addAll(List.of("email", "phone"));
        InputParameterSpec owner = new InputParameterSpec();
        owner.setName("owner");
        owner.setType("string");
        return List.of(quote, channel, owner);
    }

    private static JsonNode schedule(String json) {
        return IkanosMappers.json().readTree(json);
    }

    private static Map<String, Object> quote(String id) {
        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("quoteId", id);
        return inputs;
    }

    private String create(Principal principal, String quoteId, String schedule) {
        return replica.schedules.create(FLOW, principal, quote(quoteId), schedule(schedule))
                .path("scheduleId").asString();
    }

    private ArrayNode listed(Principal principal, String flow, boolean all) {
        return (ArrayNode) replica.schedules.list(principal, Set.of(flow), all).get("schedules");
    }

    private ArrayNode operatorView() {
        ArrayNode list = IkanosMappers.json().createArrayNode();
        assertFalse(replica.schedules.operatorView(list));
        return list;
    }

    private String refusal(String schedule) {
        return assertThrows(RefusedException.class, () -> replica.schedules.create(FLOW, ALICE,
                quote("Q-1"), schedule(schedule))).getMessage();
    }

    private StoredSchedule stored(String id) {
        return stores.schedules().get(id).orElseThrow();
    }

    // ── Creation and bounds ──

    @Test
    void createShouldAnswerTheIdentifierTheNextTimeAndTheExpiry() {
        ObjectNode created = replica.schedules.create(FLOW, ALICE, quote("Q-1"),
                schedule("{\"everyMs\": 7200000}"));

        assertTrue(created.path("scheduleId").asString().startsWith("sch_"));
        assertEquals("2026-12-24T12:00:00Z", created.path("nextAt").asString());
        assertEquals(clock.instant().plusMillis(90 * DAY).toString(),
                created.path("expiresAt").asString());
    }

    @Test
    void createShouldGiveEachScheduleAnIdentifierNobodyCanGuess() {
        assertNotEquals(AgentSchedules.newId(), AgentSchedules.newId());
        assertEquals(36, AgentSchedules.newId().length());
    }

    @Test
    void createShouldRunACronInItsTimezone() {
        ObjectNode created = replica.schedules.create(FLOW, ALICE, quote("Q-1"),
                schedule("{\"cron\": \"0 9 * * *\", \"timezone\": \"Europe/Paris\"}"));

        assertEquals("2026-12-25T08:00:00Z", created.path("nextAt").asString());
    }

    @Test
    void createShouldEndAScheduleAtEndAtWhenItIsSooner() {
        ObjectNode created = replica.schedules.create(FLOW, ALICE, quote("Q-1"),
                schedule("{\"everyMs\": 3600000, \"endAt\": \"2026-12-25T10:00:00+01:00\"}"));

        assertEquals("2026-12-25T09:00:00Z", created.path("expiresAt").asString());
    }

    @Test
    void createShouldEndAOneTimeScheduleAtItsTime() {
        ObjectNode created = replica.schedules.create(FLOW, ALICE, quote("Q-1"),
                schedule("{\"at\": \"2026-12-27T10:00:00Z\"}"));

        assertEquals("2026-12-27T10:00:00Z", created.path("nextAt").asString());
        assertEquals("2026-12-27T10:00:00Z", created.path("expiresAt").asString());
    }

    @Test
    void createShouldRefuseAFormTheFlowDoesNotAllow() {
        RefusedException refused = assertThrows(RefusedException.class,
                () -> replica.schedules.create(OTHER_FLOW, ALICE, quote("Q-1"),
                        schedule("{\"cron\": \"0 9 * * *\"}")));

        assertTrue(refused.getMessage().contains("takes no 'cron' schedule"),
                refused.getMessage());
    }

    @Test
    void createShouldRefuseTwoFormsAtOnce() {
        assertTrue(refusal("{\"cron\": \"0 9 * * *\", \"everyMs\": 7200000}")
                .contains("exactly one of"));
    }

    @Test
    void createShouldRefuseAScheduleWithoutAForm() {
        assertTrue(refusal("{\"endAt\": \"2026-12-25T10:00:00Z\"}").contains("exactly one of"));
    }

    @Test
    void createShouldRefuseAFieldItDoesNotKnow() {
        assertTrue(refusal("{\"everyMs\": 7200000, \"overlap\": \"allow\"}")
                .contains("no field 'overlap'"));
    }

    @Test
    void createShouldRefuseAPeriodUnderTheFlowsMinimum() {
        assertTrue(refusal("{\"everyMs\": 600000}").contains("at least 3600000"));
    }

    @Test
    void createShouldRefuseACronWhoseTimesAreNearerThanTheFlowsMinimum() {
        String message = refusal("{\"cron\": \"0,30 9 * * *\"}");

        assertTrue(message.contains("nearer than this flow allows (3600000 ms)"), message);
        assertTrue(message.contains("2026-12-25T09:00:00Z and 2026-12-25T09:30:00Z"), message);
    }

    @Test
    void createShouldRefuseACronThatDoesNotRead() {
        assertTrue(refusal("{\"cron\": \"0 9 * * * *\"}").contains("not a valid five-field"));
    }

    @Test
    void createShouldRefuseATimezoneThatIsNoZone() {
        assertTrue(refusal("{\"cron\": \"0 9 * * *\", \"timezone\": \"Mars/Olympus\"}")
                .contains("IANA zone name"));
    }

    @Test
    void createShouldRefuseATimeInThePast() {
        assertEquals("'at' is in the past", refusal("{\"at\": \"2026-12-24T09:59:59Z\"}"));
    }

    @Test
    void createShouldRefuseATimeBeyondTheFlowsLifetime() {
        assertTrue(refusal("{\"at\": \"2027-06-01T00:00:00Z\"}")
                .contains("beyond the longest a schedule of this flow lives"));
    }

    @Test
    void createShouldRefuseATimeWithoutAnOffset() {
        assertTrue(refusal("{\"at\": \"2026-12-27T10:00:00\"}").contains("RFC 3339"));
    }

    @Test
    void createShouldRefuseAnEndInThePast() {
        assertEquals("'endAt' is in the past",
                refusal("{\"everyMs\": 7200000, \"endAt\": \"2026-12-24T09:00:00Z\"}"));
    }

    @Test
    void createShouldRefuseAScheduleThatEndsBeforeItsFirstTime() {
        assertTrue(refusal("{\"everyMs\": 7200000, \"endAt\": \"2026-12-24T11:00:00Z\"}")
                .contains("no time before it ends"));
    }

    @Test
    void createShouldRefuseOneMoreThanTheMostACallerMayHold() {
        create(ALICE, "Q-1", "{\"everyMs\": 7200000}");
        create(ALICE, "Q-2", "{\"everyMs\": 7200000}");

        assertTrue(refusal("{\"everyMs\": 7200000}").contains("already hold 2 schedule(s)"));
    }

    @Test
    void createShouldCountEachCallersSchedulesApart() {
        create(ALICE, "Q-1", "{\"everyMs\": 7200000}");
        create(ALICE, "Q-2", "{\"everyMs\": 7200000}");

        assertTrue(create(BOB, "Q-3", "{\"everyMs\": 7200000}").startsWith("sch_"));
    }

    @Test
    void createShouldAcceptOneMoreOnceOneIsCancelled() {
        String first = create(ALICE, "Q-1", "{\"everyMs\": 7200000}");
        create(ALICE, "Q-2", "{\"everyMs\": 7200000}");

        assertTrue(replica.schedules.cancel(first, ALICE, Set.of(FLOW), false));

        assertTrue(create(ALICE, "Q-3", "{\"everyMs\": 7200000}").startsWith("sch_"));
    }

    @Test
    void createShouldRefuseAMissingRequiredInput() {
        RefusedException refused = assertThrows(RefusedException.class,
                () -> replica.schedules.create(FLOW, ALICE, Map.of(),
                        schedule("{\"everyMs\": 7200000}")));

        assertEquals("Input 'quoteId' is required", refused.getMessage());
    }

    /** Schedules of a flow that requires the creator's subject. */
    private AgentSchedules requiringOwner(AgentSchedules.Starter starter) {
        List<InputParameterSpec> inputs = inputsOf();
        inputs.get(2).setRequired(true);
        return new AgentSchedules(stores.schedules(), new JsonPayloadCodec(), key, clock,
                List.of(new AgentSchedules.Target(FLOW, bounds(List.of("at"), HOUR, 2, 90 * DAY),
                        trigger(FLOW), inputs)), starter);
    }

    @Test
    void createShouldRefuseACallerWithoutTheSubjectTheFlowRequires() {
        AgentSchedules schedules = requiringOwner(Mockito.mock(AgentSchedules.Starter.class));
        JsonNode at = schedule("{\"at\": \"2026-12-24T12:00:00Z\"}");
        Principal batch = new Principal("batch", null, "batch");

        String message = assertThrows(RefusedException.class, () -> schedules.create(FLOW, batch,
                quote("Q-1"), at)).getMessage();

        assertTrue(message.contains("'owner'") && message.contains("$.data.principal.subject"),
                message);
        assertTrue(schedules.create(FLOW, ALICE, quote("Q-1"), at).has("scheduleId"));
    }

    @Test
    void fireDueShouldNotRunAScheduleWithoutTheSubjectTheFlowCameToRequire() {
        create(new Principal("batch", null, "batch"), "Q-1",
                "{\"at\": \"2026-12-24T12:00:00Z\"}");
        AgentSchedules.Starter starter = Mockito.mock(AgentSchedules.Starter.class);
        clock.plus(Duration.ofHours(2));

        requiringOwner(starter).fireDue();

        Mockito.verify(starter, Mockito.never()).start(Mockito.any(), Mockito.any(),
                Mockito.any());
        assertTrue(audit.stream().anyMatch(line -> line.startsWith("schedule.fired")
                && line.endsWith("status=skipped: refused")), audit.toString());
    }

    @Test
    void createShouldRefuseAnInputOutsideItsAllowedValues() {
        Map<String, Object> inputs = quote("Q-1");
        inputs.put("channel", "pigeon");

        RefusedException refused = assertThrows(RefusedException.class,
                () -> replica.schedules.create(FLOW, ALICE, inputs,
                        schedule("{\"everyMs\": 7200000}")));

        assertTrue(refused.getMessage().contains("'channel' is not one of its allowed values"));
    }

    @Test
    void createShouldRefuseInputsTooLargeToKeep() {
        RefusedException refused = assertThrows(RefusedException.class,
                () -> replica.schedules.create(FLOW, ALICE, quote("Q".repeat(70_000)),
                        schedule("{\"everyMs\": 7200000}")));

        assertTrue(refused.getMessage().contains("at most 65536 bytes"));
    }

    @Test
    void createShouldRefuseAFlowThatTakesNoSchedule() {
        RefusedException refused = assertThrows(RefusedException.class,
                () -> replica.schedules.create("sales.other", ALICE, quote("Q-1"),
                        schedule("{\"everyMs\": 7200000}")));

        assertTrue(refused.getMessage().contains("takes no schedule"));
    }

    // ── What is stored ──

    @Test
    void aStoredScheduleShouldCarryWhoCreatedItAndNoInputInTheClear() {
        String id = create(ALICE, "Q-SECRET-42", "{\"everyMs\": 7200000}");

        StoredSchedule stored = stored(id);

        assertEquals(ALICE.owner(), stored.owner());
        assertEquals("alice", stored.subject());
        assertEquals("desk", stored.clientId());
        assertFalse(new String(stored.data(), StandardCharsets.ISO_8859_1)
                .contains("Q-SECRET-42"), "The inputs are sealed");
    }

    @Test
    void aStoredScheduleShouldNotKeepAnInputTheFlowBindsItself() {
        Map<String, Object> inputs = quote("Q-1");
        inputs.put("owner", "mallory");
        String id = replica.schedules.create(FLOW, ALICE, inputs,
                schedule("{\"everyMs\": 7200000}")).path("scheduleId").asString();

        clock.plus(Duration.ofHours(2));
        replica.schedules.fireDue();

        assertEquals(List.of(Map.of("quoteId", "Q-1")), replica.inputs,
                "What the caller gave for a bound input is dropped");
        ExecutionRecord run = stores.index().findByLabel(AgentSchedules.LABEL, id).get(0);
        JsonNode recorded = (JsonNode) replica.runner.input(run.executionId()).orElseThrow();
        assertEquals("alice", recorded.path("inputs").path("owner").asString(),
                "The flow gets who created the schedule, from the envelope");
    }

    @Test
    void aPrincipalShouldDropASubjectThatCouldSplitALogLine() {
        Principal odd = new Principal("owner", "alice\nschedule.fired id=forged", "desk 2");

        assertNull(odd.subject());
        assertNull(odd.clientId());
    }

    // ── Listing and cancelling ──

    @Test
    void listShouldGiveACallerItsOwnSchedulesWithTheirInputs() {
        String mine = create(ALICE, "Q-1", "{\"cron\": \"0 9 * * *\"}");
        create(BOB, "Q-2", "{\"everyMs\": 7200000}");

        ArrayNode listed = listed(ALICE, FLOW, false);

        assertEquals(1, listed.size());
        assertEquals(mine, listed.get(0).path("scheduleId").asString());
        assertEquals("cron", listed.get(0).path("form").asString());
        assertEquals("0 9 * * *", listed.get(0).path("cron").asString());
        assertEquals("UTC", listed.get(0).path("timezone").asString());
        assertEquals("Q-1", listed.get(0).path("inputs").path("quoteId").asString());
        assertFalse(listed.get(0).has("subject"));
    }

    @Test
    void listShouldGiveAnAdministratorEveryScheduleWithoutTheOthersInputs() {
        create(ALICE, "Q-1", "{\"everyMs\": 7200000}");
        // The list is oldest first
        clock.plus(Duration.ofSeconds(1));
        create(BOB, "Q-2", "{\"everyMs\": 7200000}");

        ArrayNode listed = listed(ALICE, FLOW, true);

        assertEquals(2, listed.size());
        JsonNode bobs = listed.get(1);
        assertEquals("bob", bobs.path("subject").asString());
        assertFalse(bobs.path("own").asBoolean());
        assertFalse(bobs.has("inputs"), "Another caller's inputs stay with them");
        assertTrue(listed.get(0).has("inputs"));
    }

    @Test
    void anAdministratorsListShouldSayWhenItIsCutAndStillGiveTheirOwn() {
        Instant due = clock.instant().plus(Duration.ofDays(1));
        for (int i = 0; i < AgentSchedules.MAX_LISTED; i++) {
            stores.schedules().create(new StoredSchedule("sch_" + i, FLOW, BOB.owner(), "bob",
                    null, "everyMs", "7200000", null, due, due.plus(Duration.ofDays(1)),
                    clock.instant(), null, null, new byte[] {1}), 10_000);
        }
        clock.plus(Duration.ofSeconds(1));
        String mine = create(ALICE, "Q-1", "{\"everyMs\": 7200000}");
        JsonNode all = replica.schedules.list(ALICE, Set.of(FLOW), true);
        assertFalse(all.has("truncated"), "Nothing of another caller is left out");
        assertEquals(AgentSchedules.MAX_LISTED + 1, all.path("schedules").size());
        stores.schedules().create(new StoredSchedule("sch_newest", FLOW, BOB.owner(), "bob",
                null, "everyMs", "7200000", null, due, due.plus(Duration.ofDays(1)),
                clock.instant(), null, null, new byte[] {1}), 10_000);

        JsonNode administrators = replica.schedules.list(ALICE, Set.of(FLOW), true);

        assertTrue(administrators.path("truncated").asBoolean());
        assertEquals(AgentSchedules.MAX_LISTED + 1, administrators.path("schedules").size());
        assertEquals(mine, administrators.path("schedules").get(0).path("scheduleId").asString());
        assertFalse(replica.schedules.list(ALICE, Set.of(FLOW), false).has("truncated"));
        ArrayNode operators = IkanosMappers.json().createArrayNode();
        assertTrue(replica.schedules.operatorView(operators));
        assertEquals(AgentSchedules.MAX_LISTED, operators.size());
    }

    @Test
    void listShouldKeepToTheFlowsItIsAskedFor() {
        create(ALICE, "Q-1", "{\"everyMs\": 7200000}");

        assertEquals(0, listed(ALICE, OTHER_FLOW, true).size());
        assertEquals(0, listed(ALICE, "sales.unknown", true).size());
    }

    @Test
    void cancelShouldLeaveAnotherCallersScheduleInPlace() {
        String bobs = create(BOB, "Q-2", "{\"everyMs\": 7200000}");

        assertFalse(replica.schedules.cancel(bobs, ALICE, Set.of(FLOW), false));

        assertTrue(stores.schedules().get(bobs).isPresent());
    }

    @Test
    void cancelShouldLetAnAdministratorRemoveAnotherCallersSchedule() {
        String bobs = create(BOB, "Q-2", "{\"everyMs\": 7200000}");

        assertTrue(replica.schedules.cancel(bobs, ALICE, Set.of(FLOW), true));

        assertTrue(stores.schedules().get(bobs).isEmpty());
        assertTrue(audit.stream().anyMatch(line -> line.startsWith("schedule.cancelled id=" + bobs)
                && line.contains("by=administrator administrator=alice")), audit.toString());
    }

    @Test
    void cancelShouldNotReachAScheduleOfAFlowItIsNotAskedFor() {
        String mine = create(ALICE, "Q-1", "{\"everyMs\": 7200000}");

        String message = assertThrows(RefusedException.class, () -> replica.schedules.cancel(
                mine, ALICE, Set.of(OTHER_FLOW), false)).getMessage();
        assertTrue(message.contains("still active") && message.contains(FLOW), message);
        for (boolean all : List.of(true, false)) {
            assertFalse(replica.schedules.cancel(mine, BOB, Set.of(OTHER_FLOW), all),
                    "Nobody else learns that it is there");
        }
        assertTrue(stores.schedules().get(mine).isPresent());
    }

    @Test
    void cancelShouldAnswerFalseForAScheduleThatIsGone() {
        String mine = create(ALICE, "Q-1", "{\"everyMs\": 7200000}");
        replica.schedules.cancel(mine, ALICE, Set.of(FLOW), false);

        assertFalse(replica.schedules.cancel(mine, ALICE, Set.of(FLOW), false));
        assertFalse(replica.schedules.cancel("sch_unknown", ALICE, Set.of(FLOW), false));
        assertFalse(replica.schedules.cancel(null, ALICE, Set.of(FLOW), false));
    }

    // ── Firing ──

    @Test
    void fireDueShouldStartNothingBeforeTheTime() {
        create(ALICE, "Q-1", "{\"at\": \"2026-12-24T10:00:10Z\"}");

        Duration wait = replica.schedules.fireDue();

        assertEquals(0, replica.started.size());
        assertEquals(Duration.ofSeconds(10), wait);
    }

    @Test
    void fireDueShouldLookAtTheStoreAgainWithinFifteenSeconds() {
        create(ALICE, "Q-1", "{\"at\": \"2026-12-24T12:00:00Z\"}");

        assertEquals(AgentSchedules.RECHECK, replica.schedules.fireDue());
    }

    @Test
    void fireDueShouldStartAOneTimeScheduleOnceAndRemoveIt() {
        String id = create(ALICE, "Q-1", "{\"at\": \"2026-12-24T12:00:00Z\"}");
        clock.plus(Duration.ofHours(2));

        replica.schedules.fireDue();
        replica.schedules.fireDue();

        assertEquals(1, replica.started.size());
        EventEnvelope event = replica.started.get(0);
        assertEquals(id + "@2026-12-24T12:00:00Z", event.eventId());
        assertEquals(FLOW + ".schedule", event.name());
        assertEquals(id, event.data().path("scheduleId").asString());
        assertEquals("2026-12-24T12:00:00Z", event.data().path("scheduledAt").asString());
        assertEquals("alice", event.data().path("principal").path("subject").asString());
        assertEquals("desk", event.data().path("principal").path("clientId").asString());
        assertFalse(event.data().path("manual").asBoolean(true));
        assertEquals(List.of(Map.of("quoteId", "Q-1")), replica.inputs);
        assertTrue(stores.schedules().get(id).isEmpty());
    }

    @Test
    void fireDueShouldMoveARecurringScheduleToItsNextTime() {
        String id = create(ALICE, "Q-1", "{\"everyMs\": 7200000}");
        clock.plus(Duration.ofHours(2));

        replica.schedules.fireDue();

        StoredSchedule moved = stored(id);
        assertEquals(Instant.parse("2026-12-24T14:00:00Z"), moved.nextAt());
        assertEquals(Instant.parse("2026-12-24T12:00:00Z"), moved.lastAt());
        assertEquals("started", moved.lastStatus());
    }

    @Test
    void fireDueShouldFireOnceForTheLatestOfTheTimesMissed() {
        String id = create(ALICE, "Q-1", "{\"everyMs\": 7200000}");
        clock.plus(Duration.ofHours(11));

        replica.schedules.fireDue();

        assertEquals(1, replica.started.size());
        JsonNode data = replica.started.get(0).data();
        assertEquals("2026-12-24T20:00:00Z", data.path("scheduledAt").asString());
        assertEquals(4, data.path("missed").asInt());
        assertEquals(Instant.parse("2026-12-24T22:00:00Z"), stored(id).nextAt());
    }

    @Test
    void fireDueShouldSkipATimeWhileTheSchedulesPreviousRunIsGoing() {
        String id = create(ALICE, "Q-1", "{\"everyMs\": 7200000}");
        clock.plus(Duration.ofHours(2));
        replica.schedules.fireDue();
        clock.plus(Duration.ofHours(2));

        replica.schedules.fireDue();

        assertEquals(1, replica.started.size());
        assertEquals("skipped: overlap", stored(id).lastStatus());
        assertEquals(Instant.parse("2026-12-24T16:00:00Z"), stored(id).nextAt());
    }

    @Test
    void fireDueShouldStartAgainOnceThePreviousRunEnded() {
        create(ALICE, "Q-1", "{\"everyMs\": 7200000}");
        clock.plus(Duration.ofHours(2));
        replica.schedules.fireDue();
        replica.endRuns();
        clock.plus(Duration.ofHours(2));

        replica.schedules.fireDue();

        assertEquals(2, replica.started.size());
    }

    @Test
    void fireDueShouldNotHoldAScheduleBackForAnotherSchedulesRun() {
        create(ALICE, "Q-1", "{\"everyMs\": 7200000}");
        create(BOB, "Q-2", "{\"everyMs\": 7200000}");
        clock.plus(Duration.ofHours(2));

        replica.schedules.fireDue();

        assertEquals(2, replica.started.size(), "Each schedule overlaps only itself");
    }

    @Test
    void fireDueShouldRemoveAScheduleWithNoTimeLeftBeforeItsExpiry() {
        String id = create(ALICE, "Q-1",
                "{\"everyMs\": 7200000, \"endAt\": \"2026-12-24T15:00:00Z\"}");
        clock.plus(Duration.ofHours(2));
        replica.schedules.fireDue();
        replica.endRuns();
        clock.plus(Duration.ofHours(2));

        replica.schedules.fireDue();

        assertEquals(2, replica.started.size());
        assertTrue(stores.schedules().get(id).isEmpty());
        assertTrue(audit.stream().anyMatch(line -> line.startsWith("schedule.expired id=" + id)),
                audit.toString());
    }

    @Test
    void fireDueShouldFireATimeMissedUntilAfterTheExpiryThenRemoveTheSchedule() {
        String id = create(ALICE, "Q-1", "{\"at\": \"2026-12-24T12:00:00Z\"}");
        clock.plus(Duration.ofHours(30));

        replica.schedules.fireDue();

        assertEquals(1, replica.started.size());
        assertTrue(stores.schedules().get(id).isEmpty());
    }

    @Test
    void fireDueShouldNotCountAsMissedATimeThatStartedBeforeItsMoveFailed() {
        AtomicInteger failing = new AtomicInteger(1);
        Replica flaky = replica("a", new Forwarding(stores.schedules()) {
            @Override
            public boolean advance(String id, Instant expected, Instant next, Instant last,
                    String status) {
                if (failing.getAndDecrement() > 0) {
                    throw new IllegalStateException("The store is away");
                }
                return super.advance(id, expected, next, last, status);
            }
        }, key);
        flaky.schedules.create(FLOW, ALICE, quote("Q-1"), schedule("{\"everyMs\": 7200000}"));
        clock.plus(Duration.ofHours(2));
        assertThrows(IllegalStateException.class, flaky.schedules::fireDue);
        flaky.endRuns();
        clock.plus(Duration.ofMinutes(121));

        assertEquals(Duration.ZERO, flaky.schedules.fireDue(), "The next read follows at once");
        flaky.schedules.fireDue();

        assertEquals(2, flaky.started.size());
        JsonNode data = flaky.started.get(1).data();
        assertEquals(0, data.path("missed").asInt());
        assertEquals("2026-12-24T12:00:00Z", data.path("previousScheduledAt").asString());
        assertEquals("2026-12-24T14:00:00Z", data.path("scheduledAt").asString());
    }

    @Test
    void fireDueShouldNotCountAsMissedACatchUpRunWhoseMoveFailed() {
        AtomicInteger failing = new AtomicInteger(1);
        Replica flaky = replica("a", new Forwarding(stores.schedules()) {
            @Override
            public boolean advance(String id, Instant expected, Instant next, Instant last,
                    String status) {
                if (failing.getAndDecrement() > 0) {
                    throw new IllegalStateException("The store is away");
                }
                return super.advance(id, expected, next, last, status);
            }
        }, key);
        flaky.schedules.create(FLOW, ALICE, quote("Q-1"), schedule("{\"everyMs\": 7200000}"));
        // 12:00 and 14:00 have come: 14:00 runs, with one missed
        clock.plus(Duration.ofMinutes(241));
        assertThrows(IllegalStateException.class, flaky.schedules::fireDue);
        flaky.endRuns();
        clock.plus(Duration.ofMinutes(121));

        assertEquals(Duration.ZERO, flaky.schedules.fireDue(), "The next read follows at once");
        flaky.schedules.fireDue();

        assertEquals(2, flaky.started.size());
        JsonNode data = flaky.started.get(1).data();
        assertEquals(0, data.path("missed").asInt());
        assertEquals("2026-12-24T14:00:00Z", data.path("previousScheduledAt").asString());
        assertEquals("2026-12-24T16:00:00Z", data.path("scheduledAt").asString());
    }

    @Test
    void fireDueShouldNotStartATimeTwiceWhenItsMoveFailed() {
        AtomicInteger failing = new AtomicInteger(1);
        Replica flaky = replica("a", new Forwarding(stores.schedules()) {
            @Override
            public boolean advance(String id, Instant expected, Instant next, Instant last,
                    String status) {
                if (failing.getAndDecrement() > 0) {
                    throw new IllegalStateException("The store is away");
                }
                return super.advance(id, expected, next, last, status);
            }
        }, key);
        String id = flaky.schedules.create(FLOW, ALICE, quote("Q-1"),
                schedule("{\"everyMs\": 7200000}")).path("scheduleId").asString();
        clock.plus(Duration.ofHours(2));
        assertThrows(IllegalStateException.class, flaky.schedules::fireDue);

        flaky.schedules.fireDue();

        assertEquals(1, flaky.started.size(), "The time read again is a repeat");
        assertEquals(1, stores.index().findByLabel(AgentSchedules.LABEL, id).size());
        assertEquals(Instant.parse("2026-12-24T14:00:00Z"), stored(id).nextAt());
        assertEquals("repeated", stored(id).lastStatus());
    }

    @Test
    void fireDueShouldRemoveAScheduleWhoseCreatorLostAccess() {
        String id = create(ALICE, "Q-1", "{\"everyMs\": 7200000}");
        replica.schedules.accessCheck(schedule -> !"alice".equals(schedule.subject()));
        clock.plus(Duration.ofHours(2));

        replica.schedules.fireDue();

        assertEquals(0, replica.started.size());
        assertTrue(stores.schedules().get(id).isEmpty());
        assertTrue(audit.stream().anyMatch(line -> line.startsWith("schedule.revoked id=" + id)),
                audit.toString());
    }

    @Test
    void fireDueShouldSkipAScheduleAnotherSealingKeyWrote() {
        String id = create(ALICE, "Q-1", "{\"everyMs\": 7200000}");
        byte[] other = new byte[16];
        other[0] = 1;
        Replica rekeyed = replica("a", stores.schedules(), new SecretKeySpec(other, "AES"));
        clock.plus(Duration.ofHours(2));

        rekeyed.schedules.fireDue();

        assertEquals(0, rekeyed.started.size());
        assertEquals("skipped: refused", stored(id).lastStatus());
    }

    @Test
    void fireDueShouldKeepAOneTimeScheduleAnotherSealingKeyWroteForAReplicaThatOpensIt() {
        String id = create(ALICE, "Q-1", "{\"at\": \"2026-12-24T12:00:00Z\"}");
        Replica rekeyed = rekeyed();
        clock.plus(Duration.ofHours(2));

        rekeyed.schedules.fireDue();

        assertTrue(stores.schedules().get(id).isPresent());
        assertTrue(audit.getLast().endsWith("status=skipped: refused"), audit.getLast());
        replica.schedules.fireDue();
        assertEquals(1, replica.started.size());
        assertTrue(audit.getLast().startsWith("schedule.completed id=" + id), audit.getLast());
    }

    @Test
    void fireDueShouldRemoveAOneTimeScheduleNoKeyOpenedForADayAsExpired() {
        String id = create(ALICE, "Q-1", "{\"at\": \"2026-12-24T12:00:00Z\"}");
        Replica rekeyed = rekeyed();
        clock.plus(Duration.ofHours(2).plus(AgentSchedules.UNOPENED_KEPT));

        rekeyed.schedules.fireDue();

        assertTrue(stores.schedules().get(id).isEmpty());
        assertTrue(audit.getLast().startsWith("schedule.expired id=" + id), audit.getLast());
    }

    private Replica rekeyed() {
        byte[] other = new byte[16];
        other[0] = 1;
        return replica("a", stores.schedules(), new SecretKeySpec(other, "AES"));
    }

    @Test
    void fireDueShouldStartATimeWhoseFirstStartWasCutShortBeforeItsInputWasRecorded() {
        String id = create(ALICE, "Q-1", "{\"at\": \"2026-12-24T12:00:00Z\"}");
        AtomicInteger failing = new AtomicInteger(1);
        io.ikanos.durable.store.JournalStore journal = stores.journal();
        stores = new Stores((io.ikanos.durable.store.JournalStore) java.lang.reflect.Proxy
                .newProxyInstance(getClass().getClassLoader(),
                        new Class<?>[] {io.ikanos.durable.store.JournalStore.class},
                        (proxy, method, arguments) -> {
                            if ("append".equals(method.getName())
                                    && failing.getAndDecrement() > 0) {
                                throw new IllegalStateException("The journal is away");
                            }
                            try {
                                return method.invoke(journal, arguments);
                            } catch (java.lang.reflect.InvocationTargetException e) {
                                throw e.getCause();
                            }
                        }), stores.index(), stores.queue(), stores.inbox(), stores.blobs(),
                stores.events(), stores.subscriptions(), stores.schedules(), stores.onClose());
        String next = create(BOB, "Q-2", "{\"at\": \"2026-12-24T12:01:00Z\"}");
        Replica cut = replica("a", stores.schedules(), key);
        clock.plus(Duration.ofHours(3));
        assertThrows(IllegalStateException.class, cut.schedules::fireDue);
        assertEquals(AgentSchedules.RECHECK, cut.schedules.fireDue());
        assertTrue(stores.schedules().get(id).isPresent(),
                "That start may still be in progress on another replica");
        assertTrue(stores.schedules().get(next).isEmpty(), "It holds no other schedule up");

        clock.plus(Duration.ofSeconds(31));
        cut.schedules.fireDue();

        assertEquals(2, cut.started.size());
        assertTrue(stores.schedules().get(id).isEmpty());
        assertTrue(audit.getLast().startsWith("schedule.completed id=" + id), audit.getLast());
    }

    @Test
    void fireDueShouldNotStartAScheduleCancelledAfterTheBatchWasRead() {
        String id = create(ALICE, "Q-1", "{\"at\": \"2026-12-24T12:00:00Z\"}");
        Replica late = replica("a", new Forwarding(stores.schedules()) {
            @Override
            public List<StoredSchedule> due(Collection<String> flows, Instant upTo, int limit) {
                List<StoredSchedule> read = super.due(flows, upTo, limit);
                super.delete(id);
                return read;
            }
        }, key);
        clock.plus(Duration.ofHours(2));

        late.schedules.fireDue();

        assertEquals(0, late.started.size());
        assertTrue(audit.stream().noneMatch(line -> line.startsWith("schedule.fired")),
                audit.toString());
    }

    @Test
    void fireDueShouldLeaveTheSchedulesOfAFlowThatTakesNoneAnyMore() {
        String id = create(ALICE, "Q-1", "{\"at\": \"2026-12-24T12:00:00Z\"}");
        AgentSchedules narrowed = new AgentSchedules(stores.schedules(), new JsonPayloadCodec(),
                key, clock, List.of(), new AgentSchedules.Starter() {
                    @Override
                    public boolean start(FlowTrigger trigger, EventEnvelope event,
                            Map<String, Object> inputs) {
                        throw new AssertionError("Nothing is due for no flow");
                    }

                    @Override
                    public boolean wasStarted(FlowTrigger trigger, String eventId) {
                        return false;
                    }

                    @Override
                    public boolean isRunning(String scheduleId) {
                        return false;
                    }
                });
        clock.plus(Duration.ofHours(2));

        narrowed.fireDue();

        assertTrue(stores.schedules().get(id).isPresent());
        String bobs = create(BOB, "Q-2", "{\"everyMs\": 7200000}");
        String alices = create(ALICE, "Q-3", "{\"everyMs\": 7200000}");
        assertFalse(narrowed.cancel(alices, BOB, Set.of(), true));
        assertTrue(narrowed.cancel(alices, ALICE, Set.of(), false),
                "Its owner still cancels it, from any adapter");
        assertTrue(narrowed.cancelByOperator(bobs));
        clock.plus(AgentSchedules.PURGE_AFTER.plus(Duration.ofMinutes(1)));
        assertEquals(1, narrowed.purge());
    }

    @Test
    void purgeShouldLeaveTheMissedTimeOfAFlowStillServedToTheReader() {
        String id = create(ALICE, "Q-1", "{\"at\": \"2026-12-24T12:00:00Z\"}");
        clock.plus(Duration.ofHours(60));

        assertEquals(0, replica.schedules.purge());
        replica.schedules.fireDue();

        assertEquals(1, replica.started.size(), "The time missed for days still fires once");
        assertTrue(stores.schedules().get(id).isEmpty());
    }

    @Test
    void fireDueShouldSetAsideAScheduleItCannotReadAndFireTheOthers() {
        Instant due = clock.instant().plus(Duration.ofHours(1));
        stores.schedules().create(new StoredSchedule("sch_unreadable", FLOW, ALICE.owner(),
                "alice", "desk", "cron", "0 * * * *", "Mars/Olympus", due,
                clock.instant().plus(Duration.ofDays(30)), clock.instant(), null, null,
                new byte[] {1}), 5);
        create(BOB, "Q-2", "{\"at\": \"2026-12-24T11:00:00Z\"}");
        clock.plus(Duration.ofHours(2));

        replica.schedules.fireDue();

        assertEquals(1, replica.started.size(), "The schedule after it is not held up");
        assertEquals(due, stored("sch_unreadable").nextAt(), "Its own time is kept");
        assertEquals(AgentSchedules.RECHECK, replica.schedules.fireDue(),
                "It is left alone meanwhile, without reading the store in a loop");
        assertEquals(1, audit.stream().filter(line -> line.startsWith(
                "schedule.fired id=sch_unreadable") && line.endsWith("status=skipped: refused"))
                .count(), audit.toString());
    }

    @Test
    void fireDueShouldWakeForTheNextScheduleWhileAnotherIsSetAside() {
        stores.schedules().create(new StoredSchedule("sch_unreadable", FLOW, ALICE.owner(),
                "alice", "desk", "cron", "0 * * * *", "Mars/Olympus",
                clock.instant().plus(Duration.ofHours(1)),
                clock.instant().plus(Duration.ofDays(30)), clock.instant(), null, null,
                new byte[] {1}), 5);
        create(BOB, "Q-2", "{\"at\": \"2026-12-24T12:00:04Z\"}");
        clock.plus(Duration.ofHours(2));

        assertEquals(Duration.ofSeconds(4), replica.schedules.fireDue(),
                "The schedule set aside delays no other");
    }

    @Test
    void fireDueShouldStillWaitWhenManySchedulesAreSetAside() {
        for (int i = 0; i < AgentSchedules.BATCH + 20; i++) {
            stores.schedules().create(new StoredSchedule("sch_unreadable_" + i, FLOW,
                    "owner-" + i, null, null, "cron", "0 * * * *", "Mars/Olympus",
                    clock.instant().plus(Duration.ofHours(1)),
                    clock.instant().plus(Duration.ofDays(30)), clock.instant(), null, null,
                    new byte[] {1}), 5);
        }
        clock.plus(Duration.ofHours(2));
        // One read a batch: the reader goes on at once while a batch was full
        Duration wait = Duration.ZERO;
        for (int read = 0; read < 3 && wait.isZero(); read++) {
            wait = replica.schedules.fireDue();
        }

        assertEquals(AgentSchedules.RECHECK, wait, "Every one is set aside: no read in a loop");
        assertEquals(AgentSchedules.RECHECK, replica.schedules.fireDue());
    }

    @Test
    void fireDueShouldRemoveAnUnreadableScheduleOnceItExpired() {
        stores.schedules().create(new StoredSchedule("sch_unreadable", FLOW, ALICE.owner(),
                "alice", "desk", "cron", "0 * * * *", "Mars/Olympus",
                clock.instant().plus(Duration.ofHours(1)),
                clock.instant().plus(Duration.ofHours(3)), clock.instant(), null, null,
                new byte[] {1}), 5);
        clock.plus(Duration.ofHours(2));
        replica.schedules.fireDue();
        assertTrue(stores.schedules().get("sch_unreadable").isPresent());
        clock.plus(Duration.ofHours(2));

        replica.schedules.fireDue();

        assertTrue(stores.schedules().get("sch_unreadable").isEmpty());
        assertTrue(audit.stream().anyMatch(line -> line.startsWith(
                "schedule.expired id=sch_unreadable")), audit.toString());
    }

    @Test
    void fireDueShouldTryAScheduleSetAsideAgainAfterAnHour() {
        Instant due = clock.instant().plus(Duration.ofHours(1));
        stores.schedules().create(new StoredSchedule("sch_unreadable", FLOW, ALICE.owner(),
                "alice", "desk", "cron", "0 * * * *", "Mars/Olympus", due,
                clock.instant().plus(Duration.ofDays(30)), clock.instant(), null, null,
                new byte[] {1}), 5);
        clock.plus(Duration.ofHours(2));
        replica.schedules.fireDue();
        clock.plus(AgentSchedules.UNREADABLE_RETRY);

        replica.schedules.fireDue();

        assertEquals(2, audit.stream().filter(line -> line.startsWith(
                "schedule.fired id=sch_unreadable")).count(), audit.toString());
    }

    @Test
    void planShouldRefuseACronWhoseOrdinaryTimesADaylightSavingChangeBringsNearer() {
        SchedulableSpec bounds = bounds(List.of("cron"), 8 * HOUR, 5, 365 * DAY);

        // Every eight hours in Paris: 23:00Z then 06:00Z on 2028-03-26, seven hours apart,
        // more than 500 times after the schedule is created
        RefusedException refused = assertThrows(RefusedException.class,
                () -> AgentSchedules.plan(bounds, schedule(
                        "{\"cron\": \"0 */8 * * *\", \"timezone\": \"Europe/Paris\"}"),
                        Instant.parse("2027-09-01T00:00:00Z")));

        assertTrue(refused.getMessage().contains("2028-03-2"), refused.getMessage());
    }

    @Test
    void planShouldRefuseACronWhoseTimesMeetAtADaylightSavingChangeFarAhead() {
        SchedulableSpec bounds = bounds(List.of("cron"), HOUR, 5, 3 * 365 * DAY);

        // 02:01 does not exist on 2027-03-28 in Paris: it fires at 03:00, a minute before 03:01,
        // more than 500 times after the schedule is created
        RefusedException refused = assertThrows(RefusedException.class,
                () -> AgentSchedules.plan(bounds, schedule(
                        "{\"cron\": \"1 2,3 * * *\", \"timezone\": \"Europe/Paris\"}"),
                        Instant.parse("2026-04-01T00:00:00Z")));

        assertTrue(refused.getMessage().contains("2027-03-28T01:"), refused.getMessage());
    }

    @Test
    void planShouldRefuseACronWhoseTimesMeetOnlyBetweenTwoMonths() {
        SchedulableSpec spec = bounds(List.of("cron"), 660_000, 2, 90 * DAY);
        // Odd days only: the 31st and the 1st are the only two in a row
        JsonNode odd = schedule("{\"cron\": \"*/11 0-20/2,23 1-31/2 * *\"}");

        String message = assertThrows(RefusedException.class, () -> AgentSchedules.plan(spec,
                odd, Instant.parse("2027-01-01T00:00:00Z"))).getMessage();

        assertTrue(message.contains("2027-01-31T23:55:00Z and 2027-02-01T00:00:00Z"), message);
        // February has no 31st, nor a 29th that year
        assertEquals(Instant.parse("2027-02-01T00:11:00Z"), AgentSchedules.plan(
                bounds(List.of("cron"), 660_000, 2, 30 * DAY), odd,
                Instant.parse("2027-02-01T00:00:00Z").plusMillis(1)).first());
    }

    @Test
    void planShouldAcceptTheSameCronInAZoneWithoutDaylightSaving() {
        SchedulableSpec bounds = bounds(List.of("cron"), HOUR, 5, 3 * 365 * DAY);

        AgentSchedules.Plan plan = AgentSchedules.plan(bounds, schedule(
                "{\"cron\": \"1 2,3 * * *\"}"), Instant.parse("2026-04-01T00:00:00Z"));

        assertEquals(Instant.parse("2026-04-01T02:01:00Z"), plan.first());
    }

    @Test
    void purgeShouldKeepAScheduleThatExpiredLessThanADayAgo() {
        String id = create(ALICE, "Q-1", "{\"at\": \"2026-12-24T12:00:00Z\"}");
        clock.plus(Duration.ofHours(20));

        assertEquals(0, replica.schedules.purge());
        assertTrue(stores.schedules().get(id).isPresent());
    }

    // ── Audit, operations and the gauge ──

    @Test
    void anAuditLineShouldTellOfEachCreationFiringAndCancellationWithoutTheInputs() {
        String id = create(ALICE, "Q-SECRET-42", "{\"everyMs\": 7200000}");
        clock.plus(Duration.ofHours(2));
        replica.schedules.fireDue();
        replica.schedules.cancel(id, ALICE, Set.of(FLOW), false);

        assertEquals(3, audit.size(), audit.toString());
        assertTrue(audit.get(0).startsWith("schedule.created id=" + id + " flow=" + FLOW
                + " subject=alice clientId=desk form=everyMs"), audit.get(0));
        assertTrue(audit.get(1).startsWith("schedule.fired id=" + id) && audit.get(1).contains(
                "scheduledAt=2026-12-24T12:00:00Z status=started"), audit.get(1));
        assertTrue(audit.get(2).startsWith("schedule.cancelled id=" + id)
                && audit.get(2).endsWith("by=owner"), audit.get(2));
        assertTrue(audit.stream().noneMatch(line -> line.contains("Q-SECRET-42")));
    }

    @Test
    void aRunAnAuditLineAndTheListsShouldTellApartTheSameSubjectOfTwoIssuersAndAGateway() {
        List<Principal> alices = List.of(alice("https://idp.example"),
                alice("https://partner.example"), ScheduleOwners.resolve(
                        "gateway", false, new ScheduleOwners.Caller(
                                false, null, "alice")));
        for (Principal alice : alices) {
            create(alice, "Q-1", "{\"at\": \"2026-12-24T12:00:00Z\"}");
            clock.plus(Duration.ofSeconds(1));
        }
        ArrayNode operators = operatorView();
        ArrayNode administrators = listed(BOB, FLOW, true);
        String extra = create(alices.get(0), "Q-2", "{\"at\": \"2026-12-24T12:00:00Z\"}");
        assertTrue(replica.schedules.cancel(extra, alices.get(1), Set.of(FLOW), true));
        assertTrue(audit.getLast().endsWith("administrator=alice administratorClientId=null"
                + " administratorIssuer=https://partner.example"), audit.getLast());
        clock.plus(Duration.ofHours(2));
        replica.schedules.fireDue();

        assertEquals(3, replica.started.size());
        Set<String> origins = Set.of("https://idp.example|", "https://partner.example|",
                "|gateway");
        assertEquals(origins, origins(replica.started.stream()
                .map(event -> event.data().path("principal")).toList()));
        assertEquals(origins, origins(operators.valueStream().toList()));
        assertEquals(origins, origins(administrators.valueStream().toList()));
        assertTrue(audit.get(1).contains(
                " subject=alice clientId=null issuer=https://partner.example form=at"),
                audit.get(1));
        assertTrue(audit.get(2).contains(" subject=alice clientId=null adapter=gateway form=at"),
                audit.get(2));
    }

    private static Principal alice(String issuer) {
        return ScheduleOwners.resolve("sales-agent", false,
                new ScheduleOwners.Caller(false,
                        Map.of("iss", issuer, "sub", "alice"), null));
    }

    private static Set<String> origins(List<JsonNode> creators) {
        creators.forEach(creator -> assertEquals("alice", creator.path("subject").asString()));
        return creators.stream().map(creator -> creator.path("issuer").asString("") + "|"
                + creator.path("adapter").asString("")).collect(
                        java.util.stream.Collectors.toSet());
    }

    @Test
    void operatorViewShouldListEveryScheduleWithWhoCreatedItAndNoInput() {
        String id = create(ALICE, "Q-1", "{\"everyMs\": 7200000}");

        ArrayNode view = operatorView();

        assertEquals(1, view.size());
        assertEquals(id, view.get(0).path("scheduleId").asString());
        assertEquals("agent", view.get(0).path("kind").asString());
        assertEquals("alice", view.get(0).path("subject").asString());
        assertFalse(view.get(0).has("inputs"));
        assertFalse(view.get(0).has("owner"));
    }

    @Test
    void cancelByOperatorShouldRemoveAScheduleOnce() {
        String id = create(ALICE, "Q-1", "{\"everyMs\": 7200000}");

        assertTrue(replica.schedules.cancelByOperator(id));
        assertFalse(replica.schedules.cancelByOperator(id));
        assertTrue(audit.get(1).endsWith("by=operator"), audit.toString());
    }

    @Test
    void activeShouldCountTheSchedulesOfEachFlow() {
        create(ALICE, "Q-1", "{\"everyMs\": 7200000}");
        create(BOB, "Q-2", "{\"everyMs\": 7200000}");

        replica.schedules.refreshActive();

        assertEquals(Map.of(FLOW, 2L, OTHER_FLOW, 0L), replica.schedules.active());
    }

    // ── Several replicas, and a restart ──

    @Test
    void twoReplicasFiringTheSameTimeShouldStartTheFlowOnce() {
        String id = create(ALICE, "Q-1", "{\"everyMs\": 7200000}");
        // Each replica read the schedule before the other moved it, as when a lease changes hands
        List<StoredSchedule> seen = stores.schedules().due(Set.of(FLOW),
                clock.instant().plus(Duration.ofHours(2)), 10);
        Replica other = replica("b", new Forwarding(stores.schedules()) {
            @Override
            public List<StoredSchedule> due(Collection<String> flows, Instant upTo, int limit) {
                return seen;
            }
        }, key);
        clock.plus(Duration.ofHours(2));

        replica.schedules.fireDue();
        other.schedules.fireDue();

        assertEquals(1, replica.started.size() + other.started.size());
        assertEquals(1, stores.index().findByLabel(AgentSchedules.LABEL, id).size());
        assertEquals(Instant.parse("2026-12-24T14:00:00Z"), stored(id).nextAt(),
                "The replica that came second moved nothing");
        assertEquals("started", stored(id).lastStatus());
    }

    @Test
    void onlyOneReplicaShouldHoldTheReadersLeaseAtATime() {
        SourceCheckpoints first = new SourceCheckpoints(stores.subscriptions(), clock, "a");
        SourceCheckpoints second = new SourceCheckpoints(stores.subscriptions(), clock, "b");

        assertTrue(first.claim(AgentSchedules.READER, CheckSource.LEASE));
        assertFalse(second.claim(AgentSchedules.READER, CheckSource.LEASE));

        clock.plus(CheckSource.LEASE.plusSeconds(1));
        assertTrue(second.claim(AgentSchedules.READER, CheckSource.LEASE),
                "Another replica takes over once the lease expired");
        assertFalse(first.claim(AgentSchedules.READER, CheckSource.LEASE));
    }

    @Test
    void aScheduleShouldSurviveARestartAndFireTheTimeMissedMeanwhile() {
        String id = create(ALICE, "Q-1", "{\"everyMs\": 7200000}");
        stores.close();
        clock.plus(Duration.ofHours(5));

        stores = H2StoreProvider.openStores(folder.resolve("store"), clock);
        Replica restarted = replica("a", stores.schedules(), key);
        restarted.schedules.fireDue();

        assertEquals(1, restarted.started.size());
        assertEquals("2026-12-24T14:00:00Z",
                restarted.started.get(0).data().path("scheduledAt").asString());
        assertEquals(1, restarted.started.get(0).data().path("missed").asInt());
        assertEquals(List.of(Map.of("quoteId", "Q-1")), restarted.inputs);
        assertEquals(Instant.parse("2026-12-24T16:00:00Z"), stored(id).nextAt());
        assertEquals(Optional.of(ALICE.owner()),
                stores.schedules().get(id).map(StoredSchedule::owner));
    }

    /** A schedule store that hands every call to another: a test overrides one. */
    private static class Forwarding implements ScheduleStore {
        private final ScheduleStore store;

        Forwarding(ScheduleStore store) {
            this.store = store;
        }

        @Override
        public Set<StoreFeature> features() {
            return store.features();
        }

        @Override
        public boolean create(StoredSchedule schedule, int maxPerOwner) {
            return store.create(schedule, maxPerOwner);
        }

        @Override
        public Optional<StoredSchedule> get(String id) {
            return store.get(id);
        }

        @Override
        public boolean delete(String id) {
            return store.delete(id);
        }

        @Override
        public List<StoredSchedule> listOwned(String owner, Collection<String> flows) {
            return store.listOwned(owner, flows);
        }

        @Override
        public List<StoredSchedule> list(Collection<String> flows, int limit) {
            return store.list(flows, limit);
        }

        @Override
        public List<StoredSchedule> due(Collection<String> flows, Instant upTo, int limit) {
            return store.due(flows, upTo, limit);
        }

        @Override
        public Optional<Instant> earliest(Collection<String> flows) {
            return store.earliest(flows);
        }

        @Override
        public boolean advance(String id, Instant expected, Instant next, Instant last,
                String status) {
            return store.advance(id, expected, next, last, status);
        }

        @Override
        public Map<String, Long> counts(Collection<String> flows) {
            return store.counts(flows);
        }

        @Override
        public long purgeExpired(Instant before, Collection<String> exceptFlows) {
            return store.purgeExpired(before, exceptFlows);
        }
    }
}
