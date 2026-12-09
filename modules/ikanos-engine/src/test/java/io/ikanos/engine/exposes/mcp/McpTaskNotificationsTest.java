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
package io.ikanos.engine.exposes.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.nimbusds.jwt.JWTClaimsSet;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.OAuth2AuthenticationRestlet;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.modern.JsonRpc;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.feature.ServerChange;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.data.Method;
import org.restlet.ext.mcp.McpProtocol;
import org.restlet.ext.mcp.McpRequestContext;
import reactor.core.publisher.Mono;
import tools.jackson.databind.ObjectMapper;

/**
 * What {@link McpTaskNotifications} lets a {@code subscriptions/listen} stream carry, without a
 * transport: the tasks it agrees to for the caller and its token, when the stream ends, how many
 * a caller keeps open, which stream a change is for, and how a stream ends once every agreed
 * task has ended. Restlet's own part, the stream, is covered by the integration tests.
 */
class McpTaskNotificationsTest {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final String NAMESPACE = "records-mcp";

    private McpServerAdapter adapter;
    private ProtocolDispatcher dispatcher;
    private final List<ServerChange> published = new CopyOnWriteArrayList<>();
    private McpTaskNotifications notifications;
    private final List<McpTaskNotifications.TaskStream> opened = new ArrayList<>();

    @BeforeEach
    void load() throws Exception {
        String yaml = "ikanos: " + VersionHelper.getSchemaVersion() + "\n" + """
                info:
                  title: Subscription security
                  description: Tasks of tools with and without their own authorization
                capability:
                  aggregates:
                  - namespace: records
                    flows:
                      read-record:
                        description: Read a record.
                        semantics:
                          interaction:
                            mode: task
                        outputParameters:
                          status:
                            type: string
                            value: read
                      update-record:
                        description: Update a record.
                        semantics:
                          interaction:
                            mode: task
                        outputParameters:
                          status:
                            type: string
                            value: updated
                  exposes:
                  - type: mcp
                    address: localhost
                    port: 9104
                    namespace: records-mcp
                    authentication:
                      type: oauth2
                      authorizationServerUri: https://idp.example.org
                      resource: https://app.example.org/mcp
                      scopes: [records.read, records.write]
                    authorization:
                      scopes: [records.read]
                    tools:
                      read-record:
                        description: Read a record.
                        ref: records.read-record
                      update-record:
                        description: Update a record.
                        ref: records.update-record
                        authorization:
                          scopes: [records.write]
                  - type: control
                    address: localhost
                    port: 0
                    durability:
                      mode: memory
                """;
        Capability capability = new Capability(
                IkanosMappers.lenientYaml().readValue(yaml, IkanosSpec.class));
        adapter = (McpServerAdapter) capability.getServerAdapters().stream()
                .filter(McpServerAdapter.class::isInstance).findFirst().orElseThrow();
        dispatcher = new ProtocolDispatcher(adapter);
        notifications = new McpTaskNotifications(adapter.getTaskService(), published::add,
                dispatcher, true, NAMESPACE);
    }

    @AfterEach
    void close() {
        release.countDown();
        opened.forEach(McpTaskNotifications.TaskStream::close);
    }

    @Test
    void interceptorShouldLeaveOutTasksWhenTheTokenMayNotCallTheirTool() throws Exception {
        Request alice = request("alice", "records.read", null);
        String readTask = task("read-record", ownerOf(alice));
        String updateTask = task("update-record", ownerOf(alice));

        Listened listened = listen(alice, readTask, updateTask);

        assertEquals(List.of(readTask), ids(listened.honoured()),
                "update-record needs records.write, which the token lacks, as tasks/get does");
    }

    @Test
    void interceptorShouldAgreeToEveryTaskWhenTheTokenMayCallTheirTools() throws Exception {
        Request alice = request("alice", "records.read records.write", null);
        String readTask = task("read-record", ownerOf(alice));
        String updateTask = task("update-record", ownerOf(alice));

        Listened listened = listen(alice, readTask, updateTask);

        assertEquals(List.of(readTask, updateTask), ids(listened.honoured()));
    }

