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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import io.ikanos.Capability;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.OutputParameterSpec;
import io.ikanos.spec.exposes.mcp.McpServerResourceSpec;
import io.ikanos.spec.util.IkanosMappers;

/**
 * An MCP resource with no {@code call}, {@code steps}, {@code ref} or {@code location} whose
 * outputs hold static values reads as a mock, as a tool does (#1542).
 */
class MockResourceIntegrationTest {

    private static final ObjectMapper JSON = IkanosMappers.json();

    private static McpServerAdapter adapter;

    @BeforeAll
    static void load() throws Exception {
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(
                new File("src/test/resources/mocks/mock-resources.yaml"), IkanosSpec.class);
        adapter = (McpServerAdapter) new Capability(spec).getServerAdapters().get(0);
    }

    @Test
    void resourcesListShouldListAMockResource() {
        JsonNode resources = McpCacheHintsIntegrationTest.dispatch(adapter, "resources/list",
                JSON.createObjectNode()).path("resources");

        assertEquals(1, resources.size(), "the fixed URI is listed, the template is not");
        assertEquals("fleet://status", resources.get(0).path("uri").asString());
    }

    @Test
    void resourcesTemplatesListShouldListAMockTemplate() {
        JsonNode templates = McpCacheHintsIntegrationTest.dispatch(adapter,
                "resources/templates/list", JSON.createObjectNode()).path("resourceTemplates");

        assertEquals("fleet://ships/{imo}", templates.get(0).path("uriTemplate").asString());
    }

    @Test
    void resourcesReadShouldAnswerTypedStaticValues() throws Exception {
        JsonNode content = read("fleet://status");

        assertEquals("application/json", content.path("mimeType").asString());
        assertEquals(JSON.readTree("{\"active\":12,\"ports\":[\"NOOSL\",\"NLRTM\"]}"),
                JSON.readTree(content.path("text").asString()));
    }

    @Test
    void resourcesReadShouldResolveUriTemplateVariables() throws Exception {
        JsonNode body = JSON.readTree(read("fleet://ships/9321483").path("text").asString());

        assertEquals("9321483", body.path("imo").asString());
        assertEquals("Northern Star", body.path("name").asString());
        assertTrue(body.path("inService").isBoolean());
    }

    @Test
    void isMockShouldFollowTheModeOfTheOtherHandlers() {
        McpServerResourceSpec mock = new McpServerResourceSpec();
        mock.setUri("fleet://status");
        McpServerResourceSpec withoutOutputs = new McpServerResourceSpec();
        withoutOutputs.setUri("fleet://none");
        McpServerResourceSpec fromFiles = new McpServerResourceSpec();
        fromFiles.setLocation("file:///tmp/docs");
        OutputParameterSpec active = new OutputParameterSpec();
        active.setName("active");
        active.setValue("12");
        mock.setOutputParameters(List.of(active));
        fromFiles.setOutputParameters(List.of(active));

        assertTrue(ResourceHandler.isMock(mock));
        assertFalse(ResourceHandler.isMock(withoutOutputs), "no outputs, nothing to answer");
        assertFalse(ResourceHandler.isMock(fromFiles), "a location serves files");
    }

    private static JsonNode read(String uri) {
        ObjectNode params = JSON.createObjectNode();
        params.put("uri", uri);
        JsonNode contents = McpCacheHintsIntegrationTest.dispatch(adapter, "resources/read",
                params).path("contents");
        assertEquals(1, contents.size());
        return contents.get(0);
    }
}
