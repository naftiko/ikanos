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
package io.ikanos.rules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import io.polychro.core.Linter;
import io.polychro.core.LinterConfig;
import io.polychro.spi.Diagnostic;
import io.polychro.spi.Document;
import io.polychro.spi.Severity;

/**
 * Tests of the Polychro ruleset ({@code ikanos-rules.yml}) and its JavaScript functions, run in
 * process with the Polychro library, the engine the {@code lint-capabilities} job runs: no
 * Node.js, no subprocess.
 *
 * <p>The ruleset and its fixtures live in {@code ikanos-spec}; this module reads them by path.
 * It exists because Polychro and {@code ikanos-spec} need incompatible versions of
 * {@code json-schema-validator}, which cannot share one test class path.</p>
 */
public class IkanosPolychroRulesetTest {

    private static Linter linter;

    private Path projectRoot;

    @BeforeAll
    public static void buildLinter() {
        Path ruleset = specModule().resolve("src/main/resources/rules/ikanos-rules.yml");
        LinterConfig config = new LinterConfig(List.of("ruleset"),
            Map.of("ruleset", Map.of("rulesetPath", ruleset.toString())), false, "json-schema");
        linter = Linter.builder().config(config).build();
    }

    @BeforeEach
    public void setUp() {
        projectRoot = specModule();
    }

    /** The {@code ikanos-spec} module, which holds the ruleset and the fixtures. */
    private static Path specModule() {
        return Path.of(System.getProperty("user.dir")).resolve("../ikanos-spec")
            .toAbsolutePath().normalize();
    }

    @Test
    public void testRulesetAcceptsValidExample() {
        LintResult result = lint("src/main/resources/schemas/examples/reverse-tunnel-ziti.yml");

        assertEquals(0, result.exitCode(),
            "Expected valid example to pass Polychro linting.\n" + result.output());
    }

    @Test
    public void testGlobalNamespaceUniquenessAcrossConsumedAndExposedAdapters() throws IOException {
        String duplicatedNamespaces = """
            ikanos: \"0.5\"
            consumes:
              - type: http
                namespace: shared
                baseUri: https://api.example.com
                resources:
                  - name: ping
                    path: /ping
                    operations:
                      - name: get-ping
                        method: GET
            capability:
              exposes:
                - type: rest
                  port: 8080
                  namespace: shared
                  resources:
                    - path: /health
                      operations:
                        - method: GET
                          outputParameters:
                            - type: string
                              const: ok
            """;

        Path tmpFile = Files.createTempFile("ikanos-dup-namespace-", ".yml");
        try {
            Files.writeString(tmpFile, duplicatedNamespaces, StandardCharsets.UTF_8);

            LintResult result = lint(tmpFile.toAbsolutePath().toString());

            assertTrue(result.exitCode() != 0,
                "Expected duplicate namespace document to fail linting, but it passed.\n"
                    + result.output());
            assertTrue(result.output().contains("ikanos-namespaces-unique"),
                "Expected lint output to reference ikanos-namespaces-unique.\n"
                    + result.output());
        } finally {
            Files.deleteIfExists(tmpFile);
        }
    }

    @Test
    public void semanticsConsistencyRuleShouldWarnWhenMcpHintsContradictSemantics()
            throws IOException {
        LintResult result =
            lintFixtureAtSeverity("rules/polychro-semantics-inconsistent.yaml", "warn");

        assertTrue(result.exitCode() != 0,
            "Expected inconsistent semantics document to produce warnings.\n"
                + result.output());
        String output = result.output();
        assertTrue(output.contains("ikanos-aggregate-semantics-consistency"),
            "Expected lint output to reference ikanos-aggregate-semantics-consistency.\n"
                + output);
        // The rule fired on both contradicting hints (readOnly and destructive): check the
        // paths of the findings.
        assertTrue(output.contains("hints.readOnly"),
            "Expected warning targeting hints.readOnly (contradicting safe=true).\n"
                + output);
        assertTrue(output.contains("hints.destructive"),
            "Expected warning targeting hints.destructive (contradicting safe=true).\n"
                + output);
    }

    @Test
    public void semanticsConsistencyRuleShouldWarnWhenRestMethodContradictsSafeSemantics()
            throws IOException {
        LintResult result =
            lintFixtureAtSeverity("rules/polychro-semantics-inconsistent.yaml", "warn");

        assertTrue(result.exitCode() != 0,
            "Expected inconsistent semantics document to produce warnings.\n"
                + result.output());
        String output = result.output();
        // The REST contradiction reports against the resource operation; assert the
        // rule fires on a REST exposes adapter path.
        assertTrue(output.contains("exposes") && output.contains("operations"),
            "Expected warning targeting a REST exposes operation contradicting "
                + "safe semantics.\n" + output);
    }

    @Test
    public void semanticsConsistencyRuleShouldWarnWhenAResourceReferencesAnUnsafeFlow()
            throws IOException {
        LintResult result =
            lintFixtureAtSeverity("rules/polychro-semantics-inconsistent.yaml", "warn");

        assertTrue(result.output().contains("resources.cache-cleared.ref"),
            "Expected a warning on the resource that references weather.clear-cache.\n"
                + result.output());
    }

    @Test
    public void semanticsConsistencyRuleShouldNotWarnWhenHintsAreConsistent()
            throws IOException {
        LintResult result = lint("src/test/resources/rules/polychro-semantics-consistent.yaml");

        String output = result.output();
        assertTrue(
            !output.contains("ikanos-aggregate-semantics-consistency"),
            "Expected no semantics consistency warnings for consistent document.\n"
                + output);
    }

    // ────────────────────────────────────────────────────────────────
    // §11 — Unified import mechanism rules
    //
    // The fixtures under src/test/resources/imports/ each trigger a single
    // import-related Polychro rule. Each assertion verifies:
    //   1. The lint exits non-zero (rule severity is `error`, except
    //      `ikanos-import-from-not-self` which is `warn` — that test
    //      asserts the rule id appears in output but does not check exit
    //      code).
    //   2. The expected rule id appears in the lint output.
    //
    // See blueprints/unified-import-mechanism.md §11 for the rule catalog
    // and ikanos-rules.yml §6 for the rule definitions.
    // ────────────────────────────────────────────────────────────────

    @Test
    public void stepsUniqueNamesRuleShouldFireWhenTwoStepsOfOneListShareAName() {
        assertRuleFires("rules/polychro-steps-duplicate-names.yaml", "ikanos-steps-unique-names");
    }

    @Test
    public void stepsUniqueNamesRuleShouldFireWhenTwoTracksOfOneParallelStepShareAName() {
        assertRuleFires("rules/polychro-tracks-duplicate-names.yaml", "ikanos-steps-unique-names");
    }

    @Test
    public void scriptDefaultsRuleShouldFireForAScriptStepNestedInAFlowTrack() {
        assertRuleFires("rules/polychro-script-defaults-nested.yaml", "ikanos-script-defaults-required");
    }

    @Test
    public void stepsUniqueNamesRuleShouldNotFireWhenStepNamesAreDistinct() {
        LintResult result = lintFixture("rules/polychro-steps-distinct-names.yaml");

        assertFalse(result.output().contains("ikanos-steps-unique-names"),
            "Expected no ikanos-steps-unique-names finding.\n" + result.output());
    }

    // The structural checks of nested steps the engine makes at load (StepGuardValidator) and
    // the schema cannot express: the violations fixture breaks each rule once.
    private static final String STEPS_STRUCTURE_VIOLATIONS =
        "rules/polychro-flow-steps-structure-violations.yaml";
    private static final List<String> STEPS_STRUCTURE_RULES = List.of(
        "ikanos-steps-sequence-placement", "ikanos-steps-end-placement",
        "ikanos-steps-elicit-placement", "ikanos-steps-track-names",
        "ikanos-steps-track-sibling-reads", "ikanos-steps-nesting-depth",
        "ikanos-foreach-limit", "ikanos-steps-reserved-names", "ikanos-steps-unreachable",
        "ikanos-steps-guarded-last-step");
    // The cases each rule description promises beyond the first fixture, one flow per rule
    private static final String STEPS_STRUCTURE_MORE_VIOLATIONS =
        "rules/polychro-flow-steps-structure-violations-more.yaml";
    private static final String FLOWS = "$.capability.aggregates[0].flows.";

    /** The steps of the one flow of the structure fixtures. */
    private static final String STEPS = "$.capability.aggregates[0].flows.get-forecast.steps";

    /** Assert that {@code ruleId} reports exactly one finding, at {@code path}. */
    private void assertFiresOnceOn(String fixturePath, String ruleId, String path) {
        LintResult result = lintFixtureAtSeverity(fixturePath, "info");
        List<String> lines = result.output().lines()
            .filter(line -> line.contains("  " + ruleId + "  ")).toList();
        assertEquals(1, lines.size(), "Expected one " + ruleId + " finding.\n" + result.output());
        assertTrue(lines.get(0).startsWith(path + "  "),
            "Expected the " + ruleId + " finding at " + path + ".\n" + result.output());
    }

    /** Assert that {@code ruleId} reports exactly one finding at each of {@code paths}. */
    private void assertFiresOn(String fixturePath, String ruleId, List<String> paths) {
        LintResult result = lintFixtureAtSeverity(fixturePath, "info");
        List<String> found = result.output().lines()
            .filter(line -> line.contains("  " + ruleId + "  "))
            .map(line -> line.substring(0, line.indexOf("  ")))
            .sorted().toList();
        assertEquals(paths.stream().sorted().toList(), found,
            "Unexpected " + ruleId + " findings.\n" + result.output());
    }

    @Test
    public void endPlacementRuleShouldFireOnAnEndInADoAndInAChoicePathNestedInOne() {
        assertFiresOn(STEPS_STRUCTURE_MORE_VIOLATIONS, "ikanos-steps-end-placement", List.of(
            FLOWS + "placements.steps[1].do.steps[0].type",
            FLOWS + "placements.steps[1].do.steps[2].then.steps[0].type"));
    }

    @Test
    public void elicitPlacementRuleShouldFireOnAnElicitInADoAndInAChoicePath() {
        // The elicit after the unguarded end of a top-level path never runs: as the engine,
        // the rule does not check it
        assertFiresOn(STEPS_STRUCTURE_MORE_VIOLATIONS, "ikanos-steps-elicit-placement", List.of(
            FLOWS + "placements.steps[1].do.steps[1].type",
            FLOWS + "placements.steps[1].do.steps[2].then.steps[1].type"));
    }

    @Test
    public void trackNamesRuleShouldFireOnATrackNamedLikeATrackOfAnotherOrAnEnclosingGroup() {
        assertFiresOn(STEPS_STRUCTURE_MORE_VIOLATIONS, "ikanos-steps-track-names", List.of(
            FLOWS + "tracks.steps[1].tracks[0].name",
            FLOWS + "tracks.steps[1].tracks[1].steps[0].tracks[0].name"));
    }

    @Test
    public void trackSiblingReadsRuleShouldFireOnEachKindOfRead() {
        assertFiresOn(STEPS_STRUCTURE_MORE_VIOLATIONS, "ikanos-steps-track-sibling-reads",
            List.of(FLOWS + "reads.steps[1].tracks[1]", FLOWS + "reads.steps[1].tracks[2]",
                FLOWS + "reads.steps[1].tracks[3]", FLOWS + "reads.steps[1].tracks[4]",
                FLOWS + "reads.steps[1].tracks[5]"));
    }

    @Test
    public void reservedNamesRuleShouldFireOnAnInputAWithKeyAStepATrackOrAnItemNamedOutcome() {
        assertFiresOn(STEPS_STRUCTURE_MORE_VIOLATIONS, "ikanos-steps-reserved-names", List.of(
            FLOWS + "reserved.inputParameters.outcome",
            FLOWS + "reserved.steps[0].name",
            FLOWS + "reserved.steps[1].as",
            FLOWS + "reserved.steps[2].as",
            FLOWS + "reserved-track.steps[1].tracks[1].name",
            "$.capability.exposes[0].tools.forecast.with.outcome",
            "$.capability.exposes[1].resources.by-outcome.inputParameters.outcome"));
    }

    @Test
    public void unreachableRuleShouldWarnOnceOnTheFirstStepAfterAnUnguardedEnd() {
        assertFiresOn(STEPS_STRUCTURE_MORE_VIOLATIONS, "ikanos-steps-unreachable", List.of(
            FLOWS + "placements.steps[2].then.steps[1]",
            FLOWS + "reserved.steps[4]"));
    }

    @Test
    public void guardedLastStepRuleShouldWarnOnlyOnAUnitThatHasNoMappingsToChooseItsAnswer() {
        // Not on a guarded end, a unit with mappings, nor an MCP resource, which has no mappings;
        // on the last step that is not an end, and on a REST operation
        assertFiresOn(STEPS_STRUCTURE_MORE_VIOLATIONS, "ikanos-steps-guarded-last-step",
            List.of(FLOWS + "last-guard.steps[1].onlyIf",
                FLOWS + "last-before-end.steps[1].onlyIf",
                "$.capability.exposes[0].tools.alert.steps[1].onlyIf",
                "$.capability.exposes[1].resources.by-outcome.operations.alert.steps[1].onlyIf"));
    }

    @Test
    public void sequencePlacementRuleShouldFireOnASequenceWrittenAsAStepOfAList() {
        assertFiresOnceOn(STEPS_STRUCTURE_VIOLATIONS, "ikanos-steps-sequence-placement",
            STEPS + "[1].type");
    }

    @Test
    public void endPlacementRuleShouldFireOnAnEndInsideAParallelTrack() {
        assertFiresOnceOn(STEPS_STRUCTURE_VIOLATIONS, "ikanos-steps-end-placement",
            STEPS + "[2].tracks[0].steps[1].type");
    }

    @Test
    public void elicitPlacementRuleShouldFireOnAnElicitInsideAParallelTrack() {
        assertFiresOnceOn(STEPS_STRUCTURE_VIOLATIONS, "ikanos-steps-elicit-placement",
            STEPS + "[2].tracks[0].steps[2].type");
    }

    @Test
    public void trackNamesRuleShouldFireOnATrackNamedLikeAStepOfItsList() {
        assertFiresOnceOn(STEPS_STRUCTURE_VIOLATIONS, "ikanos-steps-track-names",
            STEPS + "[2].tracks[2].name");
    }

    @Test
    public void trackSiblingReadsRuleShouldFireOnATrackReadingAnotherTrackThroughWith() {
        assertFiresOnceOn(STEPS_STRUCTURE_VIOLATIONS, "ikanos-steps-track-sibling-reads",
            STEPS + "[2].tracks[1]");
    }

    @Test
    public void nestingDepthRuleShouldWarnOnABodyNestedMoreThanThreeLevelsDeep() {
        assertFiresOnceOn(STEPS_STRUCTURE_VIOLATIONS, "ikanos-steps-nesting-depth",
            STEPS + "[3].do.tracks[0].then.do");
    }

    @Test
    public void forEachLimitRuleShouldWarnOnAForEachOverAStepResultWithNoLimit() {
        assertFiresOnceOn(STEPS_STRUCTURE_VIOLATIONS, "ikanos-foreach-limit",
            STEPS + "[3].items");
    }

    @Test
    public void stepsStructureRulesShouldNotFireOnWellFormedNestedSteps() {
        LintResult result = lintFixtureAtSeverity(
            "rules/polychro-flow-steps-structure-compliant.yaml", "info");

        for (String ruleId : STEPS_STRUCTURE_RULES) {
            assertEquals(0, findings(result, ruleId),
                "Expected no " + ruleId + " finding.\n" + result.output());
        }
    }

    @Test
    public void capabilityNoRootSectionsRuleShouldFireWhenCapabilityDocumentHasRootBinds() {
        assertRuleFires("rules/capability-root-binds.yaml", "ikanos-capability-no-root-sections");
    }

    @Test
    public void standaloneNoImportsRuleShouldFireWhenStandaloneFileContainsImport() {
        assertRuleFires("imports/standalone-with-imports.yaml", "ikanos-standalone-no-imports");
    }

    @Test
    public void importFromRequiredRuleShouldFireWhenImportFieldIsMissing() {
        assertRuleFires("imports/import-missing-fields.yaml", "ikanos-import-from-required");
    }

    @Test
    public void importImportRequiredRuleShouldFireWhenFromFieldIsMissing() {
        assertRuleFires("imports/import-missing-fields.yaml", "ikanos-import-import-required");
    }

    @Test
    public void importUniqueAliasRuleShouldFireWhenTwoImportsShareEffectiveNamespace() {
        assertRuleFires("imports/import-duplicate-alias.yaml", "ikanos-import-unique-alias");
    }

    @Test
    public void importFromNotSelfRuleShouldFireWhenImportFromIsBareDot() {
        LintResult result = lintFixture("imports/import-from-self.yaml");
        assertTrue(result.output().contains("ikanos-import-from-not-self"),
            "Expected lint output to reference ikanos-import-from-not-self.\n"
                + result.output());
    }

    @Test
    public void exposesNamespaceRequiredRuleShouldFireForStandaloneExposeMissingNamespace() {
        assertRuleFires("imports/exposes-namespace-missing.yaml",
            "ikanos-exposes-namespace-required");
    }

    @Test
    public void exposesNamespaceRequiredRuleShouldFireForCapabilityExposeMissingNamespace() {
        assertRuleFires("imports/capability-exposes-namespace-missing.yaml",
            "ikanos-exposes-namespace-required");
    }

    @Test
    public void exposesNamespaceRequiredRuleShouldNotFireForStandaloneControlExpose() {
        LintResult result = lintFixture("imports/exposes-control-without-namespace.yaml");
        assertEquals(0, result.exitCode(),
            "Expected the fixture to lint cleanly.\n" + result.output());
        assertFalse(result.output().contains("ikanos-exposes-namespace-required"),
            "Expected no ikanos-exposes-namespace-required error for a standalone control "
                + "adapter.\n" + result.output());
    }

    @Test
    public void exposesNamespaceRequiredRuleShouldNotFireForCapabilityControlExpose() {
        LintResult result = lintFixture(
            "imports/capability-exposes-control-without-namespace.yaml");
        assertEquals(0, result.exitCode(),
            "Expected the fixture to lint cleanly.\n" + result.output());
        assertFalse(result.output().contains("ikanos-exposes-namespace-required"),
            "Expected no ikanos-exposes-namespace-required error for a control adapter.\n"
                + result.output());
    }

    @Test
    public void aggregatesNamespaceRequiredRuleShouldFireForStandaloneAggregateMissingNamespace() {
        assertRuleFires("imports/aggregates-namespace-missing.yaml",
            "ikanos-aggregates-namespace-required");
    }

    @Test
    public void aggregatesNamespaceRequiredRuleShouldFireForCapabilityAggregateMissingNamespace() {
        assertRuleFires("imports/capability-aggregates-namespace-missing.yaml",
            "ikanos-aggregates-namespace-required");
    }

    @Test
    public void aggregatesNamespaceRequiredRuleShouldNotFireForCapabilityAggregateImport() {
        LintResult result = lintFixture("imports/capability-aggregates-import-entry.yaml");
        assertFalse(result.output().contains("ikanos-aggregates-namespace-required"),
            "Expected no namespace error on an aggregate import entry.\n" + result.output());
    }

    // ────────────────────────────────────────────────────────────────
    // Reverse-tunnel rules (PR #513)
    // ────────────────────────────────────────────────────────────────

    @Test
    public void tunnelIdentityMustBindRuleShouldFireWhenNamespaceIsUndeclared() {
        LintResult result = lint("src/test/resources/rules/polychro-tunnel-identity-unbound.yaml");

        assertTrue(result.exitCode() != 0,
            "Expected unbound-identity fixture to fail linting.\n" + result.output());
        assertTrue(result.output().contains("ikanos-tunnel-identity-must-bind"),
            "Expected lint output to reference ikanos-tunnel-identity-must-bind.\n"
                + result.output());
    }

    @Test
    public void tunnelIdentityMustBindRuleShouldNotFireWhenBindingIsDeclared() {
        LintResult result = lint("src/test/resources/rules/polychro-tunnel-identity-bound.yaml");

        String output = result.output();
        assertTrue(!output.contains("ikanos-tunnel-identity-must-bind"),
            "Expected no tunnel-identity-must-bind warnings for a correctly bound "
                + "document.\n" + output);
    }

    @Test
    public void tunnelFallbackDirectWarnsRuleShouldFireOnNonLoopbackBaseUri() {
        LintResult result = lintFixture("rules/polychro-tunnel-fallback-direct-public.yaml");

        assertTrue(result.output().contains("ikanos-tunnel-fallback-direct-warns"),
            "Expected lint output to reference ikanos-tunnel-fallback-direct-warns.\n"
                + result.output());
    }

    // ────────────────────────────────────────────────────────────────
    // MCP trust rules (#483)
    // ────────────────────────────────────────────────────────────────

    @Test
    public void mcpTrustNetworkTooBroadRuleShouldFireWhenEveryAddressIsTrusted() {
        LintResult result = lintFixture("rules/polychro-mcp-trust-broad-network.yaml");
        assertTrue(result.output().contains("ikanos-mcp-trust-network-too-broad"),
            "Expected 0.0.0.0/0 and ::/0 in trustedNetworks to be flagged (#483).\n"
                + result.output());
    }

    @Test
    public void mcpTrustNetworkTooBroadRuleShouldNotFireOnScopedNetworks() {
        LintResult result = lintFixture("rules/polychro-mcp-trust-networks-scoped.yaml");
        assertTrue(!result.output().contains("ikanos-mcp-trust-network-too-broad"),
            "Expected scoped private networks not to be flagged.\n" + result.output());
    }

    @Test
    public void mcpTrustLoopbackRuleShouldFireWhenAdapterListensBeyondLoopback() {
        LintResult result =
            lintFixture("rules/polychro-mcp-trust-loopback-public-address.yaml");
        assertTrue(result.output().contains("ikanos-mcp-trust-loopback-on-public-address"),
            "Expected trusted loopback peers on a 0.0.0.0 adapter to be flagged (#483).\n"
                + result.output());
    }