    @Test
    void interceptorShouldEndTheStreamAtOnceWhenOnlyAnotherCallersTaskIsAsked() throws Exception {
        Request alice = request("alice", "records.read", null);
        String bobsTask = task("read-record",
                ownerOf(request("bob", "records.read", null)));

        Listened listened = listen(alice, bobsTask);

        assertNull(listened.honoured(), "Left out as an unknown task, so taskIds is refused");
        assertEquals(Optional.of(Instant.EPOCH), listened.context().streamExpiry(),
                "Nothing to send: the stream ends once acknowledged");
    }

    @Test
    void interceptorShouldSetTheStreamExpiryWhenTheTokenHasOne() throws Exception {
        Date expiry = new Date(System.currentTimeMillis() + 60_000);
        Request alice = request("alice", "records.read", expiry);
        String readTask = task("read-record", ownerOf(alice));

        Listened listened = listen(alice, readTask);

        assertEquals(Optional.of(expiry.toInstant()), listened.context().streamExpiry());
        assertTrue(listened.context().streamCheck().isPresent(),
                "The check that ends the stream once every task has ended");
    }

    @Test
    void interceptorShouldSetNoExpiryWhenTheTokenHasNone() throws Exception {
        Request alice = request("alice", "records.read", null);
        String readTask = task("read-record", ownerOf(alice));

        Listened listened = listen(alice, readTask);

        assertTrue(listened.context().streamExpiry().isEmpty());
    }

    @Test
    void interceptorShouldRefuseTaskIdsWhenTheTasksExtensionIsNotDeclared() throws Exception {
        Request alice = request("alice", "records.read", null);
        Listened listened = listen(alice, false, "{\"taskIds\":[\"t\"]}");

        assertEquals(-32021, listened.response().error().code());
        assertEquals(0, notifications.openStreams(), "No stream opened");
    }

    @Test
    void interceptorShouldRefuseTaskIdsWhenMalformed() throws Exception {
        Request alice = request("alice", "records.read", null);

        assertEquals(-32602, listen(alice, true, "{\"taskIds\":\"t\"}").response().error().code());
        assertEquals(-32602, listen(alice, true, "{\"taskIds\":[1]}").response().error().code());
    }

    @Test
    void interceptorShouldRefuseAStreamWhenTheCallerKeepsItsLimitOpen() throws Exception {
        Request alice = request("alice", "records.read", null);
        for (int i = 0; i < McpTaskNotifications.MAX_SUBSCRIPTIONS_PER_OWNER; i++) {
            opened.add(notifications.open(ownerOf(alice), List.of(), alice));
        }

        Listened refused = listen(alice, true, "{}");
        assertEquals(-32600, refused.response().error().code(),
                "A request past the limit is refused: " + refused.response());

        // Another caller is not held back by alice's streams.
        Request bob = request("bob", "records.read", null);
        assertNotNull(listen(bob, true, "{}").context().streamExpiry().orElse(null));
        opened.forEach(McpTaskNotifications.TaskStream::close);
        assertEquals(0, notifications.openStreams(), "A closed stream frees its slot");
    }

