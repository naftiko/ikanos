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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import io.ikanos.Capability;
import io.ikanos.embedded.EmbeddedCapabilities;
import io.ikanos.embedded.tck.EmbeddedBridge.BridgeResult;

/**
 * The cases every framework bridge built on {@code ikanos-embedded} must pass, so an Ikanos tool
 * behaves the same whichever framework runs it.
 *
 * <p>A bridge extends this class and implements {@link #bridge}. The cases start the capabilities
 * themselves, with {@link EmbeddedCapabilities}, before handing them to the bridge.</p>
 *
 * <p>The engine turns every failure inside a tool into an error result that names a log reference
 * only, which {@link #callShouldHideTheCauseWhenAStepFails} covers. A
 * {@link io.ikanos.embedded.ToolOutcome.Failure} therefore cannot be reached through a capability:
 * a bridge covers how it maps one in its own unit tests, with an
 * {@link io.ikanos.embedded.EmbeddedTool} bound to a stub {@link io.ikanos.embedded.ToolInvoker}.</p>
 */
public abstract class EmbeddedBridgeConformanceTest {

    /** Namespace of the fleet capability's MCP exposes block in the single-capability cases. */
    protected static final String FLEET = "fleet";

    private FleetFixture fixture;
    private final List<EmbeddedCapabilities> started = new ArrayList<>();

    /**
     * Builds the bridge under test over started capabilities.
     *
     * @param capabilities started capabilities
     * @param exposeNamespaces MCP exposes namespaces to restrict the tools to; empty for all
     * @param toolNamePrefix prefix of the names shown to the model; empty for none
     * @return the bridge
     * @throws IllegalArgumentException (possibly as the cause of the framework's own exception)
     *     when two tools would be shown under the same name, or a namespace matches no MCP exposes
     */
    protected abstract EmbeddedBridge bridge(List<Capability> capabilities,
            Set<String> exposeNamespaces, String toolNamePrefix);

    @BeforeEach
    void startFixture() throws IOException {
        fixture = new FleetFixture();
    }

    @AfterEach
    void stopFixture() {
        started.forEach(EmbeddedCapabilities::close);
        fixture.close();
    }

    /** @return the fixture serving the fleet capability's upstream */
    protected FleetFixture fixture() {
        return fixture;
    }

    /**
     * @param namespaces one MCP exposes namespace per fleet capability to build
     * @return the capabilities, started
     * @throws IOException when a capability cannot be built
     */
    protected List<Capability> startedFleet(String... namespaces) throws IOException {
        List<Capability> capabilities = new ArrayList<>();
        for (String namespace : namespaces) {
            capabilities.add(fixture.capability(namespace));
        }
        started.add(EmbeddedCapabilities.of(capabilities).start());
        return capabilities;
    }

    private EmbeddedBridge fleetBridge() throws IOException {
        return bridge(startedFleet(FLEET), Set.of(), "");
    }

    @Test
    void bridgeShouldShowEveryMcpToolUnderItsDeclaredName() throws IOException {
        assertEquals(FleetFixture.TOOLS, fleetBridge().toolNames());
    }

    @Test
    void bridgeShouldShowToolsUnderPrefixedNamesWhenPrefixIsSet() throws IOException {
        EmbeddedBridge bridge = bridge(startedFleet(FLEET), Set.of(), "fleet_");

        assertEquals(FleetFixture.TOOLS.stream().map(name -> "fleet_" + name).toList(),
                bridge.toolNames());
    }

    @Test
    void bridgeShouldShowTheDescriptionTheCapabilityDeclares() throws IOException {
        assertEquals("List ships by status",
                fleetBridge().description(FleetFixture.LIST_SHIPS));
    }

    @Test
    void callShouldReturnTheUpstreamResultAndPassArguments() throws IOException {
        BridgeResult result = fleetBridge().call(FleetFixture.LIST_SHIPS, "{\"status\":\"active\"}");

        BridgeResult.Text text = assertInstanceOf(BridgeResult.Text.class, result);
        assertTrue(text.text().contains("Sea Eagle"), text.text());
        assertEquals(List.of("GET /ships?status=active"), fixture.requests);
    }

    @Test
    void callShouldCallTheEngineWithTheDeclaredNameWhenPrefixIsSet() throws IOException {
        EmbeddedBridge bridge = bridge(startedFleet(FLEET), Set.of(), "fleet_");

        BridgeResult result = bridge.call("fleet_" + FleetFixture.LIST_SHIPS,
                "{\"status\":\"active\"}");

        assertInstanceOf(BridgeResult.Text.class, result);
    }

    @Test
    void callShouldGiveTheModelTheErrorTheCapabilityReturns() throws IOException {
        BridgeResult result = fleetBridge().call(FleetFixture.INSPECT_SHIP, "{}");

        BridgeResult.VisibleError error = assertInstanceOf(BridgeResult.VisibleError.class, result);
        assertTrue(error.text().contains(FleetFixture.REGISTRY_ERROR), error.text());
    }

    @Test
    void callShouldHideTheCauseWhenAStepFails() throws IOException {
        BridgeResult result = fleetBridge().call(FleetFixture.COUNT_CREW, "{}");

        BridgeResult.VisibleError error = assertInstanceOf(BridgeResult.VisibleError.class, result);
        assertFalse(error.text().contains("internal.example"), error.text());
        assertFalse(error.text().contains("Crew service down"), error.text());
    }

    @Test
    void bridgeShouldRefuseTwoToolsShownUnderTheSameName() throws IOException {
        List<Capability> capabilities = startedFleet("fleet-a", "fleet-b");

        RuntimeException error = assertThrows(RuntimeException.class,
                () -> bridge(capabilities, Set.of(), ""));

        assertTrue(causeMessage(error).startsWith("Duplicate Ikanos tool name 'list-ships'"),
                causeMessage(error));
    }

    @Test
    void bridgeShouldKeepToolsOfSeveralCapabilitiesApartWithNamespaces() throws IOException {
        List<Capability> capabilities = startedFleet("fleet-a", "fleet-b");

        EmbeddedBridge bridge = bridge(capabilities, Set.of("fleet-b"), "");

        assertEquals(FleetFixture.TOOLS, bridge.toolNames());
    }

    @Test
    void bridgeShouldRefuseANamespaceThatMatchesNoMcpExposes() throws IOException {
        List<Capability> capabilities = startedFleet(FLEET);

        RuntimeException error = assertThrows(RuntimeException.class,
                () -> bridge(capabilities, Set.of("cargo"), ""));

        assertEquals("No MCP expose found for namespace(s) [cargo]", causeMessage(error));
    }

    /** The message of the first {@link IllegalArgumentException} in the cause chain. */
    private static String causeMessage(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof IllegalArgumentException) {
                return t.getMessage();
            }
        }
        return "no IllegalArgumentException in " + error;
    }
}