    @Test
    public void mcpTrustLoopbackRuleShouldNotFireWhenAdapterListensOnLoopback() {
        LintResult result =
            lintFixture("rules/polychro-mcp-trust-loopback-local-address.yaml");
        assertTrue(!result.output().contains("ikanos-mcp-trust-loopback-on-public-address"),
            "Expected trusted loopback peers on a loopback adapter not to be flagged.\n"
                + result.output());
    }

    @Test
    public void mcpTrustLoopbackRuleShouldFireWhenAddressIsAHostnameStartingWith127() {
        assertWarnsOn("rules/polychro-mcp-trust-loopback-hostname-127-prefix.yaml",
            "ikanos-mcp-trust-loopback-on-public-address", "'127.0.0.1/32'");
    }

    @Test
    public void mcpTrustLoopbackRuleShouldNotFireWhenAdapterListensOnExpandedIpv6Loopback() {
        LintResult result = lintFixture("rules/polychro-mcp-trust-loopback-expanded-ipv6.yaml");
        assertTrue(!result.output().contains("ikanos-mcp-trust-loopback-on-public-address"),
            "Expected 0:0:0:0:0:0:0:1 to be read as loopback.\n" + result.output());
    }

    @Test
    public void mcpTrustLoopbackRuleShouldNotFireOnScopedNetworks() {
        LintResult result = lintFixture("rules/polychro-mcp-trust-networks-scoped.yaml");
        assertTrue(!result.output().contains("ikanos-mcp-trust-loopback-on-public-address"),
            "Expected scoped private networks not to be flagged.\n" + result.output());
    }

    @Test
    public void mcpTrustNetworkTooBroadRuleShouldFireOnTheIpv6WholeAddressSpace() {
        assertWarnsOn("rules/polychro-mcp-trust-ipv6-broad.yaml",
            "ikanos-mcp-trust-network-too-broad", "'::/0'");
    }

    @Test
    public void mcpTrustNetworkTooBroadRuleShouldFireOnIpv4MappedWholeIpv4Space() {
        assertWarnsOn("rules/polychro-mcp-trust-ipv4-mapped-broad.yaml",
            "ikanos-mcp-trust-network-too-broad", "'::ffff:0.0.0.0/96'");
    }

    @Test
    public void mcpTrustLoopbackRuleShouldFireOnIpv6LoopbackWhenAdapterListensOnAllIpv6() {
        assertWarnsOn("rules/polychro-mcp-trust-ipv6-loopback-public.yaml",
            "ikanos-mcp-trust-loopback-on-public-address", "'::1/128'");
    }

    @Test
    public void mcpTrustLoopbackRuleShouldFireOnLoopbackRangeWithout127001() {
        assertWarnsOn("rules/polychro-mcp-trust-loopback-range-public.yaml",
            "ikanos-mcp-trust-loopback-on-public-address", "'127.1.0.0/16'");
    }

    @Test
    public void mcpTrustNetworkTooBroadRuleShouldReportEachBroadEntryAtItsPath() {
        // #1069: the function read Polychro's missing context and failed on every adapter.
        assertReportsAt("rules/polychro-mcp-trust-broad-network.yaml",
            "ikanos-mcp-trust-network-too-broad",
            "$.capability.exposes[0].trust.trustedNetworks[0]");
        assertReportsAt("rules/polychro-mcp-trust-broad-network.yaml",
            "ikanos-mcp-trust-network-too-broad",
            "$.capability.exposes[0].trust.trustedNetworks[1]");
    }

    @Test
    public void mcpTrustLoopbackRuleShouldReportTheLoopbackEntryAtItsPath() {
        assertReportsAt("rules/polychro-mcp-trust-loopback-public-address.yaml",
            "ikanos-mcp-trust-loopback-on-public-address",
            "$.capability.exposes[0].trust.trustedNetworks[0]");
    }

    // ────────────────────────────────────────────────────────────────
    // MCP DNS rebinding rule (#1209)
    // ────────────────────────────────────────────────────────────────

    @Test
    public void mcpDnsRebindingRuleShouldFireWhenAPublicAdapterServesDownloadLinks() {
        assertReportsAt("rules/polychro-mcp-dns-rebinding-files.yaml",
            "ikanos-mcp-dns-rebinding-public-address", "$.capability.exposes[0].address");
    }

    @Test
    public void mcpDnsRebindingRuleShouldFireWhenAPublicAdapterServesARestrictedCard() {
        assertReportsAt("rules/polychro-mcp-dns-rebinding-restricted-card.yaml",
            "ikanos-mcp-dns-rebinding-public-address", "$.capability.exposes[0].address");
    }

    @Test
    public void mcpDnsRebindingRuleShouldNotFireWhenAPublicAdapterServesNothingOnGet() {
        // GET answers 405 without files, and the default Origin check refuses a rebound POST.
        LintResult result = lintFixture("rules/polychro-mcp-dns-rebinding-plain-tools.yaml");
        assertFalse(result.output().contains("ikanos-mcp-dns-rebinding-public-address"),
            result.output());
    }

    @Test
    public void mcpDnsRebindingRuleShouldNotFireWhenAdapterWithDownloadsDeclaresAllowedHosts() {
        LintResult result =
            lintFixture("rules/polychro-mcp-dns-rebinding-files-allowlisted.yaml");
        assertFalse(result.output().contains("ikanos-mcp-dns-rebinding-public-address"),
            result.output());
    }

    @Test
    public void mcpDnsRebindingRuleShouldNotFireWhenAdapterDeclaresAnAllowlist() {
        LintResult result = lintFixtureAtSeverity(
            "rules/polychro-mcp-dns-rebinding-allowlisted.yaml", "info");
        assertEquals(0, result.exitCode(), result.output());
    }

    @Test
    public void mcpDnsRebindingRuleShouldNotFireWhenAdapterListensOnLoopback() {
        LintResult result = lintFixture("rules/polychro-mcp-dns-rebinding-loopback.yaml");
        assertFalse(result.output().contains("ikanos-mcp-dns-rebinding-public-address"),
            "Expected an adapter on the default loopback address not to be flagged.\n"
                + result.output());
    }

    @Test
    public void mcpDnsRebindingRuleShouldNotFireOnIpv4MappedLoopbackInHex() {
        // ::ffff:7f00:1 is 127.0.0.1, which the engine reads as loopback.
        LintResult result =
            lintFixture("rules/polychro-mcp-dns-rebinding-mapped-loopback.yaml");
        assertFalse(result.output().contains("ikanos-mcp-dns-rebinding-public-address"),
            "Expected ::ffff:7f00:1 to be read as loopback.\n" + result.output());
    }

    @Test
    public void mcpDnsRebindingRuleShouldFireWhenOnlyAllowedOriginsIsDeclared() {
        // allowedOrigins does not protect a GET download: a browser sends no Origin there.
        assertReportsAt("rules/polychro-mcp-dns-rebinding-origins-only.yaml",
            "ikanos-mcp-dns-rebinding-public-address", "$.capability.exposes[0].address");
    }

    @Test
    public void mcpIpv6LiteralRuleShouldFireOnABracketedHostThatIsNotIpv6() {
        assertReportsAt("rules/polychro-mcp-allowed-hosts-ipv6-invalid.yaml",
            "ikanos-mcp-allowed-hosts-ipv6-literal",
            "$.capability.exposes[0].allowedHosts[1]");
        assertReportsAt("rules/polychro-mcp-allowed-hosts-ipv6-invalid.yaml",
            "ikanos-mcp-allowed-hosts-ipv6-literal",
            "$.capability.exposes[0].allowedOrigins[1]");
    }

    @Test
    public void mcpIpv6LiteralRuleShouldNotFireOnValidIpv6Entries() {
        LintResult result = lintFixture("rules/polychro-mcp-dns-rebinding-allowlisted.yaml");
        assertFalse(result.output().contains("ikanos-mcp-allowed-hosts-ipv6-literal"),
            result.output());
    }

    /**
     * {@code mcp-dns-rebinding.js} carries a copy of the address parsing of
     * {@code mcp-trust-networks.js}, since Polychro loads each function file on its own: both
     * rules must read an address the same way.
     */
    @ParameterizedTest
    @ValueSource(strings = {"isLoopbackAddress", "samePrefix", "isIpv4Mapped", "ipv4Bits",
        "ipv6Bits", "groupOf"})
    public void copiedAddressParsingShouldMatchTheTrustNetworksFunction(String name)
            throws IOException {
        Path functions = specModule().resolve("src/main/resources/rules/functions");
        String trust = Files.readString(functions.resolve("mcp-trust-networks.js"));
        String rebinding = Files.readString(functions.resolve("mcp-dns-rebinding.js"));

        assertEquals(functionSource(trust, name), functionSource(rebinding, name), name);
    }

    /** The source of a top-level JavaScript function, from its keyword to its closing brace. */
    private static String functionSource(String source, String name) {
        String normalized = source.replace("\r\n", "\n");
        int start = normalized.indexOf("\nfunction " + name + "(");
        assertTrue(start >= 0, "function " + name + " not found");
        int end = normalized.indexOf("\n}\n", start);
        assertTrue(end >= 0, "end of function " + name + " not found");
        return normalized.substring(start + 1, end + 2);
    }

    @Test
    public void mcpTrustRulesShouldNotFailOnScopedNetworks() {
        LintResult result = lintFixtureAtSeverity("rules/polychro-mcp-trust-networks-scoped.yaml",
            "info");
        assertEquals(0, result.exitCode(),
            "#1069: a compliant trust block must lint clean, without a function failure.\n"
                + result.output());
    }

    // ────────────────────────────────────────────────────────────────
    // Shared listener rules (#893)
    // ────────────────────────────────────────────────────────────────

    @Test
    public void sharedListenerRulesShouldNotFireOnDistinctMountsAndBoundHosts() {
        LintResult result = lintFixture("rules/polychro-shared-listener-compliant.yaml");
        assertFalse(result.output().contains("ikanos-exposes-mounts-distinct"),
            "Expected distinct paths and hosts on one port not to be flagged.\n"
                + result.output());
        assertFalse(result.output().contains("ikanos-exposes-hosts-must-bind"),
            "Expected a hosts entry bound to a declared key not to be flagged.\n"
                + result.output());
    }

    @Test
    public void mountsDistinctRuleShouldFireWhenTwoAdaptersShareTheRootOfAPort() {
        assertRuleFires("rules/polychro-shared-listener-same-path.yaml",
            "ikanos-exposes-mounts-distinct");
    }

    @Test
    public void mountsDistinctRuleShouldFireWhenAPathIsNestedInAnother() {
        assertRuleFires("rules/polychro-shared-listener-nested-path.yaml",
            "ikanos-exposes-mounts-distinct");
    }

    @Test
    public void hostsMustBindRuleShouldFireWhenTheKeyIsNotDeclared() {
        assertRuleFires("rules/polychro-shared-listener-unbound-host.yaml",
            "ikanos-exposes-hosts-must-bind");
    }

    // ────────────────────────────────────────────────────────────────
    // Exposed TLS (#744)
    // ────────────────────────────────────────────────────────────────

    @Test
    public void tlsRulesShouldNotFireOnBoundTlsSharedByAListener() {
        LintResult result = lintFixtureAtSeverity("rules/polychro-exposes-tls-compliant.yaml",
            "info");
        for (String rule : List.of("ikanos-exposes-listener-tls-consistent",
                "ikanos-tls-binds-ref", "ikanos-tls-private-key-must-bind",
                "ikanos-tls-literal-pem", "ikanos-exposes-credentials-over-plaintext")) {
            assertFalse(result.output().contains(rule),
                "Expected " + rule + " not to fire.\n" + result.output());
        }
    }

    @Test
    public void tlsBindsRefRuleShouldReportAnUndeclaredKeyAtThePrivateKey() {
        assertRuleFires("rules/polychro-exposes-tls-unbound.yaml", "ikanos-tls-binds-ref");
        assertReportsAt("rules/polychro-exposes-tls-unbound.yaml", "ikanos-tls-binds-ref",
            "$.capability.exposes[0].tls.serverPrivateKey");
    }

    @Test
    public void tlsBindsRefRuleShouldReportAnUndeclaredKeyAtTheClientAuthorities() {
        assertRuleFires("rules/polychro-exposes-tls-unbound-client-ca.yaml", "ikanos-tls-binds-ref");
        assertReportsAt("rules/polychro-exposes-tls-unbound-client-ca.yaml", "ikanos-tls-binds-ref",
            "$.capability.exposes[0].tls.clientCertificateAuthorities");
    }

    @Test
    public void tlsPrivateKeyRuleShouldWarnOnAKeyWrittenIntoTheCapability() {
        assertWarnsOn("rules/polychro-exposes-tls-literal-key.yaml",
            "ikanos-tls-private-key-must-bind", "is written into the capability");
    }

    @Test
    public void tlsLiteralPemRuleShouldFireOnLiteralValuesTheEngineCannotRead() {
        String fixture = "rules/polychro-exposes-tls-literal-not-pem.yaml";
        assertRuleFires(fixture, "ikanos-tls-literal-pem");
        assertReportsAt(fixture, "ikanos-tls-literal-pem",
            "$.capability.exposes[0].tls.serverCertificate");
        assertWarnsOn(fixture, "ikanos-tls-literal-pem", "is a PEM RSA PRIVATE KEY");
        assertReportsAt(fixture, "ikanos-tls-literal-pem",
            "$.capability.exposes[0].tls.serverPrivateKey");
        assertReportsAt(fixture, "ikanos-tls-literal-pem",
            "$.capability.exposes[1].tls.serverPrivateKey");
        assertReportsAt(fixture, "ikanos-tls-literal-pem",
            "$.capability.exposes[1].tls.clientCertificateAuthorities");
        assertFalse(lintFixture(fixture).output().lines().anyMatch(line ->
                line.startsWith("$.capability.exposes[1].tls.serverCertificate  ")
                    && line.contains("ikanos-tls-literal-pem")),
            "A literal PEM certificate must not be reported.");
    }

    @Test
    public void tlsLiteralPemRuleShouldNotFireOnLiteralPemBlocks() {
        LintResult result = lintFixtureAtSeverity("rules/polychro-exposes-tls-literal-pem.yaml",
            "info");
        assertFalse(result.output().contains("ikanos-tls-literal-pem"),
            "Expected ikanos-tls-literal-pem not to fire.\n" + result.output());
        assertTrue(result.output().contains("ikanos-tls-private-key-must-bind"),
            "Expected the literal key to be reported as a warning.\n" + result.output());
    }

    @Test
    public void listenerTlsRuleShouldFireWhenOnlyOneAdapterOfAListenerVerifiesClients() {
        assertRuleFires("rules/polychro-exposes-tls-client-ca-listener.yaml",
            "ikanos-exposes-listener-tls-consistent");
        assertReportsAt("rules/polychro-exposes-tls-client-ca-listener.yaml",
            "ikanos-exposes-listener-tls-consistent", "$.capability.exposes[1].tls");
    }

    @Test
    public void listenerTlsRuleShouldFireWhenAdaptersOfAListenerRequireClientsDifferently() {
        assertRuleFires("rules/polychro-exposes-tls-client-required-listener.yaml",
            "ikanos-exposes-listener-tls-consistent");
        assertReportsAt("rules/polychro-exposes-tls-client-required-listener.yaml",
            "ikanos-exposes-listener-tls-consistent", "$.capability.exposes[1].tls");
    }

    @Test
    public void listenerTlsRuleShouldFireWhenOnlyOneAdapterOfAListenerDeclaresTls() {
        assertRuleFires("rules/polychro-exposes-tls-mixed-listener.yaml",
            "ikanos-exposes-listener-tls-consistent");
        assertReportsAt("rules/polychro-exposes-tls-mixed-listener.yaml",
            "ikanos-exposes-listener-tls-consistent", "$.capability.exposes[1].tls");
    }

    @Test
    public void plaintextCredentialsRuleShouldWarnOnAuthenticationBeyondLoopbackWithoutTls() {
        assertWarnsOn("rules/polychro-exposes-credentials-plaintext.yaml",
            "ikanos-exposes-credentials-over-plaintext", "listens on '0.0.0.0'");
    }

    // ────────────────────────────────────────────────────────────────
    // Authorization (#999)
    // ────────────────────────────────────────────────────────────────

    @Test
    public void authorizationRulesShouldNotFireOnAuthorizationOfOAuth2Adapters() {
        LintResult result = lintFixture("rules/polychro-authorization-compliant.yaml");
        assertEquals(0, result.exitCode(), result.output());
        assertFalse(result.output().contains("ikanos-authorization-"), result.output());
        assertFalse(result.output().contains("ikanos-oauth2-scopes-not-enforced"),
            result.output());
    }

    @Test
    public void requiresOAuth2RuleShouldFireOnABearerAdapterAndOnStdio() {
        LintResult result = lintFixture("rules/polychro-authorization-violations.yaml");
        assertTrue(result.output().contains("operation 'records.update-record' needs"),
            result.output());
        assertTrue(result.output().contains("cannot be enforced on the stdio transport"),
            result.output());
    }

    @Test
    public void requiresScopesDeclaredRuleShouldFireOnAnUnlistedScope() {
        assertRuleFires("rules/polychro-authorization-violations.yaml",
            "ikanos-authorization-scopes-declared");
    }

    @Test
    public void mcpOAuth2ResourceEndpointRuleShouldWarnOnAResourceThatIsNotTheEndpointOrAParent() {
        LintResult result = lintFixture("rules/polychro-mcp-resource-endpoint-violations.yaml");
        assertTrue(result.output().contains("ikanos-mcp-oauth2-resource-endpoint"),
            result.output());
    }

    @Test
    public void mcpOAuth2ResourceEndpointRuleShouldNotFireOnAParentTheEndpointAnAudienceOrNoPath() {
        LintResult result = lintFixture("rules/polychro-mcp-resource-endpoint-compliant.yaml");
        assertFalse(result.output().contains("ikanos-mcp-oauth2-resource-endpoint"),
            result.output());
    }

    @Test
    public void machineClientsRuleShouldWarnOnARestAdapterAndOnStdio() {
        LintResult result = lintFixture("rules/polychro-oauth2-machine-clients-violations.yaml");
        assertTrue(result.output().lines().anyMatch(line ->
                line.contains("ikanos-oauth2-machine-clients-mcp")
                    && line.contains("a 'rest' adapter")),
            result.output());
        assertTrue(result.output().lines().anyMatch(line ->
                line.contains("ikanos-oauth2-machine-clients-mcp")
                    && line.contains("the stdio transport")),
            result.output());
    }

    @Test
    public void machineClientsRuleShouldNotFireOnAnHttpMcpAdapterOrWhenFalse() {
        LintResult result = lintFixture("rules/polychro-oauth2-machine-clients-compliant.yaml");
        assertEquals(0, result.exitCode(), result.output());
        assertFalse(result.output().contains("ikanos-oauth2-machine-clients-mcp"),
            result.output());
    }

    @Test
    public void oauth2ScopesNotEnforcedRuleShouldWarnWhenNoAuthorizationIsDeclared() {
        LintResult result = lintFixture("rules/polychro-authorization-violations.yaml");
        assertTrue(result.output().contains("ikanos-oauth2-scopes-not-enforced"),
            result.output());
    }

    // ────────────────────────────────────────────────────────────────
    // Anonymous access (#1291)
    // ────────────────────────────────────────────────────────────────

    @Test
    public void authorizationRulesShouldNotFireOnAnonymousItemsOfAnOptionalAuthentication() {
        LintResult result = lintFixture("rules/polychro-authorization-anonymous-compliant.yaml");
        assertEquals(0, result.exitCode(), result.output());
        assertFalse(result.output().contains("ikanos-authorization-"), result.output());
    }

    @Test
    public void anonymousRuleShouldFireOnAnAnonymousToolWhenAuthenticationIsRequired() {
        LintResult result = lintFixture("rules/polychro-authorization-anonymous-violations.yaml");
        assertTrue(result.output().contains("'access: anonymous' on tool 'search-products' needs"),
            result.output());
    }

    @Test
    public void anonymousRuleShouldFireOnAnAccessWithoutAuthentication() {
        LintResult result = lintFixture("rules/polychro-authorization-anonymous-violations.yaml");
        assertTrue(result.output().contains("'access' on prompt 'assistant' needs"),
            result.output());
    }

    @Test
    public void scopesNotEnforcedRuleShouldFireWhenEveryAuthorizationIsAnAccessOnly() {
        // As AccessControl.unenforcedScopesWarning: 'access' alone requires no scope.
        assertRuleFires("rules/polychro-authorization-anonymous-violations.yaml",
            "ikanos-oauth2-scopes-not-enforced");
    }

    @Test
    public void anonymousSharedStateRuleShouldWarnOnAnonymousToolsThatCreateTasks() {
        // As GuestSharedState: every caller without a credential shares them (#1291)
        LintResult result = lintFixture("rules/polychro-anonymous-shared-state-violations.yaml");
        assertTrue(result.output().contains("ikanos-anonymous-shared-state")
            && result.output().contains("Its anonymous tools create tasks:"), result.output());
    }

    @Test
    public void anonymousSharedStateRuleShouldWarnOnAnonymousToolsThatCreateHostedFiles() {
        LintResult result = lintFixture("rules/polychro-anonymous-shared-state-violations.yaml");
        assertTrue(result.output().contains(
            "Its anonymous tools create download links and upload slots:"), result.output());
    }

    @Test
    public void anonymousSharedStateRuleShouldNotFireWhenTheToolsThatCreateStateNeedACredential() {
        LintResult result = lintFixture("rules/polychro-anonymous-shared-state-compliant.yaml");
        assertFalse(result.output().contains("ikanos-anonymous-shared-state"), result.output());
    }

    // ────────────────────────────────────────────────────────────────
    // MCP Apps rules (SEP-1865)
    // ────────────────────────────────────────────────────────────────

    @Test
    public void mcpUiResourceMimeTypeRuleShouldFireWhenViewLacksMcpAppProfile() {
        assertRuleFires("rules/polychro-mcp-ui-violations.yaml",
            "ikanos-mcp-ui-resource-mime-type");
    }

