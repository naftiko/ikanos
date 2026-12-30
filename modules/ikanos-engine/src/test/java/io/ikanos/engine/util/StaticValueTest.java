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

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.ikanos.spec.OutputParameterSpec;
import io.ikanos.spec.util.IkanosMappers;

/**
 * Typed static values (#1541): a static {@code value} is any JSON, keeps its type, resolves
 * Mustache in its strings, and is read as the output's declared type.
 */
class StaticValueTest {

    private static final ObjectMapper JSON = IkanosMappers.json();

    private static OutputParameterSpec output(String type, String valueJson) throws Exception {
        OutputParameterSpec spec = new OutputParameterSpec();
        spec.setName("out");
        spec.setType(type);
        spec.setValueNode(JSON.readTree(valueJson));
        return spec;
    }

    @Test
    void staticValueShouldKeepANumber() throws Exception {
        JsonNode answer = Resolver.staticValue(output("number", "51200"), JSON, Map.of());

        assertTrue(answer.isNumber(), "a number value answers a number, never its text");
        assertEquals(51200, answer.asInt());
    }

    @Test
    void staticValueShouldKeepABoolean() throws Exception {
        JsonNode answer = Resolver.staticValue(output("boolean", "true"), JSON, Map.of());

        assertTrue(answer.isBoolean());
        assertTrue(answer.asBoolean());
    }

    @Test
    void staticValueShouldReadAStringOnANumberOutputAsANumber() throws Exception {
        JsonNode answer = Resolver.staticValue(output("number", "\"42\""), JSON, Map.of());

        assertTrue(answer.isNumber(), "beta11 answered \"42\"; a number output now answers 42");
        assertEquals(42, answer.asInt());
    }

    @Test
    void staticValueShouldReadAStringOnABooleanOutputAsABoolean() throws Exception {
        JsonNode answer = Resolver.staticValue(output("boolean", "\"false\""), JSON, Map.of());

        assertTrue(answer.isBoolean());
        assertEquals(false, answer.asBoolean());
    }

    @Test
    void staticValueShouldAnswerNullWhenAStringDoesNotConvertToItsType() throws Exception {
        JsonNode answer = Resolver.staticValue(output("number", "\"many\""), JSON, Map.of());

        assertTrue(answer.isNull(), "as a mapped value that does not convert");
    }

    @Test
    void staticValueShouldKeepEveryItemOfAnArray() throws Exception {
        JsonNode answer = Resolver.staticValue(output("array",
                "[{\"name\":\"Ana Silva\"},{\"name\":\"Joe Park\"},{\"name\":\"Li Wei\"}]"), JSON,
                Map.of());

        assertEquals(3, answer.size(), "beta11 kept at most one item");
        assertEquals("Joe Park", answer.get(1).path("name").asString());
    }

    @Test
    void staticValueShouldKeepAnObjectWhole() throws Exception {
        JsonNode answer = Resolver.staticValue(output("object",
                "{\"status\":\"active\",\"crew\":12,\"flags\":{\"eu\":true}}"), JSON, Map.of());

        assertEquals("active", answer.path("status").asString());
        assertEquals(12, answer.path("crew").asInt());
        assertTrue(answer.path("flags").path("eu").isBoolean());
    }

    @Test
    void staticValueShouldGiveAWholeTagTheTypeOfItsInput() throws Exception {
        JsonNode answer = Resolver.staticValue(output(null, "\"{{count}}\""), JSON,
                Map.of("count", 7));

        assertTrue(answer.isNumber(), "a string that is exactly one tag takes the input's type");
        assertEquals(7, answer.asInt());
    }

    @Test
    void staticValueShouldGiveAWholeTagAListInput() throws Exception {
        JsonNode answer = Resolver.staticValue(output("array", "\"{{ids}}\""), JSON,
                Map.of("ids", List.of("A", "B")));

        assertEquals(JSON.readTree("[\"A\",\"B\"]"), answer);
    }

    @Test
    void staticValueShouldRenderATagInsideALongerStringAsText() throws Exception {
        JsonNode answer = Resolver.staticValue(output("string", "\"V-{{imo}}\""), JSON,
                Map.of("imo", 9321483));

        assertEquals("V-9321483", answer.asString());
    }

    @Test
    void staticValueShouldResolveMustacheInEveryStringLeaf() throws Exception {
        JsonNode answer = Resolver.staticValue(output("object",
                "{\"imo\":\"{{imo_number}}\",\"legs\":[{\"label\":\"to {{port}}\"}]}"), JSON,
                Map.of("imo_number", "9321483", "port", "NLRTM"));

        assertEquals("9321483", answer.path("imo").asString());
        assertEquals("to NLRTM", answer.path("legs").get(0).path("label").asString());
    }

    @Test
    void staticValueShouldRenderAWholeTagWithAnAbsentInputAsText() throws Exception {
        JsonNode answer = Resolver.staticValue(output("string", "\"{{imo}}\""), JSON,
                Map.of("other", "x"));

        assertEquals("", answer.asString(), "as before typed values: an absent input renders"
                + " as empty text");
    }

    @Test
    void staticValueShouldReadANumberOnAStringOutputAsText() throws Exception {
        JsonNode answer = Resolver.staticValue(output("string", "42"), JSON, Map.of());

        assertEquals("42", answer.asString());
        assertTrue(answer.isString());
    }

    @Test
    void buildMockDataShouldBuildTypedOutputs() throws Exception {
        JsonNode mock = Resolver.buildMockData(List.of(named("tonnage", "number", "51200"),
                named("active", "boolean", "true"), named("crew", "array", "[1,2]")), JSON,
                Map.of());

        assertEquals(JSON.readTree("{\"tonnage\":51200,\"active\":true,\"crew\":[1,2]}"), mock);
    }

    @Test
    void buildMockDataShouldKeepTheKeyOfAValueThatDoesNotConvert() throws Exception {
        JsonNode mock = Resolver.buildMockData(List.of(named("tonnage", "number", "\"many\""),
                named("name", "string", "\"Northern Star\"")), JSON, Map.of());

        assertTrue(mock.has("tonnage"), "the key stays, as in call mode and a live projection");
        assertTrue(mock.get("tonnage").isNull());
        assertEquals("Northern Star", mock.get("name").asString());
    }

    @Test
    void buildMockValueShouldKeepAnArrayItemWhoseValueDoesNotConvert() throws Exception {
        OutputParameterSpec list = new OutputParameterSpec();
        list.setName("tonnages");
        list.setType("array");
        list.setItems(output("number", "\"many\""));

        assertEquals(JSON.readTree("[null]"), Resolver.buildMockValue(list, JSON, Map.of()));
    }

    private static OutputParameterSpec named(String name, String type, String valueJson)
            throws Exception {
        OutputParameterSpec spec = output(type, valueJson);
        spec.setName(name);
        return spec;
    }
}
