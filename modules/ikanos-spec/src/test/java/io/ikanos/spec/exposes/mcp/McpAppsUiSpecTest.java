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
package io.ikanos.spec.exposes.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.ikanos.spec.util.IkanosMappers;

/**
 * Deserialization tests for the {@code meta} blocks on tools and resources: the MCP Apps
 * {@code meta.ui} and the free-form keys next to it (#1290).
 */
class McpAppsUiSpecTest {

    private final ObjectMapper yaml = IkanosMappers.yaml();

    @Test
    void toolSpecShouldDeserializeUiResourceUriAndVisibility() throws Exception {
        McpServerToolSpec tool = yaml.readValue("""
                name: refresh-forecast
                description: Re-fetch the forecast.
                meta:
                  ui:
                    resourceUri: ui://weather/forecast/index.html
                    visibility: [app]
                """, McpServerToolSpec.class);

        assertNotNull(tool.getUi());
        assertEquals("ui://weather/forecast/index.html", tool.getUi().getResourceUri());
        assertEquals(List.of("app"), tool.getUi().getVisibility());
    }

    @Test
    void toolSpecShouldLeaveUiNullWhenOmitted() throws Exception {
        McpServerToolSpec tool = yaml.readValue("""
                name: get-forecast
                description: Forecast.
                """, McpServerToolSpec.class);

        assertNull(tool.getUi());
    }

    @Test
    void toolUiShouldDefaultToEmptyVisibility() throws Exception {
        McpToolUiSpec ui = yaml.readValue("resourceUri: ui://x/index.html\n", McpToolUiSpec.class);

        assertTrue(ui.getVisibility().isEmpty(), "Unauthored visibility must stay empty");
    }

    @Test
    void resourceSpecShouldDeserializeFullUiBlock() throws Exception {
        McpServerResourceSpec resource = yaml.readValue("""
                name: forecast-view
                uri: ui://weather/forecast
                location: file:///opt/weather/ui
                mimeType: text/html;profile=mcp-app
                meta:
                  ui:
                    csp:
                      connectDomains: [https://api.weather.test]
                      resourceDomains: [https://cdn.test]
                    permissions:
                      clipboardWrite: true
                      camera: false
                    domain: abc.example
                    prefersBorder: true
                """, McpServerResourceSpec.class);

        McpResourceUiSpec ui = resource.getUi();
        assertNotNull(ui);
        assertEquals(List.of("https://api.weather.test"), ui.getCsp().getConnectDomains());
        assertEquals(List.of("https://cdn.test"), ui.getCsp().getResourceDomains());
        assertNull(ui.getCsp().getFrameDomains());
        assertEquals(Boolean.TRUE, ui.getPermissions().getClipboardWrite());
        assertEquals(Boolean.FALSE, ui.getPermissions().getCamera());
        assertNull(ui.getPermissions().getMicrophone());
        assertEquals("abc.example", ui.getDomain());
        assertEquals(Boolean.TRUE, ui.getPrefersBorder());
    }

    @Test
    void toolSpecShouldKeepCustomMetaKeysInDeclarationOrder() throws Exception {
        McpServerToolSpec tool = yaml.readValue("""
                name: update-cart
                description: Update the cart.
                meta:
                  ui:
                    resourceUri: ui://shop/checkout/index.html
                  openai/widgetAccessible: true
                  vendor/hints:
                    layout: card
                """, McpServerToolSpec.class);

        assertEquals("ui://shop/checkout/index.html", tool.getUi().getResourceUri());
        Map<String, Object> additional = tool.getMeta().getAdditional();
        assertEquals(List.of("openai/widgetAccessible", "vendor/hints"),
                List.copyOf(additional.keySet()));
        assertEquals(Boolean.TRUE, additional.get("openai/widgetAccessible"));
        assertEquals(Map.of("layout", "card"), additional.get("vendor/hints"));
    }

    @Test
    void toolSpecShouldSerializeMetaWithUiAndCustomKeysSideBySide() throws Exception {
        McpServerToolSpec tool = yaml.readValue("""
                name: update-cart
                description: Update the cart.
                meta:
                  ui:
                    resourceUri: ui://shop/checkout/index.html
                  openai/widgetAccessible: true
                """, McpServerToolSpec.class);

        String json = IkanosMappers.json().writeValueAsString(tool);

        assertTrue(json.contains("\"meta\":{\"ui\":{"
                + "\"resourceUri\":\"ui://shop/checkout/index.html\"},"
                + "\"openai/widgetAccessible\":true}"), json);
        assertFalse(json.contains("\"additional\""), json);
    }

    @Test
    void toolSpecShouldRejectUiOutsideMetaWithMigrationMessage() {
        Exception error = assertThrows(Exception.class, () -> yaml.readValue("""
                name: refresh-forecast
                description: Re-fetch the forecast.
                ui:
                  resourceUri: ui://weather/forecast/index.html
                """, McpServerToolSpec.class));

        assertTrue(error.getMessage().contains(McpMetaSpec.UI_MOVED), error.getMessage());
    }

    @Test
    void resourceSpecShouldRejectUiOutsideMetaWithMigrationMessage() {
        Exception error = assertThrows(Exception.class, () -> yaml.readValue("""
                name: forecast-view
                uri: ui://weather/forecast
                location: file:///opt/weather/ui
                mimeType: text/html;profile=mcp-app
                ui:
                  prefersBorder: true
                """, McpServerResourceSpec.class));

        assertTrue(error.getMessage().contains(McpMetaSpec.UI_MOVED), error.getMessage());
    }

    @Test
    void uiMovedRuleShouldCarryTheSameMessage() throws Exception {
        JsonNode rule;
        try (InputStream rules = McpAppsUiSpecTest.class.getClassLoader()
                .getResourceAsStream("rules/ikanos-rules.yml")) {
            rule = yaml.readTree(rules).path("rules").path("ikanos-mcp-ui-moved");
        }

        assertEquals(McpMetaSpec.UI_MOVED, rule.path("message").asString(null));
        assertEquals("error", rule.path("severity").asString(null));
    }
}
