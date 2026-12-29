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
package io.ikanos.engine.consumes.sql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.ServerSocket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.ikanos.Capability;
import io.ikanos.engine.observability.OtelTestFixtures;
import io.ikanos.engine.observability.TelemetryBootstrap;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.data.SpanData;

/**
 * A REST operation selects its answer from its output with declared responses (#1546), on an
 * in-process HSQLDB database. The rules-engine case: a database function that answers every
 * command with one row, {@code {ok: false, status: 422, errors: [...]}} for a refusal, which the
 * engine reads as a successful SQL call, gives a REST {@code 422} with the errors, without
 * changing the function. Also {@code output == null} as a {@code 404} (#1547), {@code steps:}
 * mode with {@code choice} and {@code end}, {@code ref:} mode, {@code Retry-After} and
 * {@code Location}, a guard that fails, caching, telemetry, and an operation without
 * {@code when}.
 */
class SqlResponseSelectionIntegrationTest {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final ObjectMapper YAML = IkanosMappers.lenientYaml();

    /** The rules engine: one row per command, a refusal included. Never changed by the tests. */
    static final String APPLY_COMMAND = """
            create function apply_command(cmd varchar(40))
              returns table("ok" boolean, "status" integer, "errors" varchar(200) array,
                "result" varchar(100))
              reads sql data
              begin atomic
                if cmd = 'refuse' then
                  return table(select false, 422,
                    array[cast('quantity must be positive' as varchar(200)),
                      cast('unknown sku' as varchar(200))],
                    cast(null as varchar(100)) from (values(0)));
                end if;
                return table(select true, 200, cast(array[] as varchar(200) array),
                  'applied ' || cmd from (values(0)));
              end""";

    private Connection keepAlive;
    private Capability capability;
    private int port;

    @BeforeEach
    void setUp() throws Exception {
        String url = "jdbc:hsqldb:mem:" + UUID.randomUUID();
        keepAlive = DriverManager.getConnection(url, "SA", "");
        try (Statement ddl = keepAlive.createStatement()) {
            ddl.execute(APPLY_COMMAND);
            ddl.execute("create table commands (id varchar(10) primary key, name varchar(40))");
            ddl.execute("insert into commands values ('c1', 'Ship')");
        }
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        capability = new Capability(YAML.readValue(yaml(url, port), IkanosSpec.class));
        capability.start();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (capability != null) {
            capability.stop();
        }
        try (Statement shutdown = keepAlive.createStatement()) {
            shutdown.execute("shutdown");
        }
        keepAlive.close();
    }

