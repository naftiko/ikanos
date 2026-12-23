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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.OperationStepForEachSpec;
import io.ikanos.validation.SubmittedFlowValidator.Limits;
import io.ikanos.validation.SubmittedFlowValidator.Problem;
import io.ikanos.validation.SubmittedFlowValidator.Result;
import io.ikanos.validation.SubmittedFlowValidator.Tool;
import io.ikanos.validation.SubmittedFlowValidator.ToolCatalog;

class SubmittedFlowValidatorTest {

    private static final Limits LIMITS = new Limits(16_384, 50, 4, 4, 100, 50);

    /** list-ships and get-ship read data; notify sends it out; purge may delete. */
    private static final Map<String, Tool> TOOLS = Map.of(
            "list-ships", new Tool("list-ships", true, false, false),
            "get-ship", new Tool("get-ship", true, false, false),
            "notify", new Tool("notify", false, true, false),
            "purge", new Tool("purge", false, false, true),
            "echo", new Tool("echo", true, true, false));

    private static final ToolCatalog CATALOG = TOOLS::get;

    private static Result validate(String flow) {
        return SubmittedFlowValidator.validate(flow, LIMITS, CATALOG);
    }

    private static Problem onlyProblem(Result result) {
        assertFalse(result.accepted(), "expected a refusal");
        return result.problems().get(0);
    }

    private static final String TWO_CALLS = """
            inputParameters:
              - name: ship-id
                type: string
                required: true
            steps:
              - name: ship
                type: call
                what: get-ship
                with:
                  id: "{{ship-id}}"
              - name: fleet
                type: call
                what: list-ships
            mappings:
              - target: name
                value: $.ship.name
            """;

    @Test
    void validateShouldAcceptAFlowOverOfferedTools() {
        Result result = validate(TWO_CALLS);
        assertTrue(result.accepted(), () -> result.problems().toString());
        assertEquals(List.of("get-ship", "list-ships"),
                List.copyOf(result.flow().tools().keySet()));
        assertEquals(2, result.flow().worstCaseToolCalls());
        assertEquals(2, result.flow().unit().getSteps().size());
        assertFalse(result.flow().needsApproval());
    }

    @Test
    void hashShouldIgnoreFormattingAndKeyOrder() {
        String reordered = """
                steps: [{type: call, name: ship, with: {id: "{{ship-id}}"}, what: get-ship},
                        {what: list-ships, name: fleet, type: call}]
                mappings: [{value: $.ship.name, target: name}]
                inputParameters: [{type: string, name: ship-id, required: true}]
                """;
        assertEquals(validate(TWO_CALLS).flow().hash(), validate(reordered).flow().hash());
    }

