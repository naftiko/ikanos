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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.exposes.mcp.McpServerToolSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * The schedules callers create at run time, as a capability declares them: a
 * {@code schedulable} flow, the MCP tool that creates schedules on it and the adapter's
 * {@code schedules}; what the load refuses, and the two tools it generates.
 */
class SchedulableValidatorTest {

    private static final String DOCUMENT = """
            ikanos: "%s"
            info:
              title: Sales
              description: Checks quotes later
            capability:
              consumes:
                - type: http
                  namespace: quotes
                  baseUri: "https://quotes.shipyard.example/api"
                  resources:
                    quotes:
                      path: /quotes/{{quoteId}}
                      operations:
                        get-quote:
                          method: GET
                        get-quote-as-caller:
                          method: GET
                          inputParameters:
                            X-On-Behalf-Of: { in: header, value: "{{auth.claims.sub}}" }
              aggregates:
                - title: Sales
                  namespace: sales
                  flows:
                    check-quote-reply:
                      description: Checks whether a quote was answered
                      schedulable:
                        forms: [at, cron]
                        minIntervalMs: 3600000
                        maxPerPrincipal: 20
                        maxLifetimeMs: 7776000000
                        with: { owner: "$.data.principal.subject" }
                      inputParameters:
                        quoteId: { type: string, description: The quote, required: true }
                        owner: { type: string, description: "Who asked, not auth.claims" }
                      steps:
                        - name: quote
                          type: call
                          what: quotes.get-quote
                          with: { quoteId: "{{quoteId}}" }
                    quote-as-caller:
                      description: Reads a quote on behalf of the caller
                      inputParameters:
                        quoteId: { type: string, description: The quote, required: true }
                      call: quotes.get-quote-as-caller
                      with: { quoteId: "{{quoteId}}" }
              exposes:
                - type: mcp
                  namespace: sales-agent
                  address: localhost
                  port: 3001
                  authentication:
                    type: oauth2
                    authorizationServerUri: "https://idp.shipyard.example"
                    resource: "https://sales.shipyard.example/mcp"
                  hints: { readOnly: true }
                  tools:
                    schedule-quote-check:
                      description: Check a quote's reply later, once or on a schedule.
                      schedule: sales.check-quote-reply
                  schedules:
                    list: list-schedules
                    cancel: cancel-schedule
                - type: control
                  address: localhost
                  port: 9090
                  durability:
                    mode: local
                    sealingKey: "{{SEALING_KEY}}"
            """.formatted(VersionHelper.getSchemaVersion());

    /** The authentication of the MCP adapter in {@link #DOCUMENT}. */
    private static final String AUTHENTICATION = """
                  authentication:
                    type: oauth2
                    authorizationServerUri: "https://idp.shipyard.example"
                    resource: "https://sales.shipyard.example/mcp"
            """;

    private static IkanosSpec spec(String... replacements) {
        String yaml = DOCUMENT;
        for (int i = 0; i < replacements.length; i += 2) {
            assertTrue(yaml.contains(replacements[i]), replacements[i]);
            yaml = yaml.replace(replacements[i], replacements[i + 1]);
        }
        return IkanosMappers.yaml().readValue(yaml, IkanosSpec.class);
    }

    private static List<String> errors(String... replacements) {
        return EventsValidator.check(spec(replacements)).errors();
    }

    private static void assertOneError(String part, String... replacements) {
        List<String> errors = errors(replacements);
        assertEquals(1, errors.size(), errors.toString());
        assertTrue(errors.get(0).contains(part), errors.get(0));
    }

    @Test
    void checkShouldAcceptASchedulableFlowWithItsToolAndSchedules() {
        EventsValidator.Findings findings = EventsValidator.check(spec());

        assertEquals(List.of(), findings.errors());
        assertEquals(List.of(), findings.warnings());
    }

    @Test
    void checkShouldAcceptTheDocumentOnceItsToolsAreGenerated() {
        IkanosSpec spec = spec();
        SchedulableValidator.expand(spec);

        assertEquals(List.of(), EventsValidator.check(spec).errors());
    }

    // ── Durability ──

    @Test
    void checkShouldRefuseASchedulableFlowUnderMemory() {
        assertOneError("durability mode 'memory' does not keep across a restart",
                "mode: local", "mode: memory");
    }