    @Test
    public void mcpUiToolOutputParametersRuleShouldFireWhenUiToolHasNoOutputParameters() {
        LintResult result = lintFixtureAtSeverity("rules/polychro-mcp-ui-violations.yaml", "info");
        assertTrue(result.output().contains("ikanos-mcp-ui-tool-output-parameters"),
            "Expected lint output to reference ikanos-mcp-ui-tool-output-parameters.\n"
                + result.output());
    }

    @Test
    public void mcpUiToolOutputParametersRuleShouldReportTheUiTool() {
        // #1069: a [?(...)] filter on the tools map selected nothing under Polychro.
        assertReportsAt("rules/polychro-mcp-ui-violations.yaml",
            "ikanos-mcp-ui-tool-output-parameters",
            "$.capability.exposes[0].tools.get-forecast");
    }

    @Test
    public void mcpUiConnectDomainsRuleShouldFireWhenViewDeclaresConnectDomains() {
        LintResult result = lintFixtureAtSeverity("rules/polychro-mcp-ui-violations.yaml", "info");
        assertTrue(result.output().contains("ikanos-mcp-ui-connect-domains-empty"),
            "Expected lint output to reference ikanos-mcp-ui-connect-domains-empty.\n"
                + result.output());
    }

    @Test
    public void mcpUiRulesShouldNotFireForCompliantView() {
        LintResult result = lintFixtureAtSeverity("rules/polychro-mcp-ui-compliant.yaml", "info");
        assertTrue(!result.output().contains("ikanos-mcp-ui-"),
            "Expected no MCP Apps rule findings for a compliant document.\n" + result.output());
    }

    // ────────────────────────────────────────────────────────────────
    // MCP completions (#1210)
    // ────────────────────────────────────────────────────────────────

    @Test
    public void completionsRuleShouldFireOnANameThatIsNotATemplateVariable() {
        assertRuleFires("rules/polychro-mcp-completions-violations.yaml",
            "ikanos-mcp-resource-completions-template-variable");
        assertReportsAt("rules/polychro-mcp-completions-violations.yaml",
            "ikanos-mcp-resource-completions-template-variable",
            "$.capability.exposes[0].resources.ship.completions.ship_type");
    }

    @Test
    public void completionsRuleShouldFireOnAResourceThatIsNotATemplate() {
        assertReportsAt("rules/polychro-mcp-completions-violations.yaml",
            "ikanos-mcp-resource-completions-template-variable",
            "$.capability.exposes[0].resources.guide.completions");
    }

    @Test
    public void completionsRuleShouldNotFireWhenEveryKeyIsATemplateVariable() {
        LintResult result =
            lintFixtureAtSeverity("rules/polychro-mcp-completions-compliant.yaml", "info");
        assertFalse(result.output().contains("ikanos-mcp-resource-completions-"),
            result.output());
    }

    // ────────────────────────────────────────────────────────────────
    // MCP tool input examples
    // ────────────────────────────────────────────────────────────────

    @Test
    public void mcpToolInputExamplesRuleShouldFireForEachInvalidExample() {
        LintResult result = lintFixtureAtSeverity(
            "rules/polychro-mcp-tool-input-examples-violations.yaml", "info");
        long findings = result.output().lines()
            .filter(line -> line.contains("ikanos-mcp-tool-input-examples")).count();
        assertEquals(9, findings,
            "Expected one finding per invalid example (enum, number, hexadecimal number,"
                + " spaced integer, large unquoted integer, decimal integer enum value,"
                + " number on a string input, boolean, object).\n"
                + result.output());
    }

    @Test
    public void mcpToolInputExamplesRuleShouldNotFireForValidExamples() {
        LintResult result = lintFixtureAtSeverity(
            "rules/polychro-mcp-tool-input-examples-compliant.yaml", "info");
        assertTrue(!result.output().contains("ikanos-mcp-tool-input-examples"),
            "Expected no example findings for valid examples.\n" + result.output());
    }

    // ────────────────────────────────────────────────────────────────
    // MCP tool search rules
    // ────────────────────────────────────────────────────────────────

    @Test
    public void mcpToolSearchReservedNamesRuleShouldFireWhenADeclaredMetaToolNameIsATool() {
        assertRuleFires("rules/polychro-mcp-tool-search-violations.yaml",
            "ikanos-mcp-tool-search-reserved-names");
    }

    @Test
    public void mcpToolSearchImplicitReservedNamesRuleShouldFireWhenADefaultMetaToolNameIsATool() {
        assertToolSearchRuleFires("ikanos-mcp-tool-search-implicit-reserved-names");
    }

    @Test
    public void mcpToolSearchLookalikeNamesRuleShouldFireForSearchUnderscoreTools() {
        assertToolSearchRuleFires("ikanos-mcp-tool-search-lookalike-names");
    }

    @Test
    public void mcpToolSearchAlwaysListedExistsRuleShouldFireForAnUnknownTool() {
        assertRuleFires("rules/polychro-mcp-tool-search-violations.yaml",
            "ikanos-mcp-tool-search-always-listed-exists");
    }

    @Test
    public void mcpToolSearchAlwaysListedSizeRuleShouldFireAboveFiveTools() {
        assertToolSearchRuleFires("ikanos-mcp-tool-search-always-listed-size");
    }

    @Test
    public void mcpToolSearchDescriptionRuleShouldFireForDeferredModeWithoutDescription() {
        assertToolSearchRuleFires("ikanos-mcp-tool-search-description");
    }

    @Test
    public void mcpToolSearchSmallCatalogRuleShouldFireForDeferredModeOnFewTools() {
        assertToolSearchRuleFires("ikanos-mcp-tool-search-small-catalog");
    }

    @Test
    public void mcpToolSearchRulesShouldNotFireForACompliantEndpoint() {
        LintResult result = lintFixtureAtSeverity(
            "rules/polychro-mcp-tool-search-compliant.yaml", "info");
        assertTrue(!result.output().contains("ikanos-mcp-tool-search-"),
            "Expected no tool search findings for a compliant document.\n" + result.output());
    }

    // ────────────────────────────────────────────────────────────────
    // MCP tool description rules (#1121)
    // ────────────────────────────────────────────────────────────────

    private static final String TOOL_DESCRIPTION_VIOLATIONS =
        "rules/polychro-mcp-tool-description-violations.yaml";

    private static final String SHARED_TOOL_DESCRIPTIONS =
        "rules/polychro-mcp-tool-description-shared.yaml";

    @Test
    public void mcpToolDescriptionRuleShouldFireForABlankDescriptionOnAListedAdapter() {
        assertReportsAt(TOOL_DESCRIPTION_VIOLATIONS, "ikanos-mcp-tool-description",
            "$.capability.exposes[0].tools.blank-tool");
    }

    @Test
    public void mcpToolDescriptionRuleShouldFireForARefToolWhoseFlowHasNoDescription() {
        assertReportsAt(TOOL_DESCRIPTION_VIOLATIONS, "ikanos-mcp-tool-description",
            "$.capability.exposes[0].tools.undescribed-flow-tool");
    }

    @Test
    public void mcpToolDescriptionRuleShouldFireForAWhitespaceOnlyDescriptionOnARefTool() {
        // The engine inherits the flow's description only when the tool's is null or empty.
        assertReportsAt(TOOL_DESCRIPTION_VIOLATIONS, "ikanos-mcp-tool-description",
            "$.capability.exposes[0].tools.whitespace-ref");
    }

    @Test
    public void mcpToolDescriptionDeferredRuleShouldFireForABlankDescriptionInDeferredMode() {
        assertRuleFires(TOOL_DESCRIPTION_VIOLATIONS, "ikanos-mcp-tool-description-deferred");
        assertReportsAt(TOOL_DESCRIPTION_VIOLATIONS, "ikanos-mcp-tool-description-deferred",
            "$.capability.exposes[1].tools.blank-deferred-tool");
    }

    @Test
    public void mcpToolDescriptionRuleShouldTreatAPinnedToolOfADeferredAdapterAsListed() {
        assertReportsAt(TOOL_DESCRIPTION_VIOLATIONS, "ikanos-mcp-tool-description",
            "$.capability.exposes[1].tools.pinned-tool");
    }

    @Test
    public void mcpToolDescriptionRulesShouldReportEachBlankToolUnderOneRuleOnly() {
        String output = lintFixture(TOOL_DESCRIPTION_VIOLATIONS).output();
        assertFalse(output.lines().anyMatch(line -> line.contains("blank-deferred-tool")
                && line.contains("  ikanos-mcp-tool-description  ")),
            "A deferred tool must be reported by the deferred rule only.\n" + output);
        assertFalse(output.lines().anyMatch(line -> (line.contains(".tools.blank-tool ")
                    || line.contains(".tools.pinned-tool "))
                && line.contains("ikanos-mcp-tool-description-deferred")),
            "A listed or pinned tool must be reported by the listed rule only.\n" + output);
    }

    @Test
    public void mcpToolDescriptionRestatesNameRuleShouldFireForSnakeAndCamelCaseNames() {
        assertReportsAt(TOOL_DESCRIPTION_VIOLATIONS, "ikanos-mcp-tool-description-restates-name",
            "$.capability.exposes[0].tools.sync_application.description");
        assertReportsAt(TOOL_DESCRIPTION_VIOLATIONS, "ikanos-mcp-tool-description-restates-name",
            "$.capability.exposes[0].tools.getForecast.description");
    }

    @Test
    public void mcpToolDescriptionRestatesNameRuleShouldIgnoreInflectedFillerWords() {
        assertReportsAt(TOOL_DESCRIPTION_VIOLATIONS, "ikanos-mcp-tool-description-restates-name",
            "$.capability.exposes[0].tools.list-users.description");
    }

    @Test
    public void mcpToolDescriptionSimilarRuleShouldFireOnTheSecondToolOfAPair() {
        assertReportsAt(TOOL_DESCRIPTION_VIOLATIONS, "ikanos-mcp-tool-description-similar",
            "$.capability.exposes[0].tools.list-closed-incidents.description");
        String output = lintFixture(TOOL_DESCRIPTION_VIOLATIONS).output();
        assertEquals(1, output.lines()
                .filter(line -> line.contains("ikanos-mcp-tool-description-similar")).count(),
            "Expected one finding per similar pair.\n" + output);
    }

    @Test
    public void mcpToolDescriptionRulesShouldNotFireForACompliantDocument() {
        LintResult result = lintFixtureAtSeverity(
            "rules/polychro-mcp-tool-description-compliant.yaml", "info");
        assertFalse(result.output().contains("ikanos-mcp-tool-description"),
            "Expected no tool description findings for a compliant document.\n"
                + result.output());
    }

    @Test
    public void mcpToolDescriptionRuleShouldResolveRefInRootLevelSectionsWithArrayFlows() {
        assertReportsAt(SHARED_TOOL_DESCRIPTIONS, "ikanos-mcp-tool-description",
            "$.exposes[0].tools.undescribed-ref");
    }

    @Test
    public void mcpToolDescriptionRestatesNameRuleShouldFireOnAnInheritedDescription() {
        // tools/list sends the flow's description under the tool's name.
        assertReportsAt(SHARED_TOOL_DESCRIPTIONS, "ikanos-mcp-tool-description-restates-name",
            "$.exposes[0].tools.get-forecast");
    }

    private void assertToolSearchRuleFires(String ruleId) {
        LintResult result = lintFixtureAtSeverity(
            "rules/polychro-mcp-tool-search-violations.yaml", "info");
        assertTrue(result.output().contains(ruleId),
            "Expected lint output to reference " + ruleId + ".\n" + result.output());
    }

    // ────────────────────────────────────────────────────────────────
    // MCP Server Card rules (SEP-2127, #1165)
    // ────────────────────────────────────────────────────────────────

    @Test
    public void mcpCardRulesShouldNotFireOnAValidCard() {
        LintResult result = lintFixtureAtSeverity("rules/polychro-mcp-card-valid.yaml", "info");
        assertTrue(!result.output().contains("ikanos-mcp-card-"),
            "Expected a valid server card not to be flagged.\n" + result.output());
    }

    @ParameterizedTest
    @ValueSource(strings = {"ikanos-mcp-card-name", "ikanos-mcp-card-version",
        "ikanos-mcp-card-description", "ikanos-mcp-card-title", "ikanos-mcp-card-authenticated",
        "ikanos-mcp-card-repository", "ikanos-mcp-card-url"})
    public void mcpCardRuleShouldFireOnItsViolation(String ruleId) {
        LintResult result =
            lintFixtureAtSeverity("rules/polychro-mcp-card-violations.yaml", "info");
        assertTrue(result.output().contains(ruleId),
            "Expected lint output to reference " + ruleId + ".\n" + result.output());
    }

    @Test
    public void mcpCardUrlRuleShouldFireOnAUrlWrittenInTheCapability() throws Exception {
        String fixture = Files.readString(
            projectRoot.resolve("src/test/resources/rules/polychro-mcp-card-valid.yaml"),
            StandardCharsets.UTF_8)
            .replace("url: \"{{PUBLIC_MCP_URL}}\"", "url: \"https://fleet.example.com/mcp\"");
        Path tmpFile = Files.createTempFile("ikanos-mcp-card-url-", ".yml");
        try {
            Files.writeString(tmpFile, fixture, StandardCharsets.UTF_8);

            LintResult result = lint(tmpFile.toAbsolutePath().toString(), "info");

            assertTrue(fixture.contains("https://fleet.example.com/mcp"),
                "the fixture must be rewritten");
            assertTrue(result.output().contains("ikanos-mcp-card-url"),
                "Expected a card url written in the capability to be flagged.\n"
                    + result.output());
        } finally {
            Files.deleteIfExists(tmpFile);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"$.capability.exposes[0].card.url",
        "$.capability.exposes[1].card.url", "$.capability.exposes[2].card.url"})
    public void mcpCardBindsRefRuleShouldFireOnAPlaceholderNoBindDeclaresAsAKey(String path) {
        // [0] an undeclared key, [1] the whole bind namespace, [2] a key its namespace lacks.
        assertRuleFires("rules/polychro-mcp-card-url-unbound.yaml", "ikanos-mcp-card-binds-ref");
        assertReportsAt("rules/polychro-mcp-card-url-unbound.yaml", "ikanos-mcp-card-binds-ref",
            path);
    }

    @Test
    public void mcpCardNameRuleShouldReportAtTheCard() {
        assertReportsAt("rules/polychro-mcp-card-violations.yaml", "ikanos-mcp-card-name",
            "$.capability.exposes[0].card");
    }

    @Test
    public void mcpCardAuthenticatedRuleShouldNotFireUnderForwardedTrust() throws Exception {
        String fixture = Files.readString(
            projectRoot.resolve("src/test/resources/rules/polychro-mcp-card-valid.yaml"),
            StandardCharsets.UTF_8)
            .replace("""
                  authentication:
                    type: "bearer"
                    token: "{{MCP_SERVER_TOKEN}}"
            """, """
                  trust:
                    mode: "forwarded"
                    agentIdentityHeader: "X-Agent-Id"
                    trustedNetworks: ["10.0.0.0/8"]
            """);
        Path tmpFile = Files.createTempFile("ikanos-mcp-card-forwarded-", ".yml");
        try {
            Files.writeString(tmpFile, fixture, StandardCharsets.UTF_8);

            LintResult result = lint(tmpFile.toAbsolutePath().toString(), "info");

            assertTrue(fixture.contains("mode: \"forwarded\""), "the fixture must be rewritten");
            assertFalse(result.output().contains("ikanos-mcp-card-authenticated"),
                "Expected forwarded trust to restrict an authenticated card.\n"
                    + result.output());
        } finally {
            Files.deleteIfExists(tmpFile);
        }
    }

    @Test
    public void mcpCardVersionRuleShouldFireOnAVersionOver255Characters() throws Exception {
        String version = "1.0.0-" + "a".repeat(250);
        String fixture = Files.readString(
            projectRoot.resolve("src/test/resources/rules/polychro-mcp-card-valid.yaml"),
            StandardCharsets.UTF_8)
            .replace("version: \"1.4.0\"", "version: \"" + version + "\"");
        Path tmpFile = Files.createTempFile("ikanos-mcp-card-version-", ".yml");
        try {
            Files.writeString(tmpFile, fixture, StandardCharsets.UTF_8);

            LintResult result = lint(tmpFile.toAbsolutePath().toString(), "info");

            assertTrue(result.output().contains("ikanos-mcp-card-version"),
                "Expected a version over 255 characters to be flagged.\n" + result.output());
        } finally {
            Files.deleteIfExists(tmpFile);
        }
    }

    // ────────────────────────────────────────────────────────────────
    // Agent Skills over MCP rules (SEP-2640)
    // ────────────────────────────────────────────────────────────────

    @Test
    public void mcpSkillAllowedToolsRuleShouldFireWhenSkillDeclaresAllowedTools() {
        LintResult result = lintFixtureAtSeverity("rules/polychro-mcp-skills-violations.yaml",
            "info");
        assertTrue(result.output().contains("ikanos-mcp-skill-allowed-tools"),
            "Expected lint output to reference ikanos-mcp-skill-allowed-tools.\n"
                + result.output());
    }

    @Test
    public void mcpSkillRulesShouldNotFireForCompliantSkill() {
        LintResult result = lintFixtureAtSeverity("rules/polychro-mcp-skills-compliant.yaml",
            "info");
        assertTrue(!result.output().contains("ikanos-mcp-skill-"),
            "Expected no Agent Skills rule findings for a compliant document.\n"
                + result.output());
    }

    @Test
    public void rulesetShouldAcceptSnakeCaseMcpToolNames() {
        LintResult result = lintFixture("rules/polychro-mcp-tool-names-compliant.yaml");
        assertEquals(0, result.exitCode(),
            "#1006: snake_case MCP tool names, and a skill naming them, must lint clean.\n"
                + result.output());
    }

    @Test
    public void rulesetShouldAcceptMcpValidPromptNames() {
        LintResult result = lintFixture("rules/polychro-mcp-prompt-names-compliant.yaml");
        assertEquals(0, result.exitCode(),
            "#1305: snake_case, camelCase and dotted MCP prompt names must lint clean.\n"
                + result.output());
    }

    // ────────────────────────────────────────────────────────────────
    // MCP prompt image and embedded-resource messages (#1212)
    // ────────────────────────────────────────────────────────────────

    private static final String PROMPT_CONTENT_VIOLATIONS =
        "rules/polychro-mcp-prompt-content-violations.yaml";

    @Test
    public void promptResourceRuleShouldFireForUriTheAdapterDoesNotServe() {
        assertReportsAt(PROMPT_CONTENT_VIOLATIONS, "ikanos-mcp-prompt-resource-declared",
            "$.capability.exposes[0].prompts.review-architecture.template[0].resource");
    }

    @Test
    public void promptResourceRuleShouldFireForSkillTheAdapterDoesNotPublish() {
        assertReportsAt(PROMPT_CONTENT_VIOLATIONS, "ikanos-mcp-prompt-resource-declared",
            "$.capability.exposes[0].prompts.review-architecture.template[1].resource");
    }

    @Test
    public void promptResourceRuleShouldFireForLiteralPrefixNoResourceStartsWith() {
        assertReportsAt(PROMPT_CONTENT_VIOLATIONS, "ikanos-mcp-prompt-resource-declared",
            "$.capability.exposes[0].prompts.review-architecture.template[4].resource");
    }

    @Test
    public void promptResourceRuleShouldAcceptUriMatchingResourceTemplate() {
        LintResult result = lintFixture(PROMPT_CONTENT_VIOLATIONS);
        assertEquals(3, findings(result, "ikanos-mcp-prompt-resource-declared"),
            "docs://pages/naming matches docs://pages/{id}: only three findings.\n"
                + result.output());
    }

    @Test
    public void promptImageRuleShouldFireForUnpaddedData() {
        assertReportsAt(PROMPT_CONTENT_VIOLATIONS, "ikanos-mcp-prompt-image-base64",
            "$.capability.exposes[0].prompts.review-architecture.template[5].image.data");
    }

    @Test
    public void promptImageRuleShouldFireForDataThatIsNotBase64() {
        assertReportsAt(PROMPT_CONTENT_VIOLATIONS, "ikanos-mcp-prompt-image-base64",
            "$.capability.exposes[0].prompts.review-architecture.template[3].image.data");
    }

    @Test
    public void rulesetShouldAcceptServedResourcesAndBase64Images() {
        LintResult result = lintFixture("rules/polychro-mcp-prompt-content-compliant.yaml");
        assertEquals(0, result.exitCode(),
            "#1212: served, templated and skill resources, placeholders and base64 images must"
                + " lint clean.\n" + result.output());
    }

    private static final String EMBEDDED_RESOURCE_ASKS_VIOLATIONS =
        "rules/polychro-mcp-embedded-resource-asks-violations.yaml";

    @Test
    public void embeddedResourceAsksRuleShouldFireOnEachPromptAndToolTheEngineRefuses() {
        // The engine refuses each of these prompts and tools at load
        // (McpEmbeddedResourceAsksParityTest)
        LintResult result = lintFixture(EMBEDDED_RESOURCE_ASKS_VIOLATIONS);
        assertEquals(9, findings(result, "ikanos-mcp-embedded-resource-asks"), result.output());
        for (String tool : List.of("confirm-report", "sign-off-report")) {
            assertReportsAt(EMBEDDED_RESOURCE_ASKS_VIOLATIONS, "ikanos-mcp-embedded-resource-asks",
                "$.capability.exposes[0].tools." + tool + ".content[1].resource");
        }
        for (String prompt : List.of("confirm-inline", "review-through-flow", "audit-two-flows",
                "sign-off-upstream", "draft-reply", "list-roots")) {
            assertReportsAt(EMBEDDED_RESOURCE_ASKS_VIOLATIONS, "ikanos-mcp-embedded-resource-asks",
                "$.capability.exposes[0].prompts." + prompt + ".template[0].resource");
        }
        assertReportsAt(EMBEDDED_RESOURCE_ASKS_VIOLATIONS, "ikanos-mcp-embedded-resource-asks",
            "$.capability.exposes[0].prompts.approve-nested.template[1].resource");
    }

