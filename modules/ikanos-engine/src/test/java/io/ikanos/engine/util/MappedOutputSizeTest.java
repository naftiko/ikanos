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

import org.junit.jupiter.api.Test;
import io.ikanos.spec.OutputParameterSpec;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.node.ObjectNode;

class MappedOutputSizeTest {

    private static ObjectNode valueOf(int characters) {
        ObjectNode value = IkanosMappers.json().createObjectNode();
        value.put("text", "x".repeat(characters));
        return value;
    }

    @Test
    void budgetShouldRefuseOneValuePlacedUnderManyTargetsPastTheBound() {
        ObjectNode value = valueOf(1_000);
        MappedOutputSize.Budget budget = MappedOutputSize.budget("test", 10_000, value);

        assertThrows(MappedOutputSize.TooLargeException.class, () -> {
            for (int i = 0; i < 100; i++) {
                budget.charge(value);
            }
        });
    }

    @Test
    void budgetShouldRefuseDistinctCopiesPastTheBound() {
        ObjectNode value = valueOf(1_000);
        MappedOutputSize.Budget budget = MappedOutputSize.budget("test", 10_000, value);

        assertThrows(MappedOutputSize.TooLargeException.class, () -> {
            for (int i = 0; i < 100; i++) {
                budget.charge(value.deepCopy());
            }
        });
    }

    @Test
    void budgetShouldAcceptALargeValueMappedOnce() {
        ObjectNode value = valueOf(20_000);
        MappedOutputSize.Budget budget = MappedOutputSize.budget("test", 10_000, value);

        assertDoesNotThrow(() -> budget.charge(value.deepCopy()));
    }

    @Test
    void budgetShouldAllowTwiceTheOutputsItReads() {
        ObjectNode first = valueOf(20_000);
        ObjectNode second = valueOf(20_000);
        MappedOutputSize.Budget budget = MappedOutputSize.budget("test", 10_000, first);
        budget.charge(first);
        budget.charge(first);

        budget.read(second);

        assertDoesNotThrow(() -> budget.charge(second));
        assertThrows(MappedOutputSize.TooLargeException.class, () -> {
            budget.charge(second);
            budget.charge(second);
        });
    }

    @Test
    void anOutputObjectWithoutPropertiesShouldChargeWhatItsMappingSelects() {
        // Selected whole by its mapping (#1104): placed like any other value, so charged too
        ObjectNode root = IkanosMappers.json().createObjectNode();
        root.set("ship", valueOf(1_000));
        OutputParameterSpec output = new OutputParameterSpec(null, "object", null, "$.ship");
        MappedOutputSize.Budget budget = MappedOutputSize.budget("test", 100);

        assertThrows(MappedOutputSize.TooLargeException.class,
            () -> Resolver.resolveOutputMappings(output, root, IkanosMappers.json(), null, true,
                budget));
    }
}
