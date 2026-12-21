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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * Every JSONPath evaluation reads a bounded number of nodes and returns a bounded number of
 * values (#1462).
 */
class JsonPathLimitsTest {

    /** {@code {"items": [{"id": 0, "tags": ["a", "b"]}, ...]}} with {@code count} items. */
    private static JsonNode document(int count) {
        ObjectNode root = JsonNodeFactory.instance.objectNode();
        ArrayNode items = root.putArray("items");
        for (int i = 0; i < count; i++) {
            ObjectNode item = items.addObject();
            item.put("id", i);
            item.putArray("tags").add("a").add("b");
        }
        return root;
    }

    @Test
    void jsonPathFindShouldStopADeepScanPastTheNodeLimit() {
        JsonNode root = document(2_000);
        JsonPathLimitException error = assertThrows(JsonPathLimitException.class,
                () -> Converter.jsonPathFind(root, "$..id", true, null,
                        new JsonPathLimits(1_000, 100_000)));
        assertTrue(error.getMessage().contains("$..id"), error.getMessage());
    }

    @Test
    void jsonPathFindShouldStopAFilterPastTheNodeLimit() {
        JsonNode root = document(2_000);
        assertThrows(JsonPathLimitException.class,
                () -> Converter.jsonPathFind(root, "$.items[?(@.id > 1500)].id", true, null,
                        new JsonPathLimits(1_000, 100_000)));
    }

    @Test
    void jsonPathFindShouldStopPastTheResultLimit() {
        JsonNode root = document(200);
        assertThrows(JsonPathLimitException.class,
                () -> Converter.jsonPathFind(root, "$.items[*].id", true, null,
                        new JsonPathLimits(1_000_000, 100)));
    }

    @Test
    void jsonPathFindShouldReadADeepScanWithinTheLimits() {
        JsonNode found = Converter.jsonPathFind(document(2_000), "$..id", true, null,
                JsonPathLimits.DEFAULT);
        assertEquals(2_000, found.size());
    }

    @Test
    void jsonPathFindShouldApplyTheDefaultLimitsToAnUnboundedScan() {
        // About 1.2 million nodes: past the default node limit
        JsonNode root = document(300_000);
        assertThrows(JsonPathLimitException.class, () -> Converter.jsonPathFind(root, "$..*"));
    }

    @Test
    void jsonPathFindShouldReadADefinitePathOfALargeDocument() {
        JsonNode found = Converter.jsonPathFind(document(300_000), "$.items[299999].id");
        assertFalse(found.isMissingNode());
        assertEquals(299_999, found.asInt());
    }

    @Test
    void jsonPathFindShouldNotCountTheElementsAFilterVisitsAsValues() {
        // 2,000 items visited, one returned: within a limit of 100 values
        JsonNode found = Converter.jsonPathFind(document(2_000), "$.items[?(@.id == 1999)].id",
                true, null, new JsonPathLimits(1_000_000, 100));
        assertEquals(1, found.size());
        assertEquals(1_999, found.get(0).asInt());
    }

    @Test
    void jsonPathFindShouldChargeTheValuesAFilterConvertsToTheNodeLimit() {
        // $.b is converted once per element of $.a: 2,000 x 2,000 nodes, far past the limit
        ObjectNode root = JsonNodeFactory.instance.objectNode();
        ArrayNode a = root.putArray("a");
        ArrayNode b = root.putArray("b");
        for (int i = 0; i < 2_000; i++) {
            a.addObject().put("id", i);
            b.add(-i - 1);
        }
        assertThrows(JsonPathLimitException.class,
                () -> Converter.jsonPathFind(root, "$.a[?(@.id in $.b)]", true, null,
                        new JsonPathLimits(100_000, 100_000)));
    }

    @Test
    void jsonPathFindShouldReturnALargeSubtreeItReadsInOneStep() {
        // Two nodes read; the value returned has some 8,000: not charged to the node limit
        JsonNode found = Converter.jsonPathFind(document(2_000), "$.items", true, null,
                new JsonPathLimits(100, 100_000));
        assertEquals(2_000, found.size());
    }

    @Test
    void jsonPathFindShouldNotEvaluateAFunctionWithAPathArgumentAfterAWildcard() {
        JsonNode found = Converter.jsonPathFind(document(2_000),
                "$.items[*].id.concat($.items[0].id)", true, null, JsonPathLimits.DEFAULT);
        assertTrue(found.isMissingNode());
    }

    @Test
    void jsonPathFindShouldChargeTheDocumentForEachPathArgumentOfAFunction() {
        // About 8,000 nodes per path argument: three of them pass a limit of 20,000
        JsonNode root = document(2_000);
        assertThrows(JsonPathLimitException.class,
                () -> Converter.jsonPathFind(root,
                        "$.items[0].id.concat($.items[1].id, $.items[2].id, $.items[3].id)",
                        true, null, new JsonPathLimits(20_000, 100_000)));
    }

    @Test
    void jsonPathFindShouldEvaluateAFunctionWithAPathArgumentWithinTheLimits() {
        JsonNode found = Converter.jsonPathFind(document(3),
                "$.items[0].id.concat($.items[1].id)", true, null, JsonPathLimits.DEFAULT);
        assertFalse(found.isMissingNode(), found.toString());
    }

    @Test
    void functionArgumentsShouldIgnorePathsInQuotedStrings() {
        assertEquals(0, Converter.FunctionArguments.of("$.a.concat('$.b', \"@.c\")")
                .pathArguments());
        assertEquals(1, Converter.FunctionArguments.of("$.a.concat('x', $.b)")
                .pathArguments());
        assertFalse(Converter.FunctionArguments.of("$.a[*].length()").perElement());
    }
}