    @Test
    public void embeddedResourceAsksRuleShouldAcceptWhatTheEngineLoads() {
        // The engine loads this fixture (McpEmbeddedResourceAsksParityTest)
        LintResult result = lintFixture("rules/polychro-mcp-embedded-resource-asks-compliant.yaml");
        assertEquals(0, result.exitCode(),
            "#1307: placeholders, a static resource declared first and resources that do not"
                + " ask must lint clean.\n" + result.output());
    }

    // ────────────────────────────────────────────────────────────────
    // MCP tool mixed-content results (#1214)
    // ────────────────────────────────────────────────────────────────

    private static final String TOOL_CONTENT_VIOLATIONS =
        "rules/polychro-mcp-tool-content-violations.yaml";

    @Test
    public void toolContentResourceRuleShouldFireForUriTheAdapterDoesNotServe() {
        assertReportsAt(TOOL_CONTENT_VIOLATIONS, "ikanos-mcp-tool-content-resource-declared",
            "$.capability.exposes[0].tools.report.content[0].resource");
    }

    @Test
    public void toolContentResourceRuleShouldFireForLiteralPrefixNoResourceStartsWith() {
        assertReportsAt(TOOL_CONTENT_VIOLATIONS, "ikanos-mcp-tool-content-resource-declared",
            "$.capability.exposes[0].tools.report.content[3].resource");
    }

    @Test
    public void toolContentResourceRuleShouldAcceptUriMatchingResourceTemplate() {
        LintResult result = lintFixture(TOOL_CONTENT_VIOLATIONS);
        assertEquals(2, findings(result, "ikanos-mcp-tool-content-resource-declared"),
            "docs://pages/naming matches docs://pages/{id}: only two findings.\n"
                + result.output());
    }

    @Test
    public void toolContentBase64RuleShouldFireForImageDataThatIsNotBase64() {
        assertReportsAt(TOOL_CONTENT_VIOLATIONS, "ikanos-mcp-tool-content-base64",
            "$.capability.exposes[0].tools.report.content[2].image.data");
    }

    @Test
    public void toolContentBase64RuleShouldFireForUnpaddedAudioData() {
        assertReportsAt(TOOL_CONTENT_VIOLATIONS, "ikanos-mcp-tool-content-base64",
            "$.capability.exposes[0].tools.report.content[4].audio.data");
    }

    @Test
    public void promptContentRulesShouldIgnoreToolContent() {
        LintResult result = lintFixture(TOOL_CONTENT_VIOLATIONS);
        assertEquals(0, findings(result, "ikanos-mcp-prompt-resource-declared")
                + findings(result, "ikanos-mcp-prompt-image-base64"),
            "Tool content is reported by the tool rules only.\n" + result.output());
    }

    @Test
    public void rulesetShouldAcceptServedResourcesAndBase64MediaInToolContent() {
        LintResult result = lintFixture("rules/polychro-mcp-tool-content-compliant.yaml");
        assertEquals(0, result.exitCode(),
            "#1214: text, base64 media, placeholders and served resources must lint clean.\n"
                + result.output());
    }

    @Test
    public void skillAdapterRemovedRuleShouldFireForCapabilityExpose() {
        assertRuleFires("rules/polychro-skill-adapter-removed-violations.yaml",
            "ikanos-skill-adapter-removed");
    }

    @Test
    public void skillAdapterRemovedRuleShouldFireForStandaloneExpose() {
        assertRuleFires("rules/polychro-skill-adapter-removed-standalone-violations.yaml",
            "ikanos-skill-adapter-removed");
    }

    @Test
    public void skillAdapterRemovedRuleShouldNotFireForSkillsOnMcpAdapter() {
        LintResult result = lintFixtureAtSeverity("rules/polychro-mcp-skills-compliant.yaml",
            "info");
        assertTrue(!result.output().contains("ikanos-skill-adapter-removed"),
            "Expected no removed-adapter finding for skills on an MCP adapter.\n"
                + result.output());
    }

    // ────────────────────────────────────────────────────────────────
    // Consumed gRPC rules (consumes type: grpc)
    // ────────────────────────────────────────────────────────────────

    @Test
    public void grpcHttpsThroughTunnelRuleShouldFireOnTheTunneledHttpsEndpointOnly() {
        LintResult result = lintFixture("rules/polychro-grpc-consumes-violations.yaml");
        assertTrue(result.exitCode() != 0,
            "Expected consumed gRPC violations to fail linting.\n" + result.output());
        assertEquals(1, countFindings(result, "ikanos-grpc-https-through-tunnel"),
            "Expected ikanos-grpc-https-through-tunnel on the one https endpoint with a tunnel.\n"
                + result.output());
    }

    @Test
    public void grpcCredentialPlaintextRuleShouldFireForEachCredentialToARemotePlainHost() {
        LintResult result = lintFixture("rules/polychro-grpc-consumes-violations.yaml");
        // authentication, a static Authorization header, a header from a binding, and the
        // userinfo bypass whose real host is evil.com.
        assertEquals(4, countFindings(result, "ikanos-grpc-credential-plaintext"),
            "Expected ikanos-grpc-credential-plaintext on the four credentials.\n"
                + result.output());
    }

    @Test
    public void grpcEndpointRulesShouldNotFireForHttpsLoopbackTunnelOrBindingEndpoints() {
        LintResult result = lintFixtureAtSeverity("rules/polychro-grpc-consumes-compliant.yaml",
            "info");
        assertEquals(0, countFindings(result, "ikanos-grpc-https-through-tunnel"),
            "Expected no https-through-tunnel finding.\n" + result.output());
        assertEquals(0, countFindings(result, "ikanos-grpc-credential-plaintext"),
            "Expected no plaintext-credential finding.\n" + result.output());
    }

    private static long countFindings(LintResult result, String ruleId) {
        return result.output().lines().filter(line -> line.contains(ruleId)).count();
    }

    // ────────────────────────────────────────────────────────────────
    // Consumed MCP rules (consumes type: mcp)
    // ────────────────────────────────────────────────────────────────

    @Test
    public void mcpConsumesEndpointHttpsRuleShouldFireForRemoteHttpAndUserinfoBypass() {
        LintResult result = lintFixture("rules/polychro-mcp-consumes-violations.yaml");
        assertTrue(result.exitCode() != 0,
            "Expected consumed MCP violations to fail linting.\n" + result.output());
        // One finding per offending endpoint: http://example.com and the two userinfo URLs
        // whose real host is evil.com.
        long findings = result.output().lines()
            .filter(line -> line.contains("ikanos-mcp-consumes-endpoint-https"))
            .count();
        assertEquals(3, findings,
            "Expected ikanos-mcp-consumes-endpoint-https on all three endpoints.\n"
                + result.output());
    }

    @Test
    public void mcpConsumedToolHintsRuleShouldFireWhenConsumedToolHasNoHints() {
        LintResult result = lintFixtureAtSeverity("rules/polychro-mcp-consumes-violations.yaml",
            "warn");
        long findings = result.output().lines()
            .filter(line -> line.contains("ikanos-mcp-consumed-tool-hints"))
            .count();
        assertEquals(1, findings,
            "Expected ikanos-mcp-consumed-tool-hints on the one tool without hints.\n"
                + result.output());
    }

    @Test
    public void mcpConsumesRulesShouldNotFireForHttpsOrLoopbackWithHints() {
        LintResult result = lintFixtureAtSeverity("rules/polychro-mcp-consumes-compliant.yaml",
            "info");
        assertTrue(!result.output().contains("ikanos-mcp-consumes-endpoint-https"),
            "Expected no endpoint findings for HTTPS and loopback endpoints.\n"
                + result.output());
        assertTrue(!result.output().contains("ikanos-mcp-consumed-tool-hints"),
            "Expected no hints findings when every consumed tool declares hints.\n"
                + result.output());
    }

    // ────────────────────────────────────────────────────────────────
    // Consumed oauth2 rules (#1217)
    // ────────────────────────────────────────────────────────────────

    @Test
    public void consumedOAuth2TokenEndpointHttpsRuleShouldFireForRemoteHttpAndUserinfoBypass() {
        LintResult result = lintFixture("rules/polychro-consumed-oauth2-violations.yaml");
        assertTrue(result.exitCode() != 0,
            "Expected consumed oauth2 violations to fail linting.\n" + result.output());
        long findings = result.output().lines()
            .filter(line -> line.contains("ikanos-consumed-oauth2-token-endpoint-https"))
            .count();
        assertEquals(3, findings,
            "Expected ikanos-consumed-oauth2-token-endpoint-https on all three endpoints.\n"
                + result.output());
    }

    @Test
    public void consumedOAuth2TokenEndpointHttpsRuleShouldNotFireForHttpsLoopbackOrBinding() {
        LintResult result = lintFixtureAtSeverity("rules/polychro-consumed-oauth2-compliant.yaml",
            "info");
        assertFalse(result.output().contains("ikanos-consumed-oauth2-token-endpoint-https"),
            "Expected no token endpoint findings for HTTPS, loopback and bound endpoints.\n"
                + result.output());
    }

    @Test
    public void consumedOAuth2FieldRulesShouldFireOnEachViolation() {
        String fixture = "rules/polychro-consumed-oauth2-fields-violations.yaml";
        assertEquals(10, countFindings(fixture,
            "ikanos-consumed-oauth2-client-authentication-fields"));
        assertEquals(3, countFindings(fixture, "ikanos-consumed-oauth2-reserved-parameters"));
        assertEquals(4, countFindings(fixture,
            "ikanos-consumed-oauth2-authorization-server"));
    }

    @Test
    public void consumedOAuth2EngineRulesShouldFireOnEachViolation() {
        String fixture = "rules/polychro-consumed-oauth2-engine-violations.yaml";
        assertEquals(6, countFindings(fixture, "ikanos-consumed-oauth2-binds-reference"));
    }

    @Test
    public void consumedOAuth2EngineRulesShouldNotFireOnBoundVariablesOfSupportedOptions() {
        LintResult result = lintFixtureAtSeverity("rules/polychro-consumed-oauth2-compliant.yaml",
            "info");
        assertFalse(result.output().contains("ikanos-consumed-oauth2-binds-reference"),
            result.output());
        assertFalse(result.output().contains("ikanos-consumed-oauth2-client-authentication-fields"),
            result.output());
    }

    @Test
    public void consumedOAuth2FieldRulesShouldNotFireOnCompliantAdapters() {
        LintResult result = lintFixtureAtSeverity("rules/polychro-consumed-oauth2-compliant.yaml",
            "info");
        assertFalse(result.output().contains("ikanos-consumed-oauth2-client-authentication-fields"),
            result.output());
        assertFalse(result.output().contains("ikanos-consumed-oauth2-reserved-parameters"),
            result.output());
        assertFalse(result.output().contains(
            "ikanos-consumed-oauth2-authorization-server"), result.output());
    }

    @Test
    public void consumedOAuth2LoopbackDiscoveryRuleShouldFireOnEachMisuse() {
        assertEquals(5, countFindings("rules/polychro-consumed-oauth2-loopback-violations.yaml",
            "ikanos-consumed-oauth2-loopback-discovery"));
    }

    @Test
    public void consumedOAuth2LoopbackDiscoveryRuleShouldNotFireOnALoopbackHarness() {
        LintResult result = lintFixtureAtSeverity("rules/polychro-consumed-oauth2-compliant.yaml",
            "info");
        assertFalse(result.output().contains("ikanos-consumed-oauth2-loopback-discovery"),
            result.output());
    }

    // ────────────────────────────────────────────────────────────────
    // Cache hint rules (#1022)
    // ────────────────────────────────────────────────────────────────

    @Test
    public void cachePublicCallerDependentRuleShouldWarnOnEachCallerDependentPublicScope() {
        assertEquals(8, countFindings("rules/polychro-cache-hints-violations.yaml",
            "ikanos-cache-public-caller-dependent"));
    }

    @Test
    public void cacheTtlFromUpstreamRuleShouldWarnWhereItHasNoEffect() {
        assertEquals(6, countFindings("rules/polychro-cache-hints-violations.yaml",
            "ikanos-cache-ttl-from-upstream-no-effect"));
    }

    @Test
    public void cacheHintRulesShouldNotFireWhenScopesAreAutoOrPrivate() {
        LintResult result = lintFixtureAtSeverity("rules/polychro-cache-hints-compliant.yaml",
            "info");
        assertEquals(0, result.exitCode(),
            "Expected the compliant cache hints fixture to lint cleanly.\n" + result.output());
        assertFalse(result.output().contains("ikanos-cache-"),
            "Expected no cache hint findings.\n" + result.output());
    }

    // Consumed mtls rules (#379)
    // ────────────────────────────────────────────────────────────────

    @Test
    public void mtlsHttpsRuleShouldFireOnAPlainHttpBaseUri() {
        assertRuleFires("rules/polychro-mtls-violations.yaml", "ikanos-mtls-https-base-uri");
        assertEquals(1, countFindings("rules/polychro-mtls-violations.yaml",
            "ikanos-mtls-https-base-uri"));
    }

    @Test
    public void mtlsBindsRuleShouldFailOnAKeyNoBindingDeclares() {
        assertRuleFires("rules/polychro-mtls-violations.yaml", "ikanos-mtls-binds-reference");
        assertWarnsOn("rules/polychro-mtls-violations.yaml",
            "ikanos-mtls-binds-reference", "'GW_CLIENT_PRIVATE_KEY'");
    }

    @Test
    public void mtlsBindsRuleShouldFailOnAnUndeclaredBindingNamespace() {
        assertWarnsOn("rules/polychro-mtls-violations.yaml",
            "ikanos-mtls-binds-reference", "'vault.GW_CLIENT_CERT'");
    }

    @Test
    public void mtlsBindsRuleShouldFailOnAKeyItsNamespaceDoesNotDeclare() {
        assertWarnsOn("rules/polychro-mtls-violations.yaml",
            "ikanos-mtls-binds-reference", "'partner-mtls.GW_KEY_PASSPHRASE'");
    }

    @Test
    public void mtlsBindsRuleShouldFailOnUnboundServerCertificateAuthorities() {
        assertWarnsOn("rules/polychro-mtls-violations.yaml",
            "ikanos-mtls-binds-reference", "'GW_CA'");
    }

    @Test
    public void mtlsBindsRuleShouldSkipAVariableInsideASectionLikeTheEngine() {
        assertEquals(4, countFindings("rules/polychro-mtls-violations.yaml",
            "ikanos-mtls-binds-reference"));
        LintResult result = lintFixtureAtSeverity("rules/polychro-mtls-violations.yaml", "warn");
        assertFalse(result.output().contains("'GW_EXTRA_CA'"), result.output());
    }

    @Test
    public void mtlsKeyRuleShouldWarnOnAKeyWrittenIntoTheCapabilityOnly() {
        assertWarnsOn("rules/polychro-mtls-violations.yaml",
            "ikanos-mtls-client-private-key-must-bind", "written into the capability");
        // The unbound reference is ikanos-mtls-binds-reference's, at error level
        assertEquals(1, countFindings("rules/polychro-mtls-violations.yaml",
            "ikanos-mtls-client-private-key-must-bind"));
    }

    @Test
    public void mtlsPassphraseRuleShouldWarnOnAPassphraseWrittenIntoTheCapabilityOnly() {
        assertWarnsOn("rules/polychro-mtls-violations.yaml",
            "ikanos-mtls-client-private-key-passphrase-must-bind", "written into the capability");
        assertEquals(1, countFindings("rules/polychro-mtls-violations.yaml",
            "ikanos-mtls-client-private-key-passphrase-must-bind"));
    }

    @Test
    public void mtlsCertificateRuleShouldWarnOnACertificateWrittenIntoTheCapabilityOnly() {
        assertWarnsOn("rules/polychro-mtls-violations.yaml",
            "ikanos-mtls-client-certificate-must-bind", "written into the capability");
        assertEquals(1, countFindings("rules/polychro-mtls-violations.yaml",
            "ikanos-mtls-client-certificate-must-bind"));
    }

    @Test
    public void testRulesetAcceptsShippedMtlsExample() {
        LintResult result = lint(
            "src/main/resources/schemas/examples/capability-mtls-client.yml", "warn");
        assertEquals(0, result.exitCode(),
            "Expected the shipped mtls example to lint clean.\n" + result.output());
    }

    @Test
    public void mtlsRulesShouldNeverQuoteTheLiteralKey() {
        LintResult result = lintFixtureAtSeverity("rules/polychro-mtls-violations.yaml", "warn");
        assertFalse(result.output().contains("not-a-real-key-written-inline"), result.output());
        assertFalse(result.output().contains("not-a-real-passphrase"), result.output());
        assertFalse(result.output().contains("not-a-real-certificate-written-inline"),
            result.output());
    }

    @Test
    public void mtlsRulesShouldNotFireOnBoundMaterialOverHttps() {
        LintResult errors = lintFixture("rules/polychro-mtls-compliant.yaml");
        assertEquals(0, errors.exitCode(),
            "Expected the compliant mtls fixture to pass linting.\n" + errors.output());
        LintResult result = lintFixtureAtSeverity("rules/polychro-mtls-compliant.yaml", "info");
        assertFalse(result.output().contains("ikanos-mtls-"),
            "Expected the compliant mtls fixture to lint clean.\n" + result.output());
    }

    private long countFindings(String fixturePath, String ruleId) {
        LintResult result = lintFixtureAtSeverity(fixturePath, "warn");
        return result.output().lines().filter(line -> line.contains(ruleId)).count();
    }

    // Consumed SQL rules (#1051)
    // ────────────────────────────────────────────────────────────────

    private long findings(LintResult result, String ruleId) {
        return result.output().lines().filter(line -> line.contains(ruleId)).count();
    }

    @Test
    public void sqlNoInlineCredentialsRuleShouldFireForLiteralUsernameAndPassword() {
        LintResult result = lintFixture("rules/polychro-sql-consumes-violations.yaml");
        assertEquals(2, findings(result, "ikanos-sql-no-inline-credentials"),
            "Expected ikanos-sql-no-inline-credentials on username and password.\n"
                + result.output());
    }

    @Test
    public void sqlStatementReadOnlyRuleShouldFireForADeleteStatement() {
        LintResult result = lintFixture("rules/polychro-sql-consumes-violations.yaml");
        assertEquals(1, findings(result, "ikanos-sql-statement-read-only"),
            "Expected ikanos-sql-statement-read-only on the DELETE statement.\n"
                + result.output());
    }

    @Test
    public void sqlPlaceholdersBoundRuleShouldFireForUnmatchedPlaceholderAndUnusedInput() {
        LintResult result = lintFixture("rules/polychro-sql-consumes-violations.yaml");
        assertEquals(2, findings(result, "ikanos-sql-placeholders-bound"),
            "Expected ikanos-sql-placeholders-bound on {{cust-id}} and on customer-id.\n"
                + result.output());
    }

    @Test
    public void sqlPlaceholdersBoundRuleShouldFireForQuotedPlaceholderSectionAndJdbcSyntax() {
        LintResult result = lintFixture("rules/polychro-sql-placeholders-violations.yaml");
        assertEquals(4, findings(result, "ikanos-sql-placeholders-bound"),
            "Expected ikanos-sql-placeholders-bound on '%{{text}}%', {{#active}}, {fn ...}"
                + " and ?.\n" + result.output());
    }

    @Test
    public void sqlPlaceholdersBoundRuleShouldReadAMySqlDoubleDashAsTheEngineDoes() {
        LintResult result = lintFixture("rules/polychro-sql-mysql-comments.yaml");
        assertEquals(1, findings(result, "ikanos-sql-placeholders-bound"),
            "Expected ikanos-sql-placeholders-bound on {{status}} only.\n" + result.output());
        assertTrue(result.output().contains("{{status}}"),
            "Expected the finding on {{status}}, after -- and a no-break space.\n"
                + result.output());
        assertTrue(!result.output().contains("{{note}}"),
            "Expected no finding on {{note}}, after -- and a control character.\n"
                + result.output());
    }

    @Test
    public void sqlStoredProcedureReadOnlyRuleShouldFireWithoutReadOnly() {
        LintResult result = lintFixture("rules/polychro-sql-consumes-violations.yaml");
        assertEquals(1, findings(result, "ikanos-sql-stored-procedure-read-only"),
            "Expected ikanos-sql-stored-procedure-read-only on get-balance.\n"
                + result.output());
    }

    @Test
    public void sqlStoredProcedureParametersRuleShouldFireForAGapAndOutParametersOnAStatement() {
        LintResult result = lintFixture("rules/polychro-sql-consumes-violations.yaml");
        assertEquals(2, findings(result, "ikanos-sql-stored-procedure-parameters"),
            "Expected ikanos-sql-stored-procedure-parameters on get-balance and total.\n"
                + result.output());
    }

    @Test
    public void sqlWriteStatementRuleShouldFireForATruncate() {
        LintResult result = lintFixture("rules/polychro-sql-consumes-violations.yaml");
        assertEquals(1, findings(result, "ikanos-sql-write-statement"),
            "Expected ikanos-sql-write-statement on empty-orders." + System.lineSeparator()
                + result.output());
    }

    @Test
    public void sqlWriteExposureRuleShouldFireForAReadOnlyToolAndARestGet() {
        LintResult result = lintFixture("rules/polychro-sql-consumes-violations.yaml");
        assertEquals(2, findings(result, "error  ikanos-sql-write-exposure"),
            "Expected ikanos-sql-write-exposure on the MCP tool and the REST GET."
                + System.lineSeparator() + result.output());
    }

    @Test
    public void sqlWriteExposureRuleShouldFollowStepsRefsResourcesAndFlows() {
        LintResult result = lintFixture("rules/polychro-sql-write-exposure-indirect.yaml");
        assertTrue(result.exitCode() != 0, "a write exposed as safe fails the lint");
        assertEquals(4, findings(result, "error  ikanos-sql-write-exposure"),
            "Expected ikanos-sql-write-exposure on the step, the ref, the resource and the safe"
                + " flow." + System.lineSeparator() + result.output());
    }

