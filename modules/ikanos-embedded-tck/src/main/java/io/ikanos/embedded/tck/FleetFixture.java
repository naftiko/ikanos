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
package io.ikanos.embedded.tck;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.ikanos.Capability;
import io.ikanos.spec.util.VersionHelper;

/**
 * A fleet capability and the upstream registry it calls, served on a local port.
 *
 * <p>Its MCP exposes block declares six tools, each covering one conformance case:</p>
 * <ul>
 * <li>{@value #LIST_SHIPS}: read-only, returns the registry's ships ({@link #SHIPS_JSON});</li>
 * <li>{@value #INSPECT_SHIP}: read-only, the registry answers {@code 503} with
 * {@link #REGISTRY_ERROR}, which the tool returns as an error for the model;</li>
 * <li>{@value #COUNT_CREW}: read-only, its only step is replaced by a handler that throws an
 * exception whose message names an internal URL ({@link #INTERNAL_URL}); the engine logs it and
 * returns an error result with a reference only;</li>
 * <li>{@value #DECOMMISSION_SHIP}: declared destructive;</li>
 * <li>{@value #RENAME_SHIP}: declares no {@code hints} at all, so it must reach a bridge as
 * {@code ToolHints.NONE} and be gated, as an unannotated tool may be destructive;</li>
 * <li>{@value #REFRESH_VIEW}: an MCP Apps tool whose visibility is {@code app} only, which a
 * model must never be shown.</li>
 * </ul>
 *
 * <p>The YAML is parsed by the engine itself, never by a test-owned mapper.</p>
 */
public final class FleetFixture implements AutoCloseable {

    /** Tool returning the registry's ships. */
    public static final String LIST_SHIPS = "list-ships";
    /** Tool whose upstream answers with an error. */
    public static final String INSPECT_SHIP = "inspect-ship";
    /** Tool whose step throws inside the engine. */
    public static final String COUNT_CREW = "count-crew";
    /** Tool declared destructive. */
    public static final String DECOMMISSION_SHIP = "decommission-ship";
    /** Tool declaring no hints. */
    public static final String RENAME_SHIP = "rename-ship";
    /** MCP Apps tool visible to the app only, never to the model. */
    public static final String REFRESH_VIEW = "refresh-view";
    /** Every tool shown to the model, in declaration order. */
    public static final List<String> TOOLS =
            List.of(LIST_SHIPS, INSPECT_SHIP, COUNT_CREW, DECOMMISSION_SHIP, RENAME_SHIP);

    /** The body the registry returns for its ships. */
    public static final String SHIPS_JSON =
            "{\"ships\":[{\"imo_number\":\"IMO-1\",\"vessel_name\":\"Sea Eagle\"}]}";
    /** The error body the registry returns when inspecting a ship. */
    public static final String REGISTRY_ERROR = "Ship registry unavailable";
    /** The internal URL the failing step's exception names; it must never reach a model. */
    public static final String INTERNAL_URL = "http://registry.internal.example/secret";

    private static final String IKANOS = VersionHelper.getSchemaVersion();

    /** Requests the registry received, as {@code METHOD path?query}. */
    public final List<String> requests = new CopyOnWriteArrayList<>();

    private final HttpServer upstream;
    private final Path viewDir;
    private final int upstreamPort;

    /**
     * Starts the upstream registry on a free local port.
     *
     * @throws IOException when the registry cannot be started
     */
    public FleetFixture() throws IOException {
        upstream = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        upstream.createContext("/ships", exchange -> respond(exchange, 200, SHIPS_JSON));
        upstream.createContext("/inspections", exchange -> respond(exchange, 503, REGISTRY_ERROR));
        upstream.createContext("/renames", exchange -> respond(exchange, 200, "{\"renamed\":true}"));
        upstream.start();
        viewDir = Files.createTempDirectory("fleet-view-");
        Files.writeString(viewDir.resolve("index.html"), "<html><body>Fleet</body></html>");
        upstreamPort = upstream.getAddress().getPort();
    }

    /** @return the port the upstream registry listens on */
    public int upstreamPort() {
        return upstreamPort;
    }

    /**
     * @param namespace the namespace of the capability's MCP exposes block
     * @return the capability YAML
     */
    public String yaml(String namespace) {
        return """
                ikanos: "%1$s"
                info:
                  title: Fleet %2$s
                  description: Conformance capability for ikanos-embedded bridges
                capability:
                  consumes:
                  - namespace: registry
                    type: http
                    baseUri: "http://localhost:%3$d"
                    resources:
                      ships:
                        path: /ships
                        operations:
                          list-ships:
                            method: GET
                            inputParameters:
                              status:
                                in: query
                          decommission:
                            method: DELETE
                      renames:
                        path: /renames
                        operations:
                          rename:
                            method: PUT
                      inspections:
                        path: /inspections
                        operations:
                          inspect:
                            method: GET
                  exposes:
                  - type: mcp
                    address: localhost
                    port: 0
                    namespace: %2$s
                    description: Fleet tools
                    resources:
                      fleet-view:
                        description: Fleet view
                        uri: ui://fleet/view
                        location: "%4$s"
                        mimeType: text/html;profile=mcp-app
                    tools:
                      list-ships:
                        description: List ships by status
                        hints:
                          readOnly: true
                        inputParameters:
                          status:
                            type: string
                            required: true
                            description: Operational status
                        call: registry.list-ships
                        with:
                          status: "{{status}}"
                      inspect-ship:
                        description: Inspect the current ship
                        hints:
                          readOnly: true
                        call: registry.inspect
                      count-crew:
                        description: Count the crew of the current ship
                        hints:
                          readOnly: true
                        steps:
                          - name: count
                            type: call
                            what: registry.list-ships
                        outputParameters:
                          total:
                            type: number
                        mappings:
                        - target: total
                          value: $.count.total
                      decommission-ship:
                        description: Decommission the current ship
                        hints:
                          readOnly: false
                          destructive: true
                        call: registry.decommission
                      rename-ship:
                        description: Rename the current ship
                        call: registry.rename
                      refresh-view:
                        description: Refresh the ship view
                        ui:
                          resourceUri: ui://fleet/view/index.html
                          visibility:
                          - app
                        call: registry.list-ships
                        with:
                          status: active
                """.formatted(IKANOS, namespace, upstreamPort,
                viewDir.toUri());
    }

    /**
     * Builds the capability, with the {@value #COUNT_CREW} step replaced by a handler that throws.
     *
     * @param namespace the namespace of the capability's MCP exposes block
     * @return the capability, built but not started
     * @throws IOException when the YAML cannot be written to a temporary file
     */
    public Capability capability(String namespace) throws IOException {
        Path file = Files.createTempFile("fleet-" + namespace + "-", ".yml");
        try {
            Files.writeString(file, yaml(namespace));
            return Capability.builder().loadFromFile(file).telemetry(false)
                    .stepHandler("count", context -> {
                        throw new IllegalStateException("Crew service down at " + INTERNAL_URL);
                    })
                    .build();
        } finally {
            Files.deleteIfExists(file);
        }
    }

    private void respond(HttpExchange exchange, int status, String body) throws IOException {
        String query = exchange.getRequestURI().getRawQuery();
        requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath()
                + (query != null ? "?" + query : ""));
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type",
                status == 200 ? "application/json" : "text/plain");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    /** Stops the upstream registry. */
    @Override
    public void close() {
        upstream.stop(0);
        try {
            Files.deleteIfExists(viewDir.resolve("index.html"));
            Files.deleteIfExists(viewDir);
        } catch (IOException e) {
            // best effort: the view lives in the temporary directory
        }
    }
}
