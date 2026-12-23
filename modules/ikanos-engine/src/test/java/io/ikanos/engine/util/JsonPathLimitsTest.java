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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;
import io.ikanos.spec.exposes.control.JsonPathManagementSpec;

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
    void jsonPathFindShouldFailWhenADeepScanReadsPastTheNodeLimit() {
        JsonNode root = document(2_000);
        JsonPathLimitException error = assertThrows(JsonPathLimitException.class,
                () -> Converter.jsonPathFind(root, "$..id", true, null,
                        new JsonPathLimits(1_000, 100_000)));
        assertTrue(error.getMessage().contains("$..id"), error.getMessage());
    }

    @Test
    void jsonPathFindShouldFailWhenAFilterReadsPastTheNodeLimit() {
        JsonNode root = document(2_000);
        assertThrows(JsonPathLimitException.class,
                () -> Converter.jsonPathFind(root, "$.items[?(@.id > 1500)].id", true, null,
                        new JsonPathLimits(1_000, 100_000)));
    }

    @Test
    void jsonPathFindShouldFailWhenItReturnsPastTheResultLimit() {
        JsonNode root = document(200);
        assertThrows(JsonPathLimitException.class,
                () -> Converter.jsonPathFind(root, "$.items[*].id", true, null,
                        new JsonPathLimits(1_000_000, 100)));
    }

    @Test
    void jsonPathFindShouldReadADeepScanWhenItStaysWithinTheLimits() {
        JsonNode found = Converter.jsonPathFind(document(2_000), "$..id", true, null,
                JsonPathLimits.DEFAULT);
        assertEquals(2_000, found.size());
    }

    @Test
    void jsonPathFindShouldFailWhenAnUnboundedScanPassesTheDefaultLimits() {
        // About 1.2 million nodes: past the default node limit
        JsonNode root = document(300_000);
        assertThrows(JsonPathLimitException.class, () -> Converter.jsonPathFind(root, "$..*"));
    }

    @Test
    void jsonPathFindShouldReadADefinitePathWhenTheDocumentIsLarge() {
        JsonNode found = Converter.jsonPathFind(document(300_000), "$.items[299999].id");
        assertFalse(found.isMissingNode());
        assertEquals(299_999, found.asInt());
    }

    @Test
    void jsonPathFindShouldNotCountAsValuesWhenAFilterOnlyVisitsElements() {
        // 2,000 items visited, one returned: within a limit of 100 values
        JsonNode found = Converter.jsonPathFind(document(2_000), "$.items[?(@.id == 1999)].id",
                true, null, new JsonPathLimits(1_000_000, 100));
        assertEquals(1, found.size());
        assertEquals(1_999, found.get(0).asInt());
    }

    @Test
    void jsonPathFindShouldFailWhenTheValuesAFilterConvertsPassTheNodeLimit() {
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
    void jsonPathFindShouldReturnALargeSubtreeWhenItReadsItInOneStep() {
        // Two nodes read; the value returned has some 8,000: not charged to the node limit
        JsonNode found = Converter.jsonPathFind(document(2_000), "$.items", true, null,
                new JsonPathLimits(100, 100_000));
        assertEquals(2_000, found.size());
    }

    @Test
    void jsonPathFindShouldNotEvaluateAFunctionWithAPathArgumentWhenItFollowsAWildcard() {
        JsonNode found = Converter.jsonPathFind(document(2_000),
                "$.items[*].id.concat($.items[0].id)", true, null, JsonPathLimits.DEFAULT);
        assertTrue(found.isMissingNode());
    }

    @Test
    void jsonPathFindShouldFailWhenThePathArgumentsOfAFunctionPassTheNodeLimit() {
        // About 8,000 nodes per path argument: three of them pass a limit of 20,000
        JsonNode root = document(2_000);
        assertThrows(JsonPathLimitException.class,
                () -> Converter.jsonPathFind(root,
                        "$.items[0].id.concat($.items[1].id, $.items[2].id, $.items[3].id)",
                        true, null, new JsonPathLimits(20_000, 100_000)));
    }

    @Test
    void jsonPathFindShouldEvaluateAFunctionWithAPathArgumentWhenItStaysWithinTheLimits() {
        JsonNode found = Converter.jsonPathFind(document(3),
                "$.items[0].id.concat($.items[1].id)", true, null, JsonPathLimits.DEFAULT);
        assertFalse(found.isMissingNode(), found.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"$.items[0:60].id.concat($.items[0].id)",
        "$.items[*]concat($.items[0].id)", "$.items[?(@.id =~ /x'?/)].id.concat($.items[0].id)",
        "$.items[0,1,2].id.concat($.items[0].id)", "$.items[ ?(@.id > 1)].id.concat($.items[0].id)",
        "$.items[-60:].id.concat($.items[0].id)", "$..id.concat($.items[0].id)"})
    void jsonPathFindShouldNotEvaluateAFunctionWithAPathArgumentWhenAnyTokenBeforeIsIndefinite(
            String mapping) {
        assertTrue(Converter.FunctionArguments.of(mapping).perElement(), mapping);
        assertTrue(Converter.jsonPathFind(document(100), mapping, true, null,
                JsonPathLimits.DEFAULT).isMissingNode(), mapping);
    }

    @Test
    void jsonPathFindShouldNotEvaluateAFunctionWithAPathArgumentWhenTheBracketRetryIsIndefinite() {
        // "a b" does not compile as written: the retry reads ['a b'], and is checked the same way
        JsonNode found = Converter.jsonPathFind(spaced(100),
                "$.items[*].a b.concat($.items[0].id)", true, null, JsonPathLimits.DEFAULT);
        assertTrue(found.isMissingNode(), found.toString());
    }

    @Test
    void jsonPathFindShouldFailWhenThePathArgumentsOfTheBracketRetryPassTheNodeLimit() {
        // About 6,000 nodes per path argument: three of them pass a limit of 15,000
        JsonNode root = spaced(2_000);
        assertThrows(JsonPathLimitException.class,
                () -> Converter.jsonPathFind(root,
                        "$.items[0].a b.concat($.items[1].id,$.items[2].id,$.items[3].id)",
                        true, null, new JsonPathLimits(15_000, 100_000)));
    }

    @Test
    void jsonPathFindShouldEvaluateAFunctionOfTheBracketRetryWhenItStaysWithinTheLimits() {
        JsonNode found = Converter.jsonPathFind(spaced(3),
                "$.items[0].a b.concat($.items[1].id)", true, null, JsonPathLimits.DEFAULT);
        assertFalse(found.isMissingNode(), found.toString());
    }

    @Test
    void jsonPathFindShouldReadEachCallersPathArgumentWhenCallsRunConcurrently()
            throws Exception {
        // Jayway keeps the value of a path argument on its compiled path: shared, it leaks
        int threads = 8;
        java.util.concurrent.ExecutorService pool =
                java.util.concurrent.Executors.newFixedThreadPool(threads);
        try {
            java.util.List<java.util.concurrent.Future<Integer>> leaks = new java.util.ArrayList<>();
            for (int t = 0; t < threads; t++) {
                String own = "S" + t;
                ObjectNode root = JsonNodeFactory.instance.objectNode().put("a", "x").put("b", own);
                leaks.add(pool.submit(() -> {
                    int leaked = 0;
                    for (int i = 0; i < 5_000; i++) {
                        JsonNode found = Converter.jsonPathFind(root, "$.a.concat($.b)", true,
                                null, JsonPathLimits.DEFAULT);
                        if (!found.asString().endsWith(own)) {
                            leaked++;
                        }
                    }
                    return leaked;
                }));
            }
            int leaked = 0;
            for (java.util.concurrent.Future<Integer> leak : leaks) {
                leaked += leak.get();
            }
            assertEquals(0, leaked);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void jsonPathFindShouldFailWhenAFunctionResultNestsWithoutEnd() {
        assertThrows(JsonPathLimitException.class,
                () -> Converter.jsonPathFind(document(3), "$.items[0].tags.append($.items)",
                        true, null, JsonPathLimits.DEFAULT));
    }

    @Test
    void jsonPathFindShouldLeaveTheDocumentAsItWasWhenAMappingAppends() {
        // A double-quoted literal: Jayway reads a single-quoted one as no argument
        JsonNode root = document(1);
        JsonNode found = Converter.jsonPathFind(root, "$.items[0].tags.append(\"z\")", true,
                null, JsonPathLimits.DEFAULT);
        assertTrue(found.toString().contains("\"z\""), found.toString());
        assertEquals(2, root.path("items").path(0).path("tags").size(), root.toString());
    }

    private static JsonNode spaced(int count) {
        ObjectNode root = JsonNodeFactory.instance.objectNode();
        ArrayNode items = root.putArray("items");
        for (int i = 0; i < count; i++) {
            items.addObject().put("id", i).put("a b", "x" + i);
        }
        return root;
    }

    @Test
    void functionArgumentsShouldCountThePathArgumentsWhenThePathIsDefinite() {
        assertEquals(1, Converter.FunctionArguments.of("$.a.concat('x', $.b)")
                .pathArguments());
        assertEquals(2, Converter.FunctionArguments.of("$.a.concat($.b, $.c)")
                .pathArguments());
        assertFalse(Converter.FunctionArguments.of("$.a[*].length()").perElement());
    }

    @Test
    void ofShouldReadTheControlPortSettingsAndKeepTheDefaultsWithoutThem() {
        assertEquals(JsonPathLimits.DEFAULT, JsonPathLimits.of(null));
        JsonPathManagementSpec spec = new JsonPathManagementSpec();
        assertEquals(JsonPathLimits.DEFAULT, JsonPathLimits.of(spec));
        spec.setMaxNodes(500);
        spec.setMaxResults(5);
        assertEquals(new JsonPathLimits(500, 5), JsonPathLimits.of(spec));
    }

    @Test
    void ofShouldRefuseALimitThatIsNotPositive() {
        JsonPathManagementSpec spec = new JsonPathManagementSpec();
        spec.setMaxNodes(0);
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> JsonPathLimits.of(spec));
        assertTrue(error.getMessage().contains("management.jsonPath"), error.getMessage());
    }

    @Test
    void withinShouldLowerEachLimitToTheCapWhereTheCapIsLower() {
        JsonPathLimits limits = new JsonPathLimits(100_000, 10_000);
        assertEquals(limits, limits.within(JsonPathLimits.DEFAULT));
        assertEquals(new JsonPathLimits(50_000, 10_000),
                limits.within(new JsonPathLimits(50_000, 50_000)));
        assertEquals(new JsonPathLimits(100_000, 20),
                limits.within(new JsonPathLimits(5_000_000, 20)));
    }

    @Test
    void bindShouldApplyToEveryEvaluationOnTheThreadAndRestoreTheLimitsBefore() {
        JsonNode root = document(200);
        assertEquals(JsonPathLimits.DEFAULT, JsonPathLimits.current());
        try (JsonPathLimits.Scope outer = JsonPathLimits.bind(new JsonPathLimits(1_000_000,
                500))) {
            assertEquals(200, Converter.jsonPathFind(root, "$.items[*].id").size());
            try (JsonPathLimits.Scope inner = JsonPathLimits.bind(new JsonPathLimits(1_000_000,
                    100))) {
                assertThrows(JsonPathLimitException.class,
                        () -> Converter.jsonPathFind(root, "$.items[*].id"));
            }
            assertEquals(500, JsonPathLimits.current().maxResults());
        }
        assertEquals(JsonPathLimits.DEFAULT, JsonPathLimits.current());
    }
}
