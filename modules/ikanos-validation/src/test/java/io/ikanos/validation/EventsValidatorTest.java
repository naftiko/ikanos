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
package io.ikanos.validation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/** Checks the MCP Events declarations of a capability (#1465). */
class EventsValidatorTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();

    @TempDir
    Path folder;

    /** A capability with every events construct, all valid. */
    static String document() {
        return """
                ikanos: "%s"
                info:
                  title: "Shipyard events"
                  description: "Events"
                capability:
                  binds:
                    - namespace: hooks
                      keys:
                        REGISTRY_HOOK_URL: REGISTRY_HOOK_URL
                        REGISTRY_WEBHOOK_SECRET: REGISTRY_WEBHOOK_SECRET
                  consumes:
                    - type: http
                      namespace: registry
                      baseUri: "https://registry.example/api"
                      resources:
                        ships:
                          path: /ships
                          operations:
                            get-ship:
                              method: GET
                            list-webhooks:
                              method: GET
                            create-webhook:
                              method: POST
                            list-changes:
                              method: GET
                      webhooks:
                        port: 8443
                        path: /registry
                        publicUrl: "{{REGISTRY_HOOK_URL}}"
                        verification:
                          preset: custom
                          header: X-Registry-Signature
                          signedContent: "headers['x-registry-timestamp'] + '.' + body"
                          timestamp: "int(headers['x-registry-timestamp'])"
                          secrets: ["{{hooks.REGISTRY_WEBHOOK_SECRET}}"]
                        register:
                          exists:
                            call: registry.list-webhooks
                            match: "result.items.exists(w, w.url == publicUrl)"
                          call: registry.create-webhook
                      events:
                        ship-status-changed:
                          delivery:
                            type: webhook
                            match: "headers['x-registry-event'] == 'ship.status-changed'"
                          eventId: "$.body.delivery_id"
                          outputParameters:
                            imo: { type: string, mapping: "$.body.imo_number" }
                            newStatus: { type: string, mapping: "$.body.status" }
                        ship-registered:
                          delivery:
                            type: poll
                            call: registry.list-changes
                            intervalMs: 60000
                          eventId: "item.imo + ':' + string(item.version)"
                          outputParameters:
                            imo: { type: string, mapping: "$.item.imo" }
                  aggregates:
                    - title: Voyages
                      namespace: voyages
                      events:
                        ship-departed:
                          description: A ship left its berth
                          outputParameters:
                            imo: { type: string }
                            name: { type: string }
                      flows:
                        record-departure:
                          description: Records a departure
                          on:
                            event: registry.ship-status-changed
                            when: "data.newStatus == 'departed'"
                            key: "data.imo + eventId"
                            with: { imo: "$.data.imo" }
                          inputParameters:
                            imo: { type: string, description: IMO, required: true }
                          steps:
                            - name: publish
                              type: emit
                              event: voyages.ship-departed
                              with: { imo: "{{imo}}" }
                        clear-departure:
                          description: Clears a departure
                          on:
                            event: voyages.ship-departed
                            with: { imo: "$.data.imo" }
                          inputParameters:
                            imo: { type: string, description: IMO, required: true }
                          steps:
                            - name: wait-berth
                              type: await
                              event: voyages.ship-departed
                              match: "event.data.imo == imo"
                              timeoutMs: 60000
                  exposes:
                    - type: mcp
                      namespace: shipyard-events
                      address: localhost
                      port: 3001
                      events:
                        ship-departed:
                          ref: voyages.ship-departed
                          inputParameters:
                            imo: { type: string, description: Only this ship }
                          filter: "!has(args.imo) || data.imo == args.imo"
                        status-changed:
                          source: registry.ship-status-changed
                          when: "data.newStatus != ''"
                          steps:
                            - name: ship
                              type: call
                              what: registry.get-ship
                          outputParameters:
                            status: { type: string }
                """.formatted(IKANOS);
    }

    private static IkanosSpec spec(String yaml) {
        return IkanosMappers.yaml().readValue(yaml, IkanosSpec.class);
    }

    private static List<String> errors(String yaml) {
        return EventsValidator.check(spec(yaml)).errors();
    }

    private static List<String> errorsWith(String from, String to) {
        String yaml = document();
        assertTrue(yaml.contains(from), from);
        return errors(yaml.replace(from, to));
    }

    private static void assertOneError(List<String> errors, String part) {
        assertEquals(1, errors.size(), errors.toString());
        assertTrue(errors.get(0).contains(part), errors.get(0));
    }

    @Test
    void checkShouldAcceptEveryEventsConstruct() {
        EventsValidator.Findings findings = EventsValidator.check(spec(document()));
        assertEquals(List.of(), findings.errors());
        assertEquals(List.of(), findings.warnings());
    }

    @Test
    void validateShouldReportTheDocumentValidAsIkanosValidateReadsIt() throws Exception {
        Path file = java.nio.file.Files.writeString(folder.resolve("events.yml"), document());
        CapabilityValidation.Report report = CapabilityValidation.validate(
                CapabilityValidation.read(file), folder);
        assertTrue(report.isValid(), report.errors().toString());
    }

    @Test
    void validateShouldReportAnEventErrorAsIkanosValidateReadsIt() throws Exception {
        Path file = java.nio.file.Files.writeString(folder.resolve("events.yml"),
                document().replace("data.newStatus == 'departed'", "data.status == 'departed'"));
        CapabilityValidation.Report report = CapabilityValidation.validate(
                CapabilityValidation.read(file), folder);
        assertFalse(report.isValid());
        assertTrue(report.errors().get(0).message().startsWith("Invalid event: The on.when"),
                report.errors().toString());
    }

    @Test
    void checkShouldRefuseAMisspelledPayloadFieldInATrigger() {
        assertOneError(errorsWith("data.newStatus == 'departed'", "data.newStatuss == 'departed'"),
                "newStatuss");
    }

    @Test
    void checkShouldRefuseATriggerOnAnUnknownEvent() {
        assertOneError(errorsWith("event: registry.ship-status-changed",
                "event: registry.ship-sunk"), "registry.ship-sunk");
    }

    @Test
    void checkShouldRefuseAnEmitOfAConsumedSource() {
        assertOneError(errorsWith("event: voyages.ship-departed\n              with: { imo",
                "event: registry.ship-status-changed\n              with: { imo"),
                "only contracts are emitted");
    }

    @Test
    void checkShouldRefuseAnEmitThatSetsAFieldTheContractDoesNotHave() {
        assertOneError(errorsWith("with: { imo: \"{{imo}}\" }",
                "with: { imo: \"{{imo}}\", flag: \"{{imo}}\" }"),
                "sets 'flag', which is not a field of contract 'voyages.ship-departed'");
    }

    @Test
    void checkShouldRefuseAnEmitThatLeavesOutARequiredField() {
        assertOneError(errorsWith("name: { type: string }",
                "name: { type: string, required: true }"),
                "does not set 'name', a required field of contract 'voyages.ship-departed'");
    }

    @Test
    void checkShouldAcceptAnEmitThatLeavesOutAnOptionalField() {
        assertTrue(errors(document()).isEmpty());
    }

    @Test
    void checkShouldRefuseAnAwaitOnAnUnknownEvent() {
        assertOneError(errorsWith("event: voyages.ship-departed\n              match",
                "event: voyages.ship-sailed\n              match"), "voyages.ship-sailed");
    }

    @Test
    void checkShouldWarnAboutANameTheAwaitMatchCannotRead() {
        EventsValidator.Findings findings = EventsValidator.check(spec(document()
                .replace("event.data.imo == imo", "event.data.imo == vessel")));
        assertEquals(List.of(), findings.errors());
        assertEquals(1, findings.warnings().size());
        assertTrue(findings.warnings().get(0).contains("'vessel'"), findings.warnings().get(0));
    }

    @Test
    void checkShouldRefuseAnAwaitMatchOverAnUnknownFieldOfTheEvent() {
        assertOneError(errorsWith("event.data.imo == imo", "event.data.berth == imo"), "berth");
    }

    @Test
    void checkShouldRefuseAStepNamedEventInAFlowThatAwaits() {
        assertOneError(errorsWith("- name: wait-berth", "- name: event"), "reserved");
    }

    @Test
    void checkShouldRefuseAnInputNamedEventInAFlowThatAwaits() {
        String yaml = document().replace(
                "imo: { type: string, description: IMO, required: true }\n"
                        + "          steps:\n            - name: wait-berth",
                "event: { type: string, description: IMO }\n"
                        + "          steps:\n            - name: wait-berth");
        // The trigger binds imo, no longer an input: two errors, the reserved name among them
        List<String> errors = errors(yaml);
        assertEquals(2, errors.size(), errors.toString());
        assertTrue(errors.stream().anyMatch(error -> error.contains("is named 'event'")),
                errors.toString());
    }

    @Test
    void checkShouldAcceptAStepNamedEventInAFlowThatDoesNotAwait() {
        assertEquals(List.of(), errorsWith("- name: publish", "- name: event"));
    }

    @Test
    void checkShouldRefuseADirectRouteStepNamedAfterAnEnvelopeRoot() {
        assertOneError(errorsWith("- name: ship", "- name: data"), "reserved");
    }

    @Test
    void checkShouldRefuseADirectRouteStepThatIsNotACallOrAScript() {
        assertOneError(errorsWith("- name: ship\n              type: call\n"
                + "              what: registry.get-ship",
                "- name: ship\n              type: end"), "call and script steps only");
    }

    @Test
    void checkShouldRefuseAFilterOverAnUndeclaredArgument() {
        assertOneError(errorsWith("data.imo == args.imo", "data.imo == args.flag"), "flag");
    }

    @Test
    void checkShouldRefuseAFilterOverAnArgumentWhenTheEventDeclaresNone() {
        assertOneError(errorsWith("""
                          inputParameters:
                            imo: { type: string, description: Only this ship }
                          filter: "!has(args.imo) || data.imo == args.imo"
                """, """
                          filter: "!has(args.imo) || data.imo == args.imo"
                """), "imo");
    }

    @Test
    void checkShouldRefuseAnEmitStepInTheStepsOfAnMcpTool() {
        assertOneError(errorsWith("""
                      events:
                        ship-departed:
                          ref: voyages.ship-departed
                """, """
                      tools:
                        publish:
                          description: Publishes a departure
                          steps:
                            - name: publish
                              type: emit
                              event: voyages.ship-departed
                      events:
                        ship-departed:
                          ref: voyages.ship-departed
                """), "Step 'publish' of MCP tool 'publish' is an emit step, which runs only in a"
                        + " flow of an aggregate");
    }

    @Test
    void checkShouldRefuseAnAwaitStepNestedInTheStepsOfAnMcpTool() {
        assertOneError(errorsWith("""
                      events:
                        ship-departed:
                          ref: voyages.ship-departed
                """, """
                      tools:
                        wait-all:
                          description: Waits for each ship
                          steps:
                            - name: each
                              type: forEach
                              items: "[1, 2]"
                              do:
                                name: wait-one
                                type: await
                                event: voyages.ship-departed
                                match: "event.data.imo == 'x'"
                                timeoutMs: 1000
                      events:
                        ship-departed:
                          ref: voyages.ship-departed
                """), "Step 'wait-one' of MCP tool 'wait-all' is an await step");
    }

    @Test
    void checkShouldRefuseATriggerWithThatBindsNoInput() {
        List<String> errors = errorsWith("""
                            key: "data.imo + eventId"
                            with: { imo: "$.data.imo" }
                """, """
                            key: "data.imo + eventId"
                            with: { imo: "$.data.imo", imoo: "$.data.imo" }
                """);
        assertOneError(errors, "binds 'imoo', which is not an input of the flow");
    }

    @Test
    void checkShouldRefuseARequiredInputTheTriggerDoesNotBind() {
        List<String> errors = errorsWith("""
                            key: "data.imo + eventId"
                            with: { imo: "$.data.imo" }
                """, """
                            key: "data.imo + eventId"
                """);
        assertOneError(errors, "The required input 'imo' of flow 'voyages.record-departure' is not"
                + " bound by on.with");
    }

    @Test
    void checkShouldAcceptARequiredInputWithADefaultTheTriggerDoesNotBind() {
        String yaml = document().replace("""
                            key: "data.imo + eventId"
                            with: { imo: "$.data.imo" }
                          inputParameters:
                            imo: { type: string, description: IMO, required: true }
                """, """
                            key: "data.imo + eventId"
                          inputParameters:
                            imo: { type: string, description: IMO, required: true, default: none }
                """);
        assertTrue(yaml.contains("default: none"));
        assertEquals(List.of(), errors(yaml));
    }

    @Test
    void checkShouldRefuseARefToAConsumedSource() {
        assertOneError(errorsWith("ref: voyages.ship-departed", "ref: registry.ship-registered"),
                "not an event contract");
    }

    @Test
    void checkShouldRefuseASourceThatIsAContract() {
        assertOneError(errorsWith("source: registry.ship-status-changed",
                "source: voyages.ship-departed"), "not an event source");
    }

    @Test
    void checkShouldRefuseAWebhookDeliveryWithoutWebhooks() {
        String yaml = document();
        int start = yaml.indexOf("      webhooks:\n");
        int end = yaml.indexOf("      events:\n        ship-status-changed");
        assertOneError(errors(yaml.substring(0, start) + yaml.substring(end)),
                "declares no webhooks");
    }

    @Test
    void checkShouldRefuseAnMcpDeliveryOnAnHttpAdapter() {
        String yaml = document();
        String poll = "type: poll\n            call: registry.list-changes\n"
                + "            intervalMs: 60000";
        String eventId = "item.imo + ':' + string(item.version)";
        assertTrue(yaml.contains(poll) && yaml.contains(eventId));
        // An upstream MCP event names no item: its eventId reads the upstream envelope
        assertOneError(errors(yaml.replace(poll, "type: mcp\n            event: ship.registered")
                .replace(eventId, "eventId + ':' + name")), "not an mcp adapter");
    }

    @Test
    void checkShouldReadTheEventIdOfAnMcpSourceOverTheUpstreamEnvelope() {
        String yaml = document().replace("type: poll\n            call: registry.list-changes\n"
                + "            intervalMs: 60000", "type: mcp\n            event: ship.registered");
        assertTrue(errors(yaml).stream().anyMatch(e -> e.contains("eventId")
                && e.contains("item")), errors(yaml).toString());
    }

    @Test
    void checkShouldRefuseAPollOfAnotherAdaptersOperation() {
        assertOneError(errorsWith("call: registry.list-changes", "call: other.list-changes"),
                "of consumed adapter 'registry' itself");
    }

    @Test
    void checkShouldRefuseAPollOfAnUnknownOperation() {
        assertOneError(errorsWith("call: registry.list-changes", "call: registry.list-all"),
                "no operation 'list-all'");
    }

    @Test
    void checkShouldRefuseASignedContentThatReadsTheBodyAsJson() {
        assertOneError(errorsWith("headers['x-registry-timestamp'] + '.' + body",
                "headers['x-registry-timestamp'] + '.' + body.id"), "signedContent");
    }

    @Test
    void checkShouldRefuseAVerificationTimestampThatIsNotANumber() {
        assertOneError(errorsWith("int(headers['x-registry-timestamp'])",
                "headers['x-registry-timestamp']"), "not a number");
    }

    @Test
    void checkShouldRefuseAnEventIdThatIsNotAKey() {
        assertOneError(errorsWith("item.imo + ':' + string(item.version)", "item.imo == 'x'"),
                "eventId");
    }

    @Test
    void checkShouldRefuseARegisterMatchOverAnUnknownName() {
        assertOneError(errorsWith("w.url == publicUrl", "w.url == endpoint"), "endpoint");
    }

    /** A stream source of the registry, appended to its events. */
    private static final String STREAM = """
                        ship-moved:
                          delivery:
                            type: stream
                            protocol: sse
                            call: registry.list-changes
                            match: "event == 'ship.moved'"
                          eventId: "$.id"
                          key: "data.imo"
                          outputParameters:
                            imo: { type: string, mapping: "$.data.imo" }
                """;

    /** The document with the stream source, and {@code record-departure} started by it. */
    private static String withStream(String stream) {
        return document().replace("""
                  aggregates:
                """, stream + """
                  aggregates:
                """);
    }

    @Test
    void checkShouldAcceptAStreamSourceWithAKeyAndAnOrderedTrigger() {
        String yaml = withStream(STREAM).replace("""
                            event: registry.ship-status-changed
                            when: "data.newStatus == 'departed'"
                            key: "data.imo + eventId"
                """, """
                            event: registry.ship-moved
                            ordered: key
                """);
        EventsValidator.Findings findings = EventsValidator.check(spec(yaml));
        assertEquals(List.of(), findings.errors());
        assertEquals(List.of(), EventsValidator.notRunYet(spec(yaml)).stream()
                .filter(place -> place.contains("ordered")).toList());
    }

    @Test
    void checkShouldRefuseAStreamMatchOverAnUnknownName() {
        assertOneError(errors(withStream(STREAM.replace("event == 'ship.moved'",
                "kind == 'ship.moved'"))), "The match of event source 'registry.ship-moved'");
    }

    @Test
    void checkShouldRefuseAKeyThatIsNotAKey() {
        assertOneError(errors(withStream(STREAM.replace("key: \"data.imo\"",
                "key: \"id == ''\""))), "The key of event source 'registry.ship-moved'");
    }

    @Test
    void checkShouldRefuseASubscribeOnAnSseStream() {
        assertOneError(errors(withStream(STREAM.replace("""
                            match: "event == 'ship.moved'"
                """, """
                            match: "event == 'ship.moved'"
                            subscribe: "{}"
                """))), "only a websocket stream sends");
    }

    @Test
    void findUnboundVariablesShouldRefuseASubscribeVariableNothingGives() {
        String yaml = withStream(STREAM.replace("protocol: sse", "protocol: websocket")
                .replace("""
                            match: "event == 'ship.moved'"
                """, """
                            with: { channel: positions }
                            subscribe: '{"channel": "{{channel}}", "after": "{{cursor}}",
                              "token": "{{REGISTRY_TOKEN}}", "tenant": "{{TENANT}}"}'
                """));
        Map<String, Object> bindings = Map.of("REGISTRY_HOOK_URL", "https://hooks.example/r",
                "hooks", Map.of("REGISTRY_WEBHOOK_SECRET", "whsec_x"),
                "REGISTRY_TOKEN", "t0ken");
        List<String> errors = EventsValidator.findUnboundVariables(spec(yaml), bindings);
        assertOneError(errors, "The subscribe of event source 'registry.ship-moved' uses TENANT,");
    }

    @Test
    void checkShouldRefuseAStreamOfAnotherAdaptersOperation() {
        assertOneError(errors(withStream(STREAM.replace("call: registry.list-changes",
                "call: other.list-changes"))), "The stream call of event source");
    }

    @Test
    void checkShouldRefuseAWebSocketStreamOnAnAdapterWithATunnel() {
        String yaml = withStream(STREAM.replace("protocol: sse", "protocol: websocket")
                .replace("match: \"event == 'ship.moved'\"", "match: \"data.kind == 'moved'\""))
                .replace("""
                      baseUri: "https://registry.example/api"
                """, """
                      baseUri: "https://registry.example/api"
                      tunnel:
                        type: ziti
                        service: registry
                        identity: "{{ZITI_IDENTITY}}"
                """);
        List<String> errors = errors(yaml);
        assertTrue(errors.stream().anyMatch(error -> error.contains("declares a tunnel")),
                errors.toString());
    }

    @Test
    void checkShouldRefuseAStreamOnAnMcpAdapter() {
        String yaml = document().replace("""
                  aggregates:
                """, """
                    - type: mcp
                      namespace: upstream
                      endpoint: "https://upstream.example/mcp"
                      events:
                        moved:
                          delivery:
                            type: stream
                            protocol: sse
                            call: upstream.watch
                          eventId: "$.id"
                  aggregates:
                """);
        List<String> errors = errors(yaml);
        assertTrue(errors.stream().anyMatch(error -> error.contains("is a mcp adapter")),
                errors.toString());
    }

    @Test
    void checkShouldRefuseAnOrderedTriggerOnASourceWithoutKey() {
        assertOneError(errorsWith("""
                            when: "data.newStatus == 'departed'"
                """, """
                            when: "data.newStatus == 'departed'"
                            ordered: key
                """), "declares no key");
    }

    @Test
    void checkShouldRefuseAnOrderedTriggerOnAContract() {
        List<String> errors = errorsWith("""
                            event: voyages.ship-departed
                            with: { imo: "$.data.imo" }
                """, """
                            event: voyages.ship-departed
                            ordered: key
                            with: { imo: "$.data.imo" }
                """);
        // The flow awaits too, which an ordered flow may not
        assertEquals(2, errors.size(), errors.toString());
        assertTrue(errors.get(0).contains("is an aggregate contract"), errors.toString());
        assertTrue(errors.get(1).contains("would hold its lane"), errors.toString());
    }

    @Test
    void checkShouldRefuseATriggerOrderedByPartitionOnASourceWithoutPartitions() {
        String yaml = withStream(STREAM).replace("""
                            event: registry.ship-status-changed
                            when: "data.newStatus == 'departed'"
                            key: "data.imo + eventId"
                """, """
                            event: registry.ship-moved
                            ordered: partition
                """);
        assertOneError(errors(yaml), "has no partitions");
    }

    @Test
    void declaredShouldNameEveryPlaceThatUsesEvents() {
        List<String> places = EventsValidator.declared(spec(document()));
        assertEquals(List.of(
                "the webhooks of consumed adapter 'registry'",
                "the events of consumed adapter 'registry'",
                "the events of aggregate 'voyages'",
                "the trigger (on) of flow 'voyages.record-departure'",
                "step 'publish' (emit) of flow 'voyages.record-departure'",
                "the trigger (on) of flow 'voyages.clear-departure'",
                "step 'wait-berth' (await) of flow 'voyages.clear-departure'",
                "the events of MCP adapter 'shipyard-events'"), places);
    }

    @Test
    void notRunYetShouldNameOnlyWhatTheEngineDoesNotRun() {
        assertEquals(List.of(), EventsValidator.notRunYet(spec(document())),
                "await steps run");
        List<String> places = EventsValidator.notRunYet(spec(withLine("timeoutMs: 60000",
                "lookbackMs: 1000")));
        assertEquals(List.of("the lookbackMs of step 'wait-berth' (await) of flow"
                + " 'voyages.clear-departure'"), places);
    }

    @Test
    void checkShouldRefuseAnAwaitWhereItCannotWait() {
        assertOneError(errorsWith("match: \"event.data.imo == imo\"",
                "match: \"event.data.imo == imo || imo == ''\""), "no top-level ==");
        assertOneError(errorsWith("match: \"event.data.imo == imo\"",
                "match: \"event.data.imo == event.data.name\""), "no top-level ==");
        assertOneError(errors(withLine("timeoutMs: 60000", "onTimeout: retry")),
                "onTimeout 'retry'");
    }

    @Test
    void checkShouldAcceptAnAwaitWithItsEqualityAmongConditions() {
        assertEquals(List.of(), errorsWith("match: \"event.data.imo == imo\"",
                "match: \"(event.data.name != '') && (imo == event.data.imo)\""));
        assertEquals(List.of(), errors(withLine("timeoutMs: 60000", "onTimeout: continue")));
    }

    @Test
    void checkShouldRefuseAFlowThatCallsAFlowThatAwaits() {
        assertOneError(errorsWith("""
                          steps:
                            - name: publish
                              type: emit
                """, """
                          steps:
                            - name: clear
                              type: call
                              what: voyages.clear-departure
                              with: { imo: "{{imo}}" }
                            - name: publish
                              type: emit
                """), "calls flow 'voyages.clear-departure', whose step 'wait-berth' awaits");
    }

    /** The document with {@code line} added after the line holding {@code after}, aligned. */
    private static String withLine(String after, String line) {
        String yaml = document();
        int at = yaml.indexOf(after);
        assertTrue(at >= 0, after);
        int start = yaml.lastIndexOf('\n', at) + 1;
        int end = yaml.indexOf('\n', at);
        return yaml.substring(0, end) + "\n" + " ".repeat(at - start) + line
                + yaml.substring(end);
    }

    @Test
    void checkShouldRefuseAStepThatAsksTheCallerInAFlowEventsStart() {
        assertOneError(errorsWith("""
                          steps:
                            - name: publish
                              type: emit
                """, """
                          steps:
                            - name: confirm
                              type: elicit
                              message: Record it?
                              fields:
                                ok: { type: boolean, description: Whether to record it }
                            - name: publish
                              type: emit
                """), "asks the caller");
    }

    @Test
    void checkShouldRefuseAStepThatAsksTheCallerInAFlowATriggeredFlowCalls() {
        String yaml = document().replace("""
                          steps:
                            - name: publish
                              type: emit
                """, """
                          steps:
                            - name: ask
                              type: call
                              what: voyages.confirm
                            - name: publish
                              type: emit
                """).replace("""
                      flows:
                """, """
                      flows:
                        confirm:
                          description: Asks to confirm
                          steps:
                            - name: confirm
                              type: elicit
                              message: Record it?
                              fields:
                                ok: { type: boolean, description: Whether to record it }
                """);
        assertOneError(errors(yaml), "elicit step 'confirm' of flow 'voyages.confirm'");
    }

    @Test
    void findUnboundVariablesShouldAcceptVariablesTheBindingsGive() {
        Map<String, Object> bindings = Map.of("REGISTRY_HOOK_URL", "https://hooks.example/r",
                "hooks", Map.of("REGISTRY_WEBHOOK_SECRET", "whsec_x"));
        assertEquals(List.of(), EventsValidator.findUnboundVariables(spec(document()), bindings));
    }

    @Test
    void findUnboundVariablesShouldRefuseAVariableNoBindingGives() {
        List<String> errors = EventsValidator.findUnboundVariables(spec(document()),
                Map.of("REGISTRY_HOOK_URL", "https://hooks.example/r"));
        assertOneError(errors, "verification secret 1 uses hooks.REGISTRY_WEBHOOK_SECRET");
        assertFalse(errors.get(0).contains("whsec"));
    }

    @Test
    void findUnboundVariablesShouldRefuseAWholeBindNamespace() {
        String yaml = document().replace("[\"{{hooks.REGISTRY_WEBHOOK_SECRET}}\"]",
                "[\"{{hooks}}\"]");
        Map<String, Object> bindings = Map.of("REGISTRY_HOOK_URL", "https://hooks.example/r",
                "hooks", Map.of("REGISTRY_WEBHOOK_SECRET", "whsec_x"));
        List<String> errors = EventsValidator.findUnboundVariables(spec(yaml), bindings);
        assertOneError(errors, "verification secret 1 uses hooks, a whole bind namespace");
        assertFalse(errors.get(0).contains("whsec"));
    }

    @Test
    void checkShouldTolerateEventsOfAnImportedAggregateOrAdapter() {
        // ikanos validate reads the document without resolving its imports: the events of an
        // imported namespace are not visible, and the engine checks them once resolved
        String yaml = document()
                .replace("""
                          aggregates:
                        """, """
                          aggregates:
                            - import: fleet
                              from: ./fleet.aggregates.yml
                        """)
                .replace("""
                          consumes:
                        """, """
                          consumes:
                            - import: harbour
                              from: ./harbour.consumes.yml
                        """)
                .replace("ref: voyages.ship-departed", "ref: fleet.ship-departed")
                .replace("source: registry.ship-status-changed", "source: harbour.berthed")
                .replace("event: voyages.ship-departed\n                              match",
                        "event: fleet.ship-departed\n                              match")
                .replace("event: voyages.ship-departed\n                              with",
                        "event: fleet.ship-departed\n                              with");
        assertTrue(yaml.contains("import: fleet") && yaml.contains("import: harbour"), yaml);
        assertEquals(List.of(), errors(yaml));
        // A namespace that is neither declared nor imported is still refused
        assertOneError(errors(yaml.replace("ref: fleet.ship-departed",
                "ref: armada.ship-departed")), "'armada.ship-departed'");
        // An imported adapter gives no contract, and an imported aggregate no source
        assertOneError(errors(yaml.replace("ref: fleet.ship-departed",
                "ref: harbour.berthed")), "not an event contract of an aggregate");
        assertOneError(errors(yaml.replace("source: harbour.berthed",
                "source: fleet.ship-departed")), "not an event source of a consumed adapter");
    }

    @Test
    void validateShouldThrowNamingEachError() {
        IkanosSpec spec = spec(document().replace("data.imo == args.imo", "data.x == args.imo"));
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> EventsValidator.validate(spec));
        assertTrue(error.getMessage().contains("The filter of MCP event 'ship-departed'"),
                error.getMessage());
    }
}
