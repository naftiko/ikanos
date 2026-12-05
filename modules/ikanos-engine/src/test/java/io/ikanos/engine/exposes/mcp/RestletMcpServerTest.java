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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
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

    /** A stop that ignores interruption must not hold the shutdown past the given bound. */
    @Test
    void stopWithinShouldStopWaitingAfterTheTimeout() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        long start = System.nanoTime();
        try {
            boolean ended = McpServerAdapter.stopWithin(() -> {
                release.await();
                return null;
            }, Duration.ofMillis(200), "test");

            assertFalse(ended);
            assertTrue(Duration.ofNanos(System.nanoTime() - start).toSeconds() < 5,
                    "stopWithin waited past its timeout");
        } finally {
            release.countDown();
        }
    }

    @Test
    void stopWithinShouldRethrowTheFailureOfAStopThatEnded() {
        IllegalStateException failure = new IllegalStateException("cannot stop");

        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> McpServerAdapter.stopWithin(() -> {
                    throw failure;
                }, Duration.ofSeconds(5), "test"));

        assertEquals(failure, thrown);
    }

    @Test
    void stopWithinShouldSayAStopEndedInTime() throws Exception {
        assertTrue(McpServerAdapter.stopWithin(() -> null, Duration.ofSeconds(5), "test"));
    }

    @Test
    void claimsUploadStateShouldClaimAPrefixedStateOnAToolThatTakesFiles() {
        assertTrue(RestletMcpServer.claimsUploadState("tools/call", "upload-report",
                RestletMcpServer.UPLOAD_STATE_PREFIX + "sealed", "upload-report"::equals));
    }

    /** Any other state stays with the SDK's codec, which refuses one it did not seal. */
    @Test
    void claimsUploadStateShouldLeaveEveryOtherStateToTheCodec() {
        String upload = RestletMcpServer.UPLOAD_STATE_PREFIX + "sealed";

        assertFalse(RestletMcpServer.claimsUploadState("tools/call", "upload-report", "sealed",
                "upload-report"::equals), "an input_required state must reach the codec");
        assertFalse(RestletMcpServer.claimsUploadState("tools/call", "echo", upload,
                "upload-report"::equals), "a tool that takes no files has no upload round");
        assertFalse(RestletMcpServer.claimsUploadState("prompts/get", "upload-report", upload,
                "upload-report"::equals), "only tools/call retries an upload round");
        assertFalse(RestletMcpServer.claimsUploadState("tools/call", null, upload, tool -> true));
        assertFalse(RestletMcpServer.claimsUploadState("tools/call", "upload-report", null,
                tool -> true));
    }
}
