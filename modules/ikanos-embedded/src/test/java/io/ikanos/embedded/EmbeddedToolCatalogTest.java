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
package io.ikanos.embedded;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import io.ikanos.Capability;
import io.ikanos.spec.util.VersionHelper;

/**
 * Which tools a catalog lists and under which names. Capabilities are built by the engine from
 * inline YAML and never started: listing tools reads the adapters only.
 */
class EmbeddedToolCatalogTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();

    /** Two MCP exposes blocks ({@code fleet}, {@code cargo}) and a REST one with no tools. */
    static final String YAML = """
            ikanos: "%s"
            info:
              display: Catalog
              description: Catalog test capability
            capability:
              consumes:
              - namespace: registry
                type: http
                baseUri: "http://localhost:1"
                resources:
                  ships:
                    path: /ships
                    operations:
                      list-ships:
                        method: GET
              exposes:
              - type: mcp
                address: localhost
                port: 0
                namespace: fleet
                description: Fleet tools
                tools:
                  list-ships:
                    description: List ships
                    hints:
                      readOnly: true
                    call: registry.list-ships
                  scrap-ship:
                    description: Scrap a ship
                    call: registry.list-ships
              - type: mcp
                address: localhost
                port: 0
                namespace: cargo
                description: Cargo tools
                authentication:
                  type: oauth2
                  authorizationServerUri: "http://127.0.0.1:1"
                  resource: "http://127.0.0.1/mcp"
                  scopes: ["cargo.read", "cargo.admin"]
                authorization:
                  scopes: ["cargo.read"]
                tools:
                  list-ships:
                    description: List cargo ships
                    authorization:
                      scopes: ["cargo.admin"]
                    call: registry.list-ships
              - type: rest
                address: localhost
                port: 0
                namespace: api
                resources:
                  ships:
                    path: /ships
                    operations:
                      list:
                        method: GET
                        call: registry.list-ships
            """.formatted(IKANOS);

    private static Capability capability() throws IOException {
        return EmbeddedCapabilities.load(
                new ByteArrayInputStream(YAML.getBytes(StandardCharsets.UTF_8)), false);
    }

    private static List<String> names(EmbeddedToolCatalog catalog) {
        return catalog.tools().stream()
                .map(tool -> tool.namespace() + "/" + tool.exposedName()).toList();
    }

    @Test
    void buildShouldListOnlyMcpToolsOfTheExposedNamespaces() throws IOException {
        EmbeddedToolCatalog catalog = EmbeddedToolCatalog.builder()
                .capabilities(capability()).exposeNamespaces("fleet").build();

        assertEquals(List.of("fleet/list-ships", "fleet/scrap-ship"), names(catalog));
    }

    @Test
    void buildShouldRefuseTwoToolsShownUnderTheSameName() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> EmbeddedToolCatalog.builder().capabilities(capability()).build());

        assertEquals("Duplicate Ikanos tool name 'list-ships' (MCP namespace 'cargo'). Use "
                + "distinct tool names, restrict exposeNamespaces, or set a toolNamePrefix.",
                error.getMessage());
    }

    @Test
    void buildShouldKeepToolsApartWithANameMapper() throws IOException {
        EmbeddedToolCatalog catalog = EmbeddedToolCatalog.builder()
                .capabilities(List.of(capability()))
                .nameMapper((namespace, tool) -> namespace + "_" + tool.name())
                .build();

        assertEquals(List.of("fleet/fleet_list-ships", "fleet/fleet_scrap-ship",
                "cargo/cargo_list-ships"), names(catalog));
    }

    @Test
    void buildShouldRefuseANamespaceThatMatchesNoMcpExposes() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> EmbeddedToolCatalog.builder().capabilities(capability())
                        .exposeNamespaces(List.of("fleet", "api", "crew")).build());

        assertEquals("No MCP expose found for namespace(s) [api, crew]", error.getMessage());
    }

    @Test
    void buildShouldRefuseANameMapperThatReturnsNoName() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> EmbeddedToolCatalog.builder().capabilities(capability())
                        .nameMapper((namespace, tool) -> null).build());

        assertTrue(error.getMessage().contains("returned no name for tool 'list-ships'"),
                error.getMessage());
    }

    @Test
    void buildShouldGiveEachToolItsOwnAuthorizationOverItsEndpoints() throws IOException {
        EmbeddedToolCatalog catalog = EmbeddedToolCatalog.builder().capabilities(capability())
                .exposeNamespaces("cargo").build();

        assertEquals(List.of("cargo.admin"),
                catalog.tool("list-ships").orElseThrow().authorization().getScopes());
    }

    @Test
    void toolShouldFindAToolByItsPrefixedName() throws IOException {
        EmbeddedToolCatalog catalog = EmbeddedToolCatalog.builder()
                .capabilities(EmbeddedCapabilities.of(capability()))
                .exposeNamespaces("fleet").toolNamePrefix("fleet_").build();

        assertEquals("list-ships", catalog.tool("fleet_list-ships").orElseThrow().name());
        assertTrue(catalog.tool("list-ships").isEmpty());
    }

    @Test
    void toolNamePrefixShouldTreatNullAsNoPrefix() throws IOException {
        EmbeddedToolCatalog catalog = EmbeddedToolCatalog.builder().capabilities(capability())
                .exposeNamespaces("cargo").toolNamePrefix(null).build();

        assertEquals(List.of("cargo/list-ships"), names(catalog));
    }
}
