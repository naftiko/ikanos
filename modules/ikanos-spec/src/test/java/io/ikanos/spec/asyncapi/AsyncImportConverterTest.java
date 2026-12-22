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
package io.ikanos.spec.asyncapi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.async.AsyncClientSpec;
import io.ikanos.spec.consumes.http.HttpClientSpec;
import io.ikanos.spec.consumes.kafka.KafkaClientSpec;
import io.ikanos.spec.events.EventSourceSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.JsonNode;

/** {@code ikanos import asyncapi}'s conversion, shared with {@code type: async}. */
class AsyncImportConverterTest {

    @TempDir
    Path folder;

    private Path fixture(String name) throws Exception {
        Path file = folder.resolve(name);
        try (InputStream in = getClass().getResourceAsStream("/asyncapi/" + name)) {
            Files.write(file, in.readAllBytes());
        }
        return file;
    }

    private static AsyncImportConverter.Conversion imported(Path file) {
        return AsyncImportConverter.importFile(file, new AsyncClientSpec());
    }

    /** What {@code type: async} expands the same document to, at load time. */
    private ClientSpec expanded(String name, String namespace) throws Exception {
        IkanosSpec spec = IkanosMappers.yaml().readValue("""
                ikanos: "%s"
                consumes:
                  - type: async
                    namespace: %s
                    spec: %s
                """.formatted(VersionHelper.getSchemaVersion(), namespace, name),
                IkanosSpec.class);
        AsyncClientExpander.expand(spec, folder);
        return spec.getConsumes().get(0);
    }

    /** The imported document as written, loaded again. */
    private static ClientSpec reloaded(ClientSpec client) throws Exception {
        String yaml = IkanosMappers.yaml().writeValueAsString(
                new AsyncImportWriter().toDocument(client));
        return IkanosMappers.yaml().readValue(yaml, IkanosSpec.class).getConsumes().get(0);
    }

    @Test
    void importFileShouldGiveTheAdapterTypeAsyncExpandsTo() throws Exception {
        AsyncImportConverter.Conversion conversion = imported(fixture("voyages.asyncapi.yml"));

        assertTrue(conversion.errors().isEmpty(), conversion.errors().toString());
        assertTrue(conversion.todos().isEmpty(), conversion.todos().toString());
        JsonNode loaded = IkanosMappers.json().valueToTree(reloaded(conversion.client()));
        JsonNode expected = IkanosMappers.json().valueToTree(
                expanded("voyages.asyncapi.yml", "voyages"));
        assertEquals(expected, loaded);
    }

    @Test
    void importFileShouldGiveTheWebSocketAdapterTypeAsyncExpandsTo() throws Exception {
        AsyncImportConverter.Conversion conversion = imported(fixture("quotes.asyncapi.yml"));
        HttpClientSpec http = assertInstanceOf(HttpClientSpec.class, conversion.client());
        assertEquals(1, conversion.todos().size(), conversion.todos().toString());
        // The one to-do: the event ID, which type: async takes from an events override
        http.getEvents().get("on-quote").setEventId("$.id");

        IkanosSpec spec = IkanosMappers.yaml().readValue("""
                ikanos: "%s"
                consumes:
                  - type: async
                    namespace: quotes
                    spec: quotes.asyncapi.yml
                    events:
                      on-quote:
                        from: onQuote
                        eventId: "$.id"
                """.formatted(VersionHelper.getSchemaVersion()), IkanosSpec.class);
        AsyncClientExpander.expand(spec, folder);

        JsonNode loaded = IkanosMappers.json().valueToTree(reloaded(http));
        assertEquals(IkanosMappers.json().valueToTree(spec.getConsumes().get(0)), loaded);
    }

    @Test
    void importFileShouldDeriveTheNamespaceFromTheTitle() throws Exception {
        AsyncImportConverter.Conversion conversion = imported(fixture("voyages.asyncapi.yml"));

        KafkaClientSpec kafka = assertInstanceOf(KafkaClientSpec.class, conversion.client());
        assertEquals("voyages", kafka.getNamespace());
        assertEquals("Voyages", conversion.title());
        assertEquals("The voyages a shipping line reports", conversion.description());
    }

    @Test
    void deriveNamespaceShouldKebabCaseTheTitle() {
        assertEquals("market-ticker", AsyncImportConverter.deriveNamespace("Market Ticker"));
        assertEquals("shop-events", AsyncImportConverter.deriveNamespace("ShopEvents"));
        assertEquals("events", AsyncImportConverter.deriveNamespace(" -- "));
        assertEquals("events", AsyncImportConverter.deriveNamespace("\u65e5\u672c"));
    }

    @Test
    void importFileShouldBindServerVariablesWithATodo() throws Exception {
        AsyncImportConverter.Conversion conversion = imported(fixture("ticker.asyncapi.yml"));

        HttpClientSpec http = assertInstanceOf(HttpClientSpec.class, conversion.client());
        assertEquals("https://{{REGION}}.ticker.example/v2", http.getBaseUri());
        assertTrue(conversion.todos().stream().anyMatch(todo -> todo.contains("{{REGION}}")
                && todo.contains("default 'eu'") && todo.contains("one of eu, us")),
                conversion.todos().toString());
    }