    private static String yaml(String url, int port) {
        return """
                ikanos: "%s"
                capability:
                  consumes:
                    - type: sql
                      namespace: rules
                      description: Rules database.
                      discovery: "off"
                      connection:
                        url: "%s"
                        username: SA
                        password: ""
                      procedures:
                        apply-command:
                          description: Applies a command; a refusal is a row too.
                          statement: select * from table(apply_command({{command}}))
                          inputParameters:
                            command: { type: string }
                        get-command:
                          description: One command.
                          statement: >-
                            select id as "id", name as "name" from commands where id = {{id}}
                          inputParameters:
                            id: { type: string }
                        get-state:
                          description: The state of the rules, and where a command lives.
                          statement: >-
                            select cast({{state}} as varchar(20)) as "state",
                            120 as "retryAfter", cast({{href}} as varchar(200)) as "href"
                            from (values(0))
                          inputParameters:
                            state: { type: string }
                            href: { type: string }
                  aggregates:
                    - namespace: commands
                      flows:
                        apply-command:
                          description: Applies a command, through a flow.
                          inputParameters:
                            command: { type: string, description: The command }
                          call: rules.apply-command
                          with:
                            command: "{{command}}"
                          outputParameters:
                            - type: object
                              mapping: $.rows[0]
                        apply-command-raw:
                          description: Applies a command, passing its result through.
                          inputParameters:
                            command: { type: string, description: The command }
                          call: rules.apply-command
                          with:
                            command: "{{command}}"
                        queued:
                          description: A mock that queues.
                          outputParameters:
                            state:
                              type: string
                              value: queued
                  exposes:
                    - type: rest
                      address: localhost
                      port: %d
                      namespace: rules-rest
                      ttlMs: 60000
                      cacheScope: public
                      resources:
                        command:
                          path: /commands/{command}
                          description: Applies a command.
                          operations:
                            apply-command:
                              method: POST
                              call: rules.apply-command
                              inputParameters:
                                command: { in: path, type: string, description: The command }
                              with:
                                command: "{{command}}"
                              outputParameters:
                                - type: object
                                  mapping: $.rows[0]
                              responses:
                                "200":
                                  description: Command applied
                                "422":
                                  description: A rule refused the command
                                  when: "output.ok == false"
                                  outputParameters:
                                    - type: object
                                      properties:
                                        errors:
                                          type: array
                                          mapping: $.rows[0].errors
                        lookup:
                          path: /lookups/{id}
                          description: One command, or 404.
                          operations:
                            get-command:
                              method: GET
                              call: rules.get-command
                              inputParameters:
                                id: { in: path, type: string, description: Command id }
                              with:
                                id: "{{id}}"
                              outputParameters:
                                - type: object
                                  mapping: $.rows[0]
                              responses:
                                "200":
                                  description: The command
                                "404":
                                  description: No such command
                                  when: "output == null"
                        plain-lookup:
                          path: /plain-lookups/{id}
                          description: One command, or null, with documentation responses.
                          operations:
                            get-command:
                              method: GET
                              call: rules.get-command
                              inputParameters:
                                id: { in: path, type: string, description: Command id }
                              with:
                                id: "{{id}}"
                              outputParameters:
                                - type: object
                                  mapping: $.rows[0]
                              responses:
                                "200":
                                  description: The command
                                "404":
                                  description: No such command
                        bad-guard:
                          path: /bad-guards/{id}
                          description: A guard that cannot be evaluated.
                          operations:
                            get-command:
                              method: GET
                              call: rules.get-command
                              inputParameters:
                                id: { in: path, type: string, description: Command id }
                              with:
                                id: "{{id}}"
                              outputParameters:
                                - type: object
                                  mapping: $.rows[0]
                              responses:
                                "422":
                                  description: Never
                                  when: "int(output.name) > 0"
                        step-command:
                          path: /step-commands/{command}
                          description: Applies a command, then reads it, unless refused.
                          operations:
                            apply-command:
                              method: POST
                              inputParameters:
                                command: { in: path, type: string, description: The command }
                              steps:
                                - name: apply
                                  type: call
                                  what: rules.apply-command
                                  with:
                                    command: "{{command}}"
                                - name: check
                                  type: choice
                                  if: "apply.rows[0].ok == false"
                                  then:
                                    type: end
                                - name: lookup
                                  type: call
                                  what: rules.get-command
                                  with:
                                    id: c1
                              mappings:
                                - target: result
                                  value: $.apply.rows[0].result
                                - target: name
                                  value: $.lookup.rows[0].name
                              outputParameters:
                                result: { type: string }
                                name: { type: string }
                              responses:
                                "200":
                                  description: Command applied
                                "422":
                                  description: A rule refused the command
                                  when: "outcome.apply == 'success' && apply.rows[0].ok == false"
                                  outputParameters:
                                    errors: { type: array }
                                  mappings:
                                    - target: errors
                                      value: $.apply.rows[0].errors
                        flow-command:
                          path: /flow-commands/{command}
                          description: Applies a command, through a flow.
                          operations:
                            apply-command:
                              method: POST
                              ref: commands.apply-command
                              responses:
                                "422":
                                  description: A rule refused the command
                                  when: "output.ok == false"
                                  outputParameters:
                                    - type: object
                                      properties:
                                        errors:
                                          type: array
                                          mapping: $.errors
                        raw-step-command:
                          path: /raw-step-commands/{command}
                          description: Applies a command through a step, mapping nothing.
                          operations:
                            apply-command:
                              method: POST
                              inputParameters:
                                command: { in: path, type: string, description: The command }
                              steps:
                                - name: apply
                                  type: call
                                  what: rules.apply-command
                                  with:
                                    command: "{{command}}"
                              responses:
                                "200":
                                  description: Command applied
                                "422":
                                  description: A rule refused the command
                                  when: "outcome.apply == 'success' && apply.rows[0].ok == false"
                                  outputParameters:
                                    errors: { type: array }
                                  mappings:
                                    - target: errors
                                      value: $.apply.rows[0].errors
                        raw-flow-command:
                          path: /raw-flow-commands/{command}
                          description: Applies a command through a flow that passes it through.
                          operations:
                            apply-command:
                              method: POST
                              ref: commands.apply-command-raw
                              outputParameters:
                                - type: object
                                  mapping: $.rows[0]
                              responses:
                                "422":
                                  description: A rule refused the command
                                  when: "output.ok == false"
                                  outputParameters:
                                    - type: object
                                      properties:
                                        errors:
                                          type: array
                                          mapping: $.rows[0].errors
                        queue:
                          path: /queue
                          description: Queues, through a mock flow.
                          operations:
                            queue:
                              method: POST
                              ref: commands.queued
                              responses:
                                "202":
                                  description: Queued
                                  when: "output.state == 'queued'"
                        call-mock:
                          path: /call-mock
                          description: A call no consumed adapter serves, answered by its mock.
                          operations:
                            queue:
                              method: POST
                              call: nowhere.queue
                              outputParameters:
                                - type: object
                                  properties:
                                    state:
                                      type: string
                                      value: queued
                              responses:
                                "202":
                                  description: Queued
                                  when: "output.value.state == 'queued'"
                        steps-mock:
                          path: /steps-mock
                          description: Steps that all skip, answered by the mock outputs.
                          operations:
                            apply:
                              method: POST
                              inputParameters:
                                run: { in: query, type: string, description: Run the step }
                              steps:
                                - name: apply
                                  type: call
                                  what: rules.apply-command
                                  onlyIf: run
                                  with:
                                    command: ship
                              outputParameters:
                                state:
                                  type: string
                                  value: dry-run
                              responses:
                                "202":
                                  description: Nothing ran
                                  when: "output.state == 'dry-run'"
                        mock-create:
                          path: /mock-creates
                          description: A mock that creates.
                          operations:
                            create:
                              method: POST
                              outputParameters:
                                id:
                                  type: string
                                  value: c9
                                href:
                                  type: string
                                  value: /commands/c9
                              responses:
                                "201":
                                  description: Created
                                  headers:
                                    Location:
                                      mapping: $.href
                        state:
                          path: /states/{state}
                          description: Creates a command, unless the rules are reloading.
                          operations:
                            create:
                              method: POST
                              call: rules.get-state
                              inputParameters:
                                state: { in: path, type: string, description: The state }
                                href: { in: query, type: string, description: Where it lives }
                              with:
                                state: "{{state}}"
                                href: "{{href}}"
                              outputParameters:
                                - type: object
                                  mapping: $.rows[0]
                              responses:
                                "201":
                                  description: Created
                                  headers:
                                    Location:
                                      mapping: $.rows[0].href
                                "503":
                                  description: The rules are reloading
                                  when: "output.state == 'reloading'"
                                  headers:
                                    Retry-After:
                                      mapping: $.rows[0].retryAfter
                """.formatted(VersionHelper.getSchemaVersion(), url, port);
    }

