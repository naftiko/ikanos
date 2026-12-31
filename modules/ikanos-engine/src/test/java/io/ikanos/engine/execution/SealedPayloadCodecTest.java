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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import javax.crypto.SecretKey;
import org.junit.jupiter.api.Test;
import io.ikanos.engine.exposes.mcp.McpRequestState;
import tools.jackson.databind.JsonNode;

/** Unit tests of {@link SealedPayloadCodec}: journal payloads sealed under the sealing key. */
class SealedPayloadCodecTest {

    private final SecretKey key = McpRequestState.randomKey();
    private final SealedPayloadCodec codec = new SealedPayloadCodec(new JsonPayloadCodec(), key);

    @Test
    void encodeShouldSealTheValue() {
        byte[] payload = codec.encode(Map.of("answer", "launch code 1234"));

        assertTrue(SealedPayloadCodec.isSealed(payload));
        assertFalse(new String(payload, StandardCharsets.ISO_8859_1).contains("launch code"));
    }

    @Test
    void decodeShouldOpenWhatEncodeSealed() {
        JsonNode value = (JsonNode) codec.decode(codec.encode(Map.of("total", 42)));

        assertEquals(42, value.path("total").asInt());
    }

    @Test
    void decodeShouldReadAPayloadWrittenBeforeTheKeyWasDeclared() {
        byte[] plain = new JsonPayloadCodec().encode(Map.of("total", 42));

        assertEquals(42, ((JsonNode) codec.decode(plain)).path("total").asInt());
    }

    @Test
    void decodeShouldFailOnAPayloadSealedUnderAnotherKey() {
        byte[] sealed = new SealedPayloadCodec(new JsonPayloadCodec(),
                McpRequestState.randomKey()).encode(Map.of("total", 42));

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> codec.decode(sealed));
        assertTrue(e.getMessage().contains("sealingKey"), e.getMessage());
    }
}