    @Test
    void bindVariablesShouldReportEachBindingOnce() {
        JsonNode server = IkanosMappers.json().createObjectNode();
        Map<String, String> bindings = new LinkedHashMap<>();
        List<String> todos = new ArrayList<>();

        String host = AsyncImportConverter.bindVariables("{region}.{Region}.{region}", server,
                server, "live", bindings, todos);
        AsyncImportConverter.bindVariables("/{region}", server, server, "live", bindings, todos);

        assertEquals("{{REGION}}.{{REGION}}.{{REGION}}", host);
        assertEquals(2, todos.size(), todos.toString());
        assertTrue(todos.get(1).contains("'region' and 'Region'"), todos.toString());
    }

    @Test
    void bindVariablesShouldReadAVariableBehindARef() throws Exception {
        JsonNode document = IkanosMappers.yaml().readTree("""
                servers:
                  live:
                    host: "{region}.example"
                    variables:
                      region: { $ref: "#/components/serverVariables/region" }
                components:
                  serverVariables:
                    region: { default: eu, enum: [eu, us] }
                """);
        List<String> todos = new ArrayList<>();

        AsyncImportConverter.bindVariables("{region}.example", document,
                document.path("servers").path("live"), "live", new LinkedHashMap<>(), todos);

        assertTrue(todos.get(0).contains("default 'eu'") && todos.get(0).contains("one of eu, us"),
                todos.toString());
    }

    @Test
    void importFileShouldKeepAParameterizedAddressWithATodo() throws Exception {
        AsyncImportConverter.Conversion conversion = imported(fixture("ticker.asyncapi.yml"));

        HttpClientSpec http = assertInstanceOf(HttpClientSpec.class, conversion.client());
        assertEquals("/prices/{symbol}", http.getResources().get("on-price").getPath());
        assertTrue(conversion.todos().stream().anyMatch(todo -> todo.contains("'on-price'")
                && todo.contains("/prices/{symbol}")), conversion.todos().toString());
    }

    @Test
    void importFileShouldLeaveANonJsonSchemaPayloadUntypedWithATodo() throws Exception {
        AsyncImportConverter.Conversion conversion = imported(fixture("ticker.asyncapi.yml"));

        EventSourceSpec trade = ((HttpClientSpec) conversion.client()).getEvents()
                .get("on-trade");
        assertTrue(trade.getOutputParameters().isEmpty());
        assertTrue(conversion.todos().stream().anyMatch(todo -> todo.contains("'on-trade'")
                && todo.contains("avro")), conversion.todos().toString());
    }

    @Test
    void importFileShouldWriteAPlaceholderEventIdForAWebSocketSource() throws Exception {
        AsyncImportConverter.Conversion conversion = imported(fixture("ticker.asyncapi.yml"));

        EventSourceSpec price = ((HttpClientSpec) conversion.client()).getEvents()
                .get("on-price");
        assertEquals(AsyncImportConverter.EVENT_ID_PLACEHOLDER, price.getEventId());
        assertEquals(5, conversion.todos().size(), conversion.todos().toString());
    }

    @Test
    void typeAsyncShouldStillFailWhereTheImportWritesPlaceholders() throws Exception {
        fixture("ticker.asyncapi.yml");
        IkanosSpec spec = IkanosMappers.yaml().readValue("""
                ikanos: "%s"
                consumes:
                  - type: async
                    namespace: ticker
                    spec: ticker.asyncapi.yml
                """.formatted(VersionHelper.getSchemaVersion()), IkanosSpec.class);

        List<String> errors = AsyncClientExpander.expandAll(spec, folder).errors();

        assertEquals(1, errors.size(), errors.toString());
        assertTrue(errors.get(0).contains("variables"), errors.toString());
    }

    @Test
    void importFileShouldStillRefuseAnUnsupportedProtocol() throws Exception {
        Path file = folder.resolve("mqtt.yml");
        Files.writeString(file, """
                asyncapi: 3.0.0
                info: { title: Sensors, version: 1.0.0 }
                servers:
                  broker: { host: mqtt.example, protocol: mqtt }
                """);

        AsyncImportConverter.Conversion conversion = imported(file);

        assertNull(conversion.client());
        assertTrue(conversion.errors().get(0).contains("'mqtt'"), conversion.errors().toString());
    }

    @Test
    void importFileShouldReportADocumentThatDoesNotParse() throws Exception {
        Path file = folder.resolve("broken.yml");
        Files.writeString(file, "asyncapi: [3.0.0\n");

        AsyncImportConverter.Conversion conversion = imported(file);

        assertNull(conversion.client());
        assertTrue(conversion.errors().get(0).contains("does not parse"),
                conversion.errors().toString());
    }
}
