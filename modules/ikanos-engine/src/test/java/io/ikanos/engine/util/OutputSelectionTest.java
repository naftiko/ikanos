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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.ikanos.engine.exposes.CallerClaims;
import io.ikanos.spec.OutputParameterSpec;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import io.ikanos.validation.CallerClaimMissingException;
/**
 * Unit tests for {@code select} and input placeholders in output mappings (#1104), evaluated
 * against a response.
 */
class OutputSelectionTest {

    private static final ObjectMapper MAPPER = IkanosMappers.json();

    private static final String INVOICES = """
            {"invoices": [
              {"number": "RAF-1", "total": 10},
              {"number": "RAF-12", "total": 20},
              {"number": "a'b\\\\c", "total": 30},
              {"number": "RAF-2", "total": 40}
            ]}""";

    private static final String LOOKUP = "$.invoices[?(@.number == {{number}})]";

    @Test
    void extractShouldKeepTheOneElementASingleFilterMatches() throws Exception {
        JsonNode invoice = extract(spec("object", LOOKUP, "single"), Map.of("number", "RAF-1"));

        assertEquals(10, invoice.path("total").asInt());
    }

    @Test
    void extractShouldFailASingleSelectionThatMatchesNothing() {
        OutputSelectionException e = assertThrows(OutputSelectionException.class,
                () -> extract(spec("object", LOOKUP, "single"), Map.of("number", "RAF-9")));

        assertEquals(0, e.getMatches());
        assertEquals("No result matches the request", e.getMessage());
    }

    @Test
    void extractShouldFailASingleSelectionThatMatchesSeveralElements() {
        OutputSelectionException e = assertThrows(OutputSelectionException.class,
                () -> extract(spec("object", "$.invoices[?(@.total > {{min}})]", "single"),
                        Map.of("min", 15)));

        assertEquals(3, e.getMatches());
    }

