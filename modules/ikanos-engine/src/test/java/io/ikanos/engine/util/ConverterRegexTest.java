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
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * A filter's {@code =~} runs on re2j, in linear time, in every JSONPath the engine reads
 * (#1462).
 */
class ConverterRegexTest {

    @Test
    void jsonPathFindShouldAnswerACatastrophicPatternOnALongValueInLinearTime() {
        ObjectNode root = JsonNodeFactory.instance.objectNode();
        ArrayNode items = root.putArray("items");
        // On java.util.regex, (a+)+$ backtracks over 'aaa…!' for longer than any test runs
        items.addObject().put("id", 1).put("name", "a".repeat(50_000) + "!");
        items.addObject().put("id", 2).put("name", "aaaa");
        JsonNode found = assertTimeoutPreemptively(Duration.ofSeconds(10),
                () -> Converter.jsonPathFind(root, "$.items[?(@.name =~ /(a+)+$/)].id"));
        assertTrue(found.isArray(), found::toString);
        assertEquals(1, found.size(), found::toString);
        assertEquals(2, found.get(0).asInt());
    }

    @Test
    void jsonPathFindShouldFailAsALimitWhenAValueIsTooLongForThePattern() {
        ObjectNode root = JsonNodeFactory.instance.objectNode();
        root.putArray("items").addObject().put("name", "a".repeat(30_000));
        JsonPathLimitException error = assertThrows(JsonPathLimitException.class,
                () -> Converter.jsonPathFind(root, "$.items[?(@.name =~ /(?:a?){200}/)].name"));
        assertTrue(error.getMessage().contains("(?:a?){200}"), error.getMessage());
    }

    @Test
    void jsonPathFindShouldFailAsALimitWhenTheMatchesOfOneEvaluationTakeTooLong() {
        ObjectNode root = JsonNodeFactory.instance.objectNode();
        ArrayNode items = root.putArray("items");
        // Each match is within its own limit; together they are not
        for (int i = 0; i < 30; i++) {
            items.addObject().put("name", "a".repeat(3_000));
        }
        JsonPathLimitException error = assertTimeoutPreemptively(Duration.ofSeconds(60),
                () -> assertThrows(JsonPathLimitException.class, () -> Converter.jsonPathFind(
                        root, "$.items[?(@.name =~ /(?:a?){200}/)].name")));
        assertTrue(error.getMessage().contains("budget of 20000000"), error.getMessage());
    }

    @Test
    void jsonPathFindShouldResolveNothingForAPatternRe2jDoesNotCompile() {
        ObjectNode root = JsonNodeFactory.instance.objectNode();
        root.putArray("items").addObject().put("name", "aa");
        assertTrue(Converter.jsonPathFind(root, "$.items[?(@.name =~ /(a)\\1/)].name")
                .isMissingNode());
    }
}