    @Test
    public void sqlWriteExposureRuleShouldFollowTheDoOfAForEachStep() {
        LintResult result = lintFixture("rules/polychro-sql-write-exposure-foreach.yaml");
        assertEquals(1, findings(result, "error  ikanos-sql-write-exposure"),
            "Expected ikanos-sql-write-exposure on the readOnly tool whose forEach do writes."
                + System.lineSeparator() + result.output());
    }

    @Test
    public void sqlWriteExposureRuleShouldFireForWriteToolsInheritingReadOnly() {
        LintResult result = lintFixture(
            "rules/polychro-sql-write-exposure-inherited-violations.yaml");
        assertTrue(result.exitCode() != 0, "a write tool inheriting readOnly fails the lint");
        assertEquals(3, findings(result, "error  ikanos-sql-write-exposure"),
            "Expected ikanos-sql-write-exposure on the call, the step and the ref tools."
                + System.lineSeparator() + result.output());
    }

    @Test
    public void sqlWriteExposureRuleShouldNotFireForWriteToolsOverridingInheritedReadOnly() {
        LintResult result = lintFixtureAtSeverity(
            "rules/polychro-sql-write-exposure-inherited-compliant.yaml", "warn");
        assertEquals(0, findings(result, "ikanos-sql-write-exposure"),
            "Expected no ikanos-sql-write-exposure." + System.lineSeparator() + result.output());
    }

    @Test
    public void sqlRulesShouldNotFireForBoundCredentialsAndMatchedReadStatements() {
        LintResult result = lintFixtureAtSeverity("rules/polychro-sql-consumes-compliant.yaml",
            "info");
        assertTrue(!result.output().contains("ikanos-sql-"),
            "Expected no consumed SQL findings.\n" + result.output());
    }

    // ────────────────────────────────────────────────────────────────
    // Structured JSON body marker rules (#1132)
    // ────────────────────────────────────────────────────────────────

    @Test
    public void bodyMarkersRuleShouldFireForEachMisusedMarker() {
        LintResult result = lintFixture("rules/polychro-body-markers-violations.yaml");
        assertTrue(result.exitCode() != 0, "a misused body marker fails the lint");
        assertEquals(9, findings(result, "ikanos-body-markers"),
            "Expected ikanos-body-markers on the root $onlyIf, the placeholder and kebab names,"
                + " $keep: false, the $first beside a member, the empty $first, the scalar"
                + " variant, the variant after the fallback and the form field.\n"
                + result.output());
        assertTrue(result.output().contains("write it 'is_escorted'"), result.output());
    }

    @Test
    public void bodyOnlyIfAmbiguousRuleShouldFireForANameThatMatchesTwoInputs() {
        LintResult result = lintFixture("rules/polychro-body-markers-violations.yaml");
        assertEquals(3, findings(result, "ikanos-body-onlyif-ambiguous"),
            "Expected is_admin, is_lead (a tool with no call) and is_retired (inputs from a"
                + " set).\n" + result.output());
        assertTrue(result.output().contains("'is_admin' matches more than one name"
            + " (is-admin, is_admin)"), result.output());
        assertTrue(result.output().contains("'is_lead' matches more than one name"
            + " (is-lead, is_lead)"), result.output());
        assertTrue(result.output().contains("'is_retired' matches more than one name"
            + " (is-retired, is_retired)"), result.output());
    }

    @Test
    public void bodyOnlyIfClaimsCachePublicRuleShouldFireForAPublicResourceReachingAClaim() {
        LintResult result = lintFixture("rules/polychro-body-markers-violations.yaml");
        assertEquals(6, findings(result, "ikanos-body-onlyif-claims-cache-public"),
            "Expected the resource that calls registry.roster, the one that reaches it"
                + " through a flow, and those that call it in a parallel track, a forEach do"
                + " and a choice path.\n"
                + result.output());
    }

    @Test
    public void bodyOnlyIfUnknownInputRuleShouldWarnForANameTheCallerDoesNotDeclare() {
        LintResult result = lintFixtureAtSeverity("rules/polychro-body-markers-violations.yaml",
            "warn");
        assertEquals(1, findings(result, "warn  ikanos-body-onlyif-unknown-input"),
            result.output());
        assertTrue(result.output().contains("'silent' is not one of its inputs"),
            result.output());
    }

    @Test
    public void bodyMarkerRulesShouldNotFireForWellFormedMarkersAndDeclaredInputs() {
        LintResult result = lintFixtureAtSeverity("rules/polychro-body-markers-compliant.yaml",
            "info");
        assertTrue(!result.output().contains("ikanos-body-"),
            "Expected no body marker findings.\n" + result.output());
    }

    @Test
    public void bodyMarkerRulesShouldFireForTheShapedBodyOfAnOasOperation() {
        // #1427: a type oas operation that shapes its body gets the body checks of an http one
        LintResult result = lintFixtureAtSeverity(
            "rules/polychro-body-markers-oas-violations.yaml", "warn");
        assertEquals(2, findings(result, "ikanos-body-markers"),
            "Expected ikanos-body-markers on the root $onlyIf and the placeholder.\n"
                + result.output());
        assertEquals(1, findings(result, "ikanos-body-onlyif-ambiguous"),
            "Expected is_lead, for promote, a tool with no call.\n" + result.output());
        assertEquals(1, findings(result, "ikanos-body-onlyif-claims-cache-public"),
            "Expected the public resource roster.\n" + result.output());
        assertEquals(0, findings(result, "ikanos-body-onlyif-unknown-input"),
            "Expected no unknown input: the contract file may give silent.\n"
                + result.output());
    }

    @Test
    public void bodyMarkerRulesShouldNotFireForAWellShapedOasBody() {
        LintResult result = lintFixtureAtSeverity(
            "rules/polychro-body-markers-oas-compliant.yaml", "info");
        assertTrue(!result.output().contains("ikanos-body-"),
            "Expected no body marker findings.\n" + result.output());
    }

    @Test
    public void sqlNoUrlCredentialsRuleShouldFireForAPasswordInTheUrl() {
        LintResult result = lintFixture("rules/polychro-sql-credentials-violations.yaml");
        assertEquals(2, findings(result, "ikanos-sql-no-url-credentials"),
            "Expected ikanos-sql-no-url-credentials on password= and on user:password@.\n"
                + result.output());
    }

    @Test
    public void sqlNoInlineCredentialsRuleShouldFireForALiteralPasswordProperty() {
        LintResult result = lintFixture("rules/polychro-sql-credentials-violations.yaml");
        assertEquals(1, findings(result, "ikanos-sql-no-inline-credentials"),
            "Expected ikanos-sql-no-inline-credentials on connection.properties.password.\n"
                + result.output());
    }

    @Test
    public void sqlStatementReadOnlyRuleShouldAcceptAParenthesizedSelect() {
        LintResult result = lintFixture("rules/polychro-sql-credentials-violations.yaml");
        assertEquals(0, findings(result, "ikanos-sql-statement-read-only"),
            "Expected no ikanos-sql-statement-read-only on (select ...).\n" + result.output());
    }

    // ────────────────────────────────────────────────────────────────
    // Flow composition rules (#794)
    // ────────────────────────────────────────────────────────────────

    @Test
    public void namespacesUniqueRuleShouldFireWhenAggregateReusesConsumedNamespace() {
        assertRuleFires("rules/polychro-flow-calls-violations.yaml", "ikanos-namespaces-unique");
    }

    @Test
    public void namespacesUniqueRuleShouldFireWhenImportedAliasReusesAggregateNamespace() {
        assertRuleFires("rules/polychro-namespace-alias-collision.yaml",
            "ikanos-namespaces-unique");
    }

    @Test
    public void flowCallTargetExistsRuleShouldFireWhenCalledFlowIsMissing() {
        assertRuleFires("rules/polychro-flow-calls-violations.yaml",
            "ikanos-flow-call-target-exists");
    }

    @Test
    public void flowCallNoCycleRuleShouldFireWhenFlowsCallEachOther() {
        assertRuleFires("rules/polychro-flow-calls-violations.yaml", "ikanos-flow-call-no-cycle");
    }

    @Test
    public void exposesCallNotFlowRuleShouldFireWhenToolCallsAFlow() {
        assertRuleFires("rules/polychro-flow-calls-violations.yaml",
            "ikanos-exposes-call-not-flow");
    }

    @Test
    public void flowCallSemanticsRuleShouldFireWhenAToolsHintsPromiseMoreThanTheFlowsItsStepsCall() {
        // #828: a call step may reach a flow, but the tool's resolved readOnly / idempotent
        // hints must hold for that flow, as for a flow calling another flow.
        LintResult result = lintFixture("rules/polychro-tool-hints-flow-steps.yaml");
        // Exactly these: quote's flow is safe, pay claims nothing, pay-destructive resolves
        // readOnly to false, and the resource and the REST operation have no hints.
        assertEquals(List.of(
                "$.capability.exposes[0].tools.pay-idempotent.hints.idempotent",
                "$.capability.exposes[0].tools.pay-read-only.hints.readOnly",
                "$.capability.exposes[1].tools.pay-by-default"),
            result.output().lines()
                .filter(line -> line.contains("ikanos-flow-call-semantics-conservative"))
                .map(line -> line.substring(0, line.indexOf("  "))).sorted().toList(),
            result.output());
    }

    @Test
    public void exposesCallNotFlowRuleShouldLetACallStepReachAFlow() {
        // #828: only the unit's own call: is refused; a call step may name a flow.
        LintResult result = lintFixture("rules/polychro-tool-hints-flow-steps.yaml");
        assertEquals(0, findings(result, "ikanos-exposes-call-not-flow"), result.output());
    }

    @Test
    public void flowCallSemanticsRuleShouldFireWhenSafeFlowCallsUnsafeOperation() {
        assertRuleFires("rules/polychro-flow-calls-violations.yaml",
            "ikanos-flow-call-semantics-conservative");
    }

    @Test
    public void flowCallTargetExistsRuleShouldFireForACallInsideAForEachDo() {
        assertRuleFires("rules/polychro-foreach-flow-calls.yaml",
            "ikanos-flow-call-target-exists");
    }

    @Test
    public void flowCallRulesShouldNotFireForCompliantComposition() {
        LintResult result = lintFixture("rules/polychro-flow-calls-compliant.yaml");
        String output = result.output();
        assertTrue(!output.contains("ikanos-flow-call-")
                && !output.contains("ikanos-exposes-call-not-flow")
                && !output.contains("ikanos-namespaces-unique"),
            "Expected no flow composition findings for a compliant document.\n" + output);
    }

    // ────────────────────────────────────────────────────────────────
    // Shared definitions (#910)
    // ────────────────────────────────────────────────────────────────

    @Test
    public void definitionsReferenceRuleShouldFireOnUnknownAndWrongKindReferences() {
        LintResult result = lintFixture("rules/polychro-definitions-violations.yaml");
        String output = result.output();
        assertTrue(result.exitCode() != 0, output);
        assertTrue(output.contains("Unknown input parameter set 'missing-in-aggregate'"), output);
        assertTrue(output.contains("Unknown input parameter set 'key'. MCP adapter 'tools'"),
            "A tool must not reach an aggregate's definitions.\n" + output);
        assertTrue(output.contains("'date-range' is a schema, not an input parameter set"),
            output);
        assertTrue(output.contains("'odata-list' is an input parameter set, not a schema"),
            output);
    }

    @Test
    public void definitionsReferenceRuleShouldFireOnNamesInheritedFromObjectPrototype() {
        LintResult result = lintFixture("rules/polychro-definitions-violations.yaml");
        String output = result.output();
        assertTrue(output.contains("Unknown input parameter set 'constructor'"), output);
        assertTrue(output.contains("Unknown schema 'toString'"), output);
    }

    @Test
    public void definitionsSetConflictRuleShouldFireWhenTwoSetsDeclareTheSameInput() {
        assertRuleFires("rules/polychro-definitions-violations.yaml",
            "ikanos-definitions-set-conflict");
    }

    @Test
    public void definitionsSchemaCycleRuleShouldFireWhenSchemasReferenceEachOther() {
        assertRuleFires("rules/polychro-definitions-violations.yaml",
            "ikanos-definitions-schema-no-cycle");
    }

    @Test
    public void definitionsUnusedRuleShouldWarnOnDefinitionsNoUnitUses() {
        LintResult result = lintFixture("rules/polychro-definitions-violations.yaml");
        assertTrue(result.output().contains("ikanos-definitions-unused")
                && result.output().contains("'never-used', which no tool uses"),
            result.output());
    }

    @Test
    public void definitionsOutputKeywordsRuleShouldNoteKeywordsAnOutputDoesNotCarry() {
        LintResult result = lintFixture("rules/polychro-definitions-violations.yaml");
        String output = result.output();
        assertTrue(output.contains("ikanos-definitions-output-keywords"), output);
        assertTrue(output.contains("Schema 'order' is used in an orchestrated output, which does"
            + " not carry its keywords description, enum, format, required."), output);
        assertTrue(output.contains("Schema 'closed' is used in an orchestrated output, which does"
            + " not carry its keywords additionalProperties."), output);
    }

    @Test
    public void definitionsRulesShouldNotFireForCompliantDefinitions() {
        LintResult result = lintFixtureAtSeverity("rules/polychro-definitions-compliant.yaml",
            "warn");
        assertEquals(0, result.exitCode(), result.output());
        assertFalse(result.output().contains("ikanos-definitions-"), result.output());
    }

    // ────────────────────────────────────────────────────────────────
    // Schemas in mapped outputs (#1036)
    // ────────────────────────────────────────────────────────────────

    @Test
    public void definitionsMappingsRuleShouldFireOnAnUnboundScalarOrArray() {
        LintResult result = lintFixture("rules/polychro-definitions-mapped-violations.yaml");
        String output = result.output();
        assertTrue(result.exitCode() != 0, output);
        assertTrue(output.contains("'schema: ship' leaves paths unbound: crew, crew[].fullName."),
            output);
    }

    @Test
    public void definitionsMappingsRuleShouldFireOnAPathTheSchemaDoesNotHave() {
        assertTrue(lintFixture("rules/polychro-definitions-mapped-violations.yaml").output()
            .contains("'schema: ship' has no path 'flag'. Its paths are imo, crew, crew[],"
                + " crew[].fullName."));
    }

    @Test
    public void definitionsMappingsRuleShouldFireOnAValueThatIsNotAJsonPath() {
        assertTrue(lintFixture("rules/polychro-definitions-mapped-violations.yaml").output()
            .contains("'schema: ship' binds 'imo' to a value that is not a JSONPath"));
    }

    @Test
    public void definitionsMappingsRuleShouldFireOnASchemaWithoutMappings() {
        assertTrue(lintFixture("rules/polychro-definitions-mapped-violations.yaml").output()
            .contains("'schema: ship' in a mapped (call-mode) output needs 'mappings'"));
    }

    @Test
    public void definitionsMappingsRuleShouldFireOnMappingsWithoutASchema() {
        assertTrue(lintFixture("rules/polychro-definitions-mapped-violations.yaml").output()
            .contains("'mappings' binds a schema, so it needs 'schema:' beside it."));
    }

    @Test
    public void definitionsMappingsRuleShouldFireOnAPropertyAPathCannotAddress() {
        assertTrue(lintFixture("rules/polychro-definitions-mapped-violations.yaml").output()
            .contains("'schema: odd' has properties that a path cannot address, as their name"
                + " contains '.', '[' or ']': call.sign."));
    }

    @Test
    public void definitionsMappingsRuleShouldFireOnAnArraySchemaReadFromNowhere() {
        assertTrue(lintFixture("rules/polychro-definitions-mapped-violations.yaml").output()
            .contains("'schema: tags' leaves paths unbound: (the output itself: set 'mapping'"
                + " beside 'schema:')."));
    }

    @Test
    public void definitionsOutputKeywordsRuleShouldNoteKeywordsAMappedOutputDoesNotCarry() {
        assertTrue(lintFixture("rules/polychro-definitions-mapped-violations.yaml").output()
            .contains("Schema 'ship' is used in a mapped output, which does not carry its"
                + " keywords format."));
    }

    @Test
    public void definitionsMappingsRuleShouldStopAtASchemaThatReferencesItself() {
        // Two self-references per level: an unbounded walk would never end
        LintResult result = assertTimeoutPreemptively(java.time.Duration.ofSeconds(60),
            () -> lintFixture("rules/polychro-definitions-mapped-violations.yaml"));
        String output = result.output();
        assertTrue(output.contains("ikanos-definitions-schema-no-cycle"), output);
        assertFalse(output.contains("'schema: tree' leaves paths unbound"), output);
    }

    @Test
    public void definitionsMappingsRuleShouldFireOnAnUnboundObjectWithoutProperties() {
        assertTrue(lintFixture("rules/polychro-definitions-mapped-violations.yaml").output()
            .contains("'schema: record' leaves paths unbound: metadata."));
    }

    @Test
    public void definitionsMappingsRuleShouldFireOnABindingTheRuntimeNeverReads() {
        assertTrue(lintFixture("rules/polychro-definitions-mapped-violations.yaml").output()
            .contains("'schema: ship' binds crew[], which the runtime never reads"));
    }

    @Test
    public void definitionsMappingsRuleShouldFireOnAMappingBesideASchemaOnAnOutputObject() {
        assertTrue(lintFixture("rules/polychro-definitions-mapped-violations.yaml").output()
            .contains("'mapping' beside 'schema: record' has no effect: an output object is"
                + " read from the response root."));
    }

    @Test
    public void definitionsMappingsRuleShouldFireOnSelectBesideASchemaOnAnOutputObject() {
        assertTrue(lintFixture("rules/polychro-definitions-mapped-violations.yaml").output()
            .contains("'select' beside 'schema: record' has no effect: an output object is"
                + " read from the response root."));
    }

    @Test
    public void definitionsMappingsRuleShouldFireOnSelectingOneElementOfAFilterForAnArray() {
        String output = lintFixture("rules/polychro-definitions-mapped-violations.yaml").output();
        assertTrue(output.lines().anyMatch(line -> line.contains("select-one-tag")
                && line.contains("'select: first' beside 'schema: tags' keeps one match of a"
                    + " mapping that ends with a filter or a wildcard")), output);
    }

    @Test
    public void definitionsMappingsRuleShouldFireOnAnOutputObjectWithoutProperties() {
        assertTrue(lintFixture("rules/polychro-definitions-mapped-violations.yaml").output()
            .contains("'schema: meta' is an object without properties, which as an output"
                + " without a 'mapping' always returns an empty object."));
    }

    @Test
    public void definitionsMappingsRuleShouldFireOnASchemaBelowInlineNestedArrays() {
        assertTrue(lintFixture("rules/polychro-definitions-mapped-violations.yaml").output()
            .contains("'schema: record' sits in the items of a nested array, which the runtime"
                + " passes through as they are"));
    }

    @Test
    public void definitionsMappingsRuleShouldFireOnABindingBelowNestedArraysInASchema() {
        assertTrue(lintFixture("rules/polychro-definitions-mapped-violations.yaml").output()
            .contains("'schema: grid' binds rows[][].value, which the runtime never reads"));
    }

    @Test
    public void definitionsMappingsRuleShouldFireOnASchemaInAnMcpResourceOutput() {
        assertTrue(lintFixture("rules/polychro-definitions-mapped-violations.yaml").output()
            .contains("MCP adapter 'fleet', resource 'flagship': 'schema:', 'mappings' and"
                + " 'mappingSets' are not supported in an MCP resource output."));
    }

    @Test
    public void definitionsMappingsRuleShouldRejectSchemasInMocksWithoutBindingThem() {
        // Mocks return static values: a schema there is rejected, never bound
        String output = lintFixture("rules/polychro-definitions-mapped-violations.yaml").output();
        assertTrue(output.lines().anyMatch(line -> line.contains("get-cargo")
                && line.contains("'schema:', 'mappings' and 'mappingSets' are not allowed in a"
                    + " mock output")),
            output);
        assertFalse(output.contains("'schema: load'"), output);
    }

    @Test
    public void definitionsMappingsRuleShouldBindMapFormOutputsOfARefTool() {
        // A ref tool's own outputs map its flow's result, whatever their form
        String output = lintFixture("rules/polychro-definitions-mapped-violations.yaml").output();
        assertTrue(output.lines().anyMatch(line -> line.contains("ref-map-form")
                && line.contains("'schema: record' in a mapped (call-mode) output needs"
                    + " 'mappings'")), output);
    }

    @Test
    public void definitionsMappingsRuleShouldBindMapFormOutputsOfARefRestOperation() {
        // A ref operation's own outputs map its flow's result, whatever their form
        assertTrue(lintFixture("rules/polychro-definitions-mapped-violations.yaml").output()
            .contains("'schema: cargo' in a mapped (call-mode) output needs 'mappings'"));
    }

    @Test
    public void definitionsMappingsRuleShouldFireOnAKeyBesideASchemaInARefToolOutput() {
        // The JSON Schema leaves a ref tool's outputs open: the rule checks the keys itself
        String output = lintFixture("rules/polychro-definitions-mapped-violations.yaml").output();
        assertTrue(output.lines().anyMatch(line -> line.contains("ref-extra-key")
                && line.contains("'schema: tags' takes only 'mappings', 'mappingSets', 'mapping'"
                    + " and 'select' in a mapped output, found [description].")), output);
    }

    @Test
    public void definitionsRulesShouldReadItemsAsTheEngineReadsThem() {
        // A list reads as its first entry, a map of objects as named declarations
        String output = lintFixture("rules/polychro-definitions-mapped-violations.yaml").output();
        assertTrue(output.lines().anyMatch(line -> line.contains("ref-list-items")
                && line.contains("Unknown schema 'nope-in-list'.")), output);
        assertTrue(output.lines().anyMatch(line -> line.contains("ref-named-items")
                && line.contains("'schema: record' in a mapped (call-mode) output needs")), output);
    }

    @Test
    public void definitionsReferenceRuleShouldFireOnAnUnknownSchemaUnderValues() {
        String output = lintFixture("rules/polychro-definitions-mapped-violations.yaml").output();
        assertTrue(output.lines().anyMatch(line -> line.contains("values-unknown")
                && line.contains("Unknown schema 'nope-values'.")), output);
    }