    @Test
    void extractShouldLogABoundMappingThatFailsAsAuthoredWithoutTheCallerValues()
            throws Exception {
        String authored = "$.invoices[?(@.number != {{customer_id}})].total.sum()";
        Logger logger = (Logger) LoggerFactory.getLogger(Converter.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        Level level = logger.getLevel();
        logger.setLevel(Level.DEBUG);
        try {
            extract(spec("number", authored, null), Map.of("customer_id", "secret-one"));
            extract(spec("number", authored, null), Map.of("customer_id", "secret-two"));
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(level);
        }

        List<ILoggingEvent> events = List.copyOf(appender.list);
        assertTrue(events.stream().noneMatch(event -> event.getFormattedMessage()
                .contains("secret") || event.getThrowableProxy() != null), events::toString);
        assertEquals(1, events.stream().filter(event -> event.getLevel() == Level.WARN
                && event.getFormattedMessage().contains(authored)).count(), events::toString);
    }

    @Test
    void extractShouldApplyAFunctionAtTheEndOfADefinitePath() throws Exception {
        JsonNode count = extract(spec("number", "$.invoices.length()", null), Map.of());

        assertEquals(4, count.asInt(), count::toString);
    }

    @Test
    void extractShouldResolveAFunctionAfterAFilterOrWildcardToNull() throws Exception {
        assertTrue(extract(spec("number", "$.invoices[*].total.sum()", null), Map.of()).isNull());
        assertTrue(extract(spec("number", "$.invoices[?(@.total > {{min}})].total.sum()", null),
                Map.of("min", 15)).isNull());
    }

    @Test
    void extractShouldMatchAStringInputWithQuotesAndBackslashesExactly() throws Exception {
        JsonNode invoice = extract(spec("object", LOOKUP, "single"), Map.of("number", "a'b\\c"));

        assertEquals(30, invoice.path("total").asInt());
    }

    @Test
    void extractShouldNotLetAnInputChangeTheFilter() {
        // Written into the path as raw text, this value would match every invoice
        OutputSelectionException e = assertThrows(OutputSelectionException.class,
                () -> extract(spec("object", LOOKUP, "single"),
                        Map.of("number", "x' || @.total > 0 || '")));

        assertEquals(0, e.getMatches());
    }

    @Test
    void extractShouldMatchAListInputExactly() throws Exception {
        JsonNode root = MAPPER.readTree("""
                {"items": [{"s": "a'b"}, {"s": "c\\\\d"}, {"s": "\\"e\\""}, {"s": "e"},
                  {"s": "A"}]}""");
        OutputParameterSpec spec = spec("array", "$.items[?(@.s in {{values}})].s", null);

        JsonNode matched =
                extract(spec, root, Map.of("values", List.of("a'b", "c\\d", "\"e\"")));
        JsonNode quotedA = extract(spec, root, Map.of("values", List.of("\"A\"")));

        assertEquals(List.of("a'b", "c\\d", "\"e\""),
                MAPPER.convertValue(matched, List.class));
        assertEquals(0, quotedA.size(), "The string \"A\", quotes included, is not A");
    }

    @Test
    void extractShouldReadABoundMappingWithoutTheBracketRetry() throws Exception {
        JsonNode root = MAPPER.readTree("""
                {"order lines": [{"sku": "A. B]"}, {"sku": "C"}]}""");
        OutputParameterSpec spec = spec("array", "$['order lines'][?(@.sku=={{sku}})].sku",
                null);

        assertEquals(List.of("A. B]"), MAPPER.convertValue(
                extract(spec, root, Map.of("sku", "A. B]")), List.class));
        assertEquals(0, extract(spec, root, Map.of("sku", "x. || @ || @ == ]")).size(),
                "An input the retry would rewrite into a match-all filter stays one literal");
    }

    private static final String OWNED = """
            {"items": [{"owner": "u1", "id": 1}, {"owner": "u2", "id": 2}, {"owner": null, "id": 3}]}""";

    private static final OutputParameterSpec MINE =
            spec("object", "$.items[?(@.owner == {{auth.claims.sub}})]", "single");

    @Test
    void extractShouldReadACallerClaimFromTheToken() throws Exception {
        Map<String, Object> inputs = new java.util.HashMap<>();
        CallerClaims.putInto(inputs, CallerClaims.of(Map.of("sub", "u2")));

        assertEquals(2, extract(MINE, MAPPER.readTree(OWNED), inputs).path("id").asInt());
    }

    @Test
    void extractShouldFailWhenTheTokenLacksTheClaim() {
        Map<String, Object> inputs = new java.util.HashMap<>();
        CallerClaims.putInto(inputs, CallerClaims.of(Map.of("client_id", "c")));

        assertThrows(CallerClaimMissingException.class,
                () -> extract(MINE, MAPPER.readTree(OWNED), inputs));
        assertThrows(CallerClaimMissingException.class,
                () -> extract(MINE, MAPPER.readTree(OWNED), new java.util.HashMap<>()),
                "Without a token, the claim is missing rather than null");
    }

    @Test
    void extractShouldRefuseAnInputThatStandsInForTheCallerClaims() {
        Map<String, Object> inputs = new java.util.HashMap<>();
        inputs.put("auth", Map.of("claims", Map.of("sub", "u1")));

        assertThrows(IllegalArgumentException.class,
                () -> extract(MINE, MAPPER.readTree(OWNED), inputs));
    }

    @Test
    void resolveExposedOutputMappingsShouldReturnTheListOneSelectedMatchHolds() throws Exception {
        OutputParameterSpec members = spec("array",
                "$.groups[?(@.name == {{group}})].members", "single");
        OutputParameterSpec item = new OutputParameterSpec();
        item.setType("string");
        members.setItems(item);

        JsonNode value = Resolver.resolveExposedOutputMappings(members, MAPPER.readTree("""
                {"groups": [{"name": "a", "members": ["x", "y"]},
                  {"name": "b", "members": ["z"]}]}"""), MAPPER, Map.of("group", "a"));

        assertEquals(List.of("x", "y"), MAPPER.convertValue(value, List.class));
    }

    @Test
    void extractShouldKeepTheFirstAndLastMatches() throws Exception {
        String mapping = "$.invoices[?(@.total > 15)].number";

        assertEquals("RAF-12", extract(spec("string", mapping, "first"), Map.of()).asString());
        assertEquals("RAF-2", extract(spec("string", mapping, "last"), Map.of()).asString());
    }

    @Test
    void extractShouldGiveNullForFirstWhenNothingMatches() throws Exception {
        JsonNode value = extract(spec("string", "$.invoices[?(@.total > 99)].number", "first"),
                Map.of());

        assertTrue(value.isNull());
    }

    @Test
    void extractShouldKeepEveryMatchForAll() throws Exception {
        JsonNode value = extract(spec("array", "$.invoices[?(@.total > 15)].number", "all"),
                Map.of());

        assertEquals(3, value.size());
    }

    @Test
    void extractShouldTakeTheOneMatchOfAFilterForAScalarWithoutSelect() throws Exception {
        JsonNode value = extract(spec("number", "$.invoices[?(@.number == 'RAF-2')].total", null),
                Map.of());

        assertEquals(40, value.asInt());
    }

    @Test
    void extractShouldKeepAnArrayReadByADefinitePathWithoutSelect() throws Exception {
        JsonNode value = extract(spec("string", "$.tags", null), MAPPER.readTree(
                "{\"tags\": [\"one\"]}"), Map.of());

        assertTrue(value.isArray(), "A definite path that reads a list keeps it");
    }

    @Test
    void extractShouldReadAnArrayFromADefinitePathAsItsMatches() throws Exception {
        JsonNode value = extract(spec("object", "$.invoices", "first"), Map.of());

        assertEquals("RAF-1", value.path("number").asString());
    }

    @Test
    void resolveExposedOutputMappingsShouldReturnTheObjectAnObjectWithoutPropertiesSelects()
            throws Exception {
        JsonNode value = Resolver.resolveExposedOutputMappings(spec("object", LOOKUP, "single"),
                MAPPER.readTree(INVOICES), MAPPER, Map.of("number", "RAF-12"));

        assertEquals(20, value.path("total").asInt());
    }

    @Test
    void resolveExposedOutputMappingsShouldReadInputsInNestedPropertyMappings() throws Exception {
        OutputParameterSpec total = spec("number", "$.invoices[?(@.number == {{number}})].total",
                "single");
        total.setName("total");
        OutputParameterSpec output = new OutputParameterSpec();
        output.setType("object");
        output.getProperties().add(total);

        JsonNode value = Resolver.resolveExposedOutputMappings(output, MAPPER.readTree(INVOICES),
                MAPPER, Map.of("number", "RAF-2"));

        assertEquals(40, value.path("total").asInt());
    }

    @Test
    void isDefinitePathShouldTellFiltersAndWildcardsFromPlainPaths() {
        assertTrue(Converter.isDefinitePath("$.a.b[0]"));
        assertTrue(!Converter.isDefinitePath("$.a[*].b"));
        assertTrue(!Converter.isDefinitePath("$.a[?(@.b == 1)]"));
        assertTrue(!Converter.isDefinitePath("$..b"));
    }

    @Test
    void endsWithElementSelectorShouldTellAFilterOrWildcardFromAPathThatReadsFurther() {
        assertTrue(OutputSelection.endsWithElementSelector("$.items[?(@.code == {{c}})]"));
        assertTrue(OutputSelection.endsWithElementSelector("$.items[ ?(@.code == ']')] "));
        assertTrue(OutputSelection.endsWithElementSelector("$.items[*]"));
        assertTrue(OutputSelection.endsWithElementSelector("$.items.*"));
        assertTrue(!OutputSelection.endsWithElementSelector("$.groups[?(@.n == 'a')].members"));
        assertTrue(!OutputSelection.endsWithElementSelector("$.items[0]"));
        assertTrue(!OutputSelection.endsWithElementSelector("$['a[?(b)]']"));
        assertTrue(!OutputSelection.endsWithElementSelector("$..members"));
        assertTrue(!OutputSelection.endsWithElementSelector(null));
    }

    @Test
    void findCompileErrorShouldReportAnInvalidPath() {
        assertTrue(Converter.findCompileError("$.a[?(@.b == )]") != null);
    }

    @Test
    void findCompileErrorShouldAcceptAPathWithSpacesThatTheRuntimeRetries() {
        assertEquals(null, Converter.findCompileError("$.properties.Due Date.date.start"));
    }

    private static JsonNode extract(OutputParameterSpec spec, Map<String, Object> inputs)
            throws Exception {
        return extract(spec, MAPPER.readTree(INVOICES), inputs);
    }

    private static JsonNode extract(OutputParameterSpec spec, JsonNode root,
            Map<String, Object> inputs) {
        return OutputSelection.extract(spec, root, inputs);
    }

    private static OutputParameterSpec spec(String type, String mapping, String select) {
        OutputParameterSpec spec = new OutputParameterSpec();
        spec.setType(type);
        spec.setMapping(mapping);
        spec.setSelect(select);
        return spec;
    }
}
