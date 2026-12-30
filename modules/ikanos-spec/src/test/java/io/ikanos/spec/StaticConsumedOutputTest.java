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
package io.ikanos.spec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import io.ikanos.spec.util.IkanosMappers;

/**
 * A consumed output's {@code value} is a JSONPath only with its prefix; anything else is static,
 * and an operation whose outputs are all static is mocked (#1543).
 */
class StaticConsumedOutputTest {

    @ParameterizedTest
    @ValueSource(strings = {"$", "$.id", "$['order lines']", " $.results[*].name ", "$..id"})
    void isJsonPathShouldAcceptThePrefix(String value) {
        assertTrue(OutputParameterSpec.isJsonPath(value));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Northern Star", "{{imo}}", "$9.99", "${{amount}}", "", "id"})
    void isJsonPathShouldRejectAnyOtherString(String value) {
        assertFalse(OutputParameterSpec.isJsonPath(value));
    }

    @Test
    void deserializationShouldReadANamedPrefixedValueAsAMapping() throws Exception {
        OutputParameterSpec spec = read("{ name: id, type: string, value: \"$.id\" }");

        assertEquals("$.id", spec.getMapping());
        assertNull(spec.getValueNode());
    }

    @Test
    void deserializationShouldReadAnyOtherNamedStringAsStatic() throws Exception {
        OutputParameterSpec spec = read("{ name: price, type: string, value: \"$9.99\" }");

        assertNull(spec.getMapping(), "beta11 read any '$' string as a JSONPath");
        assertEquals("$9.99", spec.getValue());
        assertTrue(spec.isStatic());
    }

    @Test
    void deserializationShouldReadANamedNumberAsStatic() throws Exception {
        OutputParameterSpec spec = read("{ name: tonnage, type: number, value: 51200 }");

        assertTrue(spec.getValueNode().isNumber());
        assertTrue(spec.isStatic());
    }

    @Test
    void isMockedShouldHoldWhenEveryOutputIsStatic() throws Exception {
        assertTrue(operation("""
                name: { type: string, value: "Northern Star" }
                tonnage: { type: number, value: 51200 }
                """).isMocked());
    }

    @Test
    void isMockedShouldNotHoldWithAJsonPathOutput() throws Exception {
        assertFalse(operation("""
                id: { type: string, value: "$.id" }
                source: { type: string, value: "ledger" }
                """).isMocked(), "a mixed operation is called");
    }

    @Test
    void isMockedShouldNotHoldWithoutOutputs() {
        assertFalse(new OperationSpec().isMocked(), "an operation with no outputs is called");
    }

    private static OutputParameterSpec read(String yaml) throws Exception {
        return IkanosMappers.yaml().readValue(yaml, OutputParameterSpec.class);
    }

    private static OperationSpec operation(String outputs) throws Exception {
        return IkanosMappers.yaml().readValue("outputParameters:\n" + outputs.indent(2),
                OperationSpec.class);
    }
}
