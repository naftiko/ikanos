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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import io.ikanos.spec.util.IkanosMappers;

/** The {@code allow} rule of an {@code authorization.policy} (#1068). */
class PolicyExpressionTest {

    private static JsonNode json(String text) {
        return IkanosMappers.json().readTree(text);
    }

    private static boolean test(String rule, String answer) {
        return PolicyExpression.parse(rule).test(json(answer));
    }

    @Test
    void testShouldAllowWhenTheFieldEqualsTheLiteral() {
        assertTrue(test("$.allowed == true", "{\"allowed\":true}"));
    }

    @Test
    void testShouldRefuseWhenTheFieldHoldsAnotherValue() {
        assertFalse(test("$.allowed == true", "{\"allowed\":false}"));
    }

    @Test
    void testShouldRefuseWhenTheFieldHoldsTheSameTextOfAnotherType() {
        assertFalse(test("$.allowed == true", "{\"allowed\":\"true\"}"));
        assertFalse(test("$.level == 1", "{\"level\":\"1\"}"));
    }

    @Test
    void testShouldRefuseWhenThePathIsMissingWhateverTheOperator() {
        assertFalse(test("$.allowed == true", "{}"));
        assertFalse(test("$.denied != true", "{}"));
        assertFalse(test("$.level < 3", "{}"));
    }

    @Test
    void testShouldReadNestedFieldsQuotedNamesAndArrayElements() {
        String answer = "{\"result\":{\"can-read\":[{\"level\":2}]}}";
        assertTrue(test("$.result['can-read'][0].level == 2", answer));
        assertTrue(test("$[\"result\"][\"can-read\"][0][\"level\"] >= 2", answer));
        assertFalse(test("$.result['can-read'][1].level == 2", answer));
    }

    @Test
    void testShouldCompareNumbersByValue() {
        assertTrue(test("$.level == 2", "{\"level\":2.0}"));
        assertTrue(test("$.level > 1.5 && $.level <= 2", "{\"level\":2}"));
        assertFalse(test("$.level > 2", "{\"level\":2}"));
    }

    @Test
    void testShouldCompareStringsAndNull() {
        assertTrue(test("$.decision == 'permit'", "{\"decision\":\"permit\"}"));
        assertTrue(test("$.decision != \"deny\"", "{\"decision\":\"permit\"}"));
        assertTrue(test("$.reason == null", "{\"reason\":null}"));
        assertFalse(test("$.reason == null", "{\"reason\":\"none\"}"));
    }

    /** {@code !=} denies on a value it cannot compare, as every other operator does. */
    @Test
    void testShouldRefuseANotEqualAgainstNullOrAnotherType() {
        assertFalse(test("$.decision != 'deny'", "{\"decision\":null}"));
        assertFalse(test("$.decision != 'deny'", "{\"decision\":{}}"));
        assertFalse(test("$.decision != 'deny'", "{\"decision\":[]}"));
        assertFalse(test("$.revoked != true", "{\"revoked\":\"true\"}"));
        assertFalse(test("$.level != 1", "{\"level\":\"2\"}"));
        assertTrue(test("$.level != 1", "{\"level\":2}"));
        assertTrue(test("$.revoked != true", "{\"revoked\":false}"));
    }

    @Test
    void testShouldHoldANotEqualNullOnAnyPresentValueOnly() {
        assertTrue(test("$.grant != null", "{\"grant\":\"read\"}"));
        assertTrue(test("$.grant != null", "{\"grant\":false}"));
        assertFalse(test("$.grant != null", "{\"grant\":null}"));
        assertFalse(test("$.grant != null", "{}"));
        assertFalse(test("$.grant == null", "{}"));
    }

    @Test
    void testShouldRefuseAnOrderingOfValuesThatDoNotCompare() {
        assertFalse(test("$.level < 3", "{\"level\":\"2\"}"));
    }

    @Test
    void testShouldApplyAndBeforeOrAndHonourParentheses() {
        String answer = "{\"a\":true,\"b\":false,\"c\":false}";
        assertTrue(test("$.a == true || $.b == true && $.c == true", answer));
        assertFalse(test("($.a == true || $.b == true) && $.c == true", answer));
    }

    @Test
    void testShouldReadTheRootOfAScalarAnswer() {
        assertTrue(test("$ == true", "true"));
        assertFalse(test("$.allowed == true", "true"));
    }

    @Test
    void testShouldRefuseANullAnswer() {
        assertFalse(PolicyExpression.parse("$.allowed == true").test(null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  ", "$.allowed", "allowed == true", "$.allowed = true",
        "$.allowed == tru", "$.allowed == true &&", "($.allowed == true", "$.a == 1 )",
        "$.level < true", "$.a == 'open", "$.a[x] == 1", "$. == 1", "$.a == 1abc",
        "$.a == 1e99999999999", "$.a == 1E+0000000001", "$.a[99999999999] == 1",
        "$.a[2147483648] == 1"})
    void parseShouldRefuseWhatIsNotARule(String rule) {
        assertThrows(IllegalArgumentException.class, () -> PolicyExpression.parse(rule));
        assertNotNull(PolicyExpression.findError(rule));
    }

    /** The ruleset reads the rule with ASCII classes: so does the load, or they would differ. */
    @ParameterizedTest
    @ValueSource(strings = {"$.allowed\u00a0== true", "$.items[\u0661] == 1",
        "$.r\u00e9sultat == true", "$.level == \u0661"})
    void parseShouldRefuseNonAsciiSpacesDigitsAndLetters(String rule) {
        assertThrows(IllegalArgumentException.class, () -> PolicyExpression.parse(rule));
    }

    @Test
    void findErrorShouldReturnNullForARule() {
        assertNull(PolicyExpression.findError("$.decision == 'permit' && $.level >= -2.5e1"));
        assertNull(PolicyExpression.findError("$.a[2147483647] == 1e999999999"));
    }

    @Test
    void findErrorShouldExplainABarePath() {
        String reason = PolicyExpression.findError("$.allowed");
        assertTrue(reason.contains("'$.allowed == true'"), reason);
    }
}
