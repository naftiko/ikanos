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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.restlet.Application;
import org.restlet.Component;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.data.Protocol;
import org.restlet.data.Reference;
import org.restlet.data.Status;
import org.restlet.routing.Router;

import com.nimbusds.jwt.JWTClaimsSet;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.OAuth2AuthenticationRestlet;
import io.ikanos.engine.exposes.ServerAdapter;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * REST input requests (E3c): an operation that reaches an {@code elicit} step answers
 * {@code 202} with MCP's {@code inputRequests} and a {@code Location}, and a {@code POST} of the
 * answers there completes it, replayed under {@code none}, journal-backed in {@code memory} and
 * {@code local} so a write before the question is made once.
 */
public class RestInputRequestIntegrationTest {

    private static final String ANSWER =
            "{\"inputResponses\":{\"steps/confirm\":{\"action\":\"accept\","
                    + "\"content\":{\"confirmed\":true}}}}";
    private static final String DECLINE =
            "{\"inputResponses\":{\"steps/confirm\":{\"action\":\"decline\"}}}";
    /** A test key shared by both processes of the restart test, made here, not written out. */
    private static final String SEALING_KEY = Base64.getEncoder().encodeToString(new byte[16]);

    private final ObjectMapper json = IkanosMappers.json();
    private final AtomicInteger bookings = new AtomicInteger();
    private final java.util.List<String> callers =
            java.util.Collections.synchronizedList(new java.util.ArrayList<>());

    @TempDir
    Path directory;

    private Component upstream;
    private int port;

