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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import io.ikanos.approval.ToolApprovalPolicy;
import io.ikanos.approval.ToolHints;
import io.ikanos.Capability;
import io.ikanos.embedded.EmbeddedCapabilities;
import io.ikanos.embedded.EmbeddedCodeMode;
import io.ikanos.embedded.EmbeddedTool;
import io.ikanos.embedded.EmbeddedToolCatalog;
import io.ikanos.embedded.tck.EmbeddedBridge.BridgeResult;
import io.ikanos.spec.util.IkanosMappers;

/**
 * The cases every framework bridge built on {@code ikanos-embedded} must pass, so an Ikanos tool
 * behaves the same whichever framework runs it.
 *
 * <p>A bridge extends this class and implements {@link #bridge}. The cases start the capabilities
 * themselves, with {@link EmbeddedCapabilities}, before handing them to the bridge.</p>
 *
 * <p>The engine turns a failure inside a tool (a step, an upstream call) into an error result that
 * names a log reference only ({@link #callShouldHideTheCauseWhenAStepFails}). It throws when it
 * rejects the call itself, such as an argument of the wrong type, which a bridge reports as a
 * failure naming the tool only ({@link #callShouldNameOnlyTheToolWhenTheEngineRejectsAnArgument}).
 * </p>
 *
 * <p>Not covered here: the lifecycle of the framework's own components, which each bridge tests in
 * its framework (the shared {@link EmbeddedCapabilities} lifecycle is tested in
 * {@code ikanos-embedded}); and the approval gate itself, whose framework wiring lands with each
 * bridge's approval module. The cases do check that a bridge carries the hints the gate classifies.
 * </p>
 *
 * <p>A bridge that offers code mode also implements {@link #codeModeBridge}; its cases are skipped
 * otherwise.</p>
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

    /**
     * Builds the bridge under test over the meta-tools of {@link EmbeddedCodeMode}, for a bridge
     * that offers code mode. The default returns {@code null}, which skips the code mode cases.
     *
     * @param tools the meta-tools, from {@link EmbeddedCodeMode#tools()}
     * @return the bridge, or {@code null} when the bridge does not offer code mode
     */
    protected EmbeddedBridge codeModeBridge(List<EmbeddedTool> tools) {
        return null;
    }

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
    void bridgeShouldNotShowAToolOnlyTheMcpAppMayCall() throws IOException {
        assertFalse(fleetBridge().toolNames().contains(FleetFixture.REFRESH_VIEW));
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
        BridgeResult result =
                fleetBridge().call(FleetFixture.LIST_SHIPS, "{\"status\":\"active\"}");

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
    void callShouldNameOnlyTheToolWhenTheEngineRejectsAnArgument() throws IOException {
        BridgeResult result = fleetBridge().call(FleetFixture.LIST_SHIPS, "{\"status\":{\"a\":1}}");

        BridgeResult.Failure failure = assertInstanceOf(BridgeResult.Failure.class, result);
        assertTrue(failure.message().contains("Tool '" + FleetFixture.LIST_SHIPS + "' failed"),
                failure.message());
        assertFalse(failure.message().contains("declared type"), failure.message());
        assertTrue(fixture.requests.isEmpty(), "the upstream must not be called");
    }

    @Test
    void hintsShouldCarryTheHintsTheCapabilityDeclares() throws IOException {
        EmbeddedBridge bridge = fleetBridge();

        assertEquals(new ToolHints(true, null), bridge.hints(FleetFixture.LIST_SHIPS));
        assertEquals(new ToolHints(false, true), bridge.hints(FleetFixture.DECOMMISSION_SHIP));
        assertEquals(ToolHints.NONE, bridge.hints(FleetFixture.RENAME_SHIP));
    }

    @ParameterizedTest(name = "{0} -> approval={1}")
    @CsvSource({
        "list-ships,        false",
        "inspect-ship,      false",
        "count-crew,        false",
        "decommission-ship, true",
        "rename-ship,       true"
    })
    void hintsShouldGateEveryToolThatMayBeDestructive(String tool, boolean gated)
            throws IOException {
        assertEquals(gated, ToolApprovalPolicy.requiresApproval(fleetBridge().hints(tool)));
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

    /** A flow that calls a read-only tool and returns only the vessel names. */
    private static final String SHIP_NAMES_FLOW = """
            steps:
              - {name: fleet, type: call, what: list-ships, with: {status: active}}
            mappings:
              - {target: names, value: "$.fleet.ships[*].vessel_name"}
            """;

    /** A flow that calls a tool without hints, which needs approval. */
    private static final String RENAME_FLOW = """
            steps:
              - {name: rename, type: call, what: rename-ship}
            """;

    private EmbeddedBridge codeModeBridge(EmbeddedCodeMode.Builder builder) throws IOException {
        EmbeddedToolCatalog catalog =
                EmbeddedToolCatalog.builder().capabilities(startedFleet(FLEET)).build();
        EmbeddedBridge bridge = codeModeBridge(builder.catalog(catalog).build().tools());
        assumeTrue(bridge != null, "the bridge does not offer code mode");
        return bridge;
    }

    private static String flowArguments(String flow) {
        return "{\"flow\":" + IkanosMappers.json().writeValueAsString(flow)
                + "}";
    }

    @Test
    void codeModeShouldShowTheThreeMetaTools() throws IOException {
        EmbeddedBridge bridge = codeModeBridge(EmbeddedCodeMode.builder());

        assertEquals(List.of("search-tools", "get-schema", "run-flow"), bridge.toolNames());
    }

    @Test
    void runFlowShouldReturnOnlyTheMappedResult() throws IOException {
        EmbeddedBridge bridge = codeModeBridge(EmbeddedCodeMode.builder());

        BridgeResult result = bridge.call("run-flow", flowArguments(SHIP_NAMES_FLOW));

        BridgeResult.Text text = assertInstanceOf(BridgeResult.Text.class, result);
        assertTrue(text.text().contains("Sea Eagle"), text.text());
        assertFalse(text.text().contains("IMO-1"), text.text());
        assertEquals(List.of("GET /ships?status=active"), fixture.requests);
    }

    @Test
    void runFlowShouldRefuseAFlowThatNeedsApprovalWhenTheHarnessTakesNone() throws IOException {
        EmbeddedBridge bridge = codeModeBridge(EmbeddedCodeMode.builder());

        BridgeResult result = bridge.call("run-flow", flowArguments(RENAME_FLOW));

        BridgeResult.VisibleError error = assertInstanceOf(BridgeResult.VisibleError.class, result);
        assertTrue(error.text().contains("approval-required"), error.text());
        assertTrue(fixture.requests.isEmpty(), "the upstream must not be called");
    }

    @Test
    void runFlowShouldRunAFlowOnceWhenTheHarnessApprovesIt() throws IOException {
        List<String> asked = new ArrayList<>();
        EmbeddedBridge bridge = codeModeBridge(EmbeddedCodeMode.builder().approvals(request -> {
            asked.addAll(request.tools());
            return true;
        }));

        BridgeResult result = bridge.call("run-flow", flowArguments(RENAME_FLOW));

        assertInstanceOf(BridgeResult.Text.class, result);
        assertEquals(List.of(FleetFixture.RENAME_SHIP), asked);
        assertEquals(List.of("PUT /renames"), fixture.requests);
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
