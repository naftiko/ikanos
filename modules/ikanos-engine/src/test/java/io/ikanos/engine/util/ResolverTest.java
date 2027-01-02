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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.restlet.Request;
import org.restlet.data.Method;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.DecimalNode;
import tools.jackson.databind.node.DoubleNode;
import tools.jackson.databind.node.FloatNode;
import tools.jackson.databind.node.NullNode;
import tools.jackson.databind.node.ObjectNode;
import io.ikanos.spec.OutputParameterSpec;
import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.util.IkanosMappers;

import io.ikanos.validation.CallerRoot;
import io.ikanos.validation.CallerClaimMissingException;
import io.ikanos.validation.CallerRootExposedException;
public class ResolverTest {

    private static final ObjectMapper MAPPER = IkanosMappers.json();

    /**
     * Regression test for: nested object property without a top-level mapping (e.g. "specs") must
     * recurse into its own properties and resolve them against the same root, instead of returning
     * null.
     *
     * <p>Scenario: a "get-ship" output spec declares a "specs" property of type object with no
     * mapping key. Its children (yearBuilt, tonnage, length) each have their own JSONPath mappings
     * that point to flat fields on the API response ($.year_built, $.gross_tonnage,
     * $.dimensions.length_overall). Before the fix, "specs" was always resolved as NullNode
     * because the resolver tried to jsonPathExtract with a null mapping.</p>
     */
    @Test
    public void resolveOutputMappingsShouldRecurseIntoNestedObjectWithoutTopLevelMapping()
            throws Exception {
        JsonNode apiResponse = MAPPER.readTree("""
                {
                  "imo_number": "IMO-9321483",
                  "vessel_name": "Northern Star",
                  "vessel_type": "cargo",
                  "flag_code": "NO",
                  "operational_status": "active",
                  "year_built": 2015,
                  "gross_tonnage": 42000,
                  "dimensions": {
                    "length_overall": 229
                  }
                }
                """);

        // Build the "specs" sub-spec (type object, no mapping, has properties)
        OutputParameterSpec yearBuilt = new OutputParameterSpec("yearBuilt", "number", null, "$.year_built");
        OutputParameterSpec tonnage = new OutputParameterSpec("tonnage", "number", null, "$.gross_tonnage");
        OutputParameterSpec length = new OutputParameterSpec("length", "number", null, "$.dimensions.length_overall");

        OutputParameterSpec specsSpec = new OutputParameterSpec();
        specsSpec.setName("specs");
        specsSpec.setType("object");
        specsSpec.getProperties().addAll(List.of(yearBuilt, tonnage, length));

        // Build the root object spec
        OutputParameterSpec imoSpec = new OutputParameterSpec("imo", "string", null, "$.imo_number");
        OutputParameterSpec nameSpec = new OutputParameterSpec("name", "string", null, "$.vessel_name");
        OutputParameterSpec statusSpec = new OutputParameterSpec("status", "string", null, "$.operational_status");

        OutputParameterSpec rootSpec = new OutputParameterSpec();
        rootSpec.setType("object");
        rootSpec.getProperties().addAll(List.of(imoSpec, nameSpec, statusSpec, specsSpec));

        JsonNode result = Resolver.resolveOutputMappings(rootSpec, apiResponse, MAPPER);

        assertNotNull(result);
        assertTrue(result.isObject());
        assertEquals("IMO-9321483", result.path("imo").asString());
        assertEquals("Northern Star", result.path("name").asString());
        assertEquals("active", result.path("status").asString());

        JsonNode specs = result.path("specs");
        assertFalse(specs.isMissingNode(), "specs must be present");
        assertFalse(specs.isNull(), "specs must not be null");
        assertTrue(specs.isObject(), "specs must be an object");
        assertEquals(2015, specs.path("yearBuilt").asInt());
        assertEquals(42000, specs.path("tonnage").asInt());
        assertEquals(229, specs.path("length").asInt());
    }

      @Test
      public void resolveMustacheTemplateShouldHandleNullAndEmptyParameters() {
        assertNull(Resolver.resolveMustacheTemplate(null, Map.of()));
        assertEquals("plain", Resolver.resolveMustacheTemplate("plain", null));
        assertEquals("plain", Resolver.resolveMustacheTemplate("plain", Map.of()));

        String rendered = Resolver.resolveMustacheTemplate("hello {{name}}/{{missing}}",
            Map.of("name", "alice"));
        assertEquals("hello alice/", rendered);
      }

      @Test
      public void resolveMustacheTemplateShouldRenderHyphenatedName() {
        // #1347: MCP tool content renders with Mustache, which reads {{ship-id}} as one name,
        // unlike the prompt placeholder pattern before the fix.
        assertEquals("Ship IMO-9321483",
            Resolver.resolveMustacheTemplate("Ship {{ship-id}}", Map.of("ship-id", "IMO-9321483")));
      }

      @Test
      public void resolveMustacheTemplateShouldKeepLiteralBraceBeforeSectionTag() {
        // #848: "{" + "{{#v}}" must not be read as a triple-mustache tag.
        assertEquals("{x}", Resolver.resolveMustacheTemplate("{{{#v}}x{{/v}}}", Map.of("v", "1")));
      }

      @Test
      public void resolveMustacheTemplateShouldKeepLiteralBraceBeforeInvertedSectionTag() {
        assertEquals("{\"invoice\":{\"none\":true}}",
            Resolver.resolveMustacheTemplate("{\"invoice\":{{{^p}}\"none\":true{{/p}}}}",
                Map.of("other", "x")));
      }

      @Test
      public void resolveMustacheTemplateShouldKeepLiteralBraceWhenParameterMapIsEmpty() {
        assertEquals("{\"invoice\":{}}",
            Resolver.resolveMustacheTemplate("{\"invoice\":{{{#p}}\"p\":\"{{p}}\"{{/p}}}}",
                Map.of()),
            "#848 with #847: the brace is kept and the absent section dropped");
      }

      @Test
      public void resolveMustacheTemplateShouldNotEncodeLiteralBraceBeforeSectionTag() {
        // The literal brace is template text, so a value encoder must not touch it.
        assertEquals("{[x]}", Resolver.resolveMustacheTemplate("{{{#v}}{{v}}{{/v}}}",
            Map.of("v", "x"), value -> "[" + value + "]"));
      }

      @Test
      public void resolveMustacheTemplateShouldKeepLiteralBraceWhenParameterHasHelperLikeName() {
        // No parameter can hide the literal brace.
        assertEquals("{1}", Resolver.resolveMustacheTemplate("{{{#x}}1{{/x}}}",
            Map.of("x", true, "__ikanos_lb", "zz")));
      }

      @Test
      public void resolveMustacheTemplateShouldKeepTwoLiteralBracesBeforeSectionTag() {
        assertEquals("{{1", Resolver.resolveMustacheTemplate("{{{{#x}}1{{/x}}",
            Map.of("x", true)));
      }

      @Test
      public void compileTemplateShouldParseLiteralBraceBeforeSectionTag() {
        // The Lago update-invoice body: compiling it raw throws "Invalid triple-mustache tag".
        String body = "{\"invoice\":{{{#status}}\"payment_status\":\"{{status}}\"{{/status}}}}";
        assertEquals("{\"invoice\":{\"payment_status\":\"succeeded\"}}",
            Resolver.compileTemplate(body).execute(Map.of("status", "succeeded")));
      }

      @Test
      public void compileTemplateShouldRejectInvalidTemplate() {
        assertThrows(com.samskivert.mustache.MustacheException.class,
            () -> Resolver.compileTemplate("{{#a}}unclosed"));
      }

      @Test
      public void resolveMustacheTemplateShouldKeepUnescapedVariableTag() {
        assertEquals("a<b", Resolver.resolveMustacheTemplate("{{{v}}}", Map.of("v", "a<b")));
      }

      @Test
      public void resolveMustacheTemplateShouldNotRewriteBracesWhenTemplateSetsDelimiters() {
        // Under author-set delimiters, "{{{#x}}" is plain text and must be kept as is.
        assertEquals("{{{#x}} X", Resolver.resolveMustacheTemplate("{{=<% %>=}}{{{#x}} <%x%>",
            Map.of("x", "X")));
      }

      @Test
      public void resolveMustacheTemplateShouldDropAbsentSectionsWhenParameterMapIsEmpty() {
        assertEquals("{\"a\":1}",
            Resolver.resolveMustacheTemplate("{\"a\":1{{#x}},\"x\":{{x}}{{/x}}}", Map.of()),
            "#847: a section over an absent key must render nothing, even with no parameters");
      }

      @Test
      public void resolveMustacheTemplateShouldDropAbsentSectionsWhenParametersAreNull() {
        assertEquals("/things",
            Resolver.resolveMustacheTemplate("/things{{#status}}?status={{status}}{{/status}}",
                null),
            "#847: a null parameter map must render like an empty one");
      }

      @Test
      public void resolveMustacheTemplateShouldRenderInvertedSectionWhenParameterMapIsEmpty() {
        assertEquals("none", Resolver.resolveMustacheTemplate("{{^x}}none{{/x}}", Map.of()),
            "#847: an inverted section over an absent key must render its content");
      }

      @Test
      public void resolveMustacheTemplateShouldKeepMissingVariableWhenParameterMapIsEmpty() {
        // A bare variable with no parameter at all stays literal, so the callers' unresolved-
        // template guards still reject a missing required value, and an exposes-side credential
        // template such as {{TOKEN}} never collapses to an empty string.
        assertEquals("/orders/{{orderId}}",
            Resolver.resolveMustacheTemplate("/orders/{{orderId}}", Map.of()));
      }

      @Test
      public void resolveMustacheTemplateShouldKeepMissingVariableWhenParametersAreNull() {
        assertEquals("/orders/{{orderId}}",
            Resolver.resolveMustacheTemplate("/orders/{{orderId}}", null));
      }

      @Test
      public void resolveMustacheTemplateShouldKeepDottedVariableWhenParameterMapIsEmpty() {
        // The binding form used by credentials must not collapse to an empty string either.
        assertEquals("{{secrets.TOKEN}}",
            Resolver.resolveMustacheTemplate("{{secrets.TOKEN}}", Map.of()));
      }

      @Test
      public void resolveMustacheTemplateShouldReturnMalformedTemplateWhenParameterMapIsEmpty() {
        // With no parameters there is nothing to substitute; a string that is not a valid
        // template (e.g. a static credential containing "{{}}") is returned as-is, as before #847.
        assertEquals("pa{{}}ss", Resolver.resolveMustacheTemplate("pa{{}}ss", Map.of()));
      }

      @Test
      public void resolveJsonTemplateShouldDropAbsentSectionWhenParameterMapIsEmpty() {
        assertEquals("{\"a\":1}",
            Resolver.resolveJsonTemplate("{\"a\":1{{#x}},\"x\":\"{{x}}\"{{/x}}}", Map.of()),
            "#847: JSON bodies must render sections even with no parameters");
      }

      @Test
      public void resolveJsonTemplateShouldKeepMissingVariableWhenParametersAreNull() {
        assertEquals("{\"a\":\"{{x}}\"}", Resolver.resolveJsonTemplate("{\"a\":\"{{x}}\"}", null));
      }

      @Test
      public void resolveJsonTemplateShouldEscapeValueInUnescapedTag() {
        // GHSA-6359-rp48-m9j6: {{{v}}} and {{&v}} must not be a way around the JSON escaping.
        String injected = "x\",\"b\":1,\"c\":\"";
        assertEquals("{\"a\":\"x\\\",\\\"b\\\":1,\\\"c\\\":\\\"\"}",
            Resolver.resolveJsonTemplate("{\"a\":\"{{{v}}}\"}", Map.of("v", injected)));
      }

      @Test
      public void resolveJsonTemplateShouldEscapeNestedValueInsideSection() {
        Map<String, Object> step = Map.of("k", "x\",\"b\":1,\"c\":\"");
        assertEquals("{\"a\":\"x\\\",\\\"b\\\":1,\\\"c\\\":\\\"\"}",
            Resolver.resolveJsonTemplate("{{#step}}{\"a\":\"{{k}}\"}{{/step}}",
                Map.of("step", step)));
      }

      @Test
      public void resolveJsonTemplateShouldQuoteCharacterValueLikeAString() {
        assertEquals("{\"a\":\"q\"}",
            Resolver.resolveJsonTemplate("{\"a\":\"{{c}}\"}", Map.of("c", 'q')));
      }

      @Test
      public void resolveJsonTemplateShouldWriteNonFiniteNumberAsNull() {
        assertEquals("{\"a\":null}",
            Resolver.resolveJsonTemplate("{\"a\":{{n}}}", Map.of("n", Double.NaN)));
      }

      @Test
      public void resolveJsonTemplateShouldRenderMissingVariableAsEmptyWhenParametersAreGiven() {
        assertEquals("{\"a\":\"\"}",
            Resolver.resolveJsonTemplate("{\"a\":\"{{missing}}\"}", Map.of("other", "x")));
      }

