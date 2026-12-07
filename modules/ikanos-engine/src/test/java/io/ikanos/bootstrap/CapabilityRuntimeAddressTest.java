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
package io.ikanos.bootstrap;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/** {@code ikanos serve --address} takes the place of {@code IKANOS_EXPOSE_ADDRESS}. */
class CapabilityRuntimeAddressTest {

    @Test
    void environmentShouldGiveTheAddressOptionAsTheExposeAddress() {
        assertEquals("0.0.0.0",
                CapabilityRuntime.environment("0.0.0.0").apply("IKANOS_EXPOSE_ADDRESS"));
    }

    @Test
    void environmentShouldLeaveTheOtherVariablesToTheProcess() {
        assertEquals(System.getenv("PATH"), CapabilityRuntime.environment("0.0.0.0").apply("PATH"));
    }

    @Test
    void environmentShouldBeTheProcessOneWithoutTheAddressOption() {
        assertEquals(System.getenv("IKANOS_EXPOSE_ADDRESS"),
                CapabilityRuntime.environment(null).apply("IKANOS_EXPOSE_ADDRESS"));
    }

    @Test
    void environmentShouldIgnoreABlankAddressOption() {
        assertEquals(System.getenv("IKANOS_EXPOSE_ADDRESS"),
                CapabilityRuntime.environment(" ").apply("IKANOS_EXPOSE_ADDRESS"));
    }
}
