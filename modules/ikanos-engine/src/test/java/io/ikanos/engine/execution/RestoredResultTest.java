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
package io.ikanos.engine.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.NullNode;

class RestoredResultTest {

    @Test
    void responseOfShouldRestoreAJsonNullBodyWhenTheResponseHadOne() {
        // A step projection whose selection kept nothing answers null (#1463): a restart too
        JsonPayloadCodec codec = new JsonPayloadCodec();
        JsonNode journaled = (JsonNode) codec.decode(codec.encode(RestoredResult.journal(
                NullNode.instance, new RestoredResult(200, "application/json",
                        NullNode.instance))));

        RestoredResult restored = RestoredResult.responseOf(journaled);

        assertTrue(restored.hasBody());
        assertEquals("null", restored.text());
    }

    @Test
    void restoredResultShouldHaveNoBodyWhenANullBodyHasNoMediaType() {
        assertFalse(new RestoredResult(NullNode.instance).hasBody());
    }
}
