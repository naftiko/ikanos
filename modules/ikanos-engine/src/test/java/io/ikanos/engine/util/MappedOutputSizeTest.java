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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import org.junit.jupiter.api.Test;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.node.ObjectNode;

class MappedOutputSizeTest {

    private static ObjectNode valueOf(int characters) {
        ObjectNode value = IkanosMappers.json().createObjectNode();
        value.put("text", "x".repeat(characters));
        return value;
    }

    @Test
    void requireShouldRefuseOneValuePlacedUnderManyTargetsPastTheBound() {
        ObjectNode value = valueOf(1_000);
        ObjectNode result = IkanosMappers.json().createObjectNode();
        for (int i = 0; i < 100; i++) {
            result.set("t" + i, value);
        }

        assertThrows(IOException.class, () -> MappedOutputSize.require(result, "test", 10_000));
    }

    @Test
    void requireShouldAcceptALargeValueMappedOnce() {
        ObjectNode result = IkanosMappers.json().createObjectNode();
        result.set("all", valueOf(20_000));

        assertDoesNotThrow(() -> MappedOutputSize.require(result, "test", 10_000));
    }
}