    @BeforeEach
    void startUpstream() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        upstream = new Component();
        upstream.getServers().add(Protocol.HTTP, port);
        upstream.getDefaultHost().attach(new Application() {
            @Override
            public Restlet createInboundRoot() {
                Router router = new Router(getContext());
                router.attach("/slots", new Restlet() {
                    @Override
                    public void handle(Request request, Response response) {
                        int n = bookings.incrementAndGet();
                        response.setStatus(Status.SUCCESS_OK);
                        response.setEntity("{\"slotId\":\"slot-" + n + "\"}",
                                MediaType.APPLICATION_JSON);
                    }
                });
                router.attach("/departures", new Restlet() {
                    @Override
                    public void handle(Request request, Response response) {
                        callers.add(request.getHeaders().getFirstValue("X-Caller", true));
                        response.setStatus(Status.SUCCESS_OK);
                        response.setEntity("{}", MediaType.APPLICATION_JSON);
                    }
                });
                return router;
            }
        });
        upstream.start();
    }

    @AfterEach
    void stopUpstream() throws Exception {
        upstream.stop();
    }

    private String capability(String control, String extraResource) {
        return """
                ikanos: "%s"
                info:
                  title: "Departure clearance"
                  description: "REST input requests"
                capability:
                  consumes:
                  - type: http
                    namespace: port
                    baseUri: "http://localhost:%d"
                    resources:
                      slots:
                        path: /slots
                        operations:
                          book-slot:
                            method: POST
                      departures:
                        path: /departures
                        operations:
                          log-departure:
                            method: POST
                            inputParameters:
                              X-Caller:
                                in: header
                                value: "{{auth.claims.sub}}"
                  aggregates:
                  - namespace: departure
                    flows:
                      confirm-departure:
                        description: Ask the duty officer to confirm a departure.
                        steps:
                          - name: confirm
                            type: elicit
                            message: Confirm the departure?
                            fields:
                              confirmed:
                                type: boolean
                                description: Whether the departure is confirmed
                        mappings:
                        - target: confirmed
                          value: $.confirm.confirmed
                        outputParameters:
                          confirmed:
                            type: boolean
                      book-then-confirm:
                        description: Book a slot, then ask to keep it.
                        steps:
                          - name: book-slot
                            type: call
                            what: port.book-slot
                          - name: confirm
                            type: elicit
                            message: Keep the booked slot?
                            fields:
                              confirmed:
                                type: boolean
                                description: Whether the slot is kept
                        mappings:
                        - target: confirmed
                          value: $.confirm.confirmed
                        outputParameters:
                          confirmed:
                            type: boolean
                      confirm-then-log:
                        description: Ask to confirm a departure, then log it for the caller.
                        steps:
                          - name: confirm
                            type: elicit
                            message: Confirm the departure?
                            fields:
                              confirmed:
                                type: boolean
                                description: Whether the departure is confirmed
                          - name: log
                            type: call
                            what: port.log-departure
                        mappings:
                        - target: confirmed
                          value: $.confirm.confirmed
                        outputParameters:
                          confirmed:
                            type: boolean
                      book-through-a-call:
                        description: Book and ask through the flow that does, as its call.
                        call: departure.book-then-confirm
                      confirm-twice:
                        description: Ask to confirm a departure, then to confirm it again.
                        steps:
                          - name: first
                            type: elicit
                            message: Confirm the departure?
                            fields:
                              confirmed:
                                type: boolean
                                description: Whether the departure is confirmed
                          - name: second
                            type: elicit
                            message: Confirm it again?
                            fields:
                              confirmed:
                                type: boolean
                                description: Whether the departure is confirmed again
                        mappings:
                        - target: confirmed
                          value: $.second.confirmed
                        outputParameters:
                          confirmed:
                            type: boolean
                      book-then-keep:
                        description: Book a slot, then ask to keep it, under its own key.
                        steps:
                          - name: book-slot
                            type: call
                            what: port.book-slot
                          - name: confirm
                            type: elicit
                            requestKey: keep_slot
                            message: Keep the booked slot?
                            fields:
                              confirmed:
                                type: boolean
                                description: Whether the slot is kept
                        mappings:
                        - target: confirmed
                          value: $.confirm.confirmed
                        outputParameters:
                          confirmed:
                            type: boolean
                      confirm-through-a-call:
                        description: Ask through the flow that asks.
                        steps:
                          - name: ask
                            type: call
                            what: departure.confirm-departure
                  exposes:
                  - type: rest
                    address: localhost
                    port: 0
                    namespace: departures
                    resources:
                      confirm:
                        path: /confirm
                        operations:
                          confirm:
                            method: POST
                            ref: departure.confirm-departure
                      book:
                        path: /book
                        operations:
                          book:
                            method: POST
                            ref: departure.book-then-confirm
                      called:
                        path: /called
                        operations:
                          called:
                            method: POST
                            ref: departure.book-through-a-call
                      twice:
                        path: /twice
                        operations:
                          twice:
                            method: POST
                            ref: departure.confirm-twice
                      keyed:
                        path: /keyed
                        operations:
                          keyed:
                            method: POST
                            ref: departure.book-then-keep
                      nested:
                        path: /nested
                        operations:
                          nested:
                            method: POST
                            ref: departure.confirm-through-a-call
                %s
                  - type: control
                    address: localhost
                    port: 0
                %s
                """.formatted(VersionHelper.getSchemaVersion(), port, extraResource, control);
    }

    private static final String NONE = "";

    private static final String MEMORY = "    durability:\n      mode: memory\n";

    private String local() {
        String path = directory.resolve("durable").toString().replace('\\', '/');
        return "    durability:\n      mode: local\n      store:\n        path: \"" + path
                + "\"\n      sealingKey: \"" + SEALING_KEY + "\"\n";
    }

    private Capability load(String control) throws Exception {
        return loadYaml(capability(control, ""));
    }

    private static Capability loadYaml(String yaml) throws Exception {
        return new Capability(IkanosMappers.yaml().readValue(yaml, IkanosSpec.class));
    }

    private static RestServerAdapter rest(Capability capability, String namespace) {
        for (ServerAdapter adapter : capability.getServerAdapters()) {
            if (adapter instanceof RestServerAdapter rest
                    && namespace.equals(rest.getRestServerSpec().getNamespace())) {
                return rest;
            }
        }
        throw new IllegalStateException("No REST adapter " + namespace);
    }

    /** The answer to the only question of {@code asked}, under the key it was asked with. */
    private String answer(Response asked, String action) throws Exception {
        String key = body(asked).path("inputRequests").propertyNames().iterator().next();
        return "{\"inputResponses\":{\"" + key + "\":{\"action\":\"" + action
                + "\",\"content\":{\"confirmed\":true}}}}";
    }

    private static RestServerAdapter rest(Capability capability) {
        for (ServerAdapter adapter : capability.getServerAdapters()) {
            if (adapter instanceof RestServerAdapter rest) {
                return rest;
            }
        }
        throw new IllegalStateException("No REST adapter");
    }

    private static Response send(RestServerAdapter adapter, Method method, String path,
            String body) {
        Request request = new Request(method, new Reference("http://localhost" + path));
        request.getResourceRef().setBaseRef("http://localhost");
        if (body != null) {
            request.setEntity(body, MediaType.APPLICATION_JSON);
        }
        Response response = new Response(request);
        adapter.getRouter().handle(request, response);
        return response;
    }

    /**
     * Sends a request as {@link OAuth2AuthenticationRestlet} hands it on once it validated
     * {@code token}, whose claims name {@code subject}.
     */
    private static Response sendAs(RestServerAdapter adapter, Method method, String path,
            String body, String subject, String token) {
        Request request = new Request(method, new Reference("http://localhost" + path));
        request.getResourceRef().setBaseRef("http://localhost");
        if (body != null) {
            request.setEntity(body, MediaType.APPLICATION_JSON);
        }
        request.getAttributes().put(OAuth2AuthenticationRestlet.VALIDATED_CLAIMS_ATTRIBUTE,
                new JWTClaimsSet.Builder().issuer("https://as.example").subject(subject)
                        .build());
        request.getAttributes().put(OAuth2AuthenticationRestlet.VALIDATED_TOKEN_ATTRIBUTE, token);
        Response response = new Response(request);
        adapter.getRouter().handle(request, response);
        return response;
    }

    private JsonNode body(Response response) throws Exception {
        return json.readTree(response.getEntity().getText());
    }

    @Test
    void anOperationThatAsksShouldAnswer202WithItsQuestionsAndALocation() throws Exception {
        Response asked = send(rest(load(NONE)), Method.POST, "/confirm", null);

        assertEquals(Status.SUCCESS_ACCEPTED, asked.getStatus());
        assertTrue(asked.getLocationRef().getPath().startsWith(RestInputRequests.PREFIX),
                String.valueOf(asked.getLocationRef()));
        JsonNode body = body(asked);
        assertEquals("input_required", body.path("status").asString());
        assertEquals("Confirm the departure?", body.path("inputRequests").path("steps/confirm")
                .path("params").path("message").asString());
    }

    @Test
    void postingTheAnswerShouldCompleteTheOperationUnderNone() throws Exception {
        RestServerAdapter adapter = rest(load(NONE));
        Response asked = send(adapter, Method.POST, "/confirm", null);

        Response done = send(adapter, Method.POST, asked.getLocationRef().getPath(), ANSWER);

        assertEquals(Status.SUCCESS_OK, done.getStatus());
        assertTrue(body(done).path("confirmed").asBoolean(), String.valueOf(body(done)));
    }

    private static final String KEYED_ANSWER =
            "{\"inputResponses\":{\"keep_slot\":{\"action\":\"accept\","
                    + "\"content\":{\"confirmed\":true}}}}";

    @Test
    void postingTheAnswerUnderTheRequestKeyShouldCompleteTheOperationUnderNone()
            throws Exception {
        RestServerAdapter adapter = rest(load(NONE));
        Response asked = send(adapter, Method.POST, "/keyed", null);
        assertEquals(java.util.List.of("keep_slot"),
                body(asked).path("inputRequests").propertyNames().stream().toList());

        Response done = send(adapter, Method.POST, asked.getLocationRef().getPath(),
                KEYED_ANSWER);

        assertEquals(Status.SUCCESS_OK, done.getStatus());
        assertTrue(body(done).path("confirmed").asBoolean(), String.valueOf(body(done)));
    }

    @Test
    void postingTheAnswerUnderTheRequestKeyShouldCompleteTheOperationInADurableMode()
            throws Exception {
        RestServerAdapter adapter = rest(load(MEMORY));
        Response asked = send(adapter, Method.POST, "/keyed", null);
        assertEquals(java.util.List.of("keep_slot"),
                body(asked).path("inputRequests").propertyNames().stream().toList());

        Response done = send(adapter, Method.POST, asked.getLocationRef().getPath(),
                KEYED_ANSWER);

        assertEquals(Status.SUCCESS_OK, done.getStatus());
        assertTrue(body(done).path("confirmed").asBoolean(), String.valueOf(body(done)));
        assertEquals(1, bookings.get(), "The slot booked before the question is booked once");
    }

    @Test
    void aDeclinedAnswerShouldAnswer409() throws Exception {
        RestServerAdapter adapter = rest(load(NONE));
        Response asked = send(adapter, Method.POST, "/confirm", null);

        Response declined = send(adapter, Method.POST, asked.getLocationRef().getPath(),
                DECLINE);

        assertEquals(Status.CLIENT_ERROR_CONFLICT, declined.getStatus());
    }

    @Test
    void underNoneTheHandleShouldOnlyTakeAnswers() throws Exception {
        RestServerAdapter adapter = rest(load(NONE));
        String location = send(adapter, Method.POST, "/confirm", null).getLocationRef().getPath();

        assertEquals(Status.CLIENT_ERROR_METHOD_NOT_ALLOWED,
                send(adapter, Method.GET, location, null).getStatus());
        assertEquals(Status.CLIENT_ERROR_GONE,
                send(adapter, Method.POST, RestInputRequests.PREFIX + "tampered", ANSWER)
                        .getStatus());
    }

    @Test
    void aWriteBeforeTheQuestionShouldBeMadeOnceInADurableMode() throws Exception {
        RestServerAdapter adapter = rest(load(MEMORY));
        Response asked = send(adapter, Method.POST, "/book", null);
        assertEquals(Status.SUCCESS_ACCEPTED, asked.getStatus());
        String location = asked.getLocationRef().getPath();

        assertEquals(Status.SUCCESS_ACCEPTED, send(adapter, Method.GET, location, null)
                .getStatus(), "GET replays the open questions");

        Response done = send(adapter, Method.POST, location, ANSWER);
        assertEquals(Status.SUCCESS_OK, done.getStatus());
        assertTrue(body(done).path("confirmed").asBoolean());
        assertEquals(1, bookings.get(), "The slot booked before the question is booked once");

        Response again = send(adapter, Method.GET, location, null);
        assertEquals(Status.SUCCESS_OK, again.getStatus(), "GET returns the recorded response");
        assertEquals(1, bookings.get());
    }

    @Test
    void getOnAnEarlierRoundsLocationShouldReturnALocationThatAnswersTheCurrentRound()
            throws Exception {
        RestServerAdapter adapter = rest(load(MEMORY));
        Response first = send(adapter, Method.POST, "/twice", null);
        String firstLocation = first.getLocationRef().getPath();
        Response second = send(adapter, Method.POST, firstLocation, answer(first, "accept"));
        assertEquals(Status.SUCCESS_ACCEPTED, second.getStatus());

        // The client lost the second response and recovers it from the first Location.
        Response recovered = send(adapter, Method.GET, firstLocation, null);

        assertEquals(Status.SUCCESS_ACCEPTED, recovered.getStatus());
        assertEquals("Confirm it again?", body(recovered).path("inputRequests")
                .path("steps/second").path("params").path("message").asString(),
                String.valueOf(body(recovered)));
        String location = recovered.getLocationRef().getPath();
        assertNotEquals(firstLocation, location, "The first round's handle answers nothing now");
        Response done = send(adapter, Method.POST, location, answer(recovered, "accept"));
        assertEquals(Status.SUCCESS_OK, done.getStatus());
        assertTrue(body(done).path("confirmed").asBoolean(), String.valueOf(body(done)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "memory"})
    void independentQuestionsShouldBeAskedTogetherAndAnsweredInPart(String mode)
            throws Exception {
        // #1308: the two elicit steps of confirm-twice read nothing of each other, so the first
        // 202 asks both; answering one asks again for the other only, then the operation ends.
        RestServerAdapter adapter = rest(load("none".equals(mode) ? NONE : MEMORY));
        Response asked = send(adapter, Method.POST, "/twice", null);
        assertEquals(java.util.List.of("steps/first", "steps/second"),
                body(asked).path("inputRequests").propertyNames().stream().toList());

        Response rest = send(adapter, Method.POST, asked.getLocationRef().getPath(),
                "{\"inputResponses\":{\"steps/first\":{\"action\":\"accept\","
                        + "\"content\":{\"confirmed\":true}}}}");
        assertEquals(Status.SUCCESS_ACCEPTED, rest.getStatus());
        assertEquals(java.util.List.of("steps/second"),
                body(rest).path("inputRequests").propertyNames().stream().toList());

        // An answer without its field is asked again under the same key.
        Response again = send(adapter, Method.POST, rest.getLocationRef().getPath(),
                "{\"inputResponses\":{\"steps/second\":{\"action\":\"accept\","
                        + "\"content\":{}}}}");
        assertEquals(Status.SUCCESS_ACCEPTED, again.getStatus());
        assertEquals(java.util.List.of("steps/second"),
                body(again).path("inputRequests").propertyNames().stream().toList());

        Response done = send(adapter, Method.POST, again.getLocationRef().getPath(),
                answer(again, "accept"));
        assertEquals(Status.SUCCESS_OK, done.getStatus());
        assertTrue(body(done).path("confirmed").asBoolean(), String.valueOf(body(done)));
    }

    @Test
    void anAnswerShouldCompleteTheOperationAfterARestart() throws Exception {
        Capability before = load(local());
        String location;
        try {
            location = send(rest(before), Method.POST, "/book", null).getLocationRef().getPath();
        } finally {
            before.getDurability().close();
        }

        Capability after = load(local());
        try {
            Response done = send(rest(after), Method.POST, location, ANSWER);

            assertEquals(Status.SUCCESS_OK, done.getStatus());
            assertEquals(1, bookings.get(), "The booking is restored from the journal");
        } finally {
            after.getDurability().close();
        }
    }

    @Test
    void aCancelledOperationShouldNoLongerTakeAnswers() throws Exception {
        RestServerAdapter adapter = rest(load(MEMORY));
        String location = send(adapter, Method.POST, "/book", null).getLocationRef().getPath();

        assertEquals(Status.SUCCESS_NO_CONTENT,
                send(adapter, Method.DELETE, location, null).getStatus());
        assertEquals(Status.CLIENT_ERROR_GONE,
                send(adapter, Method.POST, location, ANSWER).getStatus());
    }

    @Test
    void aResourceUnderTheReservedPrefixShouldFailToLoad() {
        String yaml = capability(NONE, """
                      reserved:
                        path: /_ikanos/mine
                        operations:
                          mine:
                            method: GET
                            ref: departure.confirm-departure
                """);

        assertThrows(Exception.class, () -> new Capability(
                IkanosMappers.yaml().readValue(yaml, IkanosSpec.class)));
    }

    @Test
    void aFlowWhoseCallAsksShouldAskAndBookOnceInADurableMode() throws Exception {
        RestServerAdapter adapter = rest(load(MEMORY));
        Response asked = send(adapter, Method.POST, "/called", null);
        assertEquals(Status.SUCCESS_ACCEPTED, asked.getStatus(), String.valueOf(asked
                .getEntityAsText()));

        Response done = send(adapter, Method.POST, asked.getLocationRef().getPath(),
                answer(asked, "accept"));

        assertEquals(Status.SUCCESS_OK, done.getStatus());
        assertEquals(1, bookings.get(), "The slot booked before the question is booked once");
    }

    @Test
    void aFlowWhoseCallAsksShouldAskUnderNone() throws Exception {
        Response asked = send(rest(load(NONE)), Method.POST, "/called", null);

        assertEquals(Status.SUCCESS_ACCEPTED, asked.getStatus(), String.valueOf(asked
                .getEntityAsText()));
    }

    @Test
    void aQuestionDeclinedInACalledFlowShouldAnswer409() throws Exception {
        RestServerAdapter adapter = rest(load(NONE));
        Response asked = send(adapter, Method.POST, "/nested", null);
        assertEquals(Status.SUCCESS_ACCEPTED, asked.getStatus());

        Response declined = send(adapter, Method.POST, asked.getLocationRef().getPath(),
                answer(asked, "decline"));

        assertEquals(Status.CLIENT_ERROR_CONFLICT, declined.getStatus());
    }

    @Test
    void theLocationShouldKeepTheAdaptersMountPath() throws Exception {
        String yaml = capability(MEMORY, "").replace("    namespace: departures\n",
                "    namespace: departures\n    path: /api\n");
        RestServerAdapter adapter = rest(loadYaml(yaml));

        Response asked = send(adapter, Method.POST, "/confirm", null);

        String location = asked.getLocationRef().getPath();
        assertTrue(location.startsWith("/api" + RestInputRequests.PREFIX), location);
        assertEquals(Status.SUCCESS_OK, send(adapter, Method.POST,
                location.substring("/api".length()), ANSWER).getStatus());
    }

    @Test
    void aHandleShouldOnlyBeAnsweredByTheAdapterThatIssuedIt() throws Exception {
        for (String control : new String[] {NONE, MEMORY}) {
            String yaml = capability(control, "").replace("  - type: control\n", """
                      - type: rest
                        address: localhost
                        port: 0
                        namespace: others
                        resources:
                          confirm:
                            path: /confirm
                            operations:
                              confirm:
                                method: POST
                                ref: departure.book-then-confirm
                      - type: control
                    """);
            Capability capability = loadYaml(yaml);
            String location = send(rest(capability, "departures"), Method.POST, "/confirm", null)
                    .getLocationRef().getPath();

            Response other = send(rest(capability, "others"), Method.POST, location, ANSWER);

            assertEquals(Status.CLIENT_ERROR_GONE, other.getStatus(), control);
            assertEquals(0, bookings.get(), "The other adapter's work never runs");
            assertEquals(Status.SUCCESS_OK, send(rest(capability, "departures"), Method.POST,
                    location, ANSWER).getStatus(), control);
        }
    }

    @Test
    void aHandleShouldBeAnsweredByTheSameSubjectWithARefreshedTokenOnly() throws Exception {
        for (String control : new String[] {NONE, MEMORY}) {
            RestServerAdapter adapter = rest(load(control));
            Response asked = sendAs(adapter, Method.POST, "/confirm", null, "alice", "token-1");
            assertEquals(Status.SUCCESS_ACCEPTED, asked.getStatus(), control);
            String location = asked.getLocationRef().getPath();

            assertEquals(Status.CLIENT_ERROR_GONE, sendAs(adapter, Method.POST, location, ANSWER,
                    "bob", "token-3").getStatus(), "Another caller's credential: " + control);
            assertEquals(Status.CLIENT_ERROR_GONE,
                    send(adapter, Method.POST, location, ANSWER).getStatus(),
                    "No credential: " + control);
            Response done = sendAs(adapter, Method.POST, location, ANSWER, "alice", "token-2");
            assertEquals(Status.SUCCESS_OK, done.getStatus(),
                    "The same subject, its token refreshed: " + control);
        }
    }

    private static final String LOGGED = """
                  logged:
                    path: /logged
                    operations:
                      logged:
                        method: POST
                        ref: departure.confirm-then-log
            """;

    @Test
    void anAnswerShouldReadTheCallerClaimsOfTheRequestThatAnswered() throws Exception {
        // #998 after #958: the answer replays the operation from saved parameters, which must not
        // carry the caller root as a plain map; it is rebuilt from the answer's validated token
        for (String control : new String[] {NONE, MEMORY}) {
            callers.clear();
            RestServerAdapter adapter = rest(loadYaml(capability(control, LOGGED)));
            Response asked = sendAs(adapter, Method.POST, "/logged", null, "alice", "token-1");
            assertEquals(Status.SUCCESS_ACCEPTED, asked.getStatus(), control);

            Response done = sendAs(adapter, Method.POST, asked.getLocationRef().getPath(),
                    answer(asked, "accept"), "alice", "token-2");

            assertEquals(Status.SUCCESS_OK, done.getStatus(),
                    control + ": " + done.getEntity().getText());
            assertEquals(java.util.List.of("alice"), callers, control);
        }
    }

    /** A GET operation that asks, declared cacheable by any cache for a minute. */
    private static final String CACHED = """
                  cached:
                    path: /cached
                    operations:
                      cached:
                        method: GET
                        ttlMs: 60000
                        cacheScope: public
                        ref: departure.confirm-departure
            """;

    /** The {@code Cache-Control} directives of {@code response}, and its {@code Vary}. */
    private static String caching(Response response) {
        return response.getCacheDirectives().stream()
                .map(directive -> directive.getValue() == null ? directive.getName()
                        : directive.getName() + "=" + directive.getValue())
                .collect(Collectors.joining(", "))
                + " | Vary: " + response.getDimensions();
    }

    private static final String NO_STORE = "no-store | Vary: []";

    @Test
    void anAnswerThatAsksOrCompletesWithAnswersShouldNeverBeStoredUnderNone() throws Exception {
        RestServerAdapter adapter = rest(loadYaml(capability(NONE, CACHED)));
        Response asked = send(adapter, Method.GET, "/cached", null);
        assertEquals(Status.SUCCESS_ACCEPTED, asked.getStatus());
        assertEquals(NO_STORE, caching(asked),
                "A public cache would hand this caller's handle to another caller");

        Response done = send(adapter, Method.POST, asked.getLocationRef().getPath(), ANSWER);
        assertEquals(Status.SUCCESS_OK, done.getStatus());
        assertEquals(NO_STORE, caching(done),
                "The answer depends on what this caller answered, which the URL does not carry");
    }

    @Test
    void anAnswerThatAsksOrCompletesWithAnswersShouldNeverBeStoredInADurableMode()
            throws Exception {
        RestServerAdapter adapter = rest(loadYaml(capability(MEMORY, CACHED)));
        Response asked = send(adapter, Method.GET, "/cached", null);
        assertEquals(Status.SUCCESS_ACCEPTED, asked.getStatus());
        assertEquals(NO_STORE, caching(asked));
        String location = asked.getLocationRef().getPath();

        Response replayed = send(adapter, Method.GET, location, null);
        assertEquals(Status.SUCCESS_ACCEPTED, replayed.getStatus());
        assertEquals(NO_STORE, caching(replayed));

        Response done = send(adapter, Method.POST, location, ANSWER);
        assertEquals(Status.SUCCESS_OK, done.getStatus());
        assertEquals(NO_STORE, caching(done));

        Response recorded = send(adapter, Method.GET, location, null);
        assertEquals(Status.SUCCESS_OK, recorded.getStatus());
        assertEquals(NO_STORE, caching(recorded));
    }

    /** An operation that asks, with a body parameter the handle carries under none. */
    private static final String NOTES = """
                  notes:
                    path: /notes
                    operations:
                      note:
                        method: POST
                        inputParameters:
                          - name: note
                            in: body
                            type: string
                        ref: departure.confirm-departure
            """;

    private static Response note(RestServerAdapter adapter, int length) {
        return send(adapter, Method.POST, "/notes",
                "{\"note\":\"" + "n".repeat(length) + "\"}");
    }

    @Test
    void underNoneTheLargestHandleShouldStayUnderTheListenersLimit() throws Exception {
        RestServerAdapter adapter = rest(loadYaml(capability(NONE, NOTES)));
        assertEquals(Status.SUCCESS_ACCEPTED, note(adapter, 1).getStatus());
        assertEquals(Status.CLIENT_ERROR_REQUEST_ENTITY_TOO_LARGE,
                note(adapter, RestInputRequests.MAX_HANDLE).getStatus());
        // The longest note whose handle still fits.
        int low = 1;
        int high = RestInputRequests.MAX_HANDLE;
        while (high - low > 1) {
            int mid = (low + high) / 2;
            if (note(adapter, mid).getStatus().equals(Status.SUCCESS_ACCEPTED)) {
                low = mid;
            } else {
                high = mid;
            }
        }
        String location = note(adapter, low).getLocationRef().getPath();
        String handle = location.substring(RestInputRequests.PREFIX.length());
        assertTrue(handle.length() <= RestInputRequests.MAX_HANDLE,
                String.valueOf(handle.length()));
        assertEquals(Status.CLIENT_ERROR_REQUEST_ENTITY_TOO_LARGE,
                note(adapter, low + 1).getStatus(), "One more character no longer fits");

        // Through the listener, with a header the size of a bearer token.
        int listenerPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            listenerPort = socket.getLocalPort();
        }
        RestServerAdapter listener = rest(loadYaml(capability(NONE, NOTES).replace(
                "    port: 0\n    namespace: departures",
                "    port: " + listenerPort + "\n    namespace: departures")));
        listener.start();
        try {
            HttpClient client = HttpClient.newHttpClient();
            HttpResponse<String> asked = client.send(HttpRequest.newBuilder(
                    URI.create("http://localhost:" + listenerPort + "/notes"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            "{\"note\":\"" + "n".repeat(low) + "\"}"))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(202, asked.statusCode(), asked.body());
            String answerLocation = asked.headers().firstValue("Location").orElseThrow();
            HttpResponse<String> answered = client.send(HttpRequest.newBuilder(
                    URI.create(answerLocation))
                    .header("Content-Type", "application/json")
                    .header("X-Token-Sized", "t".repeat(1500))
                    .POST(HttpRequest.BodyPublishers.ofString(ANSWER))
                    .build(), HttpResponse.BodyHandlers.ofString());
            // A URI segment variable overflowed the listener thread's stack on such a handle: 404.
            assertEquals(200, answered.statusCode(), answered.body());
        } finally {
            listener.stop();
        }
    }

    @Test
    void anAnswerBodyThatCannotBeReadShouldAnswer400NamingTheProblem() throws Exception {
        for (String control : new String[] {NONE, MEMORY}) {
            RestServerAdapter adapter = rest(load(control));
            String location = send(adapter, Method.POST, "/confirm", null).getLocationRef()
                    .getPath();

            Response truncated = send(adapter, Method.POST, location,
                    ANSWER.substring(0, ANSWER.length() - 3));
            assertEquals(Status.CLIENT_ERROR_BAD_REQUEST, truncated.getStatus(), control);
            assertTrue(body(truncated).path("error").asString().contains("not valid JSON"),
                    String.valueOf(body(truncated)));
            Response unwrapped = send(adapter, Method.POST, location,
                    "{\"steps/confirm\":{\"action\":\"accept\"}}");
            assertEquals(Status.CLIENT_ERROR_BAD_REQUEST, unwrapped.getStatus(), control);
            assertTrue(body(unwrapped).path("error").asString().contains("inputResponses"),
                    String.valueOf(body(unwrapped)));
            assertEquals(Status.CLIENT_ERROR_BAD_REQUEST,
                    send(adapter, Method.POST, location, "[]").getStatus(), control);

            assertEquals(Status.SUCCESS_OK,
                    send(adapter, Method.POST, location, ANSWER).getStatus(),
                    "The handle still takes a readable answer: " + control);
        }
    }
    /** An operation that asks, then selects its declared response from the flow's output. */
    private static final String REFUSABLE = """
                      refusable:
                        path: /refusable
                        operations:
                          refusable:
                            method: POST
                            ref: departure.confirm-departure
                            responses:
                              "409":
                                description: The officer did not confirm
                                when: "output.confirmed == false"
                                outputParameters:
                                  - type: object
                                    properties:
                                      refused:
                                        type: boolean
                                        mapping: $.confirmed
                """;

    private static final String REFUSE =
            "{\"inputResponses\":{\"steps/confirm\":{\"action\":\"accept\","
                    + "\"content\":{\"confirmed\":false}}}}";

    @Test
    void aRoundShouldKeepTheSelectedStatusAndBody() throws Exception {
        for (String control : new String[] {NONE, MEMORY}) {
            RestServerAdapter adapter = rest(loadYaml(capability(control, REFUSABLE)));

            Response asked = send(adapter, Method.POST, "/refusable", null);
            assertEquals(Status.SUCCESS_ACCEPTED, asked.getStatus(), control);
            Response refused = send(adapter, Method.POST, asked.getLocationRef().getPath(),
                    REFUSE);
            assertEquals(409, refused.getStatus().getCode(), control);
            assertEquals("false", body(refused).path("refused").toString(), control);

            Response askedAgain = send(adapter, Method.POST, "/refusable", null);
            Response confirmed = send(adapter, Method.POST,
                    askedAgain.getLocationRef().getPath(), ANSWER);
            assertEquals(Status.SUCCESS_OK, confirmed.getStatus(), control);
            assertTrue(body(confirmed).path("confirmed").asBoolean(), control);
        }
    }
}
