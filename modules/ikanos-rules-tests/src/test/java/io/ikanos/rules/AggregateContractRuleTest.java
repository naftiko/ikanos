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
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import io.polychro.core.Linter;
import io.polychro.core.LinterConfig;
import io.polychro.spi.Diagnostic;
import io.polychro.spi.Document;
import io.polychro.spi.Severity;

/**
 * The opt-in {@code ikanos-aggregate-contract} rule (issue #1292), used the way a project uses
 * it: {@code contract-rules.yml}, a ruleset of its own, declares the function and the rule with
 * its contract aggregates in {@code functionOptions.contracts}, a copy of the aggregates of
 * {@code cart-contract.yml} that a test keeps equal.
 */
public class AggregateContractRuleTest {

    private static final String RULE = "ikanos-aggregate-contract";
    private static final String FIXTURES = "src/test/resources/rules/aggregate-contract/";

    @TempDir
    static Path tempDir;

    private static Linter contractLinter;
    private static Linter defaultLinter;

    @BeforeAll
    public static void buildLinters() {
        contractLinter = linter(specModule().resolve(FIXTURES + "contract-rules.yml"));
        defaultLinter = linter(ikanosRuleset());
    }

    private static Linter linter(Path ruleset) {
        LinterConfig config = new LinterConfig(List.of("ruleset"),
            Map.of("ruleset", Map.of("rulesetPath", ruleset.toString())), false, "json-schema");
        return Linter.builder().config(config).build();
    }

    private static Path specModule() {
        return Path.of(System.getProperty("user.dir")).resolve("../ikanos-spec")
            .toAbsolutePath().normalize();
    }

    private static Path ikanosRuleset() {
        return specModule().resolve("src/main/resources/rules/ikanos-rules.yml");
    }

    private static List<Diagnostic> lint(Linter linter, String fixture) {
        return linter.lint(Document.fromYaml(specModule().resolve(FIXTURES + fixture)));
    }

    private static List<String> findings(Linter linter, String fixture) {
        return lint(linter, fixture).stream()
            .filter(d -> RULE.equals(d.code()))
            .map(d -> d.path() + "  " + d.message())
            .toList();
    }

