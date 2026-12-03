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
package io.ikanos.engine.exposes.mcp;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.util.Arrays;
import javax.crypto.SecretKey;
import org.junit.jupiter.api.Test;

/** Unit tests of {@link RestletMcpServer}. */
class RestletMcpServerTest {

    @Test
    void requestStateKeyShouldBeTheSameForTheSameSealingKey() {
        SecretKey sealingKey = McpRequestState.randomKey();

        // Replicas sharing durability.sealingKey must open each other's requestState
        assertArrayEquals(RestletMcpServer.requestStateKey(sealingKey),
                RestletMcpServer.requestStateKey(sealingKey));
    }

    @Test
    void requestStateKeyShouldBeA32ByteKeyOtherThanTheSealingKey() {
        SecretKey sealingKey = McpRequestState.randomKey();

        byte[] key = RestletMcpServer.requestStateKey(sealingKey);

        assertEquals(32, key.length);
        assertFalse(Arrays.equals(sealingKey.getEncoded(), key),
                "Restlet's codec must not share the capability's sealing key");
    }

    @Test
    void requestStateKeyShouldDifferForAnotherSealingKey() {
        assertFalse(Arrays.equals(RestletMcpServer.requestStateKey(McpRequestState.randomKey()),
                RestletMcpServer.requestStateKey(McpRequestState.randomKey())));
    }
}
