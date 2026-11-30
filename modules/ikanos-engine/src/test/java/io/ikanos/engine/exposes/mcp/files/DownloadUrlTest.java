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
package io.ikanos.engine.exposes.mcp.files;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;

/** The one way the MCP and the REST adapter read the URL of a {@code download}. */
class DownloadUrlTest {

    private static JsonNode json(String text) {
        return IkanosMappers.json().readTree(text);
    }

    private static final OriginAllowlist STORAGE =
            OriginAllowlist.of("MCP namespace 'docs'", List.of("https://storage.example.com"));

    @Test
    void ofShouldReadAStringPropertyAndAcceptItWhenNoAllowlistIsDeclared() {
        DownloadUrl found = DownloadUrl.of(json("{\"u\": \"https://a.example/f\"}"), "u", null);

        assertEquals("https://a.example/f", found.url());
        assertFalse(found.refused());
        assertTrue(found.https());
    }

    @Test
    void ofShouldRefuseAUrlOutsideTheAllowlistWhateverItsScheme() {
        assertTrue(DownloadUrl.of(json("{\"u\": \"https://evil.example/f\"}"), "u", STORAGE)
                .refused());
        assertTrue(DownloadUrl.of(json("{\"u\": \"http://evil.example/f\"}"), "u", STORAGE)
                .refused());
        assertFalse(DownloadUrl.of(json("{\"u\": \"https://storage.example.com/f\"}"), "u",
                STORAGE).refused());
    }

    @Test
    void ofShouldGiveNoUrlForAMissingBlankOrNonStringProperty() {
        assertNull(DownloadUrl.of(json("{}"), "u", STORAGE).url());
        assertNull(DownloadUrl.of(json("{\"u\": \"  \"}"), "u", STORAGE).url());
        assertNull(DownloadUrl.of(json("{\"u\": 7}"), "u", STORAGE).url());
        assertNull(DownloadUrl.of(json("{\"u\": \"x\"}"), null, STORAGE).url());
        assertFalse(DownloadUrl.of(json("{}"), "u", STORAGE).https());
    }

    @Test
    void httpsShouldBeFalseForAPlainHttpUrl() {
        assertFalse(DownloadUrl.of(json("{\"u\": \"http://a.example/f\"}"), "u", null).https());
    }
}
