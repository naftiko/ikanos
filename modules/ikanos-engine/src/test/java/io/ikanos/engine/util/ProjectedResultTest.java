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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import io.ikanos.engine.consumes.ConsumedOperationView;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.engine.consumes.Outcome;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.NullNode;

/** The result a call step that projects its own answer leaves as the run's last result (#1463). */
class ProjectedResultTest {

    /** A live result with a raw body, a header and a status, recording its release. */
    private static final class Live implements ConsumedResult {
        boolean released;

        @Override
        public Outcome outcome() {
            return Outcome.SUCCESS;
        }

        @Override
        public int status() {
            return 201;
        }

        @Override
        public String reason() {
            return "Created";
        }

        @Override
        public boolean hasBody() {
            return true;
        }

        @Override
        public String mediaType() {
            return "application/vnd.github+json";
        }

        @Override
        public String text() {
            return "{\"raw\":true}";
        }

        @Override
        public JsonNode document() {
            return IkanosMappers.json().createObjectNode().put("raw", true);
        }

        @Override
        public byte[] bytes(long maxBytes) {
            return text().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        }

        @Override
        public ConsumedOperationView operation() {
            return ConsumedOperationView.NONE;
        }

        @Override
        public void release() {
            released = true;
        }

        @Override
        public String header(String name) {
            return "ETag".equalsIgnoreCase(name) ? "\"v1\"" : null;
        }
    }

    @Test
    void projectedResultShouldAnswerTheProjectionWithTheLiveStatusAndHeaders() throws Exception {
        Live live = new Live();
        JsonNode projected = IkanosMappers.json().readTree("[{\"filename\":\"a.java\"}]");

        ProjectedResult result = new ProjectedResult(live, projected);

        assertSame(projected, result.document());
        assertEquals("[{\"filename\":\"a.java\"}]", result.text());
        assertEquals("application/json", result.mediaType());
        assertTrue(result.nativeDocument());
        assertEquals(201, result.status());
        assertEquals("Created", result.reason());
        assertEquals("\"v1\"", result.header("ETag"));
        assertSame(ConsumedOperationView.NONE, result.operation());
    }

    @Test
    void projectedResultShouldHaveNoBodyWhenThereIsNoProjection() throws Exception {
        ProjectedResult result = new ProjectedResult(new Live(), null);

        assertFalse(result.hasBody());
        assertNull(result.text());
        assertNull(result.mediaType());
        assertNull(result.bytes(10));
    }

    @Test
    void projectedResultShouldAnswerJsonNullWhenTheSelectionKeptNothing() throws Exception {
        // As a call-mode unit answers a selection that keeps nothing (#1104)
        ProjectedResult result = new ProjectedResult(new Live(), NullNode.instance);

        assertTrue(result.hasBody());
        assertEquals("null", result.text());
        assertEquals("application/json", result.mediaType());
        assertSame(NullNode.instance, result.document());
    }

    @Test
    void releaseShouldReleaseTheLiveResultWhenCalled() {
        Live live = new Live();

        new ProjectedResult(live, NullNode.instance).release();

        assertTrue(live.released);
    }
}