    @Test
    void openShouldShareALargerLimitWhenCallersCannotBeToldApart() {
        String anonymous = AgentIdentityResolver.anonymousOwner(NAMESPACE);
        for (int i = 0; i < McpTaskNotifications.MAX_ANONYMOUS_SUBSCRIPTIONS; i++) {
            opened.add(notifications.open(anonymous, List.of(), null));
        }

        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> notifications.open(anonymous, List.of(), null));
        assertTrue(refused.getMessage().contains("callers it does not identify"),
                "The message does not blame one caller: " + refused.getMessage());
    }

    @Test
    void openShouldShareTheLargerLimitAmongGuestsRatherThanHoldEachToTheSmallOne() {
        String guest = AgentIdentityResolver.guestOwner(NAMESPACE);
        for (int i = 0; i < McpTaskNotifications.MAX_SUBSCRIPTIONS_PER_OWNER + 1; i++) {
            opened.add(notifications.open(guest, List.of(), null));
        }

        // Past the per-caller limit, and still open: guests share the pool of 256, as the
        // callers a request without a credential cannot tell apart
        assertEquals(McpTaskNotifications.MAX_SUBSCRIPTIONS_PER_OWNER + 1,
                notifications.openStreams());
        for (int i = McpTaskNotifications.MAX_SUBSCRIPTIONS_PER_OWNER + 1;
                i < McpTaskNotifications.MAX_ANONYMOUS_SUBSCRIPTIONS; i++) {
            opened.add(notifications.open(guest, List.of(), null));
        }
        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> notifications.open(guest, List.of(), null));
        assertTrue(refused.getMessage().contains("callers it does not identify"),
                "The message does not blame one caller: " + refused.getMessage());
    }

    @Test
    void agreedTasksShouldBeWrittenAsTaskIdsWhenAcknowledged() throws Exception {
        Request alice = request("alice", "records.read", null);
        String readTask = task("read-record", ownerOf(alice));

        Listened listened = listen(alice, readTask);
        String written = McpJsonDefaults.getMapper().writeValueAsString(
                McpSchema.SubscriptionFilter.of(Map.of("taskIds", listened.honoured())));

        assertEquals("{\"taskIds\":[\"" + readTask + "\"]}", written,
                "Each stream's entry is written as the task ID");
    }

    @Test
    void changeShouldBeHonouredOnlyByItsOwnStreamWhenTwoAgreeToOneTask() throws Exception {
        Request alice = request("alice", "records.read", null);
        String readTask = task("read-record", ownerOf(alice));
        awaitEnd(readTask, ownerOf(alice));
        McpTaskNotifications.TaskStream first = notifications.open(ownerOf(alice),
                List.of(readTask), alice);
        McpTaskNotifications.TaskStream second = notifications.open(ownerOf(alice),
                List.of(readTask), alice);
        opened.add(first);
        opened.add(second);
        McpSchema.SubscriptionFilter firstFilter = filterOf(first);
        McpSchema.SubscriptionFilter secondFilter = filterOf(second);

        ServerChange change = await(published, each -> each.isHonouredBy(firstFilter));

        assertFalse(change.isHonouredBy(secondFilter),
                "Two streams agree to the task: each gets its own change");
        assertFalse(change.isHonouredBy(McpSchema.SubscriptionFilter.of(
                Map.of("taskIds", List.of(readTask)))), "Nor a stream it is not for");
    }

    @Test
    void streamShouldEndWhenTheFinalStateOfEveryTaskWasSent() throws Exception {
        Request alice = request("alice", "records.read", null);
        String readTask = task("read-record", ownerOf(alice));
        awaitEnd(readTask, ownerOf(alice));
        McpTaskNotifications.TaskStream stream = notifications.open(ownerOf(alice),
                List.of(readTask), alice);
        opened.add(stream);
        McpSchema.SubscriptionFilter filter = filterOf(stream);
        ServerChange state = await(published, each -> each.isHonouredBy(filter)
                && each instanceof McpTaskNotifications.TaskChange);
        assertTrue(stream.mayDeliver(), "The final state itself is delivered");

        // Restlet asks for the params as it writes the state to the client
        Object params = state.params();

        assertEquals("completed", ((Map<?, ?>) params).get("status"));
        assertFalse(stream.mayDeliver(), "Nothing to send any more: the stream's check refuses");
        ServerChange end = await(published, each -> each.isHonouredBy(filter)
                && each instanceof McpTaskNotifications.EndOfStream);
        assertInstanceOf(McpTaskNotifications.EndOfStream.class, end,
                "What makes Restlet run the check and end the stream");
    }

    @Test
    void streamShouldPublishAgainTheStatesItMissedWhenItStartsMidRound() throws Exception {
        Request alice = request("alice", "records.read", null);
        String first = task("read-record", ownerOf(alice));
        String second = task("read-record", ownerOf(alice));
        awaitEnd(first, ownerOf(alice));
        awaitEnd(second, ownerOf(alice));
        McpTaskNotifications.TaskStream stream = notifications.open(ownerOf(alice),
                List.of(first, second), alice);
        opened.add(stream);
        McpSchema.SubscriptionFilter filter = filterOf(stream);
        ServerChange secondState = await(published, each -> each.isHonouredBy(filter)
                && each instanceof McpTaskNotifications.TaskChange change
                && change.taskId().equals(second));
        int before = published.size();

        // The stream took changes from the second task's state on: the first one's was lost
        secondState.params();

        ServerChange firstState = awaitFrom(before, each ->
                each instanceof McpTaskNotifications.TaskChange change
                        && change.taskId().equals(first));
        assertTrue(stream.mayDeliver(), "The first task's final state is still to be sent");
        firstState.params();
        assertFalse(stream.mayDeliver(), "Both final states were sent: the stream ends");
    }

    @Test
    void interceptorShouldRefuseTaskIdsWhenThereAreMoreThanTheLimit() throws Exception {
        Request alice = request("alice", "records.read", null);
        String[] tooMany = new String[McpTaskNotifications.MAX_TASKS + 1];
        for (int index = 0; index < tooMany.length; index++) {
            tooMany[index] = "task-" + index;
        }

        JsonRpc.JSONRPCResponse.JSONRPCError refused = listen(alice, tooMany).response().error();
        assertEquals(-32602, refused.code());
        assertTrue(refused.message().contains("more than " + McpTaskNotifications.MAX_TASKS),
                refused.message());
        assertEquals(0, notifications.openStreams(), "No stream opened");
        // The same ID named twice counts once
        String[] repeated = new String[McpTaskNotifications.MAX_TASKS + 1];
        java.util.Arrays.fill(repeated, "task-0");
        assertNull(listen(alice, repeated).response().error());
    }

    @Test
    void openShouldListenToTaskChangesOnlyWhileAStreamIsOpen() {
        Request alice = request("alice", "records.read", null);
        int before = adapter.getTaskService().listenerCount();

        McpTaskNotifications.TaskStream first = notifications.open(ownerOf(alice), List.of(),
                alice);
        McpTaskNotifications.TaskStream second = notifications.open(ownerOf(alice), List.of(),
                alice);
        assertEquals(before + 1, adapter.getTaskService().listenerCount(),
                "One listener for every stream");
        first.close();
        assertEquals(before + 1, adapter.getTaskService().listenerCount());
        second.close();
        assertEquals(before, adapter.getTaskService().listenerCount(),
                "No stream is open: nothing listens");
    }

    @Test
    void streamShouldEndWhenItsTaskCanNoLongerBeRead() throws Exception {
        Request alice = request("alice", "records.read", null);
        String taskId = task("read-record", ownerOf(alice));
        awaitEnd(taskId, ownerOf(alice));
        McpTaskService tasks = org.mockito.Mockito.spy(adapter.getTaskService());
        // Expired or deleted after the stream agreed to it
        org.mockito.Mockito.doReturn(java.util.Optional.empty()).when(tasks)
                .notification(taskId, ownerOf(alice));
        McpTaskNotifications gone = new McpTaskNotifications(tasks, published::add, dispatcher,
                true, NAMESPACE);
        McpTaskNotifications.TaskStream stream = gone.open(ownerOf(alice), List.of(taskId),
                alice);
        opened.add(stream);

        await(published, each -> each instanceof McpTaskNotifications.EndOfStream end
                && end.isHonouredBy(filterOf(stream)));
        assertFalse(stream.mayDeliver(), "Its only task is gone: the stream ends");
    }

    @Test
    void streamShouldPublishAMissedStateAgainWhenReadingItFailedAsItStarted() throws Exception {
        Request alice = request("alice", "records.read", null);
        String first = task("read-record", ownerOf(alice));
        String second = task("read-record", ownerOf(alice));
        awaitEnd(first, ownerOf(alice));
        awaitEnd(second, ownerOf(alice));
        McpTaskService tasks = org.mockito.Mockito.spy(adapter.getTaskService());
        // The store fails once on the first task, as the stream starts: stubbed before any
        // thread reads through the spy, and failing only within the start's replay
        java.util.concurrent.CountDownLatch failed = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean failNext =
                new java.util.concurrent.atomic.AtomicBoolean(true);
        org.mockito.Mockito.doAnswer(invocation -> {
            if (Arrays.stream(Thread.currentThread().getStackTrace())
                    .anyMatch(frame -> frame.getMethodName().equals("afterStart"))
                    && failNext.getAndSet(false)) {
                failed.countDown();
                throw new IllegalStateException("The store is unreachable");
            }
            return invocation.callRealMethod();
        }).when(tasks).notification(first, ownerOf(alice));
        McpTaskNotifications failing = new McpTaskNotifications(tasks, published::add,
                dispatcher, true, NAMESPACE);
        McpTaskNotifications.TaskStream stream = failing.open(ownerOf(alice),
                List.of(first, second), alice);
        opened.add(stream);
        McpSchema.SubscriptionFilter filter = filterOf(stream);
        ServerChange secondState = await(published, each -> each.isHonouredBy(filter)
                && each instanceof McpTaskNotifications.TaskChange change
                && change.taskId().equals(second));
        int before = published.size();

        secondState.params();
        assertTrue(failed.await(10, TimeUnit.SECONDS), "The start read the first task again");

        // Only a reading after the start publishes in round 0: the next one sends the state
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        boolean republished = false;
        while (!republished && System.nanoTime() < deadline) {
            stream.rescan();
            for (int index = before; index < published.size(); index++) {
                republished |= published.get(index)
                        instanceof McpTaskNotifications.TaskChange change
                        && change.taskId().equals(first) && change.round() == 0;
            }
            Thread.sleep(20);
        }
        assertTrue(republished, "The first task's state was published again");
    }

    @Test
    void streamsShouldShareOneStoreReadPerTaskAndIntervalWhenTheyWatchTheSameTasks()
            throws Exception {
        Request alice = request("alice", "records.read", null);
        List<String> watched = List.of(waitingTask(ownerOf(alice)), waitingTask(ownerOf(alice)),
                waitingTask(ownerOf(alice)));
        AtomicLong clock = new AtomicLong(TimeUnit.HOURS.toNanos(1));
        McpTaskNotifications shared = new McpTaskNotifications(adapter.getTaskService(),
                published::add, dispatcher, true, NAMESPACE, clock::get);
        List<McpTaskNotifications.TaskStream> streams = new ArrayList<>();
        for (int stream = 0; stream < 8; stream++) {
            streams.add(shared.open(ownerOf(alice), watched, alice));
        }
        opened.addAll(streams);
        joined(streams);
        awaitNoMoreReads(shared);

        for (int interval = 0; interval < 3; interval++) {
            clock.addAndGet(McpTaskNotifications.LOCAL_RESCAN_INTERVAL.toNanos());
            long before = shared.storeReads();
            streams.forEach(McpTaskNotifications.TaskStream::rescan);
            assertEquals(watched.size(), shared.storeReads() - before,
                    "8 streams on 3 tasks: one read per task, not one per stream and task");
        }
    }

    @Test
    void streamsShouldShareTheReadOfATaskThatChangedWhenTheyWatchTheSameTask() throws Exception {
        Request alice = request("alice", "records.read", null);
        String watched = waitingTask(ownerOf(alice));
        McpTaskNotifications shared = new McpTaskNotifications(adapter.getTaskService(),
                published::add, dispatcher, true, NAMESPACE);
        List<McpTaskNotifications.TaskStream> streams = new ArrayList<>();
        for (int stream = 0; stream < 8; stream++) {
            streams.add(shared.open(ownerOf(alice), List.of(watched), alice));
        }
        opened.addAll(streams);
        joined(streams);
        awaitNoMoreReads(shared);
        long before = shared.storeReads();

        release.countDown();
        for (McpTaskNotifications.TaskStream stream : streams) {
            McpSchema.SubscriptionFilter filter = filterOf(stream);
            await(published, each -> each.isHonouredBy(filter)
                    && each instanceof McpTaskNotifications.TaskChange change
                    && change.params() instanceof Map<?, ?> state
                    && "completed".equals(state.get("status")));
        }

        assertTrue(shared.storeReads() - before <= 3,
                "Every stream heard of the change, from a few reads: "
                        + (shared.storeReads() - before));
    }

    @Test
    void sharedReadsShouldStayWithTheOwnerOfTheTaskWhenAnotherCallerAsksForIt() throws Exception {
        Request alice = request("alice", "records.read", null);
        Request bob = request("bob", "records.read", null);
        String alices = waitingTask(ownerOf(alice));
        String bobs = waitingTask(ownerOf(bob));
        AtomicLong clock = new AtomicLong(TimeUnit.HOURS.toNanos(1));
        McpTaskNotifications shared = new McpTaskNotifications(adapter.getTaskService(),
                published::add, dispatcher, true, NAMESPACE, clock::get);
        List<McpTaskNotifications.TaskStream> aliceStreams = List.of(
                shared.open(ownerOf(alice), List.of(alices), alice),
                shared.open(ownerOf(alice), List.of(alices), alice));
        // Bob asks for Alice's task too: it is left out as an unknown one
        List<McpTaskNotifications.TaskStream> bobStreams = List.of(
                shared.open(ownerOf(bob), List.of(alices, bobs), bob),
                shared.open(ownerOf(bob), List.of(bobs, alices), bob));
        List<McpTaskNotifications.TaskStream> all = new ArrayList<>(aliceStreams);
        all.addAll(bobStreams);
        opened.addAll(all);
        joined(all);
        awaitNoMoreReads(shared);

        clock.addAndGet(McpTaskNotifications.LOCAL_RESCAN_INTERVAL.toNanos());
        long before = shared.storeReads();
        all.forEach(McpTaskNotifications.TaskStream::rescan);

        assertEquals(2, shared.storeReads() - before,
                "One read per owner and task, for Alice's and for Bob's");
        for (McpTaskNotifications.TaskStream stream : bobStreams) {
            assertEquals(List.of(bobs), stream.agreed, "Bob's streams carry only his task");
            McpSchema.SubscriptionFilter filter = filterOf(stream);
            for (ServerChange change : published) {
                if (change.isHonouredBy(filter)
                        && change instanceof McpTaskNotifications.TaskChange state) {
                    assertEquals(bobs, state.taskId());
                }
            }
        }
    }

    private final CountDownLatch release = new CountDownLatch(1);

    /** A task that keeps working until the test releases it. */
    private String waitingTask(String owner) {
        return adapter.getTaskService().create("mcp:" + NAMESPACE + "/read-record", owner,
                JSON.createObjectNode(), () -> {
                    release.await(60, TimeUnit.SECONDS);
                    return JSON.createObjectNode();
                }).path("taskId").asString();
    }

    /** Has each stream take its first state, as Restlet's stream does when it writes it. */
    private void joined(List<McpTaskNotifications.TaskStream> streams)
            throws InterruptedException {
        for (McpTaskNotifications.TaskStream stream : streams) {
            McpSchema.SubscriptionFilter filter = filterOf(stream);
            await(published, each -> each.isHonouredBy(filter)
                    && each instanceof McpTaskNotifications.TaskChange).params();
        }
    }

    /** Waits until the streams that started have made their first reads. */
    private static void awaitNoMoreReads(McpTaskNotifications notifications)
            throws InterruptedException {
        long last = -1;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            long reads = notifications.storeReads();
            if (reads == last) {
                return;
            }
            last = reads;
            Thread.sleep(300);
        }
    }

    private record Listened(McpRequestContext context, Object honoured,
            JsonRpc.JSONRPCResponse response) {
    }

    /** A {@code subscriptions/listen} of a client that declares the tasks extension. */
    private Listened listen(Request request, String... taskIds) throws Exception {
        return listen(request, true, "{\"taskIds\":" + JSON.writeValueAsString(taskIds) + "}");
    }

    /**
     * Runs a {@code subscriptions/listen} through the interceptor, then honours {@code taskIds}
     * as Restlet would, in place of the stream.
     */
    private Listened listen(Request request, boolean declareTasks, String filter)
            throws Exception {
        Map<String, Object> params = new java.util.LinkedHashMap<>();
        params.put("notifications", JSON.readValue(filter, Map.class));
        Map<String, Object> capabilities = declareTasks
                ? Map.of("extensions", Map.of("io.modelcontextprotocol/tasks", Map.of()))
                : Map.of();
        params.put("_meta", Map.of("io.modelcontextprotocol/clientCapabilities", capabilities));
        JsonRpc.JSONRPCRequest listen = new JsonRpc.JSONRPCRequest("2.0",
                "subscriptions/listen", 7, params);
        McpRequestContext context = new McpRequestContext(request, new Response(request),
                McpProtocol.MODERN_VERSION);
        Object[] honoured = new Object[1];
        JsonRpc.JSONRPCResponse response = notifications.interceptor().intercept(listen,
                context, (message, forwarded) -> {
                    Object asked = ((Map<?, ?>) params.get("notifications")).get("taskIds");
                    honoured[0] = asked == null ? null : notifications.subscription().honour()
                            .honour(forwarded, asked);
                    return Mono.just(JsonRpc.JSONRPCResponse.result(7, Map.of()));
                }).block();
        return new Listened(context, honoured[0], response);
    }

    private static McpSchema.SubscriptionFilter filterOf(McpTaskNotifications.TaskStream stream) {
        return McpSchema.SubscriptionFilter.of(Map.of("taskIds", stream.elements));
    }

    private static List<String> ids(Object honoured) {
        List<String> ids = new ArrayList<>();
        for (Object entry : (List<?>) honoured) {
            ids.add(((McpTaskNotifications.AgreedTask) entry).taskId());
        }
        return ids;
    }

    private static ServerChange await(List<ServerChange> changes, Predicate<ServerChange> matches)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            for (ServerChange change : changes) {
                if (matches.test(change)) {
                    return change;
                }
            }
            Thread.sleep(10);
        }
        throw new AssertionError("No matching change was published: " + changes);
    }

    /** The first change published at {@code from} or later that matches. */
    private ServerChange awaitFrom(int from, Predicate<ServerChange> matches)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            for (int index = from; index < published.size(); index++) {
                if (matches.test(published.get(index))) {
                    return published.get(index);
                }
            }
            Thread.sleep(10);
        }
        throw new AssertionError("No matching change was published: " + published);
    }

    private void awaitEnd(String taskId, String owner) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline && !"completed".equals(adapter.getTaskService()
                .get(taskId, owner).orElseThrow().path("status").asString())) {
            Thread.sleep(20);
        }
    }

    private String task(String tool, String owner) {
        return adapter.getTaskService().create("mcp:" + NAMESPACE + "/" + tool, owner,
                JSON.createObjectNode(), JSON::createObjectNode).path("taskId").asString();
    }

    private static String ownerOf(Request request) {
        return AgentIdentityResolver.ownerOf(NAMESPACE, request, Optional.empty());
    }

    private static Request request(String subject, String scope, Date expiry) {
        Request request = new Request(Method.POST, "http://localhost/mcp");
        JWTClaimsSet.Builder claims = new JWTClaimsSet.Builder().issuer("https://idp.example.org")
                .subject(subject).claim("scope", scope);
        if (expiry != null) {
            claims.expirationTime(expiry);
        }
        request.getAttributes().put(OAuth2AuthenticationRestlet.VALIDATED_CLAIMS_ATTRIBUTE,
                claims.build());
        return request;
    }
}