    @Test
    void checkShouldRefuseASchedulableFlowWithoutDurability() {
        assertOneError("durability mode 'none'", """
                      durability:
                        mode: local
                        sealingKey: "{{SEALING_KEY}}"
                """, "");
    }

    @Test
    void checkShouldRefuseASchedulableFlowWithoutASealingKey() {
        assertOneError("durability.sealingKey, which is not declared",
                "        sealingKey: \"{{SEALING_KEY}}\"\n", "");
    }

    // ── The flow ──

    @Test
    void checkShouldRefuseASchedulableFlowWithATriggerOfItsOwn() {
        List<String> errors = errors("          schedulable:\n", """
                          on:
                            schedule:
                              everyMs: 3600000
                          schedulable:
                """);

        assertTrue(errors.stream().anyMatch(error -> error.contains(
                "declares both 'schedulable' and 'on'")), errors.toString());
    }

    @Test
    void checkShouldRefuseAMissingBound() {
        assertOneError("is schedulable without 'maxPerPrincipal'",
                "            maxPerPrincipal: 20\n", "");
    }

    @Test
    void checkShouldRefuseABoundOutOfRange() {
        assertOneError("schedulable.maxPerPrincipal of flow 'sales.check-quote-reply' is 0",
                "maxPerPrincipal: 20", "maxPerPrincipal: 0");
        assertOneError("schedulable.minIntervalMs of flow 'sales.check-quote-reply' is 1000",
                "minIntervalMs: 3600000", "minIntervalMs: 1000");
    }

    @Test
    void checkShouldRefuseAnEmptyListOfForms() {
        assertOneError("lists no form", "forms: [at, cron]", "forms: []");
    }

    @Test
    void checkShouldRefuseABindingOfSomethingThatIsNoInput() {
        assertOneError("binds 'tenant', which is not an input of the flow",
                "with: { owner: \"$.data.principal.subject\" }",
                "with: { tenant: \"$.data.principal.clientId\" }");
    }

    @Test
    void checkShouldRefuseAnInputNamedAsTheScheduleArgument() {
        assertOneError("has an input named 'schedule'",
                "            owner: { type: string, description: \"Who asked, not auth.claims\" }",
                "            owner: { type: string, description: Who asked }\n"
                        + "            schedule: { type: string, description: When }");
    }

    @Test
    void checkShouldRefuseAFlowThatTakesAFile() {
        assertOneError("takes a file ('scan')",
                "            owner: { type: string, description: \"Who asked, not auth.claims\" }",
                "            owner: { type: string, description: Who asked }\n"
                        + "            scan: { type: file, description: A scan }");
    }

    @Test
    void checkShouldWarnOfALifetimeShorterThanTheInterval() {
        EventsValidator.Findings findings = EventsValidator.check(spec(
                "maxLifetimeMs: 7776000000", "maxLifetimeMs: 600000"));

        assertEquals(List.of(), findings.errors());
        assertEquals(1, findings.warnings().size(), findings.warnings().toString());
        assertTrue(findings.warnings().get(0).contains("runs once at most"));
    }

    // ── The identity of a scheduled run ──

    @Test
    void checkShouldRefuseAFlowThatReadsTheCallersTokenInATemplate() {
        assertOneError("flow 'sales.check-quote-reply' reads the caller's token (auth.claims)",
                "with: { quoteId: \"{{quoteId}}\" }\n        quote-as-caller",
                "with: { quoteId: \"{{quoteId}}\", user: \"{{auth.claims.sub}}\" }\n"
                        + "        quote-as-caller");
    }

    @Test
    void checkShouldRefuseAFlowThatReadsTheCallersTokenInAGuard() {
        assertOneError("flow 'sales.check-quote-reply' reads the caller's token",
                "              what: quotes.get-quote\n",
                "              what: quotes.get-quote\n"
                        + "              onlyIf: \"auth.claims.role == 'sales'\"\n");
    }

    @Test
    void checkShouldRefuseAFlowThatCallsAnOperationReadingTheCallersToken() {
        assertOneError("consumed operation 'quotes.get-quote-as-caller' reads the caller's token",
                "              what: quotes.get-quote\n",
                "              what: quotes.get-quote-as-caller\n");
    }

