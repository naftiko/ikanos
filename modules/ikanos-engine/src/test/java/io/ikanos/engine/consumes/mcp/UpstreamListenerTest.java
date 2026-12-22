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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import io.modelcontextprotocol.modern.McpException;

/** Which ends of an upstream's listen stream the listener opens it again after. */
class UpstreamListenerTest {

    @Test
    void isTransientShouldBeTrueWhenTheConnectionFails() {
        assertTrue(UpstreamListener.isTransient(new IOException("connection reset")));
        assertTrue(UpstreamListener.isTransient(new McpClientException("unreachable")));
    }

    @Test
    void isTransientShouldBeFalseWhenTheUpstreamAnswersWithAnError() {
        assertFalse(UpstreamListener.isTransient(new McpException(-32601, "Method not found")));
        assertFalse(UpstreamListener.isTransient(new McpException(-32602, "Invalid params")));
        assertFalse(UpstreamListener.isTransient(
                new McpException(-32022, "Unsupported protocol version")));
    }

    @Test
    void isTransientShouldBeTrueWhenTheUpstreamAnswersAnInternalError() {
        assertTrue(UpstreamListener.isTransient(new McpException(-32603, "Internal error")));
    }

    @Test
    void isTransientShouldBeTrueWhenTheUpstreamEndedTheStream() {
        assertTrue(UpstreamListener.isTransient(new UpstreamListener.StreamEndedException()));
    }

    @Test
    void backoffShouldDoubleUpToTheLongestWait() {
        assertEquals(Duration.ofSeconds(1), UpstreamListener.backoff(Duration.ofSeconds(1), 1));
        assertEquals(Duration.ofSeconds(4), UpstreamListener.backoff(Duration.ofSeconds(1), 3));
        assertEquals(UpstreamListener.MAX_BACKOFF,
                UpstreamListener.backoff(Duration.ofSeconds(1), 40));
    }

    @Test
    void isTransientShouldBeFalseWhenTheUpstreamSpeaksTheLegacyRevision() {
        assertFalse(UpstreamListener.isTransient(
                new UpstreamListener.LegacyUpstreamException("legacy")));
    }

    @Test
    void filterShouldBeEmptyWhenItAsksForNothing() {
        assertTrue(new UpstreamListener.Filter(List.of(), false, false, false).isEmpty());
        assertFalse(new UpstreamListener.Filter(List.of("status://now"), false, false, false)
                .isEmpty());
        assertFalse(new UpstreamListener.Filter(List.of(), false, false, true).isEmpty());
    }
}
