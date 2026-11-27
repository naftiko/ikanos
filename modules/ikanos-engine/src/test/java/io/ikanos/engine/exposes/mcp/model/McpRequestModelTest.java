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
package io.ikanos.engine.exposes.mcp.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import io.ikanos.spec.util.IkanosMappers;

public class McpRequestModelTest {

    private static final ObjectMapper JSON = IkanosMappers.json();

    @Test
    void fromWireShouldParseEveryResultType() {
        assertEquals(McpResultType.COMPLETE, McpResultType.fromWire("complete"));
        assertEquals(McpResultType.INPUT_REQUIRED, McpResultType.fromWire("input_required"));
        assertEquals(McpResultType.TASK, McpResultType.fromWire("task"));
    }

    @Test
    void fromWireShouldTreatAMissingValueAsComplete() {
        assertEquals(McpResultType.COMPLETE, McpResultType.fromWire(null));
        assertEquals(McpResultType.COMPLETE, McpResultType.fromWire(""));
    }

    @Test
    void fromWireShouldRejectAnUnknownValue() {
        assertThrows(IllegalArgumentException.class, () -> McpResultType.fromWire("pending"));
    }

    @Test
    void capabilitiesShouldReadTheTasksExtensionAndElicitationOfTheRequest() {
        RequestClientCapabilities capabilities = RequestClientCapabilities.from(JSON.readTree("""
                {"_meta": {"io.modelcontextprotocol/clientCapabilities": {
                  "extensions": {"io.modelcontextprotocol/tasks": {}},
                  "elicitation": {}
                }}}"""));

        assertTrue(capabilities.supportsTasks());
        assertTrue(capabilities.supportsElicitation());
        assertFalse(capabilities.hasExtension("io.modelcontextprotocol/ui"));
    }

    private static RequestClientCapabilities elicitation(String declared) {
        return RequestClientCapabilities.from(JSON.readTree("""
                {"_meta": {"io.modelcontextprotocol/clientCapabilities": {
                  "elicitation": %s
                }}}""".formatted(declared)));
    }

    @Test
    void supportsFormElicitationShouldHoldWhenTheClientDeclaresNoMode() {
        assertTrue(elicitation("{}").supportsFormElicitation());
    }

    @Test
    void supportsUrlElicitationShouldNotHoldWhenTheClientDeclaresNoMode() {
        assertFalse(elicitation("{}").supportsUrlElicitation());
    }

    @Test
    void supportsElicitationShouldReadEachDeclaredMode() {
        RequestClientCapabilities both = elicitation("{\"form\": {}, \"url\": {}}");

        assertTrue(both.supportsElicitation("form"));
        assertTrue(both.supportsElicitation("url"));
    }

    @Test
    void supportsFormElicitationShouldNotHoldWhenTheClientDeclaresUrlOnly() {
        RequestClientCapabilities urlOnly = elicitation("{\"url\": {}}");

        assertFalse(urlOnly.supportsFormElicitation());
        assertTrue(urlOnly.supportsUrlElicitation());
    }

    @Test
    void capabilitiesShouldReadTheDownloadSettingOfTheFilesExtension() {
        RequestClientCapabilities capabilities = RequestClientCapabilities.from(JSON.readTree("""
                {"_meta": {"io.modelcontextprotocol/clientCapabilities": {
                  "extensions": {"io.modelcontextprotocol/files": {"download": {}}}
                }}}"""));

        assertTrue(capabilities.acceptsDownloads());
        assertFalse(capabilities.acceptsUploads());
    }

    @Test
    void capabilitiesShouldNotAcceptDownloadsDeclaredFalse() {
        RequestClientCapabilities capabilities = RequestClientCapabilities.from(JSON.readTree("""
                {"_meta": {"io.modelcontextprotocol/clientCapabilities": {
                  "extensions": {"io.modelcontextprotocol/files": {"download": false,
                                                                   "upload": true}}
                }}}"""));

        assertFalse(capabilities.acceptsDownloads());
        assertTrue(capabilities.acceptsUploads());
    }

    @Test
    void capabilitiesShouldNotAcceptDownloadsWithoutTheFilesExtension() {
        assertFalse(RequestClientCapabilities.from(JSON.readTree("{}")).acceptsDownloads());
    }

    @Test
    void capabilitiesShouldBeEmptyWhenTheRequestDeclaresNone() {
        assertFalse(RequestClientCapabilities.from(null).supportsTasks());
        assertFalse(RequestClientCapabilities.from(JSON.readTree("{}")).supportsTasks());
        assertFalse(RequestClientCapabilities.from(JSON.readTree(
                "{\"_meta\": {\"io.modelcontextprotocol/clientCapabilities\": \"tasks\"}}"))
                .supportsElicitation());
    }
}