    @Test
    void checkShouldRefuseAFlowThatReachesTheCallersTokenThroughAnotherFlow() {
        assertOneError("consumed operation 'quotes.get-quote-as-caller' reads the caller's token",
                "              what: quotes.get-quote\n",
                "              what: sales.quote-as-caller\n");
    }

    @Test
    void checkShouldRefuseAFlowWhoseAdapterSendsTheCallersIdentityOnEveryCall() {
        assertOneError("consumed operation 'quotes.get-quote' reads the caller's token", """
                      baseUri: "https://quotes.shipyard.example/api"
                """, """
                      baseUri: "https://quotes.shipyard.example/api"
                      inputParameters:
                        X-User: { in: header, value: "{{auth.claims.sub}}" }
                """);
    }

    @Test
    void checkShouldNotTakeAnotherOperationsReadForTheOneCalled() {
        // get-quote-as-caller reads the caller, but the schedulable flow calls get-quote
        assertEquals(List.of(), errors());
    }

    @Test
    void readsShouldLeaveProseAndOtherNamesAlone() {
        assertFalse(SchedulableValidator.reads(IkanosMappers.json().readTree(
                "{\"description\":\"reads auth.claims.sub\",\"value\":\"{{oauth.claims.sub}}\","
                        + "\"path\":\"$.auth.claims\"}")));
        assertTrue(SchedulableValidator.reads(IkanosMappers.json().readTree(
                "{\"steps\":[{\"with\":{\"user\":\"{{ auth.claims.sub }}\"}}]}")));
        assertTrue(SchedulableValidator.reads(IkanosMappers.json().readTree(
                "{\"body\":{\"$onlyIf\":\"auth.claims.tenant\"}}")));
    }

    @Test
    void checkShouldRefuseASchedulableFlowThatAsksTheCaller() {
        List<String> errors = errors("""
                            - name: quote
                              type: call
                              what: quotes.get-quote
                              with: { quoteId: "{{quoteId}}" }
                        quote-as-caller:
                """, """
                            - name: confirm
                              type: elicit
                              message: Really?
                              fields:
                                ok: { type: boolean, description: Whether to go on }
                        quote-as-caller:
                """);

        assertTrue(errors.stream().anyMatch(error -> error.contains(
                "a scheduled run has no caller, but it reaches elicit step 'confirm'")),
                errors.toString());
    }

    // ── The tools ──

    @Test
    void checkShouldRefuseAToolThatSchedulesAnUnknownFlow() {
        assertOneError("schedules 'sales.nothing', which is not an aggregate flow",
                "schedule: sales.check-quote-reply", "schedule: sales.nothing");
    }

    @Test
    void checkShouldRefuseAToolThatSchedulesAFlowThatDoesNotAllowIt() {
        assertOneError("does not declare 'schedulable'",
                "schedule: sales.check-quote-reply", "schedule: sales.quote-as-caller");
    }

    @Test
    void checkShouldRefuseAScheduleToolThatAlsoRunsSomething() {
        assertOneError("declares 'schedule' beside what defines an execution",
                "          schedule: sales.check-quote-reply\n",
                "          schedule: sales.check-quote-reply\n"
                        + "          ref: sales.quote-as-caller\n");
    }

    @Test
    void checkShouldRefuseAScheduleToolOnAnAdapterWithoutSchedules() {
        assertOneError("declares no 'schedules'", """
                      schedules:
                        list: list-schedules
                        cancel: cancel-schedule
                """, "");
    }

    @Test
    void checkShouldRefuseTheSameNameForListAndCancel() {
        assertOneError("give list and cancel the same name 'list-schedules'",
                "cancel: cancel-schedule", "cancel: list-schedules");
    }

    @Test
    void checkShouldRefuseAGeneratedToolNamedAsADeclaredOne() {
        assertOneError("name the tool 'schedule-quote-check', which 'tools' already declares",
                "cancel: cancel-schedule", "cancel: schedule-quote-check");
    }

    @Test
    void checkShouldRefuseSchedulesOnAnAdapterWhoseToolsCreateNone() {
        List<String> errors = errors("          schedule: sales.check-quote-reply\n",
                "          ref: sales.quote-as-caller\n");

        assertTrue(errors.stream().anyMatch(error -> error.contains(
                "declares 'schedules', but none of its tools creates one")), errors.toString());
    }

