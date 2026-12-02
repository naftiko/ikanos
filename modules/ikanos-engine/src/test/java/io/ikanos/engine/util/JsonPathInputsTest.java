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
package io.ikanos.engine.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;

/**
 * Unit tests for input placeholders in output mappings (#1104): each input is inserted as a
 * JSONPath literal, and misplaced placeholders are reported.
 */
class JsonPathInputsTest {

    private static final String LOOKUP = "$.invoices[?(@.number == {{number}})]";

    @Test
    void bindShouldQuoteAStringInput() {
        assertEquals("$.invoices[?(@.number == 'RAF-1')]",
                JsonPathInputs.bind(LOOKUP, Map.of("number", "RAF-1")));
    }

    @Test
    void bindShouldEscapeQuotesAndBackslashesInAStringInput() {
        assertEquals("$.invoices[?(@.number == 'a\\'b\\\\c')]",
                JsonPathInputs.bind(LOOKUP, Map.of("number", "a'b\\c")));
    }

    @Test
    void bindShouldWriteNumbersAndBooleansAsLiterals() {
        Map<String, Object> inputs = Map.of("n", 42, "d", new BigDecimal("1.50"), "f", 2.5d,
                "b", true);

        assertEquals("[?(@.a == 42 && @.b == 1.50 && @.c == 2.5 && @.d == true)]",
                JsonPathInputs.bind("[?(@.a == {{n}} && @.b == {{d}} && @.c == {{f}}"
                        + " && @.d == {{b}})]", inputs));
    }

    @Test
    void bindShouldWriteNullForAnAbsentInputOrAnObject() {
        Map<String, Object> inputs = new HashMap<>();
        inputs.put("object", Map.of("k", "v"));
        inputs.put("none", null);

        assertEquals("[?(@.a == null || @.b == null || @.c == null)]",
                JsonPathInputs.bind("[?(@.a == {{missing}} || @.b == {{object}}"
                        + " || @.c == {{none}})]", inputs));
    }

    @Test
    void bindShouldWriteAListOfScalarsAsAList() {
        assertEquals("$.items[?(@.status in [\"'open'\",3,null])]",
                JsonPathInputs.bind("$.items[?(@.status in {{statuses}})]",
                        Map.of("statuses", List.of("open", 3, Map.of()))));
    }

    @Test
    void bindShouldReadADottedNameThroughNestedMaps() {
        Map<String, Object> inputs = Map.of("auth", Map.of("claims", Map.of("sub", "u1")));

        assertEquals("$.items[?(@.owner == 'u1')]",
                JsonPathInputs.bind("$.items[?(@.owner == {{auth.claims.sub}})]", inputs));
    }

    @Test
    void bindShouldReadAJsonNodeInput() throws Exception {
        JsonNode node = IkanosMappers.json().readTree("\"x\"");

        assertEquals("$.a[?(@.b == 'x')]",
                JsonPathInputs.bind("$.a[?(@.b == {{v}})]", Map.of("v", node)));
    }

    @Test
    void bindShouldLeaveAMappingWithoutPlaceholdersUnchanged() {
        assertEquals("$.invoices[0]", JsonPathInputs.bind("$.invoices[0]", null));
    }

    @Test
    void findErrorsShouldAcceptAPlaceholderInAFilter() {
        assertEquals(List.of(), JsonPathInputs.findErrors(LOOKUP, "here"));
    }

    @Test
    void findErrorsShouldAcceptAPlaceholderInANestedFilter() {
        assertEquals(List.of(), JsonPathInputs.findErrors(
                "$.a[?(@.tags[?(@.name == {{tag}})] && (@.x == {{x}}))]", "here"));
    }

    @Test
    void findErrorsShouldRejectAPlaceholderOutsideAFilter() {
        assertEquals(List.of("here: placeholder {{key}} in mapping '$.items.{{key}}' is outside a"
                + " filter. An input can only be compared in a filter, such as"
                + " [?(@.number == {{key}})]."),
                JsonPathInputs.findErrors("$.items.{{key}}", "here"));
    }

    @Test
    void findErrorsShouldRejectAPlaceholderAfterAClosedFilter() {
        List<String> errors = JsonPathInputs.findErrors("$.a[?(@.x == 1)].{{key}}", "here");

        assertEquals(1, errors.size());
        assertTrue(errors.get(0).contains("is outside a filter"), errors::toString);
    }

    @Test
    void findErrorsShouldAcceptAFilterOpenedWithSpaces() {
        assertEquals(List.of(), JsonPathInputs.findErrors("$.a[ ?(@.x == {{x}})]", "here"));
        assertEquals(List.of(), JsonPathInputs.findErrors("$.a[? (@.x == {{x}})]", "here"));
    }