    private HttpResponse<String> send(String method, String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .version(HttpClient.Version.HTTP_1_1)
                .method(method, HttpRequest.BodyPublishers.noBody()).build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void aRefusalRowShouldAnswer422WithItsErrorsInCallMode() throws Exception {
        HttpResponse<String> response = send("POST", "/commands/refuse");

        assertEquals(422, response.statusCode(), response.body());
        JsonNode body = JSON.readTree(response.body());
        assertEquals(List.of("quantity must be positive", "unknown sku"),
                List.of(body.get("errors").get(0).asString(), body.get("errors").get(1).asString()),
                response.body());
        assertFalse(body.has("ok"), "the 422 answers its own body: " + response.body());
    }

    @Test
    void anAcceptedRowShouldAnswer200WithTheResultInCallMode() throws Exception {
        HttpResponse<String> response = send("POST", "/commands/ship");

        assertEquals(200, response.statusCode(), response.body());
        JsonNode body = JSON.readTree(response.body());
        assertTrue(body.get("ok").asBoolean(), response.body());
        assertEquals("applied ship", body.get("result").asString(), response.body());
    }

    @Test
    void outputNullShouldAnswer404AndAFoundRow200() throws Exception {
        HttpResponse<String> missing = send("GET", "/lookups/nope");
        assertEquals(404, missing.statusCode(), missing.body());
        assertEquals("null", missing.body().strip());

        HttpResponse<String> found = send("GET", "/lookups/c1");
        assertEquals(200, found.statusCode(), found.body());
        assertEquals("Ship", JSON.readTree(found.body()).get("name").asString(), found.body());
    }

    @Test
    void aSelected404OnAGetShouldNotBeCached() throws Exception {
        HttpResponse<String> found = send("GET", "/lookups/c1");
        assertTrue(found.headers().firstValue("Cache-Control").isPresent(),
                "a successful GET keeps its Cache-Control: " + found.headers().map());

        HttpResponse<String> missing = send("GET", "/lookups/nope");
        assertEquals(404, missing.statusCode(), missing.body());
        assertEquals(Optional.empty(), missing.headers().firstValue("Cache-Control"),
                missing.headers().map().toString());
    }

    @Test
    void anOperationWithoutWhenShouldAnswerAsBefore() throws Exception {
        HttpResponse<String> missing = send("GET", "/plain-lookups/nope");
        assertEquals(200, missing.statusCode(), missing.body());
        assertEquals("null", missing.body().strip());

        HttpResponse<String> found = send("GET", "/plain-lookups/c1");
        assertEquals(200, found.statusCode(), found.body());
        assertEquals("Ship", JSON.readTree(found.body()).get("name").asString(), found.body());
    }

    @Test
    void aWhenThatCannotBeEvaluatedShouldAnswer500WithAReference() throws Exception {
        HttpResponse<String> response = send("GET", "/bad-guards/c1");

        assertEquals(500, response.statusCode(), response.body());
        assertTrue(response.body().startsWith("Failed to select the response (reference: "),
                response.body());
        assertFalse(response.body().contains("Ship"), response.body());
        assertFalse(response.body().contains("int("), response.body());
    }

    @Test
    void stepsModeShouldAnswer422WhenTheChoiceEndsTheRun() throws Exception {
        HttpResponse<String> refused = send("POST", "/step-commands/refuse");

        assertEquals(422, refused.statusCode(), refused.body());
        JsonNode body = JSON.readTree(refused.body());
        assertEquals(2, body.get("errors").size(), refused.body());
        assertEquals("unknown sku", body.get("errors").get(1).asString(), refused.body());
        assertFalse(body.has("name"), refused.body());
    }

    @Test
    void stepsModeShouldAnswer200WithItsMappingsWhenAccepted() throws Exception {
        HttpResponse<String> accepted = send("POST", "/step-commands/ship");

        assertEquals(200, accepted.statusCode(), accepted.body());
        JsonNode body = JSON.readTree(accepted.body());
        assertEquals("applied ship", body.get("result").asString(), accepted.body());
        assertEquals("Ship", body.get("name").asString(), accepted.body());
    }

    @Test
    void refModeShouldSelectFromTheFlowOutput() throws Exception {
        HttpResponse<String> refused = send("POST", "/flow-commands/refuse");
        assertEquals(422, refused.statusCode(), refused.body());
        assertEquals("quantity must be positive",
                JSON.readTree(refused.body()).get("errors").get(0).asString(), refused.body());

        HttpResponse<String> accepted = send("POST", "/flow-commands/ship");
        assertEquals(200, accepted.statusCode(), accepted.body());
        assertEquals("applied ship", JSON.readTree(accepted.body()).get("result").asString(),
                accepted.body());
    }

    @Test
    void aSelectedResponseShouldSetLocation() throws Exception {
        HttpResponse<String> created = send("POST", "/states/ready?href=" + encode("/commands/c1"));

        assertEquals(201, created.statusCode(), created.body());
        assertEquals(Optional.of("/commands/c1"), created.headers().firstValue("Location"));
    }

    @Test
    void aLocationOnTheRequestOriginShouldBeSentAsItsPath() throws Exception {
        HttpResponse<String> created = send("POST", "/states/ready?href="
                + encode("http://localhost:" + port + "/commands/c1?view=full"));

        assertEquals(201, created.statusCode(), created.body());
        assertEquals(Optional.of("/commands/c1?view=full"),
                created.headers().firstValue("Location"));
    }

    @Test
    void aLocationOnAnotherServerShouldNotBeSent() throws Exception {
        for (String href : new String[] {"https://evil.example/commands/c1",
                "//evil.example/commands/c1", "http://localhost:1/commands/c1", "/a\\b"}) {
            HttpResponse<String> created = send("POST", "/states/ready?href=" + encode(href));

            assertEquals(201, created.statusCode(), created.body());
            assertEquals(Optional.empty(), created.headers().firstValue("Location"), href);
        }
    }

    @Test
    void aSelectedResponseShouldSetRetryAfter() throws Exception {
        ZonedDateTime before = ZonedDateTime.now().withNano(0);
        HttpResponse<String> reloading = send("POST", "/states/reloading?href=" + encode("/x"));

        assertEquals(503, reloading.statusCode(), reloading.body());
        String retryAfter = reloading.headers().firstValue("Retry-After").orElseThrow();
        Duration wait = Duration.between(before,
                ZonedDateTime.parse(retryAfter, DateTimeFormatter.RFC_1123_DATE_TIME));
        assertTrue(wait.getSeconds() >= 110 && wait.getSeconds() <= 130, retryAfter);
        assertEquals(Optional.empty(), reloading.headers().firstValue("Location"),
                "only the selected response's headers are sent");
    }

    @Test
    void aSelected422ShouldNotMarkTheServerSpanAsAnError() throws Exception {
        InMemorySpanExporter exporter = InMemorySpanExporter.create();
        TelemetryBootstrap.init(OpenTelemetrySdk.builder()
                .setTracerProvider(OtelTestFixtures.tracerProvider(exporter))
                .setPropagators(OtelTestFixtures.w3cPropagators()).build());
        try {
            HttpResponse<String> response = send("POST", "/commands/refuse");
            assertEquals(422, response.statusCode(), response.body());

            // The span ends as the answer is handed to the connector: wait for it briefly
            Optional<SpanData> found = Optional.empty();
            for (int i = 0; i < 50 && found.isEmpty(); i++) {
                found = exporter.getFinishedSpanItems().stream()
                        .filter(span -> span.getKind() == SpanKind.SERVER).findFirst();
                if (found.isEmpty()) {
                    Thread.sleep(100);
                }
            }
            SpanData server = found.orElseThrow();
            assertNotEquals(StatusCode.ERROR, server.getStatus().getStatusCode());
        } finally {
            TelemetryBootstrap.reset();
        }
    }

    @Test
    void stepsModeWithoutMappingsShouldSelectFromTheStepOutputsAndOutcomes() throws Exception {
        HttpResponse<String> refused = send("POST", "/raw-step-commands/refuse");
        assertEquals(422, refused.statusCode(), refused.body());
        assertEquals("unknown sku",
                JSON.readTree(refused.body()).get("errors").get(1).asString(), refused.body());

        HttpResponse<String> accepted = send("POST", "/raw-step-commands/ship");
        assertEquals(200, accepted.statusCode(), accepted.body());
        assertEquals("applied ship", JSON.readTree(accepted.body()).get("rows").get(0)
                .get("result").asString(), accepted.body());
    }

    @Test
    void refModeThroughAPassThroughFlowShouldSelectFromTheOperationOutput() throws Exception {
        HttpResponse<String> refused = send("POST", "/raw-flow-commands/refuse");
        assertEquals(422, refused.statusCode(), refused.body());
        JsonNode body = JSON.readTree(refused.body());
        assertEquals("quantity must be positive", body.get("errors").get(0).asString(),
                refused.body());
        assertFalse(body.has("ok"), refused.body());

        HttpResponse<String> accepted = send("POST", "/raw-flow-commands/ship");
        assertEquals(200, accepted.statusCode(), accepted.body());
        assertEquals("applied ship", JSON.readTree(accepted.body()).get("result").asString(),
                accepted.body());
    }

    @Test
    void aMockFlowShouldSelectFromItsOutput() throws Exception {
        HttpResponse<String> queued = send("POST", "/queue");

        assertEquals(202, queued.statusCode(), queued.body());
        assertEquals("queued", JSON.readTree(queued.body()).get("state").asString(),
                queued.body());
    }

    @Test
    void theCallModeMockShouldSelectFromItsOutput() throws Exception {
        HttpResponse<String> queued = send("POST", "/call-mock");

        // The mock of an unnamed output answers it under "value", as it does without selection
        assertEquals(202, queued.statusCode(), queued.body());
        assertEquals("queued", JSON.readTree(queued.body()).path("value").path("state")
                .asString(), queued.body());
    }

    @Test
    void stepsThatAllSkipShouldSelectFromTheMockOutput() throws Exception {
        HttpResponse<String> dryRun = send("POST", "/steps-mock");

        assertEquals(202, dryRun.statusCode(), dryRun.body());
        assertEquals("dry-run", JSON.readTree(dryRun.body()).get("state").asString(),
                dryRun.body());
    }

    @Test
    void aMockOperationShouldSetLocationFromAMappingOfItsOutput() throws Exception {
        HttpResponse<String> created = send("POST", "/mock-creates");

        assertEquals(201, created.statusCode(), created.body());
        assertEquals(Optional.of("/commands/c9"), created.headers().firstValue("Location"));
        assertEquals("c9", JSON.readTree(created.body()).get("id").asString(), created.body());
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