    @Test
    public void definitionsMappingsRuleShouldFireOnAJsonSchemaRefInARefToolOutput() {
        String output = lintFixture("rules/polychro-definitions-mapped-violations.yaml").output();
        assertTrue(output.lines().anyMatch(line -> line.contains("ref-json-ref")
                && line.contains("'$ref' is not supported. Reference a schema of the definitions"
                    + " by its bare name, with 'schema: name'.")), output);
    }

    @Test
    public void definitionsMappingsRuleShouldSpendOneBudgetAcrossTheBindingsOfANamespace() {
        // Each binding stays under the budget alone; together they exceed it, as in the engine
        String output = lintFixture("rules/polychro-definitions-mapped-budget.yaml").output();
        List<String> lines = output.lines()
            .filter(line -> line.contains("its definitions expand to more than 100000")).toList();
        assertEquals(1, lines.size(), output);
        assertTrue(lines.get(0).contains("second-grid"), output);
    }

    @Test
    public void definitionsRulesShouldNotFireForCompliantMappedOutputs() {
        LintResult result = lintFixtureAtSeverity(
            "rules/polychro-definitions-mapped-compliant.yaml", "warn");
        assertEquals(0, result.exitCode(), result.output());
        assertFalse(result.output().contains("ikanos-definitions-"), result.output());
    }

    // ────────────────────────────────────────────────────────────────
    // Mapping sets in mapped outputs (#1133)
    // ────────────────────────────────────────────────────────────────

    private static final String MAPPING_SETS =
        "rules/polychro-definitions-mapping-sets-violations.yaml";

    @Test
    public void definitionsReferenceRuleShouldFireOnAnUnknownMappingSet() {
        String output = lintFixture(MAPPING_SETS).output();
        assertTrue(output.contains("Unknown mapping set 'ship-from-crm'. MCP adapter 'fleet'"
            + " declares ship-from-registry, ship-with-owner, ship-static, never-used,"
            + " empty-set, mock-only, crew-items, crew-names."), output);
        assertFalse(output.lines().anyMatch(line -> line.contains("unknown-set")
            && line.contains("leaves paths unbound")), output);
    }

    @Test
    public void definitionsRulesShouldBoundTheTextQuotedFromLongMappingSetPaths() {
        String output = lintFixture("rules/polychro-definitions-mapping-sets-long-paths.yaml")
            .output();
        // The long path is cut at 100 characters, and the schema's 13 paths are quoted 10 at a time
        assertTrue(output.lines().anyMatch(line -> line.contains("'schema: ship' has no path '"
            + "p".repeat(100) + "...' (mapping set 'wide'). Its paths are imo, p0, p1, p2, p3,"
            + " p4, p5, p6, p7, p8 and 3 more.")), output);
        // The names an unknown reference quotes are bounded too: 13 declared, 10 shown
        assertTrue(output.lines().anyMatch(line -> line.contains("Unknown mapping set 'typo'.")
            && line.contains(" and 3 more.")), output);
        assertFalse(output.contains("p".repeat(101)), output);
    }

    @Test
    public void definitionsReferenceRuleShouldFireOnASchemaListedAsAMappingSet() {
        assertTrue(lintFixture(MAPPING_SETS).output()
            .contains("'ship' is a schema, not a mapping set. Use it with 'schema: ship'."));
    }

    @Test
    public void definitionsMappingsRuleShouldNameTheMappingSetOfAPathTheSchemaDoesNotHave() {
        assertTrue(lintFixture(MAPPING_SETS).output()
            .contains("'schema: ship' has no path 'owner' (mapping set 'ship-with-owner')."
                + " Its paths are imo, flag."));
    }

    @Test
    public void definitionsMappingsRuleShouldFireOnceOnAMappingSetValueThatIsNotAJsonPath() {
        String output = lintFixture(MAPPING_SETS).output();
        assertEquals(1, output.lines().filter(line -> line.contains(
            "mapping set 'ship-static' binds 'imo' to a value that is not a JSONPath")).count(),
            output);
        assertFalse(output.contains("'schema: ship' binds 'imo'"), output);
    }

    @Test
    public void definitionsMappingsRuleShouldFireOnMappingSetsWithoutASchema() {
        assertTrue(lintFixture(MAPPING_SETS).output()
            .contains("'mappingSets' binds a schema, so it needs 'schema:' beside it."));
    }

    @Test
    public void definitionsMappingsRuleShouldFireOnMappingSetsInAMockOutput() {
        String output = lintFixture(MAPPING_SETS).output();
        assertTrue(output.lines().anyMatch(line -> line.contains("mock-ship")
            && line.contains("'schema:', 'mappings' and 'mappingSets' are not allowed in a mock"
                + " output")), output);
    }

    @Test
    public void definitionsUnusedRuleShouldWarnOnAMappingSetNoUnitUses() {
        String output = lintFixture(MAPPING_SETS).output();
        assertTrue(output.contains("declares the mapping set 'never-used', which no tool uses."),
            output);
        assertFalse(output.contains("mapping set 'ship-from-registry', which no tool uses"),
            output);
    }

    @Test
    public void definitionsMappingsRuleShouldFireOnAMappingSetThatDeclaresNoMapping() {
        assertTrue(lintFixture(MAPPING_SETS).output().contains("MCP adapter 'fleet', mapping set"
            + " 'empty-set' declares no mapping. Declare it as a map of paths to JSONPaths."));
    }

    @Test
    public void definitionsUnusedRuleShouldNotWarnOnAMappingSetListedOnlyWhereItIsRejected() {
        String output = lintFixture(MAPPING_SETS).output();
        assertFalse(output.contains("mapping set 'mock-only', which no tool uses"), output);
    }

    @Test
    public void definitionsRulesShouldReadASingleMappingSetNameAsAList() {
        String output = lintFixture(MAPPING_SETS).output();
        assertFalse(output.lines().anyMatch(line -> line.contains("single-name")
            && line.contains("ikanos-definitions-")), output);
    }

    @Test
    public void definitionsMappingsRuleShouldNameTheMappingSetOfABindingTheRuntimeNeverReads() {
        String output = lintFixture(MAPPING_SETS).output();
        assertTrue(output.lines().anyMatch(line -> line.contains("set-never-read")
            && line.contains("'schema: crewed' binds crew[] (mapping set 'crew-items'), which the"
                + " runtime never reads")), output);
    }

    @Test
    public void definitionsReferenceRuleShouldFireOnAnUnknownMappingSetUnderValues() {
        String output = lintFixture(MAPPING_SETS).output();
        assertTrue(output.lines().anyMatch(line -> line.contains("values-typo")
            && line.contains("Unknown mapping set 'ship-from-typo'.")), output);
    }

    @Test
    public void definitionsReferenceRuleShouldReadANumericMappingSetNameAsItsText() {
        String output = lintFixture(MAPPING_SETS).output();
        assertTrue(output.lines().anyMatch(line -> line.contains("numeric-name")
            && line.contains("Unknown mapping set '1'.")), output);
    }

    @Test
    public void definitionsReferenceRuleShouldFireOnAnUnknownMappingSetOfARestAdapter() {
        String output = lintFixture(MAPPING_SETS).output();
        assertTrue(output.lines().anyMatch(line -> line.contains("rest-unknown-set")
            && line.contains("Unknown mapping set 'ship-from-rest-typo'. REST adapter"
                + " 'fleet-rest' declares ship-from-registry, rest-never-used.")), output);
    }

    @Test
    public void definitionsUnusedRuleShouldWarnOnAMappingSetNoRestOperationUses() {
        String output = lintFixture(MAPPING_SETS).output();
        assertTrue(output.contains("REST adapter 'fleet-rest' declares the mapping set"
            + " 'rest-never-used', which no resource or operation uses."), output);
        assertFalse(output.contains("'fleet-rest' declares the mapping set 'ship-from-registry'"),
            output);
    }

    @Test
    public void definitionsMappingsRuleShouldChargeTheEntriesOfAMappingSetToTheBudget() {
        // The grids spend 99,996 declarations; the last binding's schema (3) fits, its schema
        // and its set's two entries (5) do not, as in the engine
        String output = lintFixture("rules/polychro-definitions-mapping-sets-budget.yaml")
            .output();
        List<String> lines = output.lines()
            .filter(line -> line.contains("its definitions expand to more than 100000")).toList();
        assertEquals(1, lines.size(), output);
        assertTrue(lines.get(0).contains("ship-from-set"), output);
    }

    @Test
    public void definitionsMappingsRuleShouldChargeTheEntriesOfAMappingSetInAStepMapping() {
        // The grids spend 99,996 declarations; the steps-mode entry's set of five entries does
        // not fit, as in the engine
        String output = lintFixture("rules/polychro-definitions-step-mapping-sets-budget.yaml")
            .output();
        List<String> lines = output.lines()
            .filter(line -> line.contains("its definitions expand to more than 100000")).toList();
        assertEquals(1, lines.size(), output);
        assertTrue(lines.get(0).contains("fleet-from-set"), output);
    }

    @Test
    public void definitionsMappingsRuleShouldChargeTheTextAStepMappingSetUseComposes() {
        // The grids spend 99,996 declarations and the set's four entries fit; the leaf's value
        // composes the three 1,022-character values bound along its path, three declarations
        // more, as in the engine
        String output = lintFixture(
            "rules/polychro-definitions-step-mapping-sets-composed-budget.yaml").output();
        List<String> lines = output.lines()
            .filter(line -> line.contains("its definitions expand to more than 100000")).toList();
        assertEquals(1, lines.size(), output);
        assertTrue(lines.get(0).contains("fleet-from-nested-set"), output);
    }

    @Test
    public void definitionsMappingsRuleShouldBoundMappingSetTextAndStepMappingTargets() {
        String output = lintFixture("rules/polychro-definitions-step-mapping-sets-limits.yaml")
            .output();
        // A set is reported where declared when a path nests too deep, or a path or value is long
        assertTrue(output.lines().anyMatch(line -> line.contains("mapping set 'too-deep' binds the"
            + " path [") && line.contains("nested deeper than 64 levels")), output);
        assertTrue(output.lines().anyMatch(line -> line.contains("mapping set 'long-path' binds"
            + " the path [" + "p".repeat(100) + "...], longer than 1024 characters")), output);
        assertTrue(output.lines().anyMatch(line -> line.contains("mapping set 'long-value' binds"
            + " [imo] to a value longer than 1024 characters")), output);
        // An explicit target too deep is refused beside an entry that lists a set, not alone
        assertTrue(output.lines().anyMatch(line -> line.contains("deep-target")
            && line.contains("a target nests at most 64 levels")), output);
        assertFalse(output.lines().anyMatch(line -> line.contains("no-sets")
            && line.contains("nests at most")), output);
        // Beside sets, a value is bounded as a set's text is: each expanded entry copies it
        assertTrue(output.lines().anyMatch(line -> line.contains("long-root")
            && line.contains("'target' and 'value' are at most 1024 characters")), output);
    }

    @Test
    public void definitionsReferenceRuleShouldFireOnAnUnknownMappingSetInAStepMapping() {
        String output = lintFixture(MAPPING_SETS).output();
        assertTrue(output.lines().anyMatch(line -> line.contains("step-unknown-set")
            && line.contains("Unknown mapping set 'ship-from-erp'.")), output);
    }

    @Test
    public void definitionsMappingsRuleShouldFireOnAStepMappingPathTheOutputDoesNotHave() {
        assertTrue(lintFixture(MAPPING_SETS).output().contains("Output 'flagship' has no path"
            + " [owner (mapping set 'ship-with-owner')]."));
    }

    @Test
    public void definitionsMappingsRuleShouldFireOnAStepMappingPathThroughArrayItems() {
        assertTrue(lintFixture(MAPPING_SETS).output().contains("[crew[].fullName (mapping set"
            + " 'crew-names')] bind array items, which a steps-mode mapping cannot reach"));
    }

    @Test
    public void definitionsReferenceRuleShouldReadASingleMappingSetNameInAStepMapping() {
        String output = lintFixture(MAPPING_SETS).output();
        assertTrue(output.lines().anyMatch(line -> line.contains("step-one-set-name")
            && line.contains("Unknown mapping set 'ship-from-nowhere'.")), output);
    }

    @Test
    public void definitionsMappingsRuleShouldFireOnMappingSetsInAnMcpResourceStepMapping() {
        assertTrue(lintFixture(MAPPING_SETS).output().contains("MCP adapter 'fleet', resource"
            + " 'flagship': 'mappingSets' is not supported in an MCP resource's mappings."));
    }

    @Test
    public void definitionsRulesShouldNotFireForCompliantMappingSets() {
        LintResult result = lintFixtureAtSeverity(
            "rules/polychro-definitions-mapping-sets-compliant.yaml", "warn");
        assertEquals(0, result.exitCode(), result.output());
        assertFalse(result.output().contains("ikanos-definitions-"), result.output());
    }

    // ────────────────────────────────────────────────────────────────
    // Rule functions under Polychro (#1069)
    // ────────────────────────────────────────────────────────────────

    @Test
    public void ruleFunctionsShouldRunOnEveryFixture() throws IOException {
        // A function that throws is only a warning ("execution failed"), and its rule never
        // reports its own finding: Polychro passes no context (naftiko/polychro#226).
        List<Path> fixtures;
        try (Stream<Path> files = Stream.concat(
                Files.list(projectRoot.resolve("src/test/resources/rules")),
                Files.list(projectRoot.resolve("src/test/resources/imports")))) {
            fixtures = files.filter(file -> file.toString().endsWith(".yaml")).sorted().toList();
        }
        assertFalse(fixtures.isEmpty(), "Expected ruleset fixtures to lint.");
        StringBuilder failures = new StringBuilder();
        for (Path fixture : fixtures) {
            lint(fixture.toString(), "error").output().lines()
                .filter(line -> line.contains("execution failed"))
                .forEach(line -> failures.append(fixture.getFileName()).append(": ")
                    .append(line).append('\n'));
        }
        assertEquals("", failures.toString(), "Expected every rule function to run.");
    }

    @Test
    public void taskModeRuleShouldFireWhenTheCapabilityHasNoDurabilityMode() {
        assertRuleFires("rules/polychro-durability-violations.yaml",
            "ikanos-task-mode-requires-durability");
    }

    @Test
    public void elicitSafetyRuleShouldFireWhenAQuestionFollowsAWriteUnderNone() {
        assertRuleFires("rules/polychro-durability-violations.yaml",
            "ikanos-elicit-after-unsafe-requires-durability");
    }

    @Test
    public void elicitRequestKeyRuleShouldFireOnAKeyAnEntryCanAskUnderTwice() {
        // #1306: a tool with two steps under one key, and an operation calling the flow twice;
        // a key reached twice in one branch of a choice, and a key reached
        // inside a forEach or a parallel track.
        LintResult result = lintFixture("rules/polychro-elicit-request-key-violations.yaml");
        assertEquals(List.of(
                "$.capability.exposes[0].tools.greet-each",
                "$.capability.exposes[0].tools.greet-in-a-branch",
                "$.capability.exposes[0].tools.greet-in-parallel",
                "$.capability.exposes[0].tools.greet-twice",
                "$.capability.exposes[1].resources.names.operations.ask-names"),
            result.output().lines()
                .filter(line -> line.contains("ikanos-elicit-request-key-unique"))
                .map(line -> line.substring(0, line.indexOf("  "))).sorted().toList(),
            result.output());
    }

    @Test
    public void elicitRequestKeyRuleShouldFireOnAPromptThatAsksUnderAKeyTwice() {
        // #1307: a prompt's steps are checked as a resource's are.
        LintResult result = lintFixture("rules/polychro-mcp-prompt-steps-violations.yaml");
        assertEquals(List.of("$.capability.exposes[0].prompts.ask_twice"),
            result.output().lines()
                .filter(line -> line.contains("ikanos-elicit-request-key-unique"))
                .map(line -> line.substring(0, line.indexOf("  "))).toList(),
            result.output());
    }

    @Test
    public void sqlWriteExposureRuleShouldFireOnAPromptThatReachesAWrite() {
        LintResult result = lintFixture("rules/polychro-mcp-prompt-steps-violations.yaml");
        assertEquals(1, findings(result, "error  ikanos-sql-write-exposure"), result.output());
        assertTrue(result.output().lines().anyMatch(line -> line.contains("ship_then_brief")
                && line.contains("ikanos-sql-write-exposure")), result.output());
    }

    @Test
    public void elicitSafetyRuleShouldFireOnAPromptThatAsksAfterAWriteUnderNone() {
        LintResult result = lintFixture("rules/polychro-mcp-prompt-steps-violations.yaml");
        assertEquals(1, findings(result, "ikanos-elicit-after-unsafe-requires-durability"),
            result.output());
        assertTrue(result.output().lines().anyMatch(line -> line.contains("book_then_ask")
                && line.contains("ikanos-elicit-after-unsafe-requires-durability")),
            result.output());
    }

    @Test
    public void promptArgumentStepNameRuleShouldFireOnAnArgumentNamedLikeAStep() {
        // #1307: mirrors the engine's PromptSteps.requireDistinctNames.
        LintResult result = lintFixture("rules/polychro-mcp-prompt-steps-violations.yaml");
        assertTrue(result.exitCode() != 0, "a clashing name fails the lint");
        assertEquals(List.of("$.capability.exposes[0].prompts.clash.arguments.destination"),
            result.output().lines()
                .filter(line -> line.contains("ikanos-mcp-prompt-argument-step-name"))
                .map(line -> line.substring(0, line.indexOf("  "))).toList(),
            result.output());
    }

    @Test
    public void resourceRefRuleShouldFireOnEachRefusalTheEngineMakesAtLoad() {
        // #1342: mirrors AggregateRefResolver.resolveMcpResourceRef
        LintResult result = lintFixture("rules/polychro-mcp-resource-ref-violations.yaml");
        assertTrue(result.exitCode() != 0, "a refused resource ref fails the lint");
        assertEquals(List.of(
                "$.capability.exposes[0].resources.object-through-schema.uri",
                "$.capability.exposes[0].resources.object-through-with.with",
                "$.capability.exposes[0].resources.object-variable.uri",
                "$.capability.exposes[0].resources.required-from-set.uri",
                "$.capability.exposes[0].resources.required-unset.uri",
                "$.capability.exposes[0].resources.task-res.ref",
                "$.capability.exposes[0].resources.unknown-variable.uri"),
            result.output().lines()
                .filter(line -> line.contains("ikanos-mcp-resource-ref"))
                .map(line -> line.substring(0, line.indexOf("  "))).sorted().toList(),
            result.output());
    }

    @Test
    public void resourceRefRuleShouldNotFireOnARefTheEngineAccepts() {
        LintResult result = lintFixture("rules/polychro-mcp-resource-ref-compliant.yaml");
        assertEquals(0, findings(result, "ikanos-mcp-resource-ref"), result.output());
        assertEquals(0, result.exitCode(), result.output());
    }

    @Test
    public void elicitRequestKeyRuleShouldNotFireWhenEachEntryAsksUnderAKeyOnce() {
        LintResult result = lintFixture("rules/polychro-elicit-request-key-compliant.yaml");
        assertEquals(0, findings(result, "ikanos-elicit-request-key-unique"), result.output());
    }

    @Test
    public void elicitSafetyRuleShouldCountACallToAConsumedToolThatMayAsk() {
        assertRuleFires("rules/polychro-durability-upstream-elicit.yaml",
            "ikanos-elicit-after-unsafe-requires-durability");
    }

    @Test
    public void elicitSafetyRuleShouldCountACallToAFlowThatMayAsk() {
        // The called flow asks through its singleton call to a consumed tool that may ask.
        assertRuleFires("rules/polychro-durability-nested-elicit.yaml",
            "ikanos-elicit-after-unsafe-requires-durability");
    }

    @Test
    public void elicitSafetyRuleShouldCountAWriteInsideAForEachDo() {
        assertRuleFires("rules/polychro-durability-foreach-elicit.yaml",
            "ikanos-elicit-after-unsafe-requires-durability");
    }

    @Test
    public void elicitSafetyRuleShouldCountASqlWriteProcedureAsUnsafe() {
        // The write flow fires; the flow that reads with a SQL procedure before asking does not.
        LintResult result = lintFixture("rules/polychro-durability-sql-write-elicit.yaml");
        assertEquals(1, findings(result, "ikanos-elicit-after-unsafe-requires-durability"),
            "Expected one replay finding, on the question after the SQL write."
                + System.lineSeparator() + result.output());
        assertTrue(result.output().lines().anyMatch(line -> line.contains("ship-then-confirm")
                && line.contains("ikanos-elicit-after-unsafe-requires-durability")),
            result.output());
    }

    @Test
    public void elicitSafetyRuleShouldNotFireUnderADurableMode() {
        // Under memory and local, a question after a write resumes a journal instead of
        // replaying the write.
        LintResult result = lintFixture("rules/polychro-durability-memory-elicit.yaml");
        assertTrue(!result.output().contains("ikanos-elicit-after-unsafe-requires-durability"),
            "Expected no replay finding under the memory mode.\n" + result.output());
    }

    @Test
    public void durabilityRulesShouldNotFireOnTheLocalMode() {
        LintResult result = lintFixture("rules/polychro-durability-local.yaml");
        assertTrue(result.exitCode() == 0 && !result.output().contains("ikanos-durability-")
                && !result.output().contains("ikanos-task-mode-"),
            "Expected the local mode to lint clean.\n" + result.output());
    }

    @Test
    public void durabilityRulesShouldNotFireOnTheMemoryMode() {
        String output = lintFixture("rules/polychro-durability-compliant.yaml").output();
        assertTrue(!output.contains("ikanos-task-mode-")
                && !output.contains("ikanos-elicit-")
                && !output.contains("ikanos-durability-")
                && !output.contains("ikanos-sealing-key-"),
            "Expected no durability findings on the memory mode.\n" + output);
    }

    // Sampling and roots input requests (#1211)