    @Test
    void checkShouldRefuseAnAdminScopeWithoutOAuth2() {
        assertOneError("schedules.adminScope of the mcp adapter 'sales-agent' needs"
                + " 'authentication: oauth2'", "cancel: cancel-schedule",
                "cancel: cancel-schedule\n        adminScope: \"schedules:admin\"",
                AUTHENTICATION, "");
    }

    @Test
    void checkShouldWarnOfAnAdapterWhoseCallersShareTheirSchedules() {
        EventsValidator.Findings findings = EventsValidator.check(spec(AUTHENTICATION, ""));

        assertEquals(List.of(), findings.errors());
        assertEquals(1, findings.warnings().size(), findings.warnings().toString());
        assertTrue(findings.warnings().get(0).contains("its authentication names no caller"));
    }

    @Test
    void checkShouldNotWarnOfAnAdapterBehindAGatewayThatNamesTheCaller() {
        EventsValidator.Findings findings = EventsValidator.check(spec(AUTHENTICATION,
                "      trust:\n        mode: forwarded\n"));

        assertEquals(List.of(), findings.warnings());
    }

    @Test
    void checkShouldRefuseALifetimeOverTenYears() {
        assertOneError("schedulable.maxLifetimeMs of flow 'sales.check-quote-reply' is"
                + " 9223372036854775807", "maxLifetimeMs: 7776000000",
                "maxLifetimeMs: 9223372036854775807");
    }

    // ── The generated tools ──

    @Test
    void expandShouldAddTheListAndCancelToolsOnce() {
        IkanosSpec spec = spec();

        SchedulableValidator.expand(spec);
        SchedulableValidator.expand(spec);

        McpServerSpec mcp = (McpServerSpec) spec.getCapability().getExposes().get(0);
        assertEquals(List.of("schedule-quote-check", "list-schedules", "cancel-schedule"),
                List.copyOf(mcp.getTools().keySet()));
        McpServerToolSpec list = mcp.getTools().get("list-schedules");
        assertEquals(SchedulableValidator.ACTION_LIST, list.getScheduleAction());
        assertTrue(list.getHints().getReadOnly());
        assertTrue(list.getInputParameters().isEmpty());
        McpServerToolSpec cancel = mcp.getTools().get("cancel-schedule");
        assertEquals(SchedulableValidator.ACTION_CANCEL, cancel.getScheduleAction());
        assertFalse(cancel.getHints().getReadOnly());
        assertTrue(cancel.getHints().getDestructive());
        assertEquals(List.of("scheduleId"), cancel.getInputParameters().stream()
                .map(input -> input.getName()).toList());
        assertTrue(cancel.getInputParameters().get(0).isRequired());
    }

    @Test
    void expandShouldNotLetACreateToolInheritTheAdaptersReadOnlyHint() {
        IkanosSpec spec = spec();

        SchedulableValidator.expand(spec);

        McpServerSpec mcp = (McpServerSpec) spec.getCapability().getExposes().get(0);
        assertEquals(Boolean.FALSE, mcp.resolveToolHints(
                mcp.getTools().get("schedule-quote-check")).getReadOnly());
    }

    @Test
    void expandShouldLeaveADeclaredToolOfTheSameNameToTheCheck() {
        IkanosSpec spec = spec("cancel: cancel-schedule", "cancel: schedule-quote-check");

        SchedulableValidator.expand(spec);

        McpServerSpec mcp = (McpServerSpec) spec.getCapability().getExposes().get(0);
        assertNull(mcp.getTools().get("schedule-quote-check").getScheduleAction());
        assertNotNull(mcp.getTools().get("schedule-quote-check").getSchedule());
    }

    @Test
    void inferredCallShouldLeaveScheduleToolsAlone() {
        IkanosSpec spec = spec();
        SchedulableValidator.expand(spec);

        assertEquals(List.of(), InferredToolCallResolver.findErrors(spec));
        InferredToolCallResolver.resolve(spec);

        McpServerSpec mcp = (McpServerSpec) spec.getCapability().getExposes().get(0);
        mcp.getTools().values().forEach(tool -> assertNull(tool.getCall(), tool.getName()));
    }

    @Test
    void validateShouldThrowWhatTheLoadRefuses() {
        IkanosSpec spec = spec("mode: local", "mode: memory");

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> EventsValidator.validate(spec));

        assertTrue(refused.getMessage().contains("schedulable"), refused.getMessage());
    }
}