      @Test
      void resolveInputParameterFromRequestShouldReturnEveryValueOfARepeatedArrayQueryParameter() {
        Request request = new Request(Method.GET, "https://example.com/ships?ids=A&ids=B");

        assertEquals(List.of("A", "B"), Resolver.resolveInputParameterFromRequest(
            queryInput("ids", "array"), request, null, MAPPER));
      }

      @Test
      void resolveInputParameterFromRequestShouldKeepEveryValueWhenOneOccurrenceHasNoValue() {
        // ?ids reads as an empty value, as in an HTML form, and does not drop A and B
        Request request = new Request(Method.GET, "https://example.com/ships?ids=A&ids&ids=B");

        assertEquals(List.of("A", "", "B"), Resolver.resolveInputParameterFromRequest(
            queryInput("ids", "array"), request, null, MAPPER));
      }

      @Test
      void resolveInputParameterFromRequestShouldLeaveAnAbsentArrayQueryParameterAbsent() {
        Request request = new Request(Method.GET, "https://example.com/ships");

        assertNull(Resolver.resolveInputParameterFromRequest(
            queryInput("ids", "array"), request, null, MAPPER));
      }

      @Test
      void resolveInputParameterFromRequestShouldParseAnObjectQueryParameterAsJson() {
        Request request = new Request(Method.GET,
            "https://example.com/ships?filter=%7B%22flag%22%3A%22NO%22%7D");

        assertEquals(Map.of("flag", "NO"), Resolver.resolveInputParameterFromRequest(
            queryInput("filter", "object"), request, null, MAPPER));
      }