    @Test
    public void elicitSafetyRuleShouldCountSampleAndRootsStepsAsQuestions() {
        LintResult result = lintFixture("rules/polychro-sample-roots-violations.yaml");
        assertEquals(List.of(
                "$.capability.exposes[0].tools.create-then-draft.steps[1]",
                "$.capability.exposes[0].tools.create-then-roots.steps[1]"),
            result.output().lines()
                .filter(line -> line.contains("ikanos-elicit-after-unsafe-requires-durability"))
                .map(line -> line.substring(0, line.indexOf("  "))).sorted().toList(),
            result.output());
    }

    @Test
    public void requestKeyRuleShouldFireOnSampleAndRootsStepsUnderOneKey() {
        LintResult result = lintFixture("rules/polychro-sample-roots-violations.yaml");
        assertEquals(List.of("$.capability.exposes[0].tools.ask-twice"),
            result.output().lines()
                .filter(line -> line.contains("ikanos-elicit-request-key-unique"))
                .map(line -> line.substring(0, line.indexOf("  "))).sorted().toList(),
            result.output());
    }

    @Test
    public void sampleNoBindingsRuleShouldFireOnABindingSentToTheModel() {
        LintResult result = lintFixture("rules/polychro-sample-roots-violations.yaml");
        assertEquals(2, findings(result, "ikanos-sample-no-bindings"),
            "Expected one finding for the system prompt and one for the message. "
                + result.output());
    }

    @Test
    public void sampleAndRootsRulesShouldNotFireOnACompliantDocument() {
        LintResult result = lintFixture("rules/polychro-sample-roots-compliant.yaml");
        assertEquals(0, findings(result, "ikanos-sample-no-bindings"), result.output());
        assertEquals(0, findings(result, "ikanos-elicit-request-key-unique"), result.output());
        assertEquals(0, findings(result, "ikanos-elicit-after-unsafe-requires-durability"),
            result.output());
        assertEquals(0, findings(result, "ikanos-sample-roots-mcp-only"), result.output());
    }

    @Test
    public void mcpOnlyRuleShouldFireOnRestOperationsThatReachSampleOrRootsSteps() {
        LintResult result = lintFixture("rules/polychro-sample-roots-violations.yaml");
        assertEquals(List.of(
                "$.capability.exposes[1].resources.replies.operations.draft",
                "$.capability.exposes[1].resources.workspace.operations.roots"),
            result.output().lines()
                .filter(line -> line.contains("ikanos-sample-roots-mcp-only"))
                .map(line -> line.substring(0, line.indexOf("  "))).sorted().toList(),
            result.output());
        assertTrue(result.output().contains("Operation 'draft' reaches the sample step"
                + " 'steps/draft'"), result.output());
    }

    // URL mode elicitation (#1151)

    @Test
    public void elicitUrlHttpsRuleShouldFireOnAPlainHttpUrl() {
        LintResult result = lintFixture("rules/polychro-elicit-url-violations.yaml");
        assertEquals(1, findings(result, "ikanos-elicit-url-https"),
            "Expected one finding, on the http URL.\n" + result.output());
    }

    @Test
    public void elicitUrlLiteralOriginRuleShouldFireOnAHostReadFromAValue() {
        LintResult result = lintFixture("rules/polychro-elicit-url-violations.yaml");
        assertEquals(1, findings(result, "ikanos-elicit-url-literal-origin"),
            "Expected one finding, on the templated host.\n" + result.output());
    }

    @Test
    public void elicitUrlSensitiveRuleShouldFireOnAUrlThatReadsClaimsOrBindings() {
        LintResult result = lintFixture("rules/polychro-elicit-url-violations.yaml");
        assertEquals(2, findings(result, "ikanos-elicit-url-no-sensitive"),
            "Expected one finding for the claim and one for the binding.\n" + result.output());
    }

    @Test
    public void elicitUrlCheckBindsCallerRuleShouldWarnOnACheckThatReadsOnlyTheId() {
        LintResult result = lintFixture("rules/polychro-elicit-url-violations.yaml");
        assertEquals(2, findings(result, "ikanos-elicit-url-check-binds-caller"),
            "Expected one warning per URL mode step, neither check reading the caller's "
                + "claims." + System.lineSeparator() + result.output());
    }

    @Test
    public void elicitFormSecretsRuleShouldWarnOnAnApiKeyField() {
        assertWarnsOn("rules/polychro-elicit-url-violations.yaml",
            "ikanos-elicit-form-no-secrets", "'apiKey'");
    }

    @Test
    public void elicitModeShapeRuleShouldFireOnAStepThatDoesNotHaveTheShapeOfItsMode() {
        LintResult result = lintFixture("rules/polychro-elicit-mode-shape-violations.yaml");
        assertEquals(2, findings(result, "ikanos-elicit-mode-shape"),
            "Expected one finding per step: the URL mode step and the form step."
                + System.lineSeparator() + result.output());
    }

    @Test
    public void elicitUrlRulesShouldNotFireOnACompliantUrlModeStep() {
        LintResult result = lintFixtureAtSeverity("rules/polychro-elicit-url-compliant.yaml",
            "warn");
        assertTrue(!result.output().contains("ikanos-elicit-"),
            "Expected no elicit finding.\n" + result.output());
    }

    @Test
    public void sealingKeyRuleShouldWarnOnAKeyWrittenIntoTheCapability() {
        assertWarnsOn("rules/polychro-durability-warnings.yaml",
            "ikanos-sealing-key-must-bind", "written into the capability");
    }

    @Test
    public void sealingKeyRuleShouldWarnOnAKeyNoBindingDeclares() {
        assertWarnsOn("rules/polychro-durability-sealing-key-unbound.yaml",
            "ikanos-sealing-key-must-bind", "'IKANOS_SEALING_KEY'");
    }

    @Test
    public void durabilityRulesShouldNotFireOnTheDistributedModeWithBoundSettings() {
        LintResult result = lintFixture("rules/polychro-durability-distributed.yaml");
        assertTrue(result.exitCode() == 0 && !result.output().contains("ikanos-distributed-")
                && !result.output().contains("ikanos-store-password-")
                && !result.output().contains("ikanos-sealing-key-"),
            "Expected the distributed mode to lint clean.\n" + result.output());
    }

    @Test
    public void distributedRuleShouldFireWithoutASealingKey() {
        assertRuleFires("rules/polychro-durability-distributed-violations.yaml",
            "ikanos-distributed-requires-sealing-key");
    }

    @Test
    public void distributedRuleShouldFireWithoutAStore() {
        assertRuleFires("rules/polychro-durability-distributed-no-store.yaml",
            "ikanos-distributed-requires-store-url");
    }

    @Test
    public void distributedRuleShouldFireWithAStoreWithoutAUrl() {
        assertRuleFires("rules/polychro-durability-distributed-no-url.yaml",
            "ikanos-distributed-requires-store-url");
    }

    @Test
    public void storeTypeRuleShouldFireWhenTheTypeIsNotTheModes() {
        assertRuleFires("rules/polychro-durability-store-type-mismatch.yaml",
            "ikanos-durability-store-type-matches-mode");
    }

    @Test
    public void storeRulesShouldNotFireOnTheModesOwnStore() {
        String output = lintFixture("rules/polychro-durability-distributed.yaml").output()
            + lintFixture("rules/polychro-durability-local.yaml").output();
        assertTrue(!output.contains("ikanos-distributed-requires-store-url")
                && !output.contains("ikanos-durability-store-type-matches-mode"),
            "Expected no store finding on the modes' own stores.\n" + output);
    }

    @Test
    public void storePasswordRuleShouldWarnOnAPasswordWrittenIntoTheCapability() {
        assertWarnsOn("rules/polychro-durability-distributed-violations.yaml",
            "ikanos-store-password-must-bind", "written into the capability");
    }

    @Test
    public void restOperationsThatAskShouldNoLongerBeWarnedAbout() {
        // REST serves input requests (202, then answers POSTed to the Location).
        String output = lintFixture("rules/polychro-durability-warnings.yaml").output();
        assertTrue(!output.contains("ikanos-elicit-not-served-over-rest"),
            "Expected no REST elicit warning.\n" + output);
    }

    @Test
    public void elicitSafetyRuleShouldNotFireWhenTheQuestionComesBeforeAnyWrite() {
        String output = lintFixture("rules/polychro-durability-none-compliant.yaml").output();
        assertTrue(!output.contains("ikanos-elicit-"),
            "Expected no elicit finding when only reads precede the question.\n" + output);
    }

    @Test
    public void mcpToolInferredCallRuleShouldFireWhenNoConsumedNamespaceHasTheOperation() {
        LintResult result = lintFixture("rules/polychro-mcp-tool-inferred-call-violations.yaml");
        assertTrue(result.output().lines().anyMatch(line ->
                line.contains("ikanos-mcp-tool-inferred-call") && line.contains("get-weather")),
            "Expected ikanos-mcp-tool-inferred-call on get-weather.\n" + result.output());
    }

    @Test
    public void mcpToolInferredCallRuleShouldFireWhenSeveralConsumedNamespacesHaveTheOperation() {
        LintResult result = lintFixture("rules/polychro-mcp-tool-inferred-call-violations.yaml");
        assertTrue(result.exitCode() != 0, result.output());
        assertTrue(result.output().lines().anyMatch(line ->
                line.contains("ikanos-mcp-tool-inferred-call") && line.contains("list-issues")),
            "Expected ikanos-mcp-tool-inferred-call on list-issues.\n" + result.output());
    }

    @Test
    public void mcpToolInferredCallRuleShouldNotFireWhenEachToolHasOneCandidate() {
        LintResult result = lintFixture("rules/polychro-mcp-tool-inferred-call-compliant.yaml");
        assertFalse(result.output().contains("ikanos-mcp-tool-inferred-call"),
            "Expected no inferred call findings for a compliant document.\n" + result.output());
    }

    @Test
    public void mcpToolInferredCallRuleShouldFindOperationOfConsumedOasAdapter() {
        // #1417: a type oas adapter keeps its operations at the top level, keyed by call name
        LintResult result = lintFixture("rules/polychro-oas-client-compliant.yaml");
        assertEquals(0, findings(result, "ikanos-mcp-tool-inferred-call"), result.output());
    }

    @Test
    public void flowCallSemanticsRuleShouldLeaveConsumedOasCallToEngine() {
        // #1417: the method of an oas operation is in the contract file, out of reach of a rule
        LintResult result = lintFixture("rules/polychro-oas-client-compliant.yaml");
        assertEquals(0, findings(result, "ikanos-flow-call-semantics-conservative"),
            result.output());
    }

    @Test
    public void consumedOasAdapterFixtureShouldLintWithoutErrors() {
        LintResult result = lintFixture("rules/polychro-oas-client-compliant.yaml");
        assertEquals(0, result.exitCode(), result.output());
    }