    /** A ruleset like contract-rules.yml whose contracts option is the given value. */
    private static Linter linterWithContracts(String name, Object contracts) throws IOException {
        Map<String, Object> options = new LinkedHashMap<>();
        options.put("contracts", contracts);
        Map<String, Object> rule = new LinkedHashMap<>();
        rule.put("message", "{{error}}");
        rule.put("severity", "error");
        rule.put("given", "$");
        rule.put("then", Map.of("function", "aggregate-contract", "functionOptions", options));
        Map<String, Object> ruleset = new LinkedHashMap<>();
        ruleset.put("functionsDir",
            ikanosRuleset().getParent().resolve("functions").toString().replace('\\', '/'));
        ruleset.put("functions", List.of("aggregate-contract"));
        ruleset.put("rules", Map.of(RULE, rule));
        Path file = tempDir.resolve(name + ".yml");
        Files.writeString(file, new ObjectMapper().writeValueAsString(ruleset),
            StandardCharsets.UTF_8);
        return linter(file);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> contractFile() throws IOException {
        return new YAMLMapper().readValue(specModule().resolve(FIXTURES + "cart-contract.yml")
            .toFile(), Map.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"cart-shopify.yml", "cart-stripe.yml", "cart-edge-cases.yml",
        "cart-contract.yml"})
    public void implementationsAndContractShouldPass(String fixture) {
        assertEquals(List.of(), findings(contractLinter, fixture));
    }

    @ParameterizedTest
    @ValueSource(strings = {"cart-shopify.yml", "cart-stripe.yml", "cart-edge-cases.yml",
        "cart-contract.yml"})
    public void exampleFilesShouldPassTheIkanosRuleset(String fixture) {
        List<String> errors = lint(defaultLinter, fixture).stream()
            .filter(d -> d.severity() == Severity.ERROR)
            .map(d -> d.path() + "  " + d.code() + "  " + d.message())
            .toList();
        assertEquals(List.of(), errors);
    }

    @Test
    public void mismatchedFlowsInputsAndOutputsShouldBeReported() {
        List<String> found = findings(contractLinter, "cart-violations.yml");
        String all = String.join("\n", found);
        assertEquals(10, found.size(), all);
        assertContains(found, "flow 'get-order': input 'options' is 'string', the contract says 'object'.");
        for (String output : List.of("order-id", "lines", "customer")) {
            assertContains(found, "capability.aggregates[1].flows.get-order.outputParameters[0]  "
                + "Aggregate 'orders' does not match contract 'orders', flow 'get-order': output '"
                + output + "' is missing.");
        }
        assertTrue(found.stream().noneMatch(f -> f.contains("outputParameters[1]")),
            "An output after one that always yields a value is never returned.\n" + all);
        assertContains(found, "flow 'create-cart': input 'currency' is 'integer', the contract says 'string'.");
        assertContains(found, "flow 'create-cart': input 'customer-id' is required, the contract makes it optional.");
        assertContains(found, "flow 'create-cart': input 'store-id' is required, and the contract does not declare it.");
        assertContains(found, "flow 'create-cart': output 'cart-id' is 'number', the contract says 'string'.");
        assertContains(found, "flow 'create-cart': output 'total' is missing.");
        assertContains(found, "Aggregate 'cart' does not match contract 'cart': flow 'add-item' is missing.");
        assertTrue(found.stream().noneMatch(f -> f.contains("catalog")),
            "An aggregate in no contract must not be checked.\n" + all);
    }

    @Test
    public void nestedInputsAndOutputsShouldBeReported() {
        List<String> found = findings(contractLinter, "cart-nested-violations.yml");
        String all = String.join("\n", found);
        assertEquals(9, found.size(), all);
        assertContains(found, "aggregates[0].flows.create-cart.outputParameters[1]  Aggregate 'cart' does not match contract 'cart', flow 'create-cart': output 'total' is missing.");
        assertContains(found, "Aggregate 'cart' does not match contract 'cart', flow 'add-item': input 'quantity' is missing.");
        assertContains(found, "flow 'get-order': output 'order-id' is 'number', the contract says 'string'.");
        assertContains(found, "flow 'add-item': input 'cart-id' is 'integer', the contract says 'string'.");
        assertContains(found, "flow 'get-order': input 'options.expand' is 'integer', the contract says 'boolean'.");
        assertContains(found, "flow 'get-order': input 'options.expand' is required, the contract makes it optional.");
        assertContains(found, "flow 'get-order': output 'lines[].sku' is missing.");
        assertContains(found, "flow 'get-order': output 'lines[].quantity' is 'string', the contract says 'number'.");
        assertContains(found, "flow 'get-order': output 'customer.email' is missing.");
    }

    @Test
    public void findingsShouldPointAtTheMismatchedNode() {
        List<String> found = findings(contractLinter, "cart-violations.yml");
        assertContains(found,
            "capability.aggregates[0].flows.create-cart.inputParameters.currency  ");
        assertContains(found, "capability.aggregates[0].flows  ");
        List<String> nested = findings(contractLinter, "cart-nested-violations.yml");
        assertContains(nested, "aggregates[0].flows.add-item.inputParameterSets  ");
    }

    @Test
    public void contractsShouldBeAcceptedAsAnAggregatesDocument() throws IOException {
        Linter linter = linterWithContracts("as-document", contractFile());
        assertEquals(10, findings(linter, "cart-violations.yml").size());
    }

    @Test
    public void contractsShouldBeAcceptedAsACapability() throws IOException {
        Map<String, Object> capability = Map.of("capability",
            Map.of("aggregates", contractFile().get("aggregates")));
        Linter linter = linterWithContracts("as-capability", capability);
        assertEquals(10, findings(linter, "cart-violations.yml").size());
    }

    @Test
    public void contractsShouldBeAcceptedAsOneAggregate() throws IOException {
        Object cart = ((List<?>) contractFile().get("aggregates")).get(0);
        Linter linter = linterWithContracts("as-aggregate", cart);
        assertEquals(6, findings(linter, "cart-violations.yml").size(),
            "Only the cart contract is given, so the orders implementation is not checked.");
    }

    @Test
    @SuppressWarnings("unchecked")
    public void rulesetContractShouldEqualTheContractFile() throws IOException {
        Map<String, Object> rules = new YAMLMapper().readValue(
            specModule().resolve(FIXTURES + "contract-rules.yml").toFile(), Map.class);
        Map<String, Object> rule =
            (Map<String, Object>) ((Map<String, Object>) rules.get("rules")).get(RULE);
        Map<String, Object> then = (Map<String, Object>) rule.get("then");
        Object inline = ((Map<String, Object>) then.get("functionOptions")).get("contracts");
        assertEquals(contractFile().get("aggregates"), inline,
            "contract-rules.yml must carry the aggregates of cart-contract.yml");
    }

    @Test
    public void ruleShouldBeOffInTheIkanosRuleset() {
        assertEquals(List.of(), findings(defaultLinter, "cart-violations.yml"));
    }

    private static void assertContains(List<String> found, String expected) {
        assertTrue(found.stream().anyMatch(f -> f.contains(expected)),
            "Expected a finding containing: " + expected + "\nFound:\n" + String.join("\n", found));
    }
}