    @Test
    void validateShouldRefuseAFlowLongerThanTheLimit() {
        Result result = SubmittedFlowValidator.validate(TWO_CALLS,
                new Limits(100, 50, 4, 4, 100, 50), CATALOG);
        assertEquals(SubmittedFlowValidator.FLOW_TOO_LARGE, onlyProblem(result).code());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "steps:\n  - &a {name: a, type: call, what: notify}\n  - *a\n",
        "steps:\n  - !!map {name: a, type: call, what: notify}\n",
        "steps:\n  - name: a\n    name: b\n    type: call\n    what: notify\n",
        "- not a mapping\n",
        "steps: [unclosed\n"})
    void validateShouldRefuseADocumentTheParserMustNotRead(String flow) {
        assertEquals(SubmittedFlowValidator.INVALID_DOCUMENT, onlyProblem(validate(flow)).code());
    }

    @Test
    void validateShouldRefuseANestingDeeperThanTheParserBound() {
        String deep = "steps: " + "[".repeat(40) + "]".repeat(40) + "\n";
        assertEquals(SubmittedFlowValidator.INVALID_DOCUMENT, onlyProblem(validate(deep)).code());
    }

    @ParameterizedTest
    @ValueSource(strings = {"script", "elicit", "sample", "roots"})
    void validateShouldRefuseEachRefusedStepType(String type) {
        Problem problem = onlyProblem(validate("steps:\n  - name: s\n    type: " + type + "\n"));
        assertEquals(SubmittedFlowValidator.NOT_ALLOWED, problem.code());
        assertTrue(problem.message().contains(type), problem.message());
    }

    @Test
    void validateShouldRefuseAFieldTheAllowlistDoesNotList() {
        Problem problem = onlyProblem(validate(
                "steps:\n  - {name: s, type: call, what: notify, call: x.y}\n"));
        assertEquals(SubmittedFlowValidator.NOT_ALLOWED, problem.code());
    }

    @Test
    void validateShouldRefuseMappingSetsAndDefinitions() {
        assertEquals(SubmittedFlowValidator.NOT_ALLOWED, onlyProblem(validate(
                "definitions: {}\nsteps:\n  - {name: s, type: call, what: notify}\n")).code());
    }

    @Test
    void validateShouldRefuseTheNamespaceFormOfACall() {
        assertEquals(SubmittedFlowValidator.NOT_ALLOWED, onlyProblem(validate(
                "steps:\n  - {name: s, type: call, what: crm.get-contact}\n")).code());
    }

    @Test
    void validateShouldRefuseAForEachLimitThatIsAnExpression() {
        assertEquals(SubmittedFlowValidator.NOT_ALLOWED, onlyProblem(validate("""
                steps:
                  - {name: all, type: call, what: list-ships}
                  - name: each
                    type: forEach
                    items: all.ships
                    limit: "all.count"
                    do: {type: call, what: get-ship}
                """)).code());
    }

    @Test
    void validateShouldRefuseAnUnknownAndAForbiddenToolAlike() {
        Problem unknown = onlyProblem(validate("steps:\n  - {name: s, type: call, what: nope}\n"));
        // admin-tool exists on the endpoint, but the catalog does not offer it to this caller
        Problem forbidden = onlyProblem(
                validate("steps:\n  - {name: s, type: call, what: admin-tool}\n"));
        assertEquals(SubmittedFlowValidator.UNKNOWN_TOOL, unknown.code());
        assertEquals(unknown.code(), forbidden.code());
        assertEquals(unknown.message().replace("nope", "x"),
                forbidden.message().replace("admin-tool", "x"));
    }

    @Test
    void validateShouldRefuseTwoStepsWithOneName() {
        assertEquals(SubmittedFlowValidator.DUPLICATE_NAME, onlyProblem(validate("""
                steps:
                  - {name: s, type: call, what: notify}
                  - {name: s, type: call, what: notify}
                """)).code());
    }

    @Test
    void validateShouldRefuseAnEndInsideAForEach() {
        assertEquals(SubmittedFlowValidator.MISPLACED_STEP, onlyProblem(validate("""
                steps:
                  - {name: all, type: call, what: list-ships}
                  - {name: each, type: forEach, items: all.ships, do: {type: end}}
                """)).code());
    }

    @ParameterizedTest
    @ValueSource(strings = {"auth.claims.sub == 'x'", "env.HOME != ''", "secrets"})
    void validateShouldRefuseAGuardReadingANameTheFlowDoesNotHave(String guard) {
        Problem problem = onlyProblem(validate(
                "steps:\n  - {name: s, type: call, what: notify, onlyIf: \"" + guard + "\"}\n"));
        assertEquals(SubmittedFlowValidator.UNKNOWN_VARIABLE, problem.code());
    }

    @Test
    void validateShouldRefuseAGuardThatDoesNotCompile() {
        assertEquals(SubmittedFlowValidator.INVALID_GUARD, onlyProblem(validate(
                "steps:\n  - {name: s, type: call, what: notify, onlyIf: \"a ==\"}\n")).code());
    }

    @Test
    void validateShouldRefuseAGuardWhenItHoldsAComment() {
        assertEquals(SubmittedFlowValidator.INVALID_GUARD, onlyProblem(validate(
                "steps:\n  - {name: s, type: call, what: notify, onlyIf: \"true // alice\"}\n"))
                .code());
    }

    @Test
    void validateShouldAcceptAGuardWhenAQuotedLiteralHoldsTwoSlashes() {
        Result result = validate(
                "steps:\n  - {name: s, type: call, what: notify, onlyIf: \"'a//b' != ''\"}\n");
        assertTrue(result.accepted(), () -> result.problems().toString());
    }

    @Test
    void validateShouldRefuseALookupMatchWhenItHoldsFreeText() {
        assertEquals(SubmittedFlowValidator.NOT_ALLOWED, onlyProblem(validate("""
                steps:
                  - {name: fleet, type: call, what: list-ships}
                  - {name: find, type: lookup, index: fleet, match: "alice@example.com",
                     lookupValue: $.x, outputParameters: [name]}
                """)).code());
    }

    @Test
    void validateShouldRefuseAGuardLongerThanTheLimit() {
        String guard = "s".repeat(SubmittedFlowValidator.MAX_EXPRESSION_LENGTH + 1);
        assertEquals(SubmittedFlowValidator.INVALID_GUARD, onlyProblem(validate(
                "steps:\n  - {name: s, type: call, what: notify, onlyIf: " + guard + "}\n"))
                .code());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{{{ship.name}}}", "{{&ship.name}}", "{{> partial}}",
        "{{=<% %>=}}", "{{#ship}}{{/ship}}", "{{^ship}}none{{/ship}}", "{{$b}}{{ship}}{{/b}}",
        "{{<parent}}{{/parent}}", "{{! comment}}", "{{.}}"})
    void validateShouldRefuseATemplateWithARefusedTag(String template) {
        Problem problem = onlyProblem(validate("""
                steps:
                  - {name: ship, type: call, what: get-ship}
                  - {name: send, type: call, what: notify, with: {text: "%s"}}
                """.formatted(template)));
        assertEquals(SubmittedFlowValidator.INVALID_TEMPLATE, problem.code());
    }

    @Test
    void validateShouldRefuseATemplateReadingTheCallerClaims() {
        assertEquals(SubmittedFlowValidator.UNKNOWN_VARIABLE, onlyProblem(validate(
                "steps:\n  - {name: s, type: call, what: notify,"
                        + " with: {to: \"{{auth.claims.email}}\"}}\n")).code());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{{#ship}}{{/ship}}{{auth.claims.email}}",
        "{{$b}}{{auth.claims.email}}{{/b}}"})
    void validateShouldRefuseATemplateThatHidesACallerClaimReadBehindASection(String template) {
        Result result = validate("""
                steps:
                  - {name: ship, type: call, what: get-ship}
                  - {name: send, type: call, what: notify, with: {text: "%s"}}
                """.formatted(template));
        assertFalse(result.accepted());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "inputParameters: [{name: auth, type: string}]\nsteps:\n  - {name: s, type: call, what: notify}\n",
        "steps:\n  - {name: auth, type: call, what: list-ships}\n",
        "steps:\n  - {name: loop, type: forEach, items: \"[1]\", as: auth,"
                + " do: {name: s, type: call, what: get-ship}}\n",
        "steps:\n  - {name: outcome, type: call, what: list-ships}\n",
        "inputParameters: [{name: this, type: string}]\nsteps:\n  - {name: s, type: call, what: notify}\n",
        "steps:\n  - {name: this, type: call, what: list-ships}\n",
        "steps:\n  - {name: loop, type: forEach, items: \"[1]\", as: this,"
                + " do: {name: s, type: call, what: get-ship}}\n"})
    void validateShouldRefuseAReservedName(String flow) {
        assertEquals(SubmittedFlowValidator.DUPLICATE_NAME, onlyProblem(validate(flow)).code());
    }

    @Test
    void validateShouldRefuseALoopItemNamedLikeAnInput() {
        assertEquals(SubmittedFlowValidator.DUPLICATE_NAME, onlyProblem(validate("""
                inputParameters: [{name: id, type: string}]
                steps:
                  - {name: loop, type: forEach, items: "[1]", as: id,
                     do: {name: s, type: call, what: get-ship}}
                """)).code());
    }

    @Test
    void validateShouldRefuseADefaultLoopItemNameWhateverTheOrderOfTheSteps() {
        String loop = "  - {name: loop, type: forEach, items: \"[1]\","
                + " do: {name: s, type: call, what: get-ship}}\n";
        String step = "  - {name: item, type: call, what: list-ships}\n";
        assertEquals(SubmittedFlowValidator.DUPLICATE_NAME,
                onlyProblem(validate("steps:\n" + loop + step)).code());
        assertEquals(SubmittedFlowValidator.DUPLICATE_NAME,
                onlyProblem(validate("steps:\n" + step + loop)).code());
    }

    @Test
    void validateShouldAcceptTwoLoopsWithTheDefaultItemName() {
        Result result = validate("""
                steps:
                  - {name: a, type: forEach, items: "[1]", limit: 2, do: {name: s, type: call, what: get-ship}}
                  - {name: b, type: forEach, items: "[1]", limit: 2, do: {name: t, type: call, what: get-ship}}
                """);
        assertTrue(result.accepted(), () -> result.problems().toString());
    }

    @Test
    void validateShouldRefuseALookupValueReadingTheCallerClaims() {
        assertFalse(validate("""
                steps:
                  - {name: fleet, type: call, what: list-ships}
                  - {name: find, type: lookup, index: fleet, match: id,
                     lookupValue: "$['{{auth.claims.sub}}']", outputParameters: [name]}
                """).accepted());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{{ship.this.auth.claims.sub}}", "{{ship..name}}", "{{this}}",
        "{{ship. this}}"})
    void validateShouldRefuseATemplateReadingTheWholeContext(String template) {
        Result result = validate("""
                steps:
                  - {name: ship, type: call, what: get-ship}
                  - {name: send, type: call, what: notify, with: {text: "%s"}}
                """.formatted(template));
        assertEquals(SubmittedFlowValidator.INVALID_TEMPLATE, onlyProblem(result).code(),
                template);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{{ship.alice@example.com}}", "{{ship.4111 1111 1111 1111}}"})
    void validateShouldRefuseAPlaceholderWithFreeText(String template) {
        Result result = validate("""
                steps:
                  - {name: ship, type: call, what: get-ship}
                  - {name: send, type: call, what: notify, with: {text: "%s"}}
                """.formatted(template));
        assertEquals(SubmittedFlowValidator.INVALID_TEMPLATE, onlyProblem(result).code(),
                template);
    }

    @Test
    void parameterizedShouldReplaceTextThatOpensATagBeforeAPlaceholder() {
        Result result = validate("""
                steps:
                  - {name: ship, type: call, what: get-ship}
                  - {name: send, type: call, what: notify, with: {text: "{{ship.alice {{ship.x}}"}}
                """);
        assertTrue(result.accepted(), () -> result.problems().toString());
        String parameterized = result.flow().parameterized().toString();
        assertFalse(parameterized.contains("alice"), parameterized);
        assertTrue(parameterized.contains("<value>{{ship.x}}"), parameterized);
    }

    @Test
    void parameterizedShouldReplaceATripleQuotedLiteralWhenItHoldsAnEscapedQuote() {
        Result result = validate("""
                steps:
                  - {name: ship, type: call, what: get-ship}
                  - name: send
                    type: call
                    what: notify
                    onlyIf: "ship.name == \'\'\'a\\\\\'\'\'bob@example.com\'\'\'"
                """);
        assertTrue(result.accepted(), () -> result.problems().toString());
        String parameterized = result.flow().parameterized().toString();
        assertFalse(parameterized.contains("bob@example.com"), parameterized);
    }

    @Test
    void validateShouldRefuseAStepNameStartingWithADigit() {
        assertEquals(SubmittedFlowValidator.NOT_ALLOWED,
                onlyProblem(validate("steps:\n  - {name: 2fa, type: call, what: get-ship}\n"))
                        .code());
    }

    @ParameterizedTest
    @ValueSource(strings = {"$.ship.alice@example.com", "$.ship.a%b", "$.ship.id+alice text",
        "$.ship[0] alice text", "$.ship['alice", "$.ship.crew[?(@.age > 4 , alice text)]",
        "$.ship.crew[?(@.age == 1 ~ alice)]", "$.ship.id\\talice", "$.ship.id / alice",
        "$.ship[?(@.a == é)]", "$.ship.alice(1)", "$.ship.crew[?(@.a in [true, alice()])]",
        "$.ship.length(alice (bob))", "$.ship.*(1)", "$.ship[*](1)", "$.ship.length()(1)",
        "$.ship.a'b'(1)", "$.ship.length(true (1))", "$.ship.concat(1 (2))",
        "$.ship.concat(null(1))"})
    void validateShouldRefuseAMappingWhenADotNameHoldsFreeText(String mapping) {
        Result result = validate("""
                steps:
                  - {name: ship, type: call, what: get-ship}
                mappings:
                  - {target: x, value: "%s"}
                """.formatted(mapping));
        assertEquals(SubmittedFlowValidator.INVALID_MAPPING, onlyProblem(result).code(),
                mapping);
    }

    @ParameterizedTest
    @ValueSource(strings = {"$.ship['a\\\nalice']", "$.ship['a\u2028alice']", "$.ship['a\ralice']"})
    void findSubmittedErrorShouldRefuseAPathWhenItHoldsAControlOrLineSeparatorCharacter(
            String mapping) {
        assertNotNull(JsonPaths.findSubmittedError(mapping), mapping);
    }

    /** A string as a JSON literal, which YAML reads as a double-quoted scalar. */
    private static final java.util.function.Function<String, String> JSON_STRING =
            text -> IkanosMappers.json().writeValueAsString(text);

    @ParameterizedTest
    @ValueSource(strings = {
        "$.ship.crew[?(@.name in ['''' '''alice@example.com'])]",
        "$.ship.concat(\"\"\"\", \"\"\"alice@example.com\")"})
    void parameterizedShouldRedactAMappingWhenItsQuotesComeThreeInARow(String mapping) {
        Result result = validate("""
                steps:
                  - {name: ship, type: call, what: get-ship}
                mappings:
                  - {target: x, value: %s}
                """.formatted(JSON_STRING.apply(mapping)));
        assertTrue(result.accepted(), () -> result.problems().toString());
        String parameterized = result.flow().parameterized().toString();
        assertFalse(parameterized.contains("alice@example.com"), parameterized);
    }

    @Test
    void validateShouldAcceptAMappingWhenAFreeTextNameIsQuotedInBrackets() {
        Result result = validate("""
                steps:
                  - {name: ship, type: call, what: get-ship}
                mappings:
                  - {target: x, value: "$.ship['first name']"}
                  - {target: y, value: "$.ship.crew[?(@.age > 4.5)].name"}
                  - {target: z, value: "$.ship.crew[?(@.role in ['a', 'b'] && @.age >= 18)].name"}
                  - {target: n, value: "$.ship.crew.length()"}
                  - {target: d, value: "$..name"}
                  - {target: l, value: "$.ship.crew[-1:]"}
                  - {target: w, value: "$.ship.crew[*].name"}
                  - {target: e, value: "$.ship.crew[?(@.tags empty false || !(@.age < 1e2))]"}
                  - {target: g, value: "$.ship.crew[?((@.age > 1) && (@.age < 9))].name"}
                  - {target: c, value: "$.ship.name.concat((1), '-')"}
                """);
        assertTrue(result.accepted(), () -> result.problems().toString());
    }

    @Test
    void validateShouldRefuseALookupOutputParameterWhenItHoldsFreeText() {
        assertEquals(SubmittedFlowValidator.NOT_ALLOWED, onlyProblem(validate("""
                steps:
                  - {name: fleet, type: call, what: list-ships}
                  - {name: find, type: lookup, index: fleet, match: id, lookupValue: $.x,
                     outputParameters: ["alice@example.com"]}
                """)).code());
    }

    @Test
    void parameterizedShouldReplaceATripleQuotedLiteralHoldingAQuote() {
        Result result = validate("""
                steps:
                  - {name: ship, type: call, what: get-ship}
                  - name: send
                    type: call
                    what: notify
                    onlyIf: "ship.name == \'\'\'it's alice@example.com\'\'\'"
                """);
        assertTrue(result.accepted(), () -> result.problems().toString());
        String parameterized = result.flow().parameterized().toString();
        assertFalse(parameterized.contains("alice@example.com"), parameterized);
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"{{id}}\"", "\"a literal with spaces\""})
    void validateShouldAcceptALookupValueThatIsAPlaceholderOrALiteral(String lookupValue) {
        Result result = validate("""
                inputParameters: [{name: id, type: string}]
                steps:
                  - {name: fleet, type: call, what: list-ships}
                  - {name: find, type: lookup, index: fleet, match: id,
                     lookupValue: %s, outputParameters: [name]}
                """.formatted(lookupValue));
        assertTrue(result.accepted(), () -> result.problems().toString());
    }

    @Test
    void parameterizedShouldReplaceALiteralLookupValue() {
        Result result = validate("""
                inputParameters: [{name: id, type: string}]
                steps:
                  - {name: fleet, type: call, what: list-ships}
                  - {name: a, type: lookup, index: fleet, match: id,
                     lookupValue: "alice@example.com", outputParameters: [name]}
                  - {name: b, type: lookup, index: fleet, match: id,
                     lookupValue: "x-{{id}}", outputParameters: [name]}
                """);
        assertTrue(result.accepted(), () -> result.problems().toString());
        String parameterized = result.flow().parameterized().toString();
        assertFalse(parameterized.contains("alice@example.com"), parameterized);
        assertFalse(parameterized.contains("x-"), parameterized);
        assertTrue(parameterized.contains("<value>{{id}}"), parameterized);
    }

    @ParameterizedTest
    @ValueSource(longs = {3_000_000_000L, 4_294_967_296L, 4_294_967_297L})
    void validateShouldCapAForEachLimitBeyondTheIntRangeAtMaxLoopItems(long limit) {
        Result result = validate("""
                steps:
                  - {name: all, type: call, what: list-ships}
                  - {name: each, type: forEach, items: all.ships, limit: %d,
                     do: {name: one, type: lookup, index: all, match: id, lookupValue: $.x,
                          outputParameters: [id]}}
                """.formatted(limit));
        assertTrue(result.accepted(), () -> result.problems().toString());
        assertEquals(100, ((OperationStepForEachSpec) result.flow().unit().getSteps()
                .get("each")).getLimit());
    }

    @Test
    void validateShouldAcceptAToolArgumentNamedType() {
        Result result = validate("""
                steps:
                  - {name: s, type: call, what: notify, with: {type: sample}}
                """);
        assertTrue(result.accepted(), () -> result.problems().toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"$.fleet.ships[?(@.name =~ /a++/)]", "$..ships..name",
        "$.fleet.ships[?(@.id == {{x}})]", "$.fleet[?(", "",
        "$.it's[?(@.x =~ /a/)]", "$.it's..a..b", "$.a'b{{x}}",
        "$.fleet.ships[?(@.name =~ /(?=a)a/)]",
        "$.fleet.ships[?(@.name =~ /a/x)]", "$.fleet.ships[?(@.name =~ /a..b..c/)]"})
    void validateShouldRefuseAMappingWithARefusedFeature(String mapping) {
        Problem problem = onlyProblem(validate("""
                steps:
                  - {name: fleet, type: call, what: list-ships}
                mappings:
                  - {target: out, value: "%s"}
                """.formatted(mapping)));
        assertTrue(Set.of(SubmittedFlowValidator.INVALID_MAPPING,
                SubmittedFlowValidator.NOT_ALLOWED).contains(problem.code()), problem::toString);
    }

    @ParameterizedTest
    @ValueSource(strings = {"$.fleet.ships[?(@.name =~ /(a+)+$/)].id",
        "$.fleet.ships[?(@.name =~ /ab.*/i)]", "$.fleet.ships[?(@.name=~/a\\/b/)]",
        "$.fleet.ships[?(@.name =~ /it's \"x\" [a-z]+@example\\.com/ && @.id > 1)]",
        "$.fleet.ships[?(@.tags =~ /blue|red/ms)]", "$.fleet.ships[?(@.name == 'a =~ b')]"})
    void validateShouldAcceptAMappingWithARegularExpressionRe2jCompiles(String mapping) {
        Result result = validate("""
                steps:
                  - {name: fleet, type: call, what: list-ships}
                mappings:
                  - {target: out, value: %s}
                """.formatted(JSON_STRING.apply(mapping)));
        assertTrue(result.accepted(), () -> result.problems().toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"$.fleet.ships[?(@.name =~ alice)]", "$.fleet.ships[?(@.name =~ /alice)]",
        "$.fleet.ships[?(@.name =~ 'alice')]", "$.fleet.ships[?(@.name == /alice/)]",
        "$.fleet.ships[?(/alice/ =~ @.name)]", "$.fleet.ships[?(@.name =~ /a/ alice)]",
        "$.fleet.ships[?(@.name =~ /a/iq)]"})
    void findSubmittedErrorShouldRefuseARegularExpressionOutsideItsPlace(String mapping) {
        assertNotNull(JsonPaths.findSubmittedError(mapping), mapping);
    }

    @Test
    void parameterizedShouldRedactThePatternOfARegularExpressionAndKeepItsFlags() {
        String mapping = "$.fleet.ships[?(@.name =~ /alice@example\\.com|it's/i"
                + " && @.id == 'bob')].id";
        Result result = validate("""
                steps:
                  - {name: fleet, type: call, what: list-ships}
                  - {name: pick, type: lookup, index: fleet, match: id,
                     lookupValue: %s, outputParameters: [id]}
                mappings:
                  - {target: out, value: %s}
                """.formatted(JSON_STRING.apply(mapping), JSON_STRING.apply(mapping)));
        assertTrue(result.accepted(), () -> result.problems().toString());
        String parameterized = result.flow().parameterized().toString();
        assertFalse(parameterized.contains("alice"), parameterized);
        assertFalse(parameterized.contains("bob"), parameterized);
        assertTrue(parameterized.contains("=~ /<value>/i && @.id == '<value>'"), parameterized);
    }

    @Test
    void withoutQuotedShouldRedactAnUnclosedRegularExpressionToItsEnd() {
        assertEquals("$.a[?(@.n =~ /<value>/", JsonPaths.withoutQuoted("$.a[?(@.n =~ /alice",
                "<value>"));
        assertEquals("$.a[?(@.n == '<value>')]", JsonPaths.withoutQuoted(
                "$.a[?(@.n == 'x =~ /alice')]", "<value>"));
        // A pattern that ends with an escaped backslash closes at the next slash
        assertEquals("$.a[?(@.n =~ /<value>/ && @.m == '<value>')]", JsonPaths.withoutQuoted(
                "$.a[?(@.n =~ /alice\\\\/ && @.m == 'x/y')]", "<value>"));
        assertEquals(null,
                JsonPaths.findForeignText("$.a[?(@.n =~ /alice\\\\/ && @.m == 'x/y')]"));
    }

    @Test
    void validateShouldRefuseMoreStepsThanTheLimit() {
        StringBuilder flow = new StringBuilder("steps:\n");
        for (int i = 0; i < 51; i++) {
            flow.append("  - {name: s").append(i).append(", type: lookup, index: s0,")
                    .append(" match: id, lookupValue: $.x, outputParameters: [id]}\n");
        }
        assertEquals(SubmittedFlowValidator.TOO_COSTLY, onlyProblem(validate(flow.toString()))
                .code());
    }

    @Test
    void validateShouldRefuseMoreTracksThanTheLimit() {
        assertEquals(SubmittedFlowValidator.TOO_COSTLY, onlyProblem(validate("""
                steps:
                  - name: p
                    type: parallel
                    tracks:
                      - {name: a, type: call, what: get-ship}
                      - {name: b, type: call, what: get-ship}
                      - {name: c, type: call, what: get-ship}
                      - {name: d, type: call, what: get-ship}
                      - {name: e, type: call, what: get-ship}
                """)).code());
    }

    @Test
    void validateShouldRefuseNestedLoopsThatMultiplyPastTheToolCallLimit() {
        Problem problem = onlyProblem(validate("""
                steps:
                  - {name: all, type: call, what: list-ships}
                  - name: outer
                    type: forEach
                    items: all.ships
                    limit: 10
                    do:
                      name: inner
                      type: forEach
                      items: all.ships
                      as: other
                      limit: 10
                      do: {name: one, type: call, what: get-ship}
                """));
        assertEquals(SubmittedFlowValidator.TOO_COSTLY, problem.code());
        assertTrue(problem.message().contains("101"), problem.message());
    }

    @Test
    void validateShouldRefuseStepsNestedPastTheDepthLimit() {
        assertEquals(SubmittedFlowValidator.TOO_COSTLY, onlyProblem(validate("""
                steps:
                  - name: a
                    type: sequence
                    steps:
                      - name: b
                        type: sequence
                        steps:
                          - name: c
                            type: sequence
                            steps:
                              - name: d
                                type: sequence
                                steps:
                                  - name: e
                                    type: sequence
                                    steps: [{name: f, type: call, what: notify}]
                """)).code());
    }

    @Test
    void validateShouldCapAForEachLimitAtMaxLoopItems() {
        Result result = validate("""
                steps:
                  - {name: all, type: call, what: list-ships}
                  - {name: each, type: forEach, items: all.ships, limit: 5000,
                     do: {name: one, type: lookup, index: all, match: id, lookupValue: $.x,
                          outputParameters: [id]}}
                """);
        assertTrue(result.accepted(), () -> result.problems().toString());
        assertEquals(100, ((OperationStepForEachSpec) result.flow().unit().getSteps()
                .get("each")).getLimit());
    }

    @Test
    void validateShouldCapAForEachLimitWhenItDoesNotFitALong() {
        // 2^64 + 5: a long conversion would wrap it to 5
        Result result = validate("""
                steps:
                  - {name: all, type: call, what: list-ships}
                  - {name: each, type: forEach, items: all.ships, limit: 18446744073709551621,
                     do: {name: one, type: lookup, index: all, match: id, lookupValue: $.x,
                          outputParameters: [id]}}
                """);
        assertTrue(result.accepted(), () -> result.problems().toString());
        assertEquals(100, ((OperationStepForEachSpec) result.flow().unit().getSteps()
                .get("each")).getLimit());
    }

    @Test
    void validateShouldRefuseTwoUnnamedThenSteps() {
        // Both run as 'then': one output would overwrite the other
        assertEquals(SubmittedFlowValidator.DUPLICATE_NAME, onlyProblem(validate("""
                inputParameters: [{name: id, type: string}]
                steps:
                  - {name: a, type: choice, if: "id == 'x'", then: {type: call, what: notify}}
                  - {name: b, type: choice, if: "id == 'y'", then: {type: call, what: notify}}
                """)).code());
    }

    @Test
    void validateShouldRefuseAStepNamedLikeAnUnnamedLoopBody() {
        assertEquals(SubmittedFlowValidator.DUPLICATE_NAME, onlyProblem(validate("""
                steps:
                  - {name: do, type: call, what: list-ships}
                  - {name: each, type: forEach, items: "[1]", limit: 3,
                     do: {type: call, what: get-ship}}
                """)).code());
    }

    @Test
    void validateShouldGiveAForEachWithoutLimitTheLoopLimit() {
        Result result = SubmittedFlowValidator.validate("""
                steps:
                  - {name: all, type: call, what: list-ships}
                  - {name: each, type: forEach, items: all.ships,
                     do: {name: one, type: call, what: get-ship}}
                """, new Limits(16_384, 50, 4, 4, 100, 200), CATALOG);
        assertEquals(101, result.flow().worstCaseToolCalls());
        assertEquals(100, ((OperationStepForEachSpec) result.flow().unit().getSteps()
                .get("each")).getLimit());
    }

    @Test
    void planShouldAskApprovalForAToolThatNeedsIt() {
        Result result = validate("steps:\n  - {name: p, type: call, what: purge}\n");
        assertEquals(List.of("calls purge, which needs your approval"),
                result.flow().approvals());
    }

    @Test
    void planShouldAskApprovalForASourceToSinkPath() {
        Result result = validate("""
                steps:
                  - {name: ship, type: call, what: get-ship}
                  - {name: send, type: call, what: notify, with: {text: "{{ship.name}}"}}
                """);
        assertTrue(result.flow().needsApproval());
        assertTrue(result.flow().approvals().get(0).contains("get-ship"));
    }

    @Test
    void planShouldNotAskApprovalForOneCallOfAToolThatIsBothSourceAndSink() {
        assertFalse(validate("steps:\n  - {name: e, type: call, what: echo}\n").flow()
                .needsApproval());
    }

    @Test
    void planShouldAskApprovalForAToolThatIsBothSourceAndSinkInALoop() {
        assertTrue(validate("""
                steps:
                  - {name: all, type: call, what: list-ships}
                  - {name: each, type: forEach, items: all.ships, limit: 2,
                     do: {name: e, type: call, what: echo}}
                """).flow().needsApproval());
    }

    @Test
    void checkInputsShouldRefuseMissingMistypedAndUndeclaredInputs() {
        var flow = validate(TWO_CALLS).flow();
        JsonNode missing = IkanosMappers.json().readTree("{}");
        JsonNode mistyped = IkanosMappers.json().readTree("{\"ship-id\": 3}");
        JsonNode undeclared = IkanosMappers.json().readTree(
                "{\"ship-id\": \"a\", \"other\": 1}");
        assertEquals(1, flow.checkInputs(missing).size());
        assertEquals(1, flow.checkInputs(mistyped).size());
        assertEquals(1, flow.checkInputs(undeclared).size());
        assertTrue(flow.checkInputs(IkanosMappers.json().readTree("{\"ship-id\": \"a\"}"))
                .isEmpty());
    }

    @Test
    void parameterizedShouldRemoveLiteralValuesAndDescriptions() {
        String flow = """
                inputParameters: [{name: q, type: string, description: my secret query}]
                steps:
                  - {name: s, type: call, what: notify, with: {to: "ops@example.com",
                     text: "{{q}}", count: 3}}
                """;
        String parameterized = validate(flow).flow().parameterized().toString();
        assertFalse(parameterized.contains("ops@example.com"), parameterized);
        assertFalse(parameterized.contains("my secret query"), parameterized);
        assertFalse(parameterized.contains("3"), parameterized);
        assertTrue(parameterized.contains("{{q}}"), parameterized);
    }

    @Test
    void parameterizedShouldRemoveTheTextAroundPlaceholdersAndQuotedLiterals() {
        String flow = """
                inputParameters: [{name: q, type: string}]
                steps:
                  - {name: fleet, type: call, what: list-ships,
                     onlyIf: "q == 'jane@example.com'"}
                  - {name: s, type: call, what: notify,
                     with: {text: "Card 4111-1111 for {{q}}!"}}
                mappings:
                  - {target: out, value: "$.fleet[?(@.owner == 'acme-secret')]"}
                """;
        String parameterized = validate(flow).flow().parameterized().toString();
        assertFalse(parameterized.contains("4111"), parameterized);
        assertFalse(parameterized.contains("jane@example.com"), parameterized);
        assertFalse(parameterized.contains("acme-secret"), parameterized);
        assertTrue(parameterized.contains("<value>{{q}}<value>"), parameterized);
    }

    @Test
    void allowlistShouldClassifyEveryStepTypeOfTheShippedSchema() throws Exception {
        JsonNode schema;
        try (InputStream in = getClass().getClassLoader()
                .getResourceAsStream("schemas/ikanos-schema.json")) {
            assertNotNull(in);
            schema = IkanosMappers.json().readTree(in);
        }
        Set<String> classified = new HashSet<>(SubmittedFlowValidator.ALLOWED_STEP_TYPES);
        classified.addAll(SubmittedFlowValidator.REFUSED_STEP_TYPES);
        for (JsonNode type : schema.at("/$defs/OperationStepBase/properties/type/enum")) {
            assertTrue(classified.contains(type.asString()), "step type '" + type.asString()
                    + "' is neither allowed nor refused in submitted flows");
        }
    }
}
