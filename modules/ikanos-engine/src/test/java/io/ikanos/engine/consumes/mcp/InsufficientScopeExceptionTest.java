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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The journal record of an {@code insufficient_scope} refusal (#1220).
 */
class InsufficientScopeExceptionTest {

    @Test
    void aRecordShouldRebuildTheNamespaceAndTheScopes() {
        InsufficientScopeException original =
                new InsufficientScopeException("billing", List.of("crm.read", "crm.admin"));

        InsufficientScopeException rebuilt =
                InsufficientScopeException.fromRecord(original.toRecord());

        assertEquals("billing", rebuilt.getNamespace());
        assertEquals(List.of("crm.read", "crm.admin"), rebuilt.getScopes());
        assertEquals(original.getMessage(), rebuilt.getMessage());
    }

    @Test
    void aRecordWithoutScopesShouldRoundTrip() {
        InsufficientScopeException rebuilt = InsufficientScopeException
                .fromRecord(new InsufficientScopeException("billing", List.of()).toRecord());

        assertEquals("billing", rebuilt.getNamespace());
        assertEquals(List.of(), rebuilt.getScopes());
    }

    @Test
    void anEmptyRecordShouldNameAnUnknownNamespace() {
        assertEquals("unknown", InsufficientScopeException.fromRecord(null).getNamespace());
    }

    @Test
    void findShouldWalkTheCauseChain() {
        InsufficientScopeException refused = new InsufficientScopeException("billing", List.of());

        assertSame(refused, InsufficientScopeException.find(new RuntimeException("x",
                new IllegalStateException(refused))));
        assertNull(InsufficientScopeException.find(new RuntimeException("x")));
    }
}
