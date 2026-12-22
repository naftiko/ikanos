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
package io.ikanos.engine.consumes.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class UpstreamRelayTest {

    @Test
    void dataOfShouldKeepTheJsonOfSmallData() {
        JsonNode data = UpstreamRelay.dataOf(Map.of("step", "fetch", "count", 3));

        assertEquals("fetch", data.path("step").asString());
        assertEquals(3, data.path("count").asInt());
    }

    @Test
    void dataOfShouldCutDataLongerThanTheRelayLimitToAString() {
        JsonNode data = UpstreamRelay.dataOf(
                Map.of("text", "x".repeat(UpstreamRelay.RELAY_MAX_CHARS * 2)));

        assertTrue(data.isString(), data.getNodeType().toString());
        assertEquals(UpstreamRelay.RELAY_MAX_CHARS + 3, data.asString().length());
        assertTrue(data.asString().startsWith("{\"text\":\"xxx"), data.asString().substring(0, 20));
        assertTrue(data.asString().endsWith("..."));
    }
}