    @Test
    void findErrorsShouldRejectAPlaceholderWhereAPropertyNameGoes() {
        assertEquals(List.of("here: placeholder {{f}} in mapping '$.a[?(@.{{f}} == 1)]' is where"
                + " a property name goes. An input can only be a value compared in a filter, such"
                + " as [?(@.number == {{f}})]."),
                JsonPathInputs.findErrors("$.a[?(@.{{f}} == 1)]", "here"));
        assertEquals(1, JsonPathInputs.findErrors("$.a[?(@[{{f}}] == {{v}})]", "here").size());
        assertEquals(1, JsonPathInputs.findErrors("$.a[?(@.b[{{i}}] == 1)]", "here").size());
    }

    @Test
    void findErrorsShouldRejectAPlaceholderInAListTheAuthorWrote() {
        assertEquals(List.of("here: placeholder {{v}} in mapping '$.a[?(@.status in ['x',"
                + " {{v}}])]' is inside a list. Pass the whole list as one input, such as"
                + " [?(@.status in {{v}})]: the engine writes each of its values as a literal."),
                JsonPathInputs.findErrors("$.a[?(@.status in ['x', {{v}}])]", "here"));
        assertEquals(2, JsonPathInputs.findErrors("$.a[?(@.s in [{{a}}, {{b}}])]", "here").size());
    }

    @Test
    void findErrorsShouldRejectAPlaceholderGluedToAName() {
        for (String mapping : List.of("$.a[?(@.price_{{c}} == 1)]", "$.a[?(@.secret{{c}} == 1)]",
                "$.a[?(@['code']{{c}} == 1)]", "$.a[?(@.{{c}}_id == 1)]")) {
            List<String> errors = JsonPathInputs.findErrors(mapping, "here");
            assertEquals(1, errors.size(), mapping);
            assertTrue(errors.get(0).contains("is where a property name goes"), mapping);
        }
    }

    @Test
    void findErrorsShouldAcceptAPlaceholderAfterAPathWithBrackets() {
        assertEquals(List.of(),
                JsonPathInputs.findErrors("$.a[?(@.tags[0] == {{t}} && @['b c'] == {{u}})]",
                        "here"));
    }

    @Test
    void findWarningsShouldReadASlashAnywhereInAFilterAsARegularExpression() {
        for (String mapping : List.of("$.items[?(@.code == /{{v}}/)]",
                "$.items[?(/{{v}}/ =~ @.code)]")) {
            assertEquals(List.of(), JsonPathInputs.findErrors(mapping, "here"), mapping);
            assertEquals(1, JsonPathInputs.findWarnings(mapping, "here").size(), mapping);
            assertEquals(mapping, JsonPathInputs.bind(mapping, Map.of("v", "x")),
                    "Literal text inside a regular expression is never replaced");
        }
    }

    @Test
    void findWarningsShouldReportAQuotedPlaceholderAsLiteralText() {
        String mapping = "$.a[?(@.number == '{{number}}')]";

        assertEquals(List.of(), JsonPathInputs.findErrors(mapping, "here"));
        assertEquals(List.of("here: {{number}} in mapping '$.a[?(@.number == '{{number}}')]' is"
                + " inside a quoted string or a regular expression, so it is literal text. To"
                + " read the input, write it without quotes: the engine inserts it as a quoted"
                + " literal."), JsonPathInputs.findWarnings(mapping, "here"));
    }

    @Test
    void findWarningsShouldReportAPlaceholderInARegularExpression() {
        String mapping = "$.a[?(@.name =~ /{{prefix}}.*/)]";

        assertEquals(List.of(), JsonPathInputs.findErrors(mapping, "here"));
        assertEquals(1, JsonPathInputs.findWarnings(mapping, "here").size());
    }

    @Test
    void bindShouldLeaveBracesInsideAQuotedNameAsTheyAre() {
        assertEquals("$['{{key}}'][?(@.x == 'v')]",
                JsonPathInputs.bind("$['{{key}}'][?(@.x == {{x}})]", Map.of("x", "v")));
    }

    @Test
    void findErrorsShouldRejectABraceThatOpensNoPlaceholder() {
        List<String> errors = JsonPathInputs.findErrors("$.a[?(@.x == {{#x}})]", "here");

        assertEquals(List.of("here: mapping '$.a[?(@.x == {{#x}})]' has a '{{' that opens no"
                + " input placeholder. Write an input as {{name}}, inside a filter."), errors);
    }

    @Test
    void namesShouldListTheInputsAMappingReads() {
        assertEquals(List.of("a", "b.c"),
                JsonPathInputs.names("$.x[?(@.a == {{a}} && @.b == {{ b.c }})]"));
    }

    @Test
    void withNullLiteralsShouldReplaceEveryPlaceholder() {
        assertEquals("$.invoices[?(@.number == null)]",
                JsonPathInputs.withNullLiterals(LOOKUP));
    }
}