      @Test
      void resolveInputParameterFromRequestShouldRejectAnObjectQueryParameterThatIsNotJson() {
        Request request = new Request(Method.GET, "https://example.com/ships?filter=NO");

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
            () -> Resolver.resolveInputParameterFromRequest(queryInput("filter", "object"),
                request, null, MAPPER));
        assertTrue(error.getMessage().contains("filter"));
      }

      @Test
      void resolveInputParameterFromRequestShouldRejectTrailingJsonAfterAnObjectQueryParameter() {
        // {"flag":"NO"} {"status":"active"}: only the first document would reach the operation
        Request request = new Request(Method.GET, "https://example.com/ships?filter="
            + "%7B%22flag%22%3A%22NO%22%7D%20%7B%22status%22%3A%22active%22%7D");

        assertThrows(IllegalArgumentException.class, () -> Resolver
            .resolveInputParameterFromRequest(queryInput("filter", "object"), request, null,
                MAPPER));
      }

      @Test
      void resolveInputParameterFromRequestShouldRejectTextAfterAnObjectQueryParameter() {
        Request request = new Request(Method.GET,
            "https://example.com/ships?filter=%7B%22flag%22%3A%22NO%22%7Dxyz");

        assertThrows(IllegalArgumentException.class, () -> Resolver
            .resolveInputParameterFromRequest(queryInput("filter", "object"), request, null,
                MAPPER));
      }

      @Test
      void resolveInputParameterFromRequestShouldRejectAQuotedJsonStringForAnObjectQueryParameter() {
        Request request = new Request(Method.GET, "https://example.com/ships?filter=%22NO%22");

        assertThrows(IllegalArgumentException.class, () -> Resolver
            .resolveInputParameterFromRequest(queryInput("filter", "object"), request, null,
                MAPPER));
      }

      @Test
      void resolveInputParameterFromRequestShouldParseAnArrayOfObjectsQueryParameterAsJson() {
        Request request = new Request(Method.GET,
            "https://example.com/ships?filters=%5B%7B%22flag%22%3A%22NO%22%7D%5D");

        assertEquals(List.of(Map.of("flag", "NO")), Resolver.resolveInputParameterFromRequest(
            arrayOfObjectsInput("filters"), request, null, MAPPER));
      }

      @Test
      void resolveInputParameterFromRequestShouldRejectAQuotedJsonStringForAnArrayOfObjects() {
        Request request = new Request(Method.GET, "https://example.com/ships?filters=%22NO%22");

        assertThrows(IllegalArgumentException.class, () -> Resolver
            .resolveInputParameterFromRequest(arrayOfObjectsInput("filters"), request, null,
                MAPPER));
      }

      private static InputParameterSpec arrayOfObjectsInput(String name) {
        InputParameterSpec input = queryInput(name, "array");
        InputParameterSpec item = new InputParameterSpec();
        item.setType("object");
        input.setItems(item);
        return input;
      }

      @Test
      void resolveInputParameterFromRequestShouldRejectAJsonArrayForAnObjectQueryParameter() {
        Request request = new Request(Method.GET, "https://example.com/ships?filter=%5B1%5D");

        assertThrows(IllegalArgumentException.class, () -> Resolver
            .resolveInputParameterFromRequest(queryInput("filter", "object"), request, null,
                MAPPER));
      }

      @Test
      void queryValuesShouldWriteAnObjectAsJson() {
        // A JSON object query input reaches a consumed query parameter as JSON, not as {flag=NO}
        Map<String, Object> filter = new java.util.LinkedHashMap<>();
        filter.put("flag", "NO");
        filter.put("min", 3);

        assertEquals(List.of("{\"flag\":\"NO\",\"min\":3}"),
            Resolver.queryValues(queryInput("filter", "object"), filter));
      }

      @Test
      void queryValuesShouldWriteEachObjectOfAListAsJson() {
        assertEquals(List.of("{\"flag\":\"NO\"}", "{\"flag\":\"PA\"}"),
            Resolver.queryValues(queryInput("filters", "array"),
                List.of(Map.of("flag", "NO"), Map.of("flag", "PA"))));
      }

      @Test
      void applyInputParametersToRequestShouldSendAnObjectHeaderAsJson() {
        InputParameterSpec header = new InputParameterSpec();
        header.setName("X-Filter");
        header.setIn("header");
        Request request = new Request(Method.GET, "https://example.com/ships");

        Resolver.applyInputParametersToRequest(request, List.of(
            new Resolver.ResolvedInputParameter(header, Map.of("flag", "NO"))));

        assertEquals("{\"flag\":\"NO\"}", request.getHeaders().getFirstValue("X-Filter"));
      }

      @Test
      void resolveMustacheTemplateShouldWriteAnObjectAsJsonAndStillReadItsFields() {
        Map<String, Object> params = Map.of("filter", Map.of("flag", "NO"));

        assertEquals("/ships?f={\"flag\":\"NO\"}&flag=NO", Resolver.resolveMustacheTemplate(
            "/ships?f={{filter}}&flag={{filter.flag}}", params));
        assertEquals("<{\"flag\":\"NO\"}>", Resolver.resolveMustacheTemplate("{{filter}}",
            params, v -> "<" + v + ">"));
      }

      @Test
      void resolveInputParameterFromRequestShouldReadTypedScalarsFromTheQuery() {
        Request request = new Request(Method.GET,
            "https://example.com/ships?limit=5&ratio=1.5&big=12345678901234&active=true");

        assertEquals(5, Resolver.resolveInputParameterFromRequest(
            queryInput("limit", "integer"), request, null, MAPPER));
        assertEquals(1.5, Resolver.resolveInputParameterFromRequest(
            queryInput("ratio", "number"), request, null, MAPPER));
        assertEquals(12345678901234L, Resolver.resolveInputParameterFromRequest(
            queryInput("big", "integer"), request, null, MAPPER));
        assertEquals(true, Resolver.resolveInputParameterFromRequest(
            queryInput("active", "boolean"), request, null, MAPPER));
        // A string input keeps its text
        assertEquals("5", Resolver.resolveInputParameterFromRequest(
            queryInput("limit", "string"), request, null, MAPPER));
      }

      @Test
      void resolveInputParameterFromRequestShouldReadTypedScalarsFromThePathAndHeaders() {
        Request request = new Request(Method.GET, "https://example.com/ships/7");
        request.getAttributes().put("page", "7");
        request.getHeaders().set("X-Dry-Run", "false");
        InputParameterSpec path = queryInput("page", "integer");
        path.setIn("path");
        InputParameterSpec header = queryInput("X-Dry-Run", "boolean");
        header.setIn("header");

        assertEquals(7, Resolver.resolveInputParameterFromRequest(path, request, null, MAPPER));
        assertEquals(false,
            Resolver.resolveInputParameterFromRequest(header, request, null, MAPPER));
      }

      @Test
      void resolveInputParameterFromRequestShouldRejectAScalarThatDoesNotParse() {
        for (String query : List.of("n=abc", "n=1.5", "n=", "n=%205", "n=5x", "n=NaN")) {
          Request request = new Request(Method.GET, "https://example.com/ships?" + query);
          IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
              () -> Resolver.resolveInputParameterFromRequest(queryInput("n", "integer"),
                  request, null, MAPPER), query);
          assertEquals("Input parameter 'n' must be an integer", e.getMessage());
        }
        for (String query : List.of("n=one", "n=1e400")) {
          Request number = new Request(Method.GET, "https://example.com/ships?" + query);
          assertThrows(IllegalArgumentException.class, () -> Resolver
              .resolveInputParameterFromRequest(queryInput("n", "number"), number, null, MAPPER),
              query);
        }
        Request flag = new Request(Method.GET, "https://example.com/ships?b=yes");
        assertThrows(IllegalArgumentException.class, () -> Resolver
            .resolveInputParameterFromRequest(queryInput("b", "boolean"), flag, null, MAPPER));
      }

      private static InputParameterSpec queryInput(String name, String type) {
        InputParameterSpec input = new InputParameterSpec();
        input.setName(name);
        input.setIn("query");
        input.setType(type);
        return input;
      }

      @Test
      public void resolveInputParameterFromRequestShouldHandlePathQueryHeaderAndBody() throws Exception {
        Request request = new Request(Method.GET, "https://example.com/search?q=ships");
        request.getAttributes().put("shipId", "IMO-1");
        request.getHeaders().set("X-Tenant", "acme");

        JsonNode body = MAPPER.readTree("{\"name\":\"Voyager\",\"meta\":{\"rank\":1}}\n");

        InputParameterSpec path = new InputParameterSpec();
        path.setName("shipId");
        path.setIn("path");

        InputParameterSpec query = new InputParameterSpec();
        query.setName("q");
        query.setIn("query");

        InputParameterSpec header = new InputParameterSpec();
        header.setName("X-Tenant");
        header.setIn("header");

        InputParameterSpec bodyJsonPath = new InputParameterSpec();
        bodyJsonPath.setName("name");
        bodyJsonPath.setIn("body");
        bodyJsonPath.setValue("$.name");

        InputParameterSpec bodyObject = new InputParameterSpec();
        bodyObject.setName("meta");
        bodyObject.setIn("body");
        bodyObject.setValue("$.meta");

        assertEquals("IMO-1", Resolver.resolveInputParameterFromRequest(path, request, body, MAPPER));
        assertEquals("ships", Resolver.resolveInputParameterFromRequest(query, request, body, MAPPER));
        assertEquals("acme", Resolver.resolveInputParameterFromRequest(header, request, body, MAPPER));
        assertEquals("Voyager",
            Resolver.resolveInputParameterFromRequest(bodyJsonPath, request, body, MAPPER));

        Object meta = Resolver.resolveInputParameterFromRequest(bodyObject, request, body, MAPPER);
        assertTrue(meta instanceof Map);
        assertEquals(1, ((Map<?, ?>) meta).get("rank"));
      }

      @Test
      public void resolveInputParameterFromRequestShouldSupportConstantAndBodyFallbacks()
          throws Exception {
        Request request = new Request(Method.GET, "https://example.com/items");
        JsonNode body = MAPPER.readTree("{\"x\":1}");

        InputParameterSpec constant = new InputParameterSpec();
        constant.setName("x");
        constant.setValue("fixed");
        constant.setIn("query");

        InputParameterSpec missingBodyPath = new InputParameterSpec();
        missingBodyPath.setName("missing");
        missingBodyPath.setIn("body");
        missingBodyPath.setValue("$.does.not.exist");

        InputParameterSpec rawBody = new InputParameterSpec();
        rawBody.setName("raw");
        rawBody.setIn("body");

        assertEquals("fixed", Resolver.resolveInputParameterFromRequest(constant, request, body, MAPPER));
        assertNull(Resolver.resolveInputParameterFromRequest(missingBodyPath, request, body, MAPPER));
        assertEquals(body, Resolver.resolveInputParameterFromRequest(rawBody, request, body, MAPPER));
      }

      @Test
      public void resolveInputParametersToRequestShouldRepeatExplodedArrayQueryParameter() {
        Request clientRequest = new Request(Method.GET, "https://api.example.com/subscriptions");
        Map<String, Object> parameters = new HashMap<>();
        parameters.put("status", List.of("active", "pending"));

        InputParameterSpec status = new InputParameterSpec();
        status.setName("status");
        status.setIn("query");
        status.setWireName("status[]");

        Resolver.resolveInputParametersToRequest(clientRequest, List.of(status), parameters);

        assertEquals("https://api.example.com/subscriptions"
                + "?status%5B%5D=active&status%5B%5D=pending",
            clientRequest.getResourceRef().toString(),
            "#851: a list is sent as a repeated parameter (style form, explode true by default)");
      }

      @Test
      public void resolveInputParametersToRequestShouldJoinNonExplodedArrayQueryParameter() {
        Request clientRequest = new Request(Method.GET, "https://api.example.com/items");
        Map<String, Object> parameters = new HashMap<>();
        parameters.put("ids", List.of("a,1", "b"));

        InputParameterSpec ids = new InputParameterSpec();
        ids.setName("ids");
        ids.setIn("query");
        ids.setExplode(Boolean.FALSE);

        Resolver.resolveInputParametersToRequest(clientRequest, List.of(ids), parameters);

        assertEquals("https://api.example.com/items?ids=a%2C1%2Cb",
            clientRequest.getResourceRef().toString());
      }

      @Test
      public void resolveInputParametersToRequestShouldJoinDelimitedArrayQueryParameter() {
        Request clientRequest = new Request(Method.GET, "https://api.example.com/items");
        Map<String, Object> parameters = new HashMap<>();
        parameters.put("tags", List.of("x", "y"));
        parameters.put("codes", List.of(1, 2));

        InputParameterSpec tags = new InputParameterSpec();
        tags.setName("tags");
        tags.setIn("query");
        tags.setStyle("pipeDelimited");
        InputParameterSpec codes = new InputParameterSpec();
        codes.setName("codes");
        codes.setIn("query");
        codes.setStyle("spaceDelimited");

        Resolver.resolveInputParametersToRequest(clientRequest, List.of(tags, codes), parameters);

        assertEquals("https://api.example.com/items?tags=x%7Cy&codes=1%202",
            clientRequest.getResourceRef().toString());
      }

      /**
       * A query value is percent-encoded as RFC 3986 does, so that a server never reads a space
       * sent as {@code +} as a literal plus sign, or the reverse. An AWS SigV4 signature of
       * {@code prefix=a/b c} sent as {@code a%2Fb+c} failed on MinIO, which reads {@code +} as a
       * space (#954).
       */
      @Test
      public void resolveInputParametersToRequestShouldEncodeSpaceAndPlusAsRfc3986QueryValues() {
        Request clientRequest = new Request(Method.GET, "https://s3.example.com/bucket");
        Map<String, Object> parameters = new HashMap<>();
        parameters.put("prefix", "a/b c");
        parameters.put("tag", "x+y");

        InputParameterSpec prefix = new InputParameterSpec();
        prefix.setName("prefix");
        prefix.setIn("query");
        InputParameterSpec tag = new InputParameterSpec();
        tag.setName("tag");
        tag.setIn("query");
        tag.setWireName("tag name");

        Resolver.resolveInputParametersToRequest(clientRequest, List.of(prefix, tag), parameters);

        assertEquals("https://s3.example.com/bucket?prefix=a%2Fb%20c&tag%20name=x%2By",
            clientRequest.getResourceRef().toString());
      }

      @Test
      public void resolveInputParametersToRequestShouldUseWireNameForScalarQueryParameter() {
        Request clientRequest = new Request(Method.GET, "https://api.example.com/items");
        Map<String, Object> parameters = new HashMap<>();
        parameters.put("page_size", 10);

        InputParameterSpec size = new InputParameterSpec();
        size.setName("page_size");
        size.setIn("query");
        size.setWireName("page[size]");

        Resolver.resolveInputParametersToRequest(clientRequest, List.of(size), parameters);

        assertEquals("https://api.example.com/items?page%5Bsize%5D=10",
            clientRequest.getResourceRef().toString());
      }

      @Test
      public void resolveInputParametersToRequestShouldSkipEmptyArrayQueryParameter() {
        Request clientRequest = new Request(Method.GET, "https://api.example.com/items");
        Map<String, Object> parameters = new HashMap<>();
        parameters.put("status", List.of());

        InputParameterSpec status = new InputParameterSpec();
        status.setName("status");
        status.setIn("query");

        Resolver.resolveInputParametersToRequest(clientRequest, List.of(status), parameters);

        assertEquals("https://api.example.com/items", clientRequest.getResourceRef().toString());
      }

      @Test
      public void resolveInputParametersToRequestShouldRepeatListFromWholeValueTemplate() {
        Request clientRequest = new Request(Method.GET, "https://api.example.com/subscriptions");
        Map<String, Object> parameters = new HashMap<>();
        parameters.put("statuses", List.of("active", "pending"));

        InputParameterSpec status = new InputParameterSpec();
        status.setName("status");
        status.setIn("query");
        status.setWireName("status[]");
        status.setValue("{{statuses}}");

        Resolver.resolveInputParametersToRequest(clientRequest, List.of(status), parameters);

        assertEquals("https://api.example.com/subscriptions"
                + "?status%5B%5D=active&status%5B%5D=pending",
            clientRequest.getResourceRef().toString(),
            "#880: a value that is exactly one placeholder passes the list, not its JSON text");
      }

      @Test
      public void resolveInputParametersToRequestShouldOmitWholeValueTemplateWhenVariableAbsent() {
        Request clientRequest = new Request(Method.GET, "https://api.example.com/subscriptions");
        Map<String, Object> parameters = new HashMap<>();
        parameters.put("other", "x");

        InputParameterSpec status = new InputParameterSpec();
        status.setName("status");
        status.setIn("query");
        status.setValue("{{statuses}}");

        Resolver.resolveInputParametersToRequest(clientRequest, List.of(status), parameters);

        assertEquals("https://api.example.com/subscriptions",
            clientRequest.getResourceRef().toString());
      }

      @Test
      public void resolveInputParametersToRequestShouldJoinListHeaderWithCommas() {
        Request clientRequest = new Request(Method.GET, "https://api.example.com/items");
        Map<String, Object> parameters = new HashMap<>();
        parameters.put("tags", List.of("a", "b"));

        InputParameterSpec tags = new InputParameterSpec();
        tags.setName("X-Tags");
        tags.setIn("header");
        tags.setValue("{{tags}}");

        Resolver.resolveInputParametersToRequest(clientRequest, List.of(tags), parameters);

        assertEquals("a,b", clientRequest.getHeaders().getFirstValue("X-Tags", true));
      }

      @Test
      public void resolveValueShouldReturnListForEveryWholeValueVariableForm() {
        List<String> statuses = List.of("active", "pending");
        Map<String, Object> parameters = Map.of("statuses", statuses);

        for (String form : List.of("{{statuses}}", "{{ statuses }}", "{{{statuses}}}",
            "{{{ statuses }}}", "{{&statuses}}", "{{& statuses}}")) {
          assertEquals(statuses, Resolver.resolveValue(form, parameters), form);
        }
      }

      @Test
      public void resolveValueShouldReturnNestedValueForDottedPath() {
        Map<String, Object> parameters =
            Map.of("step", Map.of("ids", List.of(1, 2)));

        assertEquals(List.of(1, 2), Resolver.resolveValue("{{step.ids}}", parameters));
      }

      @Test
      public void resolveValueShouldKeepNumberAndBooleanTypes() {
        Map<String, Object> parameters = Map.of("count", 5, "enabled", false);

        assertEquals(5, Resolver.resolveValue("{{count}}", parameters));
        assertEquals(Boolean.FALSE, Resolver.resolveValue("{{enabled}}", parameters));
      }

      @Test
      public void resolveValueShouldReturnNullWhenWholeValueVariableIsAbsent() {
        assertNull(Resolver.resolveValue("{{statuses}}", Map.of("other", "x")));
        assertNull(Resolver.resolveValue("{{step.missing}}", Map.of("step", Map.of())));
      }

      // Replaces resolveValueShouldKeepUnresolvedLeftoverWhenThereAreNoParameters: with no
      // parameters at all, an absent whole-value variable used to come back as its own text, so
      // with: {status: "{{statuses}}"} sent status[]=%7B%7Bstatuses%7D%7D upstream. An absent
      // value is null whatever the size of the map; missing values are flagged on the consumed
      // template instead (Resolver.missingVariables, #858).
      @Test
      public void resolveValueShouldReturnNullWhenWholeValueVariableIsAbsentAndThereAreNoParameters() {
        assertNull(Resolver.resolveValue("{{statuses}}", Map.of()));
        assertNull(Resolver.resolveValue("{{ statuses }}", null));
      }

      @Test
      public void resolveValueShouldKeepMixedTemplateTextWhenThereAreNoParameters() {
        assertEquals("x-{{statuses}}", Resolver.resolveValue("x-{{statuses}}", Map.of()));
      }

      @Test
      public void resolveValueShouldRenderMixedTemplateAsText() {
        Map<String, Object> parameters = Map.of("statuses", List.of("active", "pending"));

        assertEquals("x-[\"active\",\"pending\"]",
            Resolver.resolveValue("x-{{statuses}}", parameters));
      }

      @Test
      public void resolveValueShouldRenderSectionTemplateAsText() {
        Map<String, Object> parameters = Map.of("other", "x");

        assertEquals("active",
            Resolver.resolveValue("{{^status}}active{{/status}}", parameters));
      }

      @Test
      public void resolveInputParametersToRequestShouldTakeEnvironmentParameterFromEnvironmentOnly() {
        // GHSA-23xc-9c84-r6qv: a caller value with the same name must not replace it.
        Request clientRequest = new Request(Method.GET, "https://api.example.com/items");
        Map<String, Object> parameters = new HashMap<>();
        parameters.put("PATH", "caller-value");

        InputParameterSpec path = new InputParameterSpec();
        path.setName("PATH");
        path.setIn("environment");

        Resolver.resolveInputParametersToRequest(clientRequest, List.of(path), parameters);

        assertEquals(System.getenv("PATH"), parameters.get("PATH"));
      }

      @Test
      public void resolveInputParametersToRequestShouldDropCallerValueForUnsetEnvironmentParameter() {
        String unset = "IKANOS_TEST_UNSET_" + java.util.UUID.randomUUID().toString()
            .replace("-", "");
        Request clientRequest = new Request(Method.GET, "https://api.example.com/items");
        Map<String, Object> parameters = new HashMap<>();
        parameters.put(unset, "caller-value");

        InputParameterSpec variable = new InputParameterSpec();
        variable.setName(unset);
        variable.setIn("environment");

        Resolver.resolveInputParametersToRequest(clientRequest, List.of(variable), parameters);

        assertFalse(parameters.containsKey(unset),
            "templates must not use a caller value in place of an unset environment variable");
      }

      @Test
      public void applyEnvironmentParametersShouldFailWhenCallerValueCannotBeReplaced() {
        // Fail closed: a map that cannot be updated must not leave the caller's value in place.
        InputParameterSpec path = new InputParameterSpec();
        path.setName("PATH");
        path.setIn("environment");

        assertThrows(UnsupportedOperationException.class,
            () -> Resolver.applyEnvironmentParameters(List.of(path),
                Map.of("PATH", "caller-value")));
        assertThrows(UnsupportedOperationException.class,
            () -> Resolver.resolveInputParametersToRequest(
                new Request(Method.GET, "https://api.example.com/items"), List.of(path),
                Map.of("PATH", "caller-value")),
            "the request builder must not swallow the failure either");
      }

      @Test
      public void resolveInputParametersToRequestShouldApplyHeaderQueryAndTemplateResolution() {
        Request clientRequest = new Request(Method.GET, "https://api.example.com/items");
        Map<String, Object> parameters = new HashMap<>();
        parameters.put("requestId", "abc");
        parameters.put("q", "ice class");

        InputParameterSpec header = new InputParameterSpec();
        header.setName("X-Trace");
        header.setIn("header");
        header.setValue("trace-{{requestId}}");

        InputParameterSpec query = new InputParameterSpec();
        query.setName("search");
        query.setIn("query");
        query.setTemplate("{{q}}");

        InputParameterSpec constant = new InputParameterSpec();
        constant.setName("X-Mode");
        constant.setIn("header");
        constant.setValue("strict");

        Resolver.resolveInputParametersToRequest(clientRequest, List.of(header, query, constant),
            parameters);

        assertEquals("trace-abc", clientRequest.getHeaders().getFirstValue("X-Trace", true));
        assertEquals("strict", clientRequest.getHeaders().getFirstValue("X-Mode", true));
        assertTrue(clientRequest.getResourceRef().toString().contains("search=ice%20class"));
        assertEquals("trace-abc", parameters.get("X-Trace"));
        assertEquals("ice class", parameters.get("search"));
      }

      @Test
      public void resolveInputParametersToRequestShouldSendCallerQueryValueContainingBraces() {
        Request clientRequest = new Request(Method.GET, "https://api.example.com/items");
        Map<String, Object> parameters = new HashMap<>();
        parameters.put("search", "{{name}}");

        InputParameterSpec query = new InputParameterSpec();
        query.setName("search");
        query.setIn("query");

        Resolver.resolveInputParametersToRequest(clientRequest, List.of(query), parameters);

        assertTrue(clientRequest.getResourceRef().toString().contains("search=%7B%7Bname%7D%7D"),
            "#858: a caller value with braces is data and must be sent: "
                + clientRequest.getResourceRef());
      }

      @Test
      public void appendQueryParameterShouldEncodeTheNameAndTheValue() {
        assertEquals("http://api/x?api_key=a%2Bb%26c%3Dd",
            Resolver.appendQueryParameter("http://api/x", "api_key", "a+b&c=d"));
        assertEquals("http://api/x?p=1&a%20b=%3D",
            Resolver.appendQueryParameter("http://api/x?p=1", "a b", "="));
      }

      /**
       * #957 review: the RFC 3986 query encoding lives in appendQueryParameter, so a query-placed
       * API key gets it too: a space as %20, never +, which an AWS SigV4 signer and S3 read alike.
       */
      @Test
      public void appendQueryParameterShouldEncodeASpaceAsPercent20() {
        assertEquals("http://api/x?api%20key=a%20b%2Bc",
            Resolver.appendQueryParameter("http://api/x", "api key", "a b+c"));
      }

      @Test
      public void missingVariablesShouldListTopLevelVariablesAbsentFromParameters() {
        assertEquals(List.of("id", "q"), Resolver.missingVariables(
            "/items/{{id}}?q={{q}}&v={{version}}", Map.of("version", "1")));
      }

      @Test
      public void missingVariablesShouldIgnoreVariablesInsideSections() {
        assertEquals(List.of(), Resolver.missingVariables(
            "{\"a\":1{{#x}},\"x\":\"{{x}}\"{{/x}}{{^y}},\"y\":0{{/y}}}", Map.of()));
      }

      @Test
      public void missingVariablesShouldCheckFirstSegmentOfDottedVariables() {
        assertEquals(List.of("step"),
            Resolver.missingVariables("{{step.id}} {{other.id}}", Map.of("other", Map.of())));
      }

      @Test
      public void emptyVariablesShouldListUnboundAndBlankVariablesByTheirFullReference() {
        assertEquals(List.of("TOKN", "EMPTY", "secrets.CRM_TOKEN"),
            Resolver.emptyVariables("sk-{{TOKN}}{{EMPTY}}{{TOKEN}}{{secrets.CRM_TOKEN}}",
                Map.of("TOKEN", "s3cr3t", "EMPTY", " ")));
      }

      @Test
      public void emptyVariablesShouldAcceptANestedValue() {
        assertEquals(List.of("vault.missing"), Resolver.emptyVariables(
            "{{vault.token}}{{vault.missing}}", Map.of("vault", Map.of("token", "s3cr3t"))));
      }

      @Test
      public void emptyVariablesShouldListEveryVariableWithoutValues() {
        assertEquals(List.of("A", "b.c"), Resolver.emptyVariables("{{A}}-{{b.c}}", null));
        assertEquals(List.of(), Resolver.emptyVariables("static", null));
      }

      @Test
      public void emptyVariablesShouldIgnoreVariablesInsideSections() {
        assertEquals(List.of(), Resolver.emptyVariables("{{#x}}{{x}}{{/x}}{{^y}}-{{/y}}",
            Map.of()));
      }

      @Test
      public void namespaceVariablesShouldListVariablesThatNameAWholeNamespace() {
        Map<String, Object> values = Map.of("tenant", Map.of("TOKEN", "s3cr3t"), "id", "42");

        assertEquals(List.of("tenant"),
            Resolver.namespaceVariables("{{id}}-{{tenant}}-{{tenant.TOKEN}}", values));
      }

      @Test
      public void namespaceVariablesShouldIgnoreKeysValuesAndUnboundVariables() {
        Map<String, Object> values = Map.of("tenant", Map.of("TOKEN", "s3cr3t"), "id", "42");

        assertEquals(List.of(), Resolver.namespaceVariables("{{tenant.TOKEN}}{{id}}{{nope}}",
            values));
        assertEquals(List.of(), Resolver.namespaceVariables("{{tenant}}", null));
        assertEquals(List.of(), Resolver.namespaceVariables("static", values));
        assertEquals(List.of(), Resolver.namespaceVariables(null, values));
      }

      @Test
      public void namespaceVariablesShouldIgnoreVariablesInsideSections() {
        assertEquals(List.of(), Resolver.namespaceVariables("{{#tenant}}{{TOKEN}}{{/tenant}}",
            Map.of("tenant", Map.of("TOKEN", "s3cr3t"))));
      }

      @Test
      public void namespaceVariablesShouldNotListACallerClaimThatIsAnObject() {
        // #998 after #1064: whether a claim is an object depends on the caller's token, so it is
        // left to requireCallerValues; the caller root itself and auth.claims stay listed
        Map<String, Object> values = new HashMap<>();
        values.put(Resolver.CALLER_ROOT, new CallerRoot(
            Map.of("claims", Map.of("tenant", Map.of("id", "acme")))));
        values.put("tenant", Map.of("TOKEN", "s3cr3t"));

        assertEquals(List.of(), Resolver.namespaceVariables(
            "{{auth.claims.tenant}}{{auth.this.claims.tenant}}", values));
        assertEquals(List.of("tenant", "auth.claims", "auth"), Resolver.namespaceVariables(
            "{{tenant}}{{auth.claims}}{{auth}}", values));
      }

      @Test
      public void namespaceVariablesShouldListAnAuthClaimsPathOfABindNamespace() {
        // A bind namespace named auth is no caller root: its maps stay listed
        Map<String, Object> values = Map.of(Resolver.CALLER_ROOT,
            Map.of("claims", Map.of("tenant", Map.of("TOKEN", "s3cr3t"))));

        assertEquals(List.of("auth.claims.tenant"),
            Resolver.namespaceVariables("{{auth.claims.tenant}}", values));
      }

      @Test
      public void referencedNamesShouldIncludeSectionsAndWhatTheyHold() {
        assertEquals(List.of("auth", "token", "vault", "fallback"), Resolver.referencedNames(
            "{{#auth}}{{token}}{{/auth}}-{{vault.key}}{{^vault}}{{fallback}}{{/vault}}"));
        assertEquals(List.of(), Resolver.referencedNames("static"));
      }

      @Test
      public void missingVariablesShouldParseLiteralBraceBeforeSectionTagLikeRendering() {
        // #848: compiled raw, this template fails and the missing "id" would go unnoticed.
        assertEquals(List.of("id"), Resolver.missingVariables(
            "{\"id\":\"{{id}}\",\"invoice\":{{{#status}}\"s\":1{{/status}}}}", Map.of()));
      }

      @Test
      public void missingVariablesShouldReturnEmptyListForInvalidTemplate() {
        assertEquals(List.of(), Resolver.missingVariables("{{#a}}unclosed", Map.of()));
      }

      @Test
      public void resolveOutputMappingsShouldHandleNullAndInvalidArrayRoots() throws Exception {
        JsonNode clientRoot = MAPPER.readTree("{\"data\":{\"id\":1}}\n");

        assertEquals(NullNode.instance, Resolver.resolveOutputMappings(null, clientRoot, MAPPER));

        OutputParameterSpec arraySpec = new OutputParameterSpec();
        arraySpec.setType("array");
        arraySpec.setMapping("$.data");

        JsonNode mapped = Resolver.resolveOutputMappings(arraySpec, clientRoot, MAPPER);
        assertTrue(mapped.isNull());
      }

      @Test
      public void resolveOutputMappingsShouldHandleArrayItemFallbackAndNullProperties()
          throws Exception {
        JsonNode clientRoot = MAPPER.readTree("""
            {
              "rows": [
              {"name":"A"},
              {"other":"B"}
              ]
            }
            """);

        OutputParameterSpec itemSpec = new OutputParameterSpec();
        itemSpec.setType("object");
        OutputParameterSpec name = new OutputParameterSpec();
        name.setName("name");
        name.setType("string");
        name.setMapping("$.name");
        itemSpec.getProperties().add(name);

        OutputParameterSpec rootArray = new OutputParameterSpec();
        rootArray.setType("array");
        rootArray.setMapping("$.rows");
        rootArray.setItems(itemSpec);

        JsonNode mapped = Resolver.resolveOutputMappings(rootArray, clientRoot, MAPPER);
        assertTrue(mapped.isArray());
        assertEquals("A", mapped.get(0).get("name").asString());
        assertTrue(mapped.get(1).get("name").isNull());

        OutputParameterSpec noItemMapping = new OutputParameterSpec();
        noItemMapping.setType("array");
        noItemMapping.setMapping("$.rows");
        OutputParameterSpec primitiveItem = new OutputParameterSpec();
        primitiveItem.setType("string");
        noItemMapping.setItems(primitiveItem);

        JsonNode passthrough = Resolver.resolveOutputMappings(noItemMapping, clientRoot, MAPPER);
        assertEquals("A", passthrough.get(0).get("name").asString());
      }

      @Test
      public void resolveOutputMappingsShouldHandleObjectValuesAndPrimitiveFallback() throws Exception {
        JsonNode root = MAPPER.readTree("""
            {
              "map": {
              "a": {"id": 10},
              "b": {"other": 20}
              },
              "value": "xyz"
            }
            """);

        OutputParameterSpec valuesSpec = new OutputParameterSpec();
        valuesSpec.setType("object");
        valuesSpec.setMapping("$.map");
        OutputParameterSpec valueItem = new OutputParameterSpec();
        valueItem.setType("number");
        valueItem.setMapping("$.id");
        valuesSpec.setValues(valueItem);

        JsonNode values = Resolver.resolveOutputMappings(valuesSpec, root, MAPPER);
        assertEquals(10, values.get("a").asInt());
        assertTrue(values.get("b").isNull());

        OutputParameterSpec primitive = new OutputParameterSpec();
        primitive.setType("string");
        primitive.setMapping("$.value");

        JsonNode primitiveValue = Resolver.resolveOutputMappings(primitive, root, MAPPER);
        assertEquals("xyz", primitiveValue.asString());
      }

    @Test
    public void resolveOutputMappingsShouldResolveMustacheTemplatesInValue() {
        OutputParameterSpec spec = new OutputParameterSpec();
        spec.setType("string");
        spec.setValue("Hello, {{name}}!");

        Map<String, Object> params = Map.of("name", "Voyager");
        JsonNode result = Resolver.resolveOutputMappings(spec, null, MAPPER, params);
        assertEquals("Hello, Voyager!", result.asString());
    }

    @Test
    public void resolveOutputMappingsShouldReturnRawValueWhenNoParameters() {
        OutputParameterSpec spec = new OutputParameterSpec();
        spec.setType("string");
        spec.setValue("static-text");

        JsonNode result = Resolver.resolveOutputMappings(spec, null, MAPPER, null);
        assertEquals("static-text", result.asString());
    }

    /**
     * Regression test for #213: array parameters in Mustache body templates must be
     * JSON-serialized, not converted via toString().
     *
     * <p>Before the fix, passing a List as a parameter value produced [CREW-001, CREW-003]
     * (no quotes), resulting in invalid JSON when substituted into a body template.</p>
     */
    @Test
    public void resolveMustacheTemplateShouldJsonSerializeArrayParameters() {
        String template = "{\"shipImo\": \"{{shipImo}}\", \"crewIds\": {{crewIds}}}";
        Map<String, Object> params = Map.of(
            "shipImo", "IMO-9321483",
            "crewIds", List.of("CREW-001", "CREW-003")
        );

        String result = Resolver.resolveMustacheTemplate(template, params);

        assertEquals("{\"shipImo\": \"IMO-9321483\", \"crewIds\": [\"CREW-001\",\"CREW-003\"]}", result);
    }

    /**
     * The value encoder transforms what a variable tag prints, never the values sections are
     * evaluated on: a section on a {@code Boolean} renders the same with or without an encoder.
     */
    @Test
    public void resolveMustacheTemplateWithEncoderShouldKeepBooleanSectionSemantics() {
        String template = "a=1{{#flag}}&b=2{{/flag}}";
        Map<String, Object> params = Map.of("flag", Boolean.FALSE);

        assertEquals(Resolver.resolveMustacheTemplate(template, params),
                Resolver.resolveMustacheTemplate(template, params, v -> "<" + v + ">"));
        assertEquals("v=<x>&n=<3>&b=<true>",
                Resolver.resolveMustacheTemplate("v={{s}}&n={{n}}&b={{b}}",
                        Map.of("s", "x", "n", 3, "b", true), v -> "<" + v + ">"));
    }

    /**
     * The value encoder applies to every value a template prints: nested paths, unescaped tags
     * and section items included, not only top-level parameters.
     */
    @Test
    public void resolveMustacheTemplateWithEncoderShouldTransformNestedAndUnescapedValues() {
        Map<String, Object> params = Map.of("step",
                Map.of("v", "x", "inner", Map.of("w", "y"), "items", List.of("p", "q")));

        assertEquals("a=<x>&b=<y>&c=<x>&d=<x>&<p><q>",
                Resolver.resolveMustacheTemplate(
                        "a={{step.v}}&b={{step.inner.w}}&c={{{step.v}}}&d={{&step.v}}"
                                + "&{{#step.items}}{{.}}{{/step.items}}",
                        params, v -> "<" + v + ">"));
    }

    @Test
    public void resolveMustacheTemplateWithoutEncoderShouldRenderNestedValuesUnchanged() {
        Map<String, Object> params = Map.of("step", Map.of("v", "x&y", "n", 2));

        assertEquals("a=x&y&n=2",
                Resolver.resolveMustacheTemplate("a={{step.v}}&n={{step.n}}", params));
        assertEquals("a=x&y&n=2",
                Resolver.resolveMustacheTemplate("a={{step.v}}&n={{step.n}}", params, null));
    }

    /**
     * Regression test for #213 (escapeHTML): Mustache HTML-escaping is disabled, so non-ASCII
     * characters must pass through unchanged.
     *
     * <p>Before the fix, escapeHTML was enabled by default, which would have corrupted characters
     * like ø (U+00F8) into their HTML entity equivalents.</p>
     */
    @Test
    public void resolveMustacheTemplateShouldPreserveNonAsciiCharacters() {
        String template = "{\"name\": \"{{name}}\", \"port\": \"{{port}}\"}";
        Map<String, Object> params = Map.of(
            "name", "Erik Lindstrøm",
            "port", "Göteborg"
        );

        String result = Resolver.resolveMustacheTemplate(template, params);

        assertEquals("{\"name\": \"Erik Lindstrøm\", \"port\": \"Göteborg\"}", result);
    }

    /**
     * A nested array with a {@code mapping} and object {@code items} must be shaped element by
     * element, exactly as a root-level array is — not passed through raw (#772).
     */
    @Test
    public void resolveOutputMappingsShouldShapeNestedMappedArrayItems() throws Exception {
        JsonNode apiResponse = MAPPER.readTree("""
                { "crew": [ { "full_name": "Ada", "rank": "captain" }, { "full_name": "Grace" } ] }
                """);
        OutputParameterSpec name = new OutputParameterSpec("name", "string", null, "$.full_name");
        OutputParameterSpec item = new OutputParameterSpec();
        item.setType("object");
        item.getProperties().add(name);
        OutputParameterSpec crew = new OutputParameterSpec("crew", "array", null, "$.crew");
        crew.setItems(item);
        OutputParameterSpec root = new OutputParameterSpec();
        root.setType("object");
        root.getProperties().add(crew);

        JsonNode result = Resolver.resolveOutputMappings(root, apiResponse, MAPPER);

        assertEquals(MAPPER.readTree("""
                { "crew": [ { "name": "Ada" }, { "name": "Grace" } ] }
                """), result);
    }

    /**
     * A nested object with both a {@code mapping} and {@code properties} must be assembled from its
     * properties, resolved relative to the extracted sub-node (#772).
     */
    @Test
    public void resolveOutputMappingsShouldShapeMappedNestedObjectRelativeToItsMapping()
            throws Exception {
        JsonNode apiResponse = MAPPER.readTree("""
                { "dimensions": { "length_overall": 229, "beam": 32 } }
                """);
        OutputParameterSpec length = new OutputParameterSpec("length", "number", null,
                "$.length_overall");
        OutputParameterSpec dimensions = new OutputParameterSpec("dimensions", "object", null,
                "$.dimensions");
        dimensions.getProperties().add(length);
        OutputParameterSpec root = new OutputParameterSpec();
        root.setType("object");
        root.getProperties().add(dimensions);

        JsonNode result = Resolver.resolveOutputMappings(root, apiResponse, MAPPER);

        assertEquals(MAPPER.readTree("""
                { "dimensions": { "length": 229 } }
                """), result);
    }

    @Test
    public void resolveOutputMappingsShouldEmitNullForMappedNestedObjectWhenSubNodeIsMissing()
            throws Exception {
        OutputParameterSpec length = new OutputParameterSpec("length", "number", null,
                "$.length_overall");
        OutputParameterSpec dimensions = new OutputParameterSpec("dimensions", "object", null,
                "$.dimensions");
        dimensions.getProperties().add(length);
        OutputParameterSpec root = new OutputParameterSpec();
        root.setType("object");
        root.getProperties().add(dimensions);

        JsonNode result = Resolver.resolveOutputMappings(root, MAPPER.readTree("{}"), MAPPER);

        assertTrue(result.has("dimensions"));
        assertTrue(result.get("dimensions").isNull());
    }

    @Test
    public void resolveOutputMappingsShouldShapeNestedValuesMap() throws Exception {
        JsonNode apiResponse = MAPPER.readTree("""
                { "ports": { "NOOSL": { "name": "Oslo", "country": "NO" } } }
                """);
        OutputParameterSpec ports = new OutputParameterSpec("ports", "object", null, "$.ports");
        ports.setValues(new OutputParameterSpec(null, "string", null, "$.name"));
        OutputParameterSpec root = new OutputParameterSpec();
        root.setType("object");
        root.getProperties().add(ports);

        JsonNode result = Resolver.resolveOutputMappings(root, apiResponse, MAPPER);

        assertEquals(MAPPER.readTree("""
                { "ports": { "NOOSL": "Oslo" } }
                """), result);
    }

    @Test
    public void resolveOutputMappingsShouldEmitNestedStaticValue() throws Exception {
        OutputParameterSpec source = new OutputParameterSpec("source", "string", null, null);
        source.setValue("registry:{{imo}}");
        OutputParameterSpec root = new OutputParameterSpec();
        root.setType("object");
        root.getProperties().add(source);

        JsonNode result = Resolver.resolveOutputMappings(root, MAPPER.readTree("{}"), MAPPER,
                Map.of("imo", "IMO-1"));

        assertEquals("registry:IMO-1", result.path("source").asString());
    }

    // ── Coercion to the declared type (exposed outputs, #772) ──────────────────────────────

    @Test
    public void coerceToDeclaredTypeShouldParseNumericText() throws Exception {
        JsonNode coerced = Resolver.coerceToDeclaredType(
                new OutputParameterSpec("n", "number", null, null), MAPPER.readTree("\"42.5\""),
                MAPPER);

        assertTrue(coerced.isNumber());
        assertEquals(42.5, coerced.asDouble());
    }

    @Test
    public void coerceToDeclaredTypeShouldNullNonNumericTextDeclaredAsNumber() throws Exception {
        JsonNode coerced = Resolver.coerceToDeclaredType(
                new OutputParameterSpec("n", "number", null, null), MAPPER.readTree("\"n/a\""),
                MAPPER);

        assertTrue(coerced.isNull());
    }

    @Test
    public void coerceToDeclaredTypeShouldNullANumberThatIsNotFinite() throws Exception {
        OutputParameterSpec number = new OutputParameterSpec("n", "number", null, null);

        for (JsonNode value : List.of(MAPPER.readTree("1e400"), MAPPER.readTree("\"-1e400\""),
                DoubleNode.valueOf(Double.NaN), FloatNode.valueOf(Float.POSITIVE_INFINITY))) {
            assertTrue(Resolver.coerceToDeclaredType(number, value, MAPPER).isNull(),
                    "JSON has no number for " + value);
        }
    }

    @Test
    public void coerceToDeclaredTypeShouldKeepADecimalTooLargeForADouble() {
        JsonNode value = DecimalNode.valueOf(new BigDecimal("1e400"));

        assertEquals(value, Resolver.coerceToDeclaredType(
                new OutputParameterSpec("n", "number", null, null), value, MAPPER));
    }

    @Test
    public void coerceToDeclaredTypeShouldParseBooleanTextCaseInsensitively() throws Exception {
        JsonNode coerced = Resolver.coerceToDeclaredType(
                new OutputParameterSpec("b", "boolean", null, null), MAPPER.readTree("\"TRUE\""),
                MAPPER);

        assertTrue(coerced.isBoolean());
        assertTrue(coerced.asBoolean());
    }

    @Test
    public void coerceToDeclaredTypeShouldRenderScalarsAndContainersAsStrings() throws Exception {
        OutputParameterSpec string = new OutputParameterSpec("s", "string", null, null);

        assertEquals("42", Resolver.coerceToDeclaredType(string, MAPPER.readTree("42"), MAPPER)
                .stringValue());
        assertEquals("{\"a\":1}", Resolver.coerceToDeclaredType(string,
                MAPPER.readTree("{\"a\":1}"), MAPPER).stringValue());
    }

    @Test
    public void coerceToDeclaredTypeShouldNullContainerTypeMismatch() throws Exception {
        assertTrue(Resolver.coerceToDeclaredType(
                new OutputParameterSpec("o", "object", null, null), MAPPER.readTree("[1]"), MAPPER)
                .isNull());
        assertTrue(Resolver.coerceToDeclaredType(
                new OutputParameterSpec("a", "array", null, null), MAPPER.readTree("{}"), MAPPER)
                .isNull());
    }

    @Test
    public void coerceToDeclaredTypeShouldKeepValueWhenNoTypeIsDeclared() throws Exception {
        JsonNode value = MAPPER.readTree("\"42\"");

        assertEquals(value, Resolver.coerceToDeclaredType(
                new OutputParameterSpec("x", null, null, null), value, MAPPER));
    }

    @Test
    public void resolveExposedOutputMappingsShouldCoerceNestedLeaves() throws Exception {
        JsonNode apiResponse = MAPPER.readTree("""
                { "tonnage": "42000", "active": "false", "crew": [ { "age": "41" } ] }
                """);
        OutputParameterSpec age = new OutputParameterSpec("age", "number", null, "$.age");
        OutputParameterSpec item = new OutputParameterSpec();
        item.setType("object");
        item.getProperties().add(age);
        OutputParameterSpec crew = new OutputParameterSpec("crew", "array", null, "$.crew");
        crew.setItems(item);
        OutputParameterSpec root = new OutputParameterSpec();
        root.setType("object");
        root.getProperties().addAll(List.of(
                new OutputParameterSpec("tonnage", "number", null, "$.tonnage"),
                new OutputParameterSpec("active", "boolean", null, "$.active"), crew));

        JsonNode result = Resolver.resolveExposedOutputMappings(root, apiResponse, MAPPER);

        assertEquals(MAPPER.readTree("""
                { "tonnage": 42000, "active": false, "crew": [ { "age": 41 } ] }
                """), result);
    }

    @Test
    public void resolveOutputMappingsShouldNotCoerceConsumedValues() throws Exception {
        JsonNode result = Resolver.resolveOutputMappings(
                new OutputParameterSpec("tonnage", "number", null, "$.tonnage"),
                MAPPER.readTree("{ \"tonnage\": \"42000\" }"), MAPPER);

        assertTrue(result.isString(),
                "consumed (step) outputs keep their upstream JSON type; only exposed outputs coerce");
    }

    // ── Steps-mode shaping (#772) ──────────────────────────────────────────────────────────

    @Test
    public void shapeStepOutputShouldPassOpenObjectThroughUnchanged() throws Exception {
        ObjectNode assembled = (ObjectNode) MAPPER.readTree(
                "{ \"properties\": { \"Status\": { \"select\": { \"name\": \"Done\" } }, \"Due date\": null } }");

        JsonNode shaped = Resolver.shapeStepOutput(
                List.of(new OutputParameterSpec("properties", "object", null, null)), assembled,
                MAPPER);

        assertEquals(assembled, shaped, "#859: an object output without properties is returned as is");
    }

    @Test
    public void shapeStepOutputShouldPassOpenArrayThroughUnchanged() throws Exception {
        ObjectNode assembled = (ObjectNode) MAPPER.readTree("{ \"tags\": [ 1, \"a\", { \"b\": true } ] }");

        JsonNode shaped = Resolver.shapeStepOutput(
                List.of(new OutputParameterSpec("tags", "array", null, null)), assembled, MAPPER);

        assertEquals(assembled, shaped, "#859: an array output without items is returned as is");
    }

    @Test
    public void shapeStepOutputShouldNullOpenObjectWhenValueIsNotAnObject() throws Exception {
        ObjectNode assembled = (ObjectNode) MAPPER.readTree("{ \"properties\": \"text\" }");

        JsonNode shaped = Resolver.shapeStepOutput(
                List.of(new OutputParameterSpec("properties", "object", null, null)), assembled,
                MAPPER);

        assertEquals(MAPPER.readTree("{ \"properties\": null }"), shaped);
    }

    @Test
    public void shapeStepOutputShouldNullOpenArrayWhenValueIsNotAnArray() throws Exception {
        ObjectNode assembled = (ObjectNode) MAPPER.readTree("{ \"tags\": { \"a\": 1 } }");

        JsonNode shaped = Resolver.shapeStepOutput(
                List.of(new OutputParameterSpec("tags", "array", null, null)), assembled, MAPPER);

        assertEquals(MAPPER.readTree("{ \"tags\": null }"), shaped);
    }

    @Test
    public void shapeStepOutputShouldNullFillUnresolvedDeclaredParameters() throws Exception {
        ObjectNode assembled = (ObjectNode) MAPPER.readTree("{ \"voyageId\": \"V-1\" }");

        JsonNode shaped = Resolver.shapeStepOutput(List.of(
                new OutputParameterSpec("voyageId", "string", null, null),
                new OutputParameterSpec("status", "string", null, null)), assembled, MAPPER);

        assertEquals(MAPPER.readTree("{ \"voyageId\": \"V-1\", \"status\": null }"), shaped);
    }

    @Test
    public void shapeStepOutputShouldShapeArrayItemsAndCoerceLeaves() throws Exception {
        ObjectNode assembled = (ObjectNode) MAPPER.readTree("""
                { "crew": [ { "fullName": "Ada", "age": "41" }, { "fullName": "Grace" }, "x" ] }
                """);
        OutputParameterSpec item = new OutputParameterSpec();
        item.setType("object");
        item.getProperties().addAll(List.of(
                new OutputParameterSpec("fullName", "string", null, null),
                new OutputParameterSpec("age", "number", null, null)));
        OutputParameterSpec crew = new OutputParameterSpec("crew", "array", null, null);
        crew.setItems(item);

        JsonNode shaped = Resolver.shapeStepOutput(List.of(crew), assembled, MAPPER);

        assertEquals(MAPPER.readTree("""
                { "crew": [ { "fullName": "Ada", "age": 41 },
                            { "fullName": "Grace", "age": null },
                            null ] }
                """), shaped);
    }

    @Test
    public void shapeStepOutputShouldNullFillNestedObjectProperties() throws Exception {
        ObjectNode assembled = (ObjectNode) MAPPER.readTree("{ \"route\": { \"from\": \"Oslo\" } }");
        OutputParameterSpec route = new OutputParameterSpec("route", "object", null, null);
        route.getProperties().addAll(List.of(
                new OutputParameterSpec("from", "string", null, null),
                new OutputParameterSpec("to", "string", null, null)));

        JsonNode shaped = Resolver.shapeStepOutput(List.of(route), assembled, MAPPER);

        assertEquals(MAPPER.readTree("{ \"route\": { \"from\": \"Oslo\", \"to\": null } }"),
                shaped);
    }

    @Test
    public void shapeStepOutputShouldKeepMappedKeysThatAreNotDeclared() throws Exception {
        ObjectNode assembled = (ObjectNode) MAPPER.readTree("{ \"a\": 1, \"extra\": true }");

        JsonNode shaped = Resolver.shapeStepOutput(
                List.of(new OutputParameterSpec("a", "number", null, null)), assembled, MAPPER);

        assertTrue(shaped.path("extra").asBoolean(),
                "shaping must never remove data a caller already receives");
    }

    @Test
    public void requireDeclaredInputTypeShouldRejectStructureWhereScalarIsDeclared() {
        // GHSA-6359-rp48-m9j6: a structured JSON body keeps a placeholder's JSON type, so an
        // object passed for a string parameter would reach the upstream as an object.
        for (String type : List.of("string", "number", "integer", "boolean")) {
            assertThrows(IllegalArgumentException.class, () -> Resolver
                    .requireDeclaredInputType(input("email", type), Map.of("$ne", "")), type);
            assertThrows(IllegalArgumentException.class,
                    () -> Resolver.requireDeclaredInputType(input("email", type), List.of("a")),
                    type);
        }
    }

    @Test
    public void requireDeclaredInputTypeShouldRejectMismatchedScalar() {
        assertThrows(IllegalArgumentException.class,
                () -> Resolver.requireDeclaredInputType(input("n", "number"), true));
        assertThrows(IllegalArgumentException.class,
                () -> Resolver.requireDeclaredInputType(input("flag", "boolean"), 1));
        assertThrows(IllegalArgumentException.class,
                () -> Resolver.requireDeclaredInputType(input("count", "integer"), 1.5));
        assertThrows(IllegalArgumentException.class,
                () -> Resolver.requireDeclaredInputType(input("props", "object"), List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> Resolver.requireDeclaredInputType(input("ids", "array"), Map.of()));
    }

    @Test
    public void requireDeclaredInputTypeShouldWriteNumberAndBooleanAsTextForString() {
        assertEquals("42", Resolver.requireDeclaredInputType(input("id", "string"), 42));
        assertEquals("true", Resolver.requireDeclaredInputType(input("id", "string"), true));
        assertEquals("7", Resolver.requireDeclaredInputType(input("id", "string"),
                MAPPER.getNodeFactory().numberNode(7)));
    }

    @Test
    public void requireDeclaredInputTypeShouldAcceptStringForEveryType() {
        // Path, query and header values are always strings.
        for (String type : List.of("string", "number", "integer", "boolean", "object", "array")) {
            assertEquals("5", Resolver.requireDeclaredInputType(input("v", type), "5"), type);
        }
    }

    @Test
    public void requireDeclaredInputTypeShouldAcceptMatchingValues() {
        Map<String, Object> props = Map.of("tokens", 5);
        List<String> ids = List.of("a", "b");
        String[] idArray = {"a"};
        ObjectNode node = MAPPER.createObjectNode().put("tokens", 5);

        assertEquals(1.5, Resolver.requireDeclaredInputType(input("n", "number"), 1.5));
        assertEquals(3, Resolver.requireDeclaredInputType(input("n", "integer"), 3));
        assertEquals(3.0, Resolver.requireDeclaredInputType(input("n", "integer"), 3.0));
        assertEquals(false, Resolver.requireDeclaredInputType(input("b", "boolean"), false));
        assertEquals(props, Resolver.requireDeclaredInputType(input("p", "object"), props));
        assertEquals(node, Resolver.requireDeclaredInputType(input("p", "object"), node));
        assertEquals(ids, Resolver.requireDeclaredInputType(input("a", "array"), ids));
        assertEquals(idArray, Resolver.requireDeclaredInputType(input("a", "array"), idArray));
    }

    @Test
    public void requireDeclaredInputTypeShouldLeaveNullAndUndeclaredTypeUnchanged() {
        Map<String, Object> props = Map.of("k", "v");

        assertNull(Resolver.requireDeclaredInputType(input("v", "string"), null));
        assertEquals(props, Resolver.requireDeclaredInputType(input("v", null), props));
        assertEquals(props, Resolver.requireDeclaredInputType(null, props));
    }

    @Test
    public void requireDeclaredInputTypeShouldNameParameterWithoutEchoingValue() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> Resolver.requireDeclaredInputType(input("email", "string"),
                        Map.of("secret-value", 1)));

        assertTrue(error.getMessage().contains("email"));
        assertFalse(error.getMessage().contains("secret-value"));
    }

    private static InputParameterSpec input(String name, String type) {
        return new InputParameterSpec(name, type, null, null);
    }

    // ─── Caller claims (#998) ───────────────────────────────────────────────────

    private static Map<String, Object> callerParameters(Map<String, Object> claims) {
        Map<String, Object> parameters = new HashMap<>();
        parameters.put("id", "42");
        parameters.put(Resolver.CALLER_ROOT, new CallerRoot(Map.of("claims", claims)));
        return parameters;
    }

    @Test
    void requireCallerValuesShouldRefuseACallerValueReadInsideASection() {
        assertThrows(IllegalArgumentException.class,
                () -> Resolver.resolveMustacheTemplate(
                        "{{#filter}}{{auth.claims.sub}}{{/filter}}",
                        callerParameters(Map.of("sub", "alice"))));
    }

    @Test
    void requireCallerValuesShouldNotLetANestedClientObjectReplaceTheCaller() {
        Map<String, Object> parameters = callerParameters(Map.of("sub", "alice"));
        parameters.put("filter", Map.of("auth", Map.of("claims", Map.of("sub", "admin"))));

        assertThrows(IllegalArgumentException.class,
                () -> Resolver.resolveMustacheTemplate(
                        "{{#filter}}owner={{auth.claims.sub}}{{/filter}}", parameters),
                "#998: a key 'auth' of a section value must never be read as the caller");
    }

    @Test
    void requireCallerValuesShouldRefuseAClaimSectionNestedInAnotherSection() {
        Map<String, Object> parameters = callerParameters(Map.of("sub", "alice"));
        parameters.put("filter", Map.of("auth", Map.of("claims", Map.of("email", "admin@x"))));

        assertThrows(IllegalArgumentException.class,
                () -> Resolver.resolveMustacheTemplate("{{#filter}}{{#auth.claims.email}}{{.}}"
                        + "{{/auth.claims.email}}{{/filter}}", parameters),
                "#998: a nested section over a claim could read the section's value");
    }

    @Test
    void requireCallerValuesShouldLeaveOtherUsesOfTheNameAuthAlone() {
        Map<String, Object> parameters = new HashMap<>();
        parameters.put(Resolver.CALLER_ROOT, Map.of("access_token", "t-1"));

        assertEquals("Bearer t-1", Resolver.resolveMustacheTemplate(
                "Bearer {{auth.access_token}}", parameters),
                "a step named auth read as before #998 keeps working");
    }

    @Test
    void requireCallerValuesShouldRefuseASectionOverTheClaims() {
        Map<String, Object> parameters = callerParameters(Map.of("email", "a@b.c"));
        parameters.put("sub", "mallory");

        assertThrows(IllegalArgumentException.class,
                () -> Resolver.resolveMustacheTemplate("{{#auth.claims}}{{sub}}{{/auth.claims}}",
                        parameters),
                "#998: a name inside the section would fall back to the client's 'sub'");
        assertThrows(IllegalArgumentException.class,
                () -> Resolver.resolveMustacheTemplate(
                        "{{^auth.claims.email}}none{{/auth.claims.email}}", parameters));
    }

    @Test
    void requireCallerValuesShouldTreatAWholeObjectReadAsMissing() {
        assertThrows(CallerClaimMissingException.class,
                () -> Resolver.resolveMustacheTemplate("{{auth.claims}}",
                        callerParameters(Map.of("sub", "alice"))));
    }

    @Test
    void requireCallerValuesShouldRefuseAStepOrWithKeyNamedLikeTheRoot() {
        Map<String, Object> parameters = new HashMap<>();
        parameters.put(Resolver.CALLER_ROOT, Map.of("claims", Map.of("sub", "upstream")));

        assertThrows(IllegalArgumentException.class,
                () -> Resolver.resolveMustacheTemplate("{{auth.claims.sub}}", parameters));
    }

    @Test
    void requireCallerValuesShouldRefuseADottedKeyShadowingTheRoot() {
        Map<String, Object> parameters = callerParameters(Map.of("sub", "alice"));
        parameters.put("auth.claims.sub", "admin");

        assertThrows(IllegalArgumentException.class,
                () -> Resolver.resolveMustacheTemplate("{{auth.claims.sub}}", parameters));
    }

    @Test
    void requireCallerValuesShouldRefuseADottedKeyShadowingTheRootThroughThis() {
        // JMustache reads a whole dotted key before the path, 'this' steps included
        for (String alias : List.of("this.auth.claims.sub", "auth.this.claims.sub")) {
            Map<String, Object> parameters = callerParameters(Map.of("sub", "alice"));
            parameters.put(alias, "admin");

            assertThrows(IllegalArgumentException.class,
                    () -> Resolver.resolveMustacheTemplate("{{" + alias + "}}", parameters),
                    "#998: an input named '" + alias + "' must not stand in for the claim");
            assertThrows(IllegalArgumentException.class,
                    () -> Resolver.resolveValue("{{" + alias + "}}", parameters));
            assertThrows(IllegalArgumentException.class,
                    () -> Resolver.resolveJsonData(Map.of("owner", "{{" + alias + "}}"),
                            parameters));
        }
    }

    @Test
    void resolveJsonDataShouldFailWhenAStructuredBodyReadsAMissingCallerClaim() {
        assertThrows(CallerClaimMissingException.class,
                () -> Resolver.resolveJsonData(Map.of("owner", "{{auth.claims.email}}"),
                        callerParameters(Map.of("sub", "alice"))));
        assertThrows(CallerClaimMissingException.class,
                () -> Resolver.resolveJsonData(Map.of("note", "by {{auth.claims.email}}"),
                        callerParameters(Map.of("sub", "alice"))));
    }

    @Test
    void resolveJsonDataShouldCheckAClaimInAnObjectWhoseOnlyIfDoesNotHold() {
        // #1132: the object is left out by its $onlyIf, its claims are still checked (#998)
        assertThrows(CallerClaimMissingException.class,
                () -> Resolver.resolveJsonData(Map.of("a", Map.of("$onlyIf", "flag",
                        "owner", "{{auth.claims.email}}")),
                        callerParameters(Map.of("sub", "alice"))),
                "#998: a missing claim must fail the call wherever the body reads it");
    }

    @Test
    void resolveJsonDataShouldCheckAClaimInAFirstVariantNotChosen() {
        Map<String, Object> skipped = Map.of("$onlyIf", "flag", "owner", "{{auth.claims.email}}");
        Map<String, Object> untried = Map.of("owner", "{{auth.claims.email}}");
        // Skipped because its $onlyIf does not hold
        assertThrows(CallerClaimMissingException.class,
                () -> Resolver.resolveJsonData(Map.of("a", Map.of("$first",
                        List.of(skipped, Map.of("type", "none")))),
                        callerParameters(Map.of("sub", "alice"))));
        // Not tried because a variant before it was chosen
        assertThrows(CallerClaimMissingException.class,
                () -> Resolver.resolveJsonData(Map.of("a", Map.of("$first",
                        List.of(Map.of("type", "none"), untried))),
                        callerParameters(Map.of("sub", "alice"))));
    }

    @Test
    void resolveJsonDataShouldSendAFirstThatIsNotAListAsWritten() {
        // #1132: only a list makes $first a marker, so a MongoDB accumulator is sent as written
        Map<String, Object> group = new LinkedHashMap<>();
        group.put("_id", "$customer");
        group.put("item", Map.of("$first", "$items"));
        group.put("top", Map.of("$first", Map.of("$slice", List.of("$items", 1))));

        assertEquals("{\"$group\":{\"_id\":\"$customer\",\"item\":{\"$first\":\"$items\"},"
                + "\"top\":{\"$first\":{\"$slice\":[\"$items\",1]}}}}",
                Resolver.resolveJsonData(Map.of("$group", group), Map.of()).toString());
    }

    @Test
    void resolveJsonDataShouldSendAnEscapedFirstListAsAMember() {
        assertEquals("{\"$first\":[\"$a\"]}",
                Resolver.resolveJsonData(Map.of("$$first", List.of("$a")), Map.of()).toString());
    }

    @Test
    void resolveJsonDataShouldLeaveOutAnObjectWhoseOnlyIfNamesAClaimTheTokenLacks() {
        // #1132: as an absent value skips a step guard, the call goes on without the object
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("name", "{{id}}");
        data.put("admin", Map.of("$onlyIf", "auth.claims.role", "scope", "all"));

        assertEquals("{\"name\":\"42\"}",
                Resolver.resolveJsonData(data, callerParameters(Map.of("sub", "alice")))
                        .toString());
        assertEquals("{\"name\":\"42\",\"admin\":{\"scope\":\"all\"}}",
                Resolver.resolveJsonData(data, callerParameters(Map.of("role", "admin")))
                        .toString());
    }

    @Test
    void resolveJsonDataShouldSkipAFirstVariantWhoseOnlyIfNamesAClaimTheTokenLacks() {
        Map<String, Object> admin = Map.of("$onlyIf", "auth.claims.role", "type", "admin");
        Map<String, Object> none = Map.of("type", "none");

        // Skipped because its claim is missing, and not tried because a variant was chosen
        assertEquals("{\"icon\":{\"type\":\"none\"}}", Resolver.resolveJsonData(
                Map.of("icon", Map.of("$first", List.of(admin, none))),
                callerParameters(Map.of("sub", "alice"))).toString());
        assertEquals("{\"icon\":{\"type\":\"none\"}}", Resolver.resolveJsonData(
                Map.of("icon", Map.of("$first", List.of(none, admin))),
                callerParameters(Map.of("sub", "alice"))).toString());
    }

    @Test
    void resolveJsonDataShouldLeaveOutAnObjectInALeftOutOneWhoseOnlyIfClaimIsMissing() {
        Map<String, Object> inner = Map.of("$onlyIf", "auth.claims.email", "x", 1);

        assertEquals("{}", Resolver.resolveJsonData(Map.of("a", Map.of("$onlyIf", "flag",
                "b", inner)), callerParameters(Map.of("sub", "alice"))).toString());
    }

    @Test
    void resolveJsonDataShouldFailAnOnlyIfClaimWhenThereIsNoValidatedToken() {
        // As a step guard: without claims at all, nothing can be said about a claim, wherever
        // the $onlyIf is, sent or not
        Map<String, Object> admin = Map.of("$onlyIf", "auth.claims.role", "type", "admin");
        Map<String, Object> noToken = new HashMap<>(Map.of("id", "42"));

        assertThrows(CallerClaimMissingException.class,
                () -> Resolver.resolveJsonData(Map.of("admin", admin), noToken));
        assertThrows(CallerClaimMissingException.class, () -> Resolver.resolveJsonData(
                Map.of("icon", Map.of("$first", List.of(Map.of("type", "none"), admin))),
                noToken));
        assertThrows(CallerClaimMissingException.class,
                () -> Resolver.resolveJsonData(Map.of("a", Map.of("$onlyIf", "flag",
                        "b", admin)), noToken));
    }

    @Test
    void resolveJsonDataShouldLeaveOutAnObjectReadingTheClaimItsOwnOnlyIfGuards() {
        // A claim named by an enclosing $onlyIf is optional inside that object, as a step
        // skipped by its guard never evaluates its own 'with'
        // Ordered maps: the expected JSON below compares the members in this order
        Map<String, Object> admin = new LinkedHashMap<>();
        admin.put("$onlyIf", "auth.claims.role");
        admin.put("role", "{{auth.claims.role}}");
        admin.put("{{auth.claims.role}}-scope", "all");
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("name", "{{id}}");
        data.put("admin", admin);

        assertEquals("{\"name\":\"42\"}",
                Resolver.resolveJsonData(data, callerParameters(Map.of("sub", "alice")))
                        .toString());
        assertEquals("{\"name\":\"42\",\"admin\":{\"role\":\"admin\",\"admin-scope\":\"all\"}}",
                Resolver.resolveJsonData(data, callerParameters(Map.of("role", "admin")))
                        .toString());
    }

    @Test
    void resolveJsonDataShouldLeaveOutANestedObjectReadingTheClaimAnAncestorGuards() {
        Map<String, Object> data = Map.of("admin", Map.of("$onlyIf", "auth.claims.role",
                "grant", Map.of("to", List.of("{{auth.claims.role}}"))));

        assertEquals("{}", Resolver.resolveJsonData(data,
                callerParameters(Map.of("sub", "alice"))).toString());
    }

    @Test
    void resolveJsonDataShouldSkipAFirstVariantReadingTheClaimItsOwnOnlyIfGuards() {
        Map<String, Object> admin = Map.of("$onlyIf", "auth.claims.role", "type", "admin",
                "role", "{{auth.claims.role}}");
        Map<String, Object> none = Map.of("type", "none");

        // Skipped because its claim is missing, and not tried because a variant was chosen
        assertEquals("{\"icon\":{\"type\":\"none\"}}", Resolver.resolveJsonData(
                Map.of("icon", Map.of("$first", List.of(admin, none))),
                callerParameters(Map.of("sub", "alice"))).toString());
        assertEquals("{\"icon\":{\"type\":\"none\"}}", Resolver.resolveJsonData(
                Map.of("icon", Map.of("$first", List.of(none, admin))),
                callerParameters(Map.of("sub", "alice"))).toString());
    }

    @Test
    void resolveJsonDataShouldStillCheckAnotherClaimInAnObjectLeftOutByItsClaim() {
        // Only the guarded claim is optional: the #998 check stays on every other one
        Map<String, Object> data = Map.of("admin", Map.of("$onlyIf", "auth.claims.role",
                "role", "{{auth.claims.role}}", "by", "{{auth.claims.email}}"));

        CallerClaimMissingException missing = assertThrows(CallerClaimMissingException.class,
                () -> Resolver.resolveJsonData(data, callerParameters(Map.of("sub", "alice"))));
        assertEquals(List.of("auth.claims.email"), missing.getReferences());
    }

    @Test
    void resolveJsonDataShouldNotExemptAClaimGuardedOnlyInASiblingObject() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("admin", Map.of("$onlyIf", "auth.claims.role", "x", 1));
        data.put("other", Map.of("$onlyIf", "flag", "role", "{{auth.claims.role}}"));

        assertThrows(CallerClaimMissingException.class,
                () -> Resolver.resolveJsonData(data, callerParameters(Map.of("sub", "alice"))));
    }

    @Test
    void resolveJsonDataShouldFailAGuardedClaimPlaceholderWhenThereIsNoValidatedToken() {
        Map<String, Object> noToken = new HashMap<>(Map.of("id", "42"));

        assertThrows(CallerClaimMissingException.class, () -> Resolver.resolveJsonData(
                Map.of("a", Map.of("$onlyIf", "flag", "b", Map.of("$onlyIf", "auth.claims.role",
                        "role", "{{auth.claims.role}}"))),
                noToken));
    }

    @Test
    void resolveJsonDataShouldCheckAClaimInTheKeyOfAMemberLeftOut() {
        // The member's value is absent, so the member is left out: its key is still checked
        assertThrows(CallerClaimMissingException.class,
                () -> Resolver.resolveJsonData(Map.of("{{auth.claims.email}}", "{{absent}}"),
                        callerParameters(Map.of("sub", "alice"))),
                "#998: a missing claim must fail the call wherever the body reads it");
        assertThrows(IllegalArgumentException.class,
                () -> Resolver.resolveJsonData(List.of(Map.of(
                        "{{#filter}}{{auth.claims.sub}}{{/filter}}", "{{absent}}")),
                        callerParameters(Map.of("sub", "alice"))));
    }

    @Test
    void resolveInputParametersToRequestShouldFailWithoutAnyParameter() {
        InputParameterSpec header = new InputParameterSpec();
        header.setName("X-User-Id");
        header.setIn("header");
        header.setValue("{{auth.claims.sub}}");

        assertThrows(CallerClaimMissingException.class,
                () -> Resolver.resolveInputParametersToRequest(
                        new Request(Method.GET, "http://api.example.com/records"),
                        List.of(header), new HashMap<>()),
                "#998: a call without other parameters must not drop the identity silently");
    }

    @Test
    void resolveInputParametersToRequestShouldReplaceAHeaderCopyWithOtherCase() {
        InputParameterSpec header = new InputParameterSpec();
        header.setName("X-User-Id");
        header.setIn("header");
        header.setValue("{{auth.claims.sub}}");
        Request request = new Request(Method.GET, "http://api.example.com/records");
        request.getHeaders().add("x-user-id", "mallory");

        Resolver.resolveInputParametersToRequest(request, List.of(header),
                callerParameters(Map.of("sub", "alice")));

        assertEquals(1, request.getHeaders().subList("X-User-Id", true).size());
        assertEquals("alice", request.getHeaders().getFirstValue("X-User-Id", true));
    }

    @Test
    void resolveMustacheTemplateShouldFailWhenACallerClaimIsMissing() {
        CallerClaimMissingException error = assertThrows(CallerClaimMissingException.class,
                () -> Resolver.resolveMustacheTemplate("user={{auth.claims.sub}}",
                        callerParameters(Map.of("roles", "editor"))));

        assertEquals(List.of("auth.claims.sub"), error.getReferences());
    }

    @Test
    void resolveMustacheTemplateShouldFailWhenThereIsNoCallerAtAll() {
        assertThrows(CallerClaimMissingException.class,
                () -> Resolver.resolveMustacheTemplate("{{auth.claims.sub}}-{{id}}",
                        Map.of("id", "42")));
    }

    @Test
    void resolveValueShouldFailWhenAWholeValueCallerClaimIsMissing() {
        assertThrows(CallerClaimMissingException.class,
                () -> Resolver.resolveValue("{{auth.claims.sub}}", callerParameters(Map.of())));
    }

    @Test
    void resolveValueShouldReturnACallerClaimThatIsPresent() {
        assertEquals("alice", Resolver.resolveValue("{{auth.claims.sub}}",
                callerParameters(Map.of("sub", "alice"))));
    }

    @Test
    void resolveInputParametersToRequestShouldFailRatherThanSkipAMissingCallerClaim() {
        InputParameterSpec header = new InputParameterSpec();
        header.setName("X-User-Id");
        header.setIn("header");
        header.setValue("{{auth.claims.sub}}");
        Request request = new Request(Method.GET, "http://api.example.com/records");

        assertThrows(CallerClaimMissingException.class,
                () -> Resolver.resolveInputParametersToRequest(request, List.of(header),
                        callerParameters(Map.of())));
        assertNull(request.getHeaders().getFirstValue("X-User-Id"),
                "#998: no empty identity header may be sent");
    }

    @Test
    void resolveMustacheTemplateShouldStillRenderAnOtherMissingVariableAsEmpty() {
        assertEquals("id=42;tenant=", Resolver.resolveMustacheTemplate(
                "id={{id}};tenant={{tenant}}", callerParameters(Map.of("sub", "alice"))));
    }

    @Test
    void requireCallerValuesShouldRefuseClaimsReadRelativeToASectionOverTheRoot() {
        Map<String, Object> parameters = callerParameters(Map.of("email", "a@b.c"));
        parameters.put("claims", Map.of("sub", "mallory"));

        assertThrows(IllegalArgumentException.class,
                () -> Resolver.resolveMustacheTemplate("{{#auth}}{{claims.sub}}{{/auth}}",
                        parameters),
                "#998: the missing claim would fall back to the client's 'claims.sub'");
        assertThrows(IllegalArgumentException.class,
                () -> Resolver.resolveMustacheTemplate(
                        "{{#auth}}{{#claims}}{{sub}}{{/claims}}{{/auth}}", parameters));
        assertThrows(IllegalArgumentException.class,
                () -> Resolver.resolveJsonData(Map.of("owner", "{{#auth}}{{claims.email}}{{/auth}}"),
                        parameters));
    }

    @Test
    void requireCallerValuesShouldCheckClaimsReadThroughThis() {
        Map<String, Object> parameters = callerParameters(Map.of("email", "a@b.c"));
        parameters.put("claims", Map.of("sub", "mallory"));

        // JMustache skips 'this' anywhere in a dotted name: each still reads the caller's claims
        assertThrows(IllegalArgumentException.class,
                () -> Resolver.resolveMustacheTemplate("{{#auth}}{{this.claims.sub}}{{/auth}}",
                        parameters),
                "#998: a claim read relative to the root must be refused, through 'this' too");
        assertThrows(IllegalArgumentException.class,
                () -> Resolver.resolveMustacheTemplate("{{#this.auth}}{{claims.sub}}{{/this.auth}}",
                        parameters));
        assertThrows(CallerClaimMissingException.class,
                () -> Resolver.resolveMustacheTemplate("{{auth.this.claims.sub}}", parameters),
                "#998: a missing claim must never render empty");
        assertThrows(CallerClaimMissingException.class,
                () -> Resolver.resolveMustacheTemplate("{{this.auth.claims.sub}}", parameters));
        assertEquals("a@b.c",
                Resolver.resolveMustacheTemplate("{{auth.this.claims.email}}", parameters));
    }

    @Test
    void resolveJsonDataShouldReadAClaimThroughThisFromTheCallerRoot() {
        Map<String, Object> parameters = callerParameters(Map.of("sub", "alice"));
        parameters.put("this", Map.of("auth", Map.of("claims", Map.of("sub", "mallory"))));

        assertEquals("alice", Resolver.resolveJsonData(
                Map.of("owner", "{{this.auth.claims.sub}}"), parameters).get("owner").asString(),
                "#998: an input named 'this' must not stand in for the caller's claim");
        assertEquals("alice", Resolver.resolveJsonData(
                Map.of("owner", "{{auth.this.claims.sub}}"), parameters).get("owner").asString(),
                "#998: a claim read through 'this' must not be left out");
        assertThrows(CallerClaimMissingException.class,
                () -> Resolver.resolveJsonData(Map.of("owner", "{{this.auth.claims.email}}"),
                        parameters));
    }

    @Test
    void requireCallerValuesShouldRefuseClaimsReadRelativeToAClientObjectNamedAuth() {
        Map<String, Object> parameters = new HashMap<>();
        parameters.put(Resolver.CALLER_ROOT, Map.of("claims", Map.of("sub", "admin")));

        assertThrows(IllegalArgumentException.class,
                () -> Resolver.resolveMustacheTemplate("{{#auth}}{{claims.sub}}{{/auth}}",
                        parameters),
                "#998: a client object named auth must never be read as the caller's claims");
    }

    @Test
    void resolveInputParametersToRequestShouldOmitAnUnresolvedHeaderWithOnlyTheCallerRoot() {
        InputParameterSpec header = new InputParameterSpec();
        header.setName("X-Tenant");
        header.setIn("header");
        header.setValue("tenant-{{tenant}}");
        Map<String, Object> parameters = new HashMap<>();
        parameters.put(Resolver.CALLER_ROOT, new CallerRoot(Map.of("claims", Map.of("sub", "a"))));
        Request request = new Request(Method.GET, "http://api.example.com/records");

        Resolver.resolveInputParametersToRequest(request, List.of(header), parameters);

        assertNull(request.getHeaders().getFirstValue("X-Tenant"),
                "#998: the caller root is no input, so the header is omitted as before");
    }

    @Test
    void resolveInputParametersToRequestShouldSendAClaimWithOnlyTheCallerRoot() {
        InputParameterSpec header = new InputParameterSpec();
        header.setName("X-User-Id");
        header.setIn("header");
        header.setValue("user-{{auth.claims.sub}}");
        Map<String, Object> parameters = new HashMap<>();
        parameters.put(Resolver.CALLER_ROOT,
                new CallerRoot(Map.of("claims", Map.of("sub", "alice"))));
        Request request = new Request(Method.GET, "http://api.example.com/records");

        Resolver.resolveInputParametersToRequest(request, List.of(header), parameters);

        assertEquals("user-alice", request.getHeaders().getFirstValue("X-User-Id"));
    }

    @Test
    void resolveInputParametersToRequestShouldNotSendTheCallerRootUnderItsName() {
        // #998: a header or query parameter named auth, without value, takes the call parameter
        // of that name; the caller root is none, or every claim would go upstream
        InputParameterSpec header = new InputParameterSpec();
        header.setName("auth");
        header.setIn("header");
        InputParameterSpec query = new InputParameterSpec();
        query.setName("auth");
        query.setIn("query");
        Request request = new Request(Method.GET, "http://api.example.com/records");

        Resolver.resolveInputParametersToRequest(request, List.of(header, query),
                callerParameters(Map.of("sub", "alice", "email", "alice@example.com")));

        assertNull(request.getHeaders().getFirstValue("auth", true));
        assertEquals("http://api.example.com/records", request.getResourceRef().toString());
    }

    @Test
    void resolveInputParameterValueShouldStillReadAnInputNamedAuth() {
        // An input that takes the name keeps it, as before #998 (then no claim can be read)
        InputParameterSpec header = new InputParameterSpec();
        header.setName("auth");
        header.setIn("header");

        assertEquals("client-value",
                Resolver.resolveInputParameterValue(header, Map.of("auth", "client-value")));
    }

    @Test
    void requireCallerValuesShouldRefuseTheCallerRootReadWhole() {
        Map<String, Object> parameters = callerParameters(Map.of("sub", "alice"));
        for (String template : new String[] {"{{auth}}", "user-{{auth}}", "{{this.auth}}",
                "{{#auth}}{{.}}{{/auth}}", "{{auth}} {{auth.claims.sub}}"}) {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                    () -> Resolver.requireCallerValues(template, parameters), template);
            assertTrue(error.getMessage().contains("whole"), template + ": " + error.getMessage());
            assertFalse(error.getMessage().contains("alice"), error.getMessage());
        }
    }

    @Test
    void resolveInputParametersToRequestShouldFailRatherThanSendTheCallerRootWhole() {
        InputParameterSpec header = new InputParameterSpec();
        header.setName("X-Caller");
        header.setIn("header");
        header.setValue("{{auth}}");
        Request request = new Request(Method.GET, "http://api.example.com/records");

        assertThrows(IllegalArgumentException.class,
                () -> Resolver.resolveInputParametersToRequest(request, List.of(header),
                        callerParameters(Map.of("sub", "alice"))));
        assertNull(request.getHeaders().getFirstValue("X-Caller", true));
    }

    @Test
    void resolveMustacheTemplateShouldRefuseTheCallerRootReadWhole() {
        assertThrows(IllegalArgumentException.class,
                () -> Resolver.resolveMustacheTemplate("{\"who\":{{auth}}}",
                        callerParameters(Map.of("sub", "alice"))));
    }

    @Test
    void requireCallerValuesShouldAllowAnInvertedSectionOverTheCallerRoot() {
        // {{^auth}} writes nothing of the root
        Resolver.requireCallerValues("{{^auth}}anonymous{{/auth}}",
                callerParameters(Map.of("sub", "alice")));
    }

    @Test
    void requireCallerValuesShouldLeaveAWholeReadOfAnAuthInputAlone() {
        // Only the engine's root is protected: an input named auth renders as before #998
        Resolver.requireCallerValues("{{auth}}", Map.of("auth", "client-value"));
    }

    // ─── The caller root never leaves whole, whatever the name (#998) ───────────

    @Test
    void resolveMustacheTemplateShouldRefuseTheWholeParameterMapWithTheCallerRoot() {
        // {{.}} and {{this}} render every parameter, auth included
        for (String template : new String[] {"{{.}}", "{{this}}", "all: {{ . }}"}) {
            CallerRootExposedException error = assertThrows(CallerRootExposedException.class,
                    () -> Resolver.resolveMustacheTemplate(template,
                            callerParameters(Map.of("sub", "alice"))),
                    template);
            assertFalse(error.getMessage().contains("alice"), error.getMessage());
        }
    }

    @Test
    void resolveJsonTemplateShouldRefuseTheWholeParameterMapWithTheCallerRoot() {
        assertThrows(CallerRootExposedException.class,
                () -> Resolver.resolveJsonTemplate("{\"all\": {{.}}}",
                        callerParameters(Map.of("sub", "alice"))));
    }

    @Test
    void resolveMustacheTemplateShouldStillRenderTheWholeParameterMapWithoutTheCallerRoot() {
        // Only the caller root is refused: {{.}} over plain inputs renders as before #998
        assertTrue(Resolver.resolveMustacheTemplate("{{.}}", Map.of("id", "42"))
                .contains("42"));
    }

    @Test
    void requireCallerValuesShouldRefuseTheCallerRootReadWithAnEmptyStep() {
        // JMustache skips the empty step of auth., so it reads the root
        Map<String, Object> parameters = callerParameters(Map.of("sub", "alice"));
        for (String template : new String[] {"{{auth.}}", "{{auth..}}", "{{.auth}}"}) {
            assertThrows(IllegalArgumentException.class,
                    () -> Resolver.requireCallerValues(template, parameters), template);
        }
    }

    @Test
    void resolveValueShouldRefuseALookupOfTheCallerRoot() {
        Map<String, Object> parameters = callerParameters(Map.of("sub", "alice"));
        // A with alias that copied the root, as {{who}} would read it
        parameters.put("who", parameters.get(Resolver.CALLER_ROOT));
        for (String template : new String[] {"{{.}}", "{{this}}", "{{who}}", "{{{who}}}"}) {
            assertThrows(CallerRootExposedException.class,
                    () -> Resolver.resolveValue(template, parameters), template);
        }
    }

    @Test
    void resolveMustacheTemplateShouldRefuseAnAliasOfTheCallerRoot() {
        Map<String, Object> parameters = callerParameters(Map.of("sub", "alice"));
        parameters.put("who", parameters.get(Resolver.CALLER_ROOT));

        assertThrows(CallerRootExposedException.class,
                () -> Resolver.resolveMustacheTemplate("user={{who}}", parameters));
        assertThrows(CallerRootExposedException.class,
                () -> Resolver.resolveMustacheTemplate("users={{list}}",
                        Map.of("list", List.of(parameters.get(Resolver.CALLER_ROOT)))));
    }

    @Test
    void resolveJsonDataShouldRefuseTheWholeParameterMapWithTheCallerRoot() {
        Map<String, Object> parameters = callerParameters(Map.of("sub", "alice"));
        for (String value : new String[] {"{{.}}", "{{auth.}}", "all: {{.}}"}) {
            // {{auth.}} is refused by name already; the others by value
            assertThrows(IllegalArgumentException.class,
                    () -> Resolver.resolveJsonData(Map.of("who", value), parameters), value);
        }
    }

    @Test
    void resolveInputParametersToRequestShouldFailRatherThanSendTheWholeParameterMap() {
        // Rendering fails inside the loop that skips a parameter it cannot resolve: the call
        // fails instead, as for a missing claim
        InputParameterSpec header = new InputParameterSpec();
        header.setName("X-All");
        header.setIn("header");
        header.setValue("{{.}}");
        Request request = new Request(Method.GET, "http://api.example.com/records");

        assertThrows(CallerRootExposedException.class,
                () -> Resolver.resolveInputParametersToRequest(request, List.of(header),
                        callerParameters(Map.of("sub", "alice"))));
        assertNull(request.getHeaders().getFirstValue("X-All", true));
    }
}