    @Test
    public void mcpToolInferredCallRuleShouldNotFireWhenOperationMayBeImported() {
        LintResult result = lintFixture("rules/polychro-mcp-tool-inferred-call-imported.yaml");
        assertFalse(result.output().contains("ikanos-mcp-tool-inferred-call"),
            "Expected no inferred call finding when a consumes import may hold the operation.\n"
                + result.output());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "outside-filter': placeholder {{key}} in mapping '$.values.{{key}}' is outside a filter",
        "schema-outside-filter': placeholder {{key}} in mapping '$.records.{{key}}' is outside"
            + " a filter",
        "set-outside-filter': placeholder {{key}} in mapping '$.labels.{{key}}' is outside"
            + " a filter",
        "property-name': placeholder {{key}} in mapping '$.values[?(@[{{key}}] == 1)]' is where"
            + " a property name goes",
        "in-list': placeholder {{status}} in mapping '$.invoices[?(@.status in ['draft',"
            + " {{status}}])]' is inside a list",
        "stray-brace': mapping '$.invoices[?(@.number == {{ 1 }})]' has a '{{' that opens no"
            + " input placeholder",
        "object-with-properties': an output object with properties, or object items, is read"
            + " from the response root",
        "array-single': 'select: single' on an array output keeps one match",
        "Consumed adapter 'lago', operation 'list-invoices': mapping"
            + " '$.invoices[?(@.number == {{number}})].id' reads an input"
    })
    public void outputMappingPlacementRuleShouldFireOnAMisplacedPlaceholderOrSelect(
            String message) {
        LintResult result = lintFixture("rules/polychro-output-mappings-violations.yaml");
        assertTrue(result.exitCode() != 0, result.output());
        assertTrue(result.output().lines().anyMatch(line ->
                line.contains("ikanos-output-mapping-placement") && line.contains(message)),
            "Expected ikanos-output-mapping-placement with: " + message + "\n"
                + result.output());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "unknown-input': placeholder {{numbr}} in mapping"
            + " '$.invoices[?(@.number == {{numbr}})]' names no declared input",
        "quoted-placeholder': {{number}} in mapping '$.invoices[?(@.number == '{{number}}')]'"
            + " is inside a quoted string or a regular expression"
    })
    public void outputMappingInputsRuleShouldWarnOnAPlaceholderThatReadsNoInput(String message) {
        LintResult result = lintFixture("rules/polychro-output-mappings-violations.yaml");
        assertTrue(result.output().lines().anyMatch(line ->
                line.contains("  warn  ikanos-output-mapping-inputs  ")
                    && line.contains(message)),
            "Expected ikanos-output-mapping-inputs with: " + message + "\n" + result.output());
    }

    @Test
    public void outputMappingRulesShouldNotFireOnWellPlacedPlaceholdersAndStaticValues() {
        LintResult result = lintFixture("rules/polychro-output-mappings-compliant.yaml");
        assertFalse(result.output().contains("ikanos-output-mapping-"),
            "Expected no output mapping findings for a compliant document.\n" + result.output());
    }

    @Test
    public void definitionsReferenceRuleShouldFireOnUnknownAndWrongKindRestReferences() {
        LintResult result = lintFixture("rules/polychro-definitions-rest-violations.yaml");
        String output = result.output();
        assertTrue(result.exitCode() != 0, output);
        assertTrue(output.contains("Unknown input parameter set 'missing-in-rest'."
                + " REST adapter 'shipyard-api'"), output);
        assertTrue(output.contains("'crew-member' is a schema, not an input parameter set"),
            output);
    }

    @Test
    public void definitionsSetConflictRuleShouldFireOnARestResource() {
        LintResult result = lintFixture("rules/polychro-definitions-rest-violations.yaml");
        assertTrue(result.output().contains("ikanos-definitions-set-conflict")
                && result.output().contains("Input 'imo' comes from both input parameter sets"
                    + " 'ship-key' and 'legacy-key'"),
            result.output());
    }

    @Test
    public void definitionsSchemaCycleRuleShouldFireOnRestSchemas() {
        LintResult result = lintFixture("rules/polychro-definitions-rest-violations.yaml");
        assertTrue(result.output().contains("ikanos-definitions-schema-no-cycle")
                && result.output().contains("crew-member -> crew-lead -> crew-member"),
            result.output());
    }

    @Test
    public void definitionsUnusedRuleShouldWarnOnRestDefinitionsNoUnitUses() {
        LintResult result = lintFixture("rules/polychro-definitions-rest-violations.yaml");
        assertTrue(result.output().contains("'never-used-rest', which no resource or operation"
                + " uses"), result.output());
    }

    @Test
    public void definitionsRulesShouldNotFireForCompliantRestDefinitions() {
        LintResult result = lintFixtureAtSeverity(
            "rules/polychro-definitions-rest-compliant.yaml", "warn");
        assertFalse(result.output().contains("ikanos-definitions-"), result.output());
    }

    // ────────────────────────────────────────────────────────────────
    // MCP files extension rules (#1047)
    // ────────────────────────────────────────────────────────────────

    private static final String FILES_VIOLATIONS = "rules/polychro-mcp-files-violations.yaml";

    @Test
    public void fileInputMaxSizeRuleShouldFireOnEveryUnboundedFileInput() {
        LintResult result = lintFixture(FILES_VIOLATIONS);
        assertTrue(result.exitCode() != 0, result.output());
        assertEquals(3, findings(result, "ikanos-file-input-max-size"), result.output());
        assertTrue(result.output().contains(
            "File input 'scan' of flow 'documents.import-scan' declares no maxSize"),
            result.output());
        assertTrue(result.output().contains("File input 'note' of MCP tool 'attach-note'"),
            result.output());
        assertTrue(result.output().contains(
            "File input 'note' of input parameter set 'note-file' of MCP adapter"),
            result.output());
    }

    @Test
    public void fileInputAcceptRuleShouldWarnOnEveryUntypedFileInput() {
        LintResult result = lintFixture(FILES_VIOLATIONS);
        assertEquals(3, findings(result, "ikanos-file-input-accept"), result.output());
        assertTrue(result.output().lines().anyMatch(line -> line.contains("  warn  ")
                && line.contains("ikanos-file-input-accept")), result.output());
    }

    @Test
    public void filesTargetHttpsRuleShouldFireOnPlainHttpPresignVerifyAndDownloadCalls() {
        LintResult result = lintFixture(FILES_VIOLATIONS);
        String output = result.output();
        // The call steps of flow export-steps: its own, and those in a track, a sequence, a do
        // and a choice path
        assertEquals(11, findings(result, "ikanos-files-target-https"), output);
        assertTrue(output.contains("upload.presign of flow 'documents.import-scan' calls"
            + " 'storage.create-upload-url'"), output);
        assertTrue(output.contains("upload.verify of flow 'documents.import-scan' calls"
            + " 'storage.head-object'"), output);
        assertTrue(output.contains("MCP tool 'export-orders', which declares download, calls"
            + " 'exports.export-orders'"), output);
        assertTrue(output.contains("MCP tool 'export-report', which declares download, through"
            + " flow 'documents.export-report', calls 'exports.export-orders'"), output);
        assertTrue(output.contains("REST operation 'export-orders', which declares download,"
            + " calls 'exports.export-orders'"), output);
        assertTrue(output.contains("REST operation 'export-via-flow', which declares download,"
            + " through flow 'documents.export-report', calls 'exports.export-orders'"), output);
        assertTrue(output.contains("REST operation 'export-via-steps', which declares download,"
            + " through flow 'documents.export-steps', calls 'exports.export-orders'"), output);
        assertReportsAt(FILES_VIOLATIONS, "ikanos-files-target-https",
            "$.capability.aggregates[0].flows.export-steps.steps[1].tracks[0].what");
        assertReportsAt(FILES_VIOLATIONS, "ikanos-files-target-https",
            "$.capability.aggregates[0].flows.export-steps.steps[1].tracks[1].steps[0].what");
        assertReportsAt(FILES_VIOLATIONS, "ikanos-files-target-https",
            "$.capability.aggregates[0].flows.export-steps.steps[2].do.what");
        assertReportsAt(FILES_VIOLATIONS, "ikanos-files-target-https",
            "$.capability.aggregates[0].flows.export-steps.steps[3].then.what");
    }

    @Test
    public void filesOmitAllowlistRuleShouldWarnWhenOmitTargetsHaveNoAllowedOrigins() {
        LintResult result = lintFixture(FILES_VIOLATIONS);
        String output = result.output();
        assertEquals(2, findings(result, "ikanos-files-omit-allowlist"), output);
        assertTrue(output.contains("from tools 'import-scan', 'export-orders', 'export-report')"),
            output);
        assertTrue(output.contains("REST adapter 'documents-api' redirects callers to download"
            + " URLs (from operations 'export-orders', 'export-via-flow', 'export-via-steps')"),
            output);
    }

    @Test
    public void filesSingleUseRuleShouldRemindOfPresignedAndHostedUploads() {
        LintResult result = lintFixture(FILES_VIOLATIONS);
        String output = result.output();
        assertEquals(3, findings(result, "ikanos-files-non-idempotent-single-use"), output);
        assertTrue(output.lines().allMatch(line ->
                !line.contains("ikanos-files-non-idempotent-single-use")
                    || line.contains("  info  ")), output);
        assertTrue(output.contains("Flow 'documents.import-scan' takes presigned uploads"),
            output);
        assertTrue(output.contains("MCP tool 'attach-note' takes hosted uploads"), output);
        assertTrue(output.contains("MCP tool 'attach-set' takes hosted uploads"), output);
    }

    @Test
    public void filePlacementRuleShouldFireOnAcceptOutsideAFileAndOnAConsumedFileInput() {
        LintResult result = lintFixture(FILES_VIOLATIONS);
        String output = result.output();
        assertEquals(2, findings(result, "ikanos-file-input-placement"), output);
        assertTrue(output.contains("Input 'label' of flow 'documents.mislabeled' declares accept"),
            output);
        assertTrue(output.contains("Input 'attachment' of a consumed operation declares"),
            output);
    }

    @Test
    public void hostedRulesShouldFireOnStdioAndOnAHeaderApiKey() {
        LintResult result = lintFixture(FILES_VIOLATIONS);
        String output = result.output();
        assertEquals(1, findings(result, "ikanos-files-hosted-stdio"), output);
        assertTrue(output.contains("MCP adapter 'stdio-hosted' hosts uploads"), output);
        assertEquals(1, findings(result, "ikanos-files-hosted-credential"), output);
        assertTrue(output.contains("MCP adapter 'key-hosted' hosts uploads"), output);
        assertEquals(1, findings(result, "ikanos-files-credential-warns"), output);
        assertTrue(output.lines().anyMatch(line -> line.contains("  warn  ")
                && line.contains("ikanos-files-credential-warns")
                && line.contains("'key-files'")), output);
    }

    @Test
    public void uploadRulesShouldFireOnElicitNoFileAndMissingPeek() {
        LintResult result = lintFixture(FILES_VIOLATIONS);
        String output = result.output();
        assertEquals(1, findings(result, "ikanos-files-upload-elicit"), output);
        assertTrue(output.contains("MCP tool 'import-asking' takes files out of band and may ask"),
            output);
        assertEquals(1, findings(result, "ikanos-files-upload-takes-file"), output);
        assertTrue(output.contains("Flow 'documents.no-file-upload' declares upload but takes"),
            output);
        assertEquals(1, findings(result, "ikanos-files-upload-accept-peek"), output);
        assertTrue(output.contains("Flow 'documents.typed-scan' declares upload and a file input"),
            output);
    }

    @Test
    public void uploadElicitRuleShouldFollowTheSamePathsAsTheEngine() {
        // Elicitation.mayAsk also follows a flow's call to another flow, and a call to a
        // consumed MCP tool declared mayElicit: true
        LintResult result = lintFixture("rules/polychro-mcp-files-elicit.yaml");
        String output = result.output();

        assertEquals(2, findings(result, "ikanos-files-upload-elicit"), output);
        assertTrue(output.contains("MCP tool 'import-nested' takes files out of band and may ask"),
            output);
        assertTrue(output.contains(
            "MCP tool 'import-approved' takes files out of band and may ask"), output);
    }

    @Test
    public void singleUseRuleShouldHonourHintsAndDestructiveWithoutReadOnly() {
        LintResult result = lintFixture("rules/polychro-mcp-files-elicit.yaml");
        String output = result.output();

        // idempotent and readOnly hints exempt a hosted tool; destructive: true without its own
        // readOnly resolves readOnly to false, so the safe semantics of its flow do not
        assertEquals(1, findings(result, "ikanos-files-non-idempotent-single-use"), output);
        assertTrue(output.contains("MCP tool 'import-destructive' takes hosted uploads"), output);
    }

    @Test
    public void needsFilesRulesShouldFireOnAnAdapterWithoutAFilesBlock() {
        LintResult result = lintFixture(FILES_VIOLATIONS);
        String output = result.output();
        assertEquals(1, findings(result, "ikanos-files-download-needs-files"), output);
        assertTrue(output.contains("MCP tool 'get-file' declares download but adapter 'no-files'"),
            output);
        assertEquals(1, findings(result, "ikanos-files-input-needs-files"), output);
        assertTrue(output.contains("MCP tool 'take-file' takes a file (type: file) but adapter"),
            output);
    }

    @Test
    public void filesRulesShouldNotFireOnTheCompliantFixture() {
        LintResult result = lintFixtureAtSeverity("rules/polychro-mcp-files-compliant.yaml",
            "info");
        assertFalse(result.output().contains("ikanos-file-input-")
                || result.output().contains("ikanos-files-"), result.output());
    }

    @Test
    public void filesRulesShouldPassTheShippedFilesExample() {
        LintResult result = lint("src/main/resources/schemas/examples/capability-mcp-files.yml",
            "warn");
        assertEquals(0, result.exitCode(), result.output());
    }

    // MCP Events (#1465)

    private static final String EVENTS_VIOLATIONS = "rules/polychro-events-violations.yaml";

    @Test
    public void eventRootNameRuleShouldFireOnNamesAGuardReadsAsAnEventRoot() {
        assertFiresOn(EVENTS_VIOLATIONS, "ikanos-event-root-name-reserved", List.of(
            FLOWS + "wait-departure.inputParameters.event",
            FLOWS + "wait-departure.steps[0].then.name",
            "$.capability.exposes[0].events.status-changed.steps[0].name"));
    }

    @Test
    public void webhookBindsRuleShouldFailOnAVariableNoBindingGives() {
        assertRuleFires(EVENTS_VIOLATIONS, "ikanos-webhook-binds-reference");
        assertWarnsOn(EVENTS_VIOLATIONS, "ikanos-webhook-binds-reference", "'HOOK_URL'");
        assertWarnsOn(EVENTS_VIOLATIONS, "ikanos-webhook-binds-reference",
            "'vault.REGISTRY_WEBHOOK_SECRET'");
        assertEquals(2, countFindings(EVENTS_VIOLATIONS, "ikanos-webhook-binds-reference"));
    }

    @Test
    public void webhookSecretRuleShouldWarnOnASecretWrittenIntoTheCapabilityOnly() {
        assertFiresOn(EVENTS_VIOLATIONS, "ikanos-webhook-secret-must-bind", List.of(
            "$.capability.consumes[0].webhooks.verification.secrets[1]"));
        assertFalse(lintFixture(EVENTS_VIOLATIONS).output().contains("whsec_not_a_real_secret"));
    }

    // MCP Events, phase 1 (#1474)

    private static final String EVENT_FLOWS_VIOLATIONS =
        "rules/polychro-events-flows-violations.yaml";
    private static final String GITHUB = "$.capability.consumes[0].";
    private static final String CONTRACTS = "$.capability.aggregates[0].events.";

    @Test
    public void durableIngressRuleShouldWarnOnEachWebhookSourceUnderMemory() {
        assertFiresOn(EVENT_FLOWS_VIOLATIONS, "ikanos-event-durable-ingress", List.of(
            GITHUB + "events.push-received", GITHUB + "events.issue-opened"));
    }

    @Test
    public void webhookEventMatchRuleShouldFireOnTheSourceWithoutAMatch() {
        assertRuleFires(EVENT_FLOWS_VIOLATIONS, "ikanos-webhook-event-match");
        assertFiresOn(EVENT_FLOWS_VIOLATIONS, "ikanos-webhook-event-match", List.of(
            GITHUB + "events.push-received.delivery"));
    }

    @Test
    public void webhooksPathRuleShouldFireOnAPathHoldingAnExposedAdapterAndOnTheControlPort() {
        assertRuleFires(EVENT_FLOWS_VIOLATIONS, "ikanos-webhooks-path-unique");
        assertFiresOn(EVENT_FLOWS_VIOLATIONS, "ikanos-webhooks-path-unique", List.of(
            GITHUB + "webhooks.path", GITHUB + "webhooks.port"));
    }

    @Test
    public void verificationTimestampRuleShouldWarnOnAPresetThatSignsNoTime() {
        assertFiresOn(EVENT_FLOWS_VIOLATIONS, "ikanos-webhook-verification-timestamp", List.of(
            GITHUB + "webhooks.verification"));
    }

    @Test
    public void producerRuleShouldWarnOnAContractNoFlowEmits() {
        assertFiresOn(EVENT_FLOWS_VIOLATIONS, "ikanos-event-has-producer", List.of(
            CONTRACTS + "build-status"));
    }

    @Test
    public void cycleRuleShouldFireOnceOnFlowsThatStartOneAnother() {
        assertRuleFires(EVENT_FLOWS_VIOLATIONS, "ikanos-event-no-cycles");
        assertFiresOn(EVENT_FLOWS_VIOLATIONS, "ikanos-event-no-cycles", List.of(
            FLOWS + "run-build.on"));
        assertWarnsOn(EVENT_FLOWS_VIOLATIONS, "ikanos-event-no-cycles",
            "builds.run-build -> builds.rebuild -> builds.run-build");
    }

    @Test
    public void pastTenseRuleShouldReportAContractNamedAsAState() {
        assertFiresOn(EVENT_FLOWS_VIOLATIONS, "ikanos-event-past-tense-name", List.of(
            CONTRACTS + "build-status"));
    }

    @Test
    public void kindTriggerRuleShouldWarnOnADerivedOrProjectionEventNoFittingFlowEmits() {
        assertFiresOn(EVENT_FLOWS_VIOLATIONS, "ikanos-event-kind-trigger", List.of(
            CONTRACTS + "builds-summarized.kind", CONTRACTS + "builds-tallied.kind"));
    }

    @Test
    public void statefulMemoryRuleShouldWarnOnAWindowUnderMemory() {
        assertFiresOn(EVENT_FLOWS_VIOLATIONS, "ikanos-event-stateful-memory", List.of(
            FLOWS + "tally-pushes.on.window"));
    }

    @Test
    public void statefulDurabilityRuleShouldFireOnACorrelationUnderNone() {
        assertFiresOn("rules/polychro-events-stateful-none.yaml",
            "ikanos-event-stateful-durability", List.of(FLOWS + "clear-departure.on.correlate"));
    }

    @Test
    public void statefulDurabilityRuleShouldNotFireUnderMemory() {
        assertFiresOn(EVENT_FLOWS_VIOLATIONS, "ikanos-event-stateful-durability", List.of());
    }

    @Test
    public void awaitKeyMatchRuleShouldFireOnAMatchWithoutAnIndexedEquality() {
        assertFiresOn(EVENTS_VIOLATIONS, "ikanos-event-await-key-match", List.of(
                FLOWS + "wait-departure.steps[1].match"));
        assertFiresOn(EVENT_FLOWS_VIOLATIONS, "ikanos-event-await-key-match", List.of());
    }

    @Test
    public void awaitDurabilityRuleShouldFireOnAWaitUnderNone() {
        assertFiresOn(EVENTS_VIOLATIONS, "ikanos-event-await-durability", List.of(
                FLOWS + "wait-departure.steps[1]"));
        assertFiresOn(EVENT_FLOWS_VIOLATIONS, "ikanos-event-await-durability", List.of());
    }

    @Test
    public void awaitMemoryRuleShouldWarnOnAWaitUnderMemory() {
        assertFiresOn(EVENT_FLOWS_VIOLATIONS, "ikanos-event-await-memory", List.of(
                FLOWS + "await-review.steps[0]"));
    }

    @Test
    public void orderedRedundantRuleShouldWarnOnAnOrderedWindow() {
        assertFiresOn(EVENT_FLOWS_VIOLATIONS, "ikanos-event-ordered-redundant", List.of(
            FLOWS + "tally-pushes.on.ordered"));
    }

    @Test
    public void orderedSourceRuleShouldFireOnAnOrderedTriggerOnASourceWithoutKey() {
        assertFiresOn(EVENT_FLOWS_VIOLATIONS, "ikanos-event-ordered-source", List.of(
            FLOWS + "tally-pushes.on.ordered", FLOWS + "track-issue.on.ordered"));
    }

    @Test
    public void eventRulesShouldNotFireOnTheCompliantFixture() {
        String output = lintFixtureAtSeverity("rules/polychro-events-compliant.yaml", "info")
            .output();
        assertFalse(output.contains("ikanos-event-") || output.contains("ikanos-webhook-"),
            output);
    }

    // ── Schedules (on.schedule) ──

    private static final String SCHEDULES_VIOLATIONS = "rules/polychro-schedules-violations.yaml";

    @Test
    public void scheduleOneFormRuleShouldFireOnBothFormsNoFormAndAScheduleBesideAnEvent() {
        assertFiresOn(SCHEDULES_VIOLATIONS, "ikanos-schedule-one-form", List.of(
            FLOWS + "both-forms.on.schedule", FLOWS + "no-form.on.schedule",
            FLOWS + "beside-event.on.event"));
    }

    @Test
    public void scheduleCronValidRuleShouldFireOnACronAndAZoneTheEngineDoesNotRead() {
        assertFiresOn(SCHEDULES_VIOLATIONS, "ikanos-schedule-cron-valid", List.of(
            FLOWS + "bad-cron.on.schedule.cron", FLOWS + "bad-cron.on.schedule.timezone",
            FLOWS + "six-fields.on.schedule.cron", FLOWS + "never-comes.on.schedule.cron",
            FLOWS + "wrong-case.on.schedule.timezone",
            FLOWS + "wrong-case-link.on.schedule.timezone"));
    }

    @Test
    public void scheduleMinPeriodRuleShouldFireOnAPeriodUnderAMinute() {
        assertFiresOn(SCHEDULES_VIOLATIONS, "ikanos-schedule-min-period", List.of(
            FLOWS + "too-often.on.schedule.everyMs"));
    }

    @Test
    public void scheduleInputsBoundRuleShouldFireOnARequiredInputWithoutBindingOrDefault() {
        assertFiresOn(SCHEDULES_VIOLATIONS, "ikanos-schedule-inputs-bound", List.of(
            FLOWS + "unbound.on"));
    }

    @Test
    public void scheduleNoStatefulOptionsRuleShouldFireOnTheOptionsOnlyEventsRead() {
        assertFiresOn(SCHEDULES_VIOLATIONS, "ikanos-schedule-no-stateful-options", List.of(
            FLOWS + "stateful.on.debounce", FLOWS + "stateful.on.keyTtlMs",
            FLOWS + "stateful.on.maxEvents"));
    }

    @Test
    public void scheduleNeedsDurabilityRuleShouldWarnOnEachScheduleUnderNone() {
        assertFiresOn(SCHEDULES_VIOLATIONS, "ikanos-schedule-needs-durability", Stream.of(
            "both-forms", "no-form", "beside-event", "bad-cron", "six-fields", "never-comes",
            "wrong-case", "wrong-case-link", "too-often", "unbound", "stateful", "replays", "idle")
            .map(flow -> FLOWS + flow + ".on.schedule").toList());
    }

    @Test
    public void scheduleReplayIdempotentRuleShouldWarnOnAPostThatCatchUpAllRepeats() {
        assertFiresOn(SCHEDULES_VIOLATIONS, "ikanos-schedule-replay-idempotent", List.of(
            FLOWS + "replays.steps[0].what"));
    }

    @Test
    public void scheduleHasEffectRuleShouldTellOfAScheduledFlowThatOnlyReads() {
        assertFiresOn(SCHEDULES_VIOLATIONS, "ikanos-schedule-has-effect", List.of(
            FLOWS + "idle.steps"));
    }

    // ── Schedules callers create (schedulable) ──

    private static final String SCHEDULABLE_VIOLATIONS =
        "rules/polychro-schedulable-violations.yaml";

    @Test
    public void schedulableBoundsDeclaredRuleShouldFireOnMissingBoundsAndMissingForms() {
        assertFiresOn(SCHEDULABLE_VIOLATIONS, "ikanos-schedulable-bounds-declared", List.of(
            FLOWS + "no-bounds.schedulable", FLOWS + "no-forms.schedulable"));
    }

    @Test
    public void schedulableNeedsDurabilityRuleShouldFireOnEachSchedulableFlowUnderMemory() {
        assertFiresOn(SCHEDULABLE_VIOLATIONS, "ikanos-schedulable-needs-durability", Stream.of(
            "no-bounds", "no-forms", "reads-caller", "titles-caller", "reaches-caller", "asks-caller",
            "bad-inputs", "remind-quote")
            .map(flow -> FLOWS + flow + ".schedulable").toList());
    }

    @Test
    public void schedulableNeedsDurabilityRuleShouldFireWithoutASealingKey() {
        assertFiresOn("rules/polychro-schedulable-no-sealing-key.yaml",
            "ikanos-schedulable-needs-durability", List.of(FLOWS + "check.schedulable"));
    }

    @Test
    public void schedulableNeedsServiceIdentityRuleShouldFireOnAFlowThatReachesTheCallersToken() {
        assertFiresOn(SCHEDULABLE_VIOLATIONS, "ikanos-schedulable-needs-service-identity",
            List.of(FLOWS + "reads-caller.schedulable", FLOWS + "titles-caller.schedulable",
                FLOWS + "reaches-caller.schedulable",
                FLOWS + "asks-caller.schedulable"));
    }

    @Test
    public void schedulableInputsRuleShouldFireOnInputsAScheduleCannotKeep() {
        assertFiresOn(SCHEDULABLE_VIOLATIONS, "ikanos-schedulable-inputs", List.of(
            FLOWS + "bad-inputs.schedulable.with.tenant",
            FLOWS + "bad-inputs.inputParameters.schedule",
            FLOWS + "bad-inputs.inputParameters.scan"));
    }

    @Test
    public void schedulableToolTargetRuleShouldFireOnAnUnknownFlowAndOnOneNotSchedulable() {
        assertFiresOn(SCHEDULABLE_VIOLATIONS, "ikanos-schedulable-tool-target", List.of(
            "$.capability.exposes[0].tools.schedule-unknown.schedule",
            "$.capability.exposes[0].tools.schedule-not-schedulable.schedule",
            "$.capability.exposes[1].tools.schedule-reminder.hints.readOnly"));
    }

    @Test
    public void schedulableRulesShouldLeaveWhatAnotherFileDeclaresAlone() {
        for (String document : List.of("rules/polychro-schedulable-imported.yaml",
                "rules/polychro-schedulable-aggregates.yaml",
                "rules/polychro-schedulable-exposes.yaml")) {
            for (String rule : List.of("ikanos-schedulable-tool-target",
                    "ikanos-schedulable-list-cancel", "ikanos-oauth2-scopes-not-enforced",
                    "ikanos-schedulable-needs-durability")) {
                assertFiresOn(document, rule, List.of());
            }
        }
    }

    @Test
    public void schedulableListCancelRuleShouldFireOnMissingClashingAndUnusedSchedules() {
        assertFiresOn(SCHEDULABLE_VIOLATIONS, "ikanos-schedulable-list-cancel", List.of(
            "$.capability.exposes[0].tools.schedule-reminder.schedule",
            "$.capability.exposes[1].schedules.cancel",
            "$.capability.exposes[1].schedules.cancel",
            "$.capability.exposes[1].schedules.list",
            "$.capability.exposes[2].schedules",
            "$.capability.exposes[2].schedules.adminScope",
            "$.capability.exposes[3].schedules.adminScope"));
    }

    @Test
    public void schedulableNeedsNamedCallerRuleShouldFireOnCallersNobodyNamesAndNeedlessSharing() {
        String exposes = "$.capability.exposes[";
        assertFiresOn("rules/polychro-schedulable-unnamed-callers.yaml",
            "ikanos-schedulable-needs-named-caller", List.of(
                exposes + "0].schedules", exposes + "1].schedules", exposes + "2].schedules",
                exposes + "3].schedules", exposes + "4].schedules", exposes + "5].schedules",
                exposes + "6].tools.schedule-check.schedule",
                exposes + "7].schedules.sharedOwner", exposes + "8].schedules.sharedOwner",
                exposes + "9].schedules"));
        assertFiresOn("rules/polychro-schedulable-unnamed-callers.yaml",
            "ikanos-schedulable-list-cancel", List.of(
                exposes + "6].tools.schedule-check.schedule", exposes + "9].schedules.adminScope"));
    }

    @Test
    public void schedulableRulesShouldPassTheShippedSchedulesExample() {
        LintResult result = lint(
            "src/main/resources/schemas/examples/capability-mcp-schedules.yml", "warn");
        assertEquals(0, result.exitCode(), result.output());
    }

    @Test
    public void schedulableConfirmUnsafeRuleShouldWarnOnAnUnsafeFlowWithoutConfirmation() {
        assertFiresOn(SCHEDULABLE_VIOLATIONS, "ikanos-schedulable-confirm-unsafe", List.of(
            "$.capability.exposes[0].tools.schedule-reminder"));
    }

    @Test
    public void schedulableRulesShouldNotFireOnTheCompliantFixture() {
        String output = lintFixtureAtSeverity("rules/polychro-schedulable-compliant.yaml", "info")
            .output();
        assertFalse(output.contains("ikanos-schedulable-"), output);
        assertFalse(output.contains("ikanos-mcp-tool-inferred-call"),
            "A schedule tool calls no consumed operation: " + output);
    }

    @Test
    public void scheduleRulesShouldNotFireOnTheCompliantFixture() {
        String output = lintFixtureAtSeverity("rules/polychro-schedules-compliant.yaml", "info")
            .output();
        assertFalse(output.contains("ikanos-schedule-"), output);
    }

    /**
     * Lint a fixture file under {@code src/test/resources/}, failing on findings at
     * {@code severity} or above.
     */
    private LintResult lintFixtureAtSeverity(String relativePath, String severity) {
        return lint("src/test/resources/" + relativePath, severity);
    }

    /**
     * Assert that linting a fixture reports {@code ruleId} on the trusted network {@code entry}
     * (quoted as it appears in the rule message).
     */
    private void assertWarnsOn(String fixturePath, String ruleId, String entry) {
        LintResult result = lintFixture(fixturePath);
        assertTrue(result.output().lines()
                .anyMatch(line -> line.contains(ruleId) && line.contains(entry)),
            "Expected " + ruleId + " on " + entry + " in '" + fixturePath + "'.\n"
                + result.output());
    }

    /**
     * Assert that linting a fixture reports {@code ruleId} at {@code path}, a JSONPath from the
     * document root.
     */
    private void assertReportsAt(String fixturePath, String ruleId, String path) {
        LintResult result = lintFixture(fixturePath);
        assertTrue(result.output().lines()
                .anyMatch(line -> line.startsWith(path + "  ")
                    && line.contains("  " + ruleId + "  ")),
            "Expected " + ruleId + " at " + path + " in '" + fixturePath + "'.\n"
                + result.output());
    }

    /**
     * Lint a fixture file under {@code src/test/resources/} with the project ruleset.
     */
    private LintResult lintFixture(String relativePath) {
        return lint("src/test/resources/" + relativePath);
    }

    /**
     * Assert that linting a fixture both exits non-zero and includes the given rule id
     * in its output. Use this for any rule whose severity is {@code error}.
     */
    private void assertRuleFires(String fixturePath, String ruleId) {
        LintResult result = lintFixture(fixturePath);
        assertTrue(result.exitCode() != 0,
            "Expected fixture '" + fixturePath + "' to fail linting, but it passed.\n"
                + result.output());
        assertTrue(result.output().contains(ruleId),
            "Expected lint output for '" + fixturePath + "' to reference " + ruleId + ".\n"
                + result.output());
    }

    /** Lint a YAML file with the project ruleset, failing on errors. */
    private LintResult lint(String file) {
        return lint(file, "error");
    }

    /**
     * Lint a YAML file with the project ruleset. The result fails ({@code exitCode} 1) when a
     * finding is at {@code failSeverity} ({@code error}, {@code warn} or {@code info}) or above.
     * Its output has one line per finding: path, severity, rule and message.
     */
    private LintResult lint(String file, String failSeverity) {
        List<Diagnostic> diagnostics = linter.lint(Document.fromYaml(projectRoot.resolve(file)));
        Severity threshold = Severity.valueOf(failSeverity.toUpperCase(Locale.ROOT));
        StringBuilder output = new StringBuilder();
        boolean failed = false;
        for (Diagnostic diagnostic : diagnostics) {
            output.append(diagnostic.path()).append("  ")
                .append(diagnostic.severity().name().toLowerCase(Locale.ROOT))
                .append("  ").append(diagnostic.code()).append("  ")
                .append(diagnostic.message()).append('\n');
            failed |= diagnostic.severity().ordinal() <= threshold.ordinal();
        }
        return new LintResult(failed ? 1 : 0, output.toString());
    }

    private record LintResult(int exitCode, String output) {
    }
}
