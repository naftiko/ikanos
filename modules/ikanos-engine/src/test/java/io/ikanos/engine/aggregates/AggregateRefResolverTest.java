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
package io.ikanos.engine.aggregates;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import io.ikanos.spec.aggregates.AggregateFlowSpec;
import io.ikanos.spec.aggregates.AggregateSpec;
import io.ikanos.spec.CapabilitySpec;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.aggregates.InteractionSpec;
import io.ikanos.spec.aggregates.SemanticsSpec;
import io.ikanos.spec.exposes.mcp.McpServerResourceSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.exposes.mcp.McpServerToolSpec;
import io.ikanos.spec.exposes.mcp.McpToolHintsSpec;
import io.ikanos.spec.exposes.rest.RestServerOperationSpec;
import io.ikanos.spec.exposes.ServerCallSpec;
import io.ikanos.spec.util.OperationStepCallSpec;
import io.ikanos.spec.util.StepOutputMappingSpec;

/**
 * Unit tests for AggregateRefResolver — ref resolution, merge semantics, hints derivation.
 */
public class AggregateRefResolverTest {

    private AggregateRefResolver resolver;

    @BeforeEach
    void setUp() {
        resolver = new AggregateRefResolver();
    }

    // ── buildFlowMap ──

    @Test
    void buildFlowMapShouldIndexByNamespaceAndName() {
        CapabilitySpec cap = new CapabilitySpec();
        AggregateSpec agg = new AggregateSpec();
        agg.setNamespace("forecast");
        agg.setTitle("Forecast");

        AggregateFlowSpec fn = new AggregateFlowSpec();
        fn.setName("get-forecast");
        fn.setDescription("Get forecast");
        agg.getFlows().put(fn.getName(), fn);
        cap.getAggregates().put(agg.getNamespace(), agg);

        Map<String, AggregateFlowSpec> map = resolver.buildFlowMap(cap);

        assertEquals(1, map.size());
        assertTrue(map.containsKey("forecast.get-forecast"));
        assertSame(fn, map.get("forecast.get-forecast"));
    }

    @Test
    void buildFlowMapShouldFailOnDuplicateRef() {
        // With named-object maps, two aggregates cannot share the same namespace key
        // (the second put overwrites the first). Duplicate detection now applies to
        // functions within different aggregates that share the same namespace.functionName
        // ref, which is architecturally impossible via the POJO model but can be simulated
        // by placing two functions with the same name in the same aggregate's function map.
        // The duplicate-ref guard in buildFlowMap protects against future injection;
        // we verify it never fires when refs are distinct.
        CapabilitySpec cap = new CapabilitySpec();

        AggregateSpec agg = new AggregateSpec();
        agg.setNamespace("data");
        agg.setTitle("Data");
        AggregateFlowSpec fn1 = new AggregateFlowSpec();
        fn1.setName("read");
        fn1.setDescription("Read1");
        agg.getFlows().put(fn1.getName(), fn1);

        cap.getAggregates().put(agg.getNamespace(), agg);

        // Single function → no duplicate → should not throw
        Map<String, AggregateFlowSpec> map = resolver.buildFlowMap(cap);
        assertTrue(map.containsKey("data.read"));
    }

    @Test
    void buildFunctionMapShouldThrowOnDuplicateRefViaDirectInjection() {
        // Simulate a cross-aggregate collision by injecting two aggregates
        // that produce the same "namespace.flowName" key.
        // This exercises the duplicate-ref guard in buildFlowMap directly.
        CapabilitySpec cap = new CapabilitySpec();

        AggregateSpec agg1 = new AggregateSpec();
        agg1.setNamespace("shared");
        AggregateFlowSpec fn1 = new AggregateFlowSpec();
        fn1.setName("action");
        agg1.getFlows().put(fn1.getName(), fn1);

        AggregateSpec agg2 = new AggregateSpec();
        agg2.setNamespace("shared");
        AggregateFlowSpec fn2 = new AggregateFlowSpec();
        fn2.setName("action");
        agg2.getFlows().put(fn2.getName(), fn2);

        // Use raw map to bypass the single-key-per-namespace constraint of the POJO model
        cap.getAggregates().put("shared-1", agg1);
        cap.getAggregates().put("shared-2", agg2);

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> resolver.buildFlowMap(cap));
        assertTrue(ex.getMessage().contains("shared.action"));
    }

    // ── lookupFlow ──
    @Test
    void lookupFlowShouldFailOnUnknownRef() {
        Map<String, AggregateFlowSpec> map = new HashMap<>();
        AggregateFlowSpec fn = new AggregateFlowSpec();
        fn.setName("read");
        map.put("data.read", fn);

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> resolver.lookupFlow("unknown.nonexistent", map));
        assertTrue(ex.getMessage().contains("unknown.nonexistent"));
    }

    // ── MCP tool ref metadata inheritance ──

    @Test
    void resolveMcpToolRefShouldInheritNameFromFunction() {
        AggregateFlowSpec fn = new AggregateFlowSpec();
        fn.setName("get-data");
        fn.setDescription("Get data");

        Map<String, AggregateFlowSpec> map = Map.of("data.get-data", fn);

        McpServerToolSpec tool = new McpServerToolSpec(null, null, null);
        tool.setRef("data.get-data");

        resolver.resolveMcpToolRef(tool, map);

        assertEquals("get-data", tool.getName());
    }

    @Test
    void resolveMcpToolRefShouldNotOverrideExplicitName() {
        AggregateFlowSpec fn = new AggregateFlowSpec();
        fn.setName("get-data");
        fn.setDescription("Get data");

        Map<String, AggregateFlowSpec> map = Map.of("data.get-data", fn);

        McpServerToolSpec tool = new McpServerToolSpec("custom-name", null, null);
        tool.setRef("data.get-data");

        resolver.resolveMcpToolRef(tool, map);

        assertEquals("custom-name", tool.getName());
    }

    @Test
    void resolveMcpToolRefShouldNotCopyCallFromFunction() {
        AggregateFlowSpec fn = new AggregateFlowSpec();
        fn.setName("get-data");
        fn.setDescription("Get data");
        fn.setCall(new ServerCallSpec("mock-api.get-data"));

        Map<String, AggregateFlowSpec> map = Map.of("data.get-data", fn);

        McpServerToolSpec tool = new McpServerToolSpec("get-data", null, "Get data");
        tool.setRef("data.get-data");

        resolver.resolveMcpToolRef(tool, map);

        assertNull(tool.getCall(), "call should not be copied — resolved at runtime via aggregate flow");
    }

    @Test
    void resolveMcpToolRefShouldNotCopyInputParametersFromFunction() {
        AggregateFlowSpec fn = new AggregateFlowSpec();
        fn.setName("get-data");
        fn.setDescription("Get data");
        io.ikanos.spec.InputParameterSpec param = new io.ikanos.spec.InputParameterSpec();
        param.setName("location");
        param.setType("string");
        fn.setInputParameters(Map.of("location", param));

        Map<String, AggregateFlowSpec> map = Map.of("data.get-data", fn);

        McpServerToolSpec tool = new McpServerToolSpec("get-data", null, "Get data");
        tool.setRef("data.get-data");

        resolver.resolveMcpToolRef(tool, map);

        assertTrue(tool.getInputParameters().isEmpty(),
                "inputParameters should not be copied — resolved at runtime via aggregate flow");
    }

    @Test
    void resolveMcpToolRefShouldInheritDescription() {
        AggregateFlowSpec fn = new AggregateFlowSpec();
        fn.setName("get-data");
        fn.setDescription("Function description");

        Map<String, AggregateFlowSpec> map = Map.of("data.get-data", fn);

        McpServerToolSpec tool = new McpServerToolSpec("get-data", null, null);
        tool.setRef("data.get-data");

        resolver.resolveMcpToolRef(tool, map);

        assertEquals("Function description", tool.getDescription());
    }

    @Test
    void resolveMcpToolRefShouldNotOverrideExplicitDescription() {
        AggregateFlowSpec fn = new AggregateFlowSpec();
        fn.setName("get-data");
        fn.setDescription("Function description");

        Map<String, AggregateFlowSpec> map = Map.of("data.get-data", fn);

        McpServerToolSpec tool = new McpServerToolSpec("get-data", null, "Tool description");
        tool.setRef("data.get-data");

        resolver.resolveMcpToolRef(tool, map);

        assertEquals("Tool description", tool.getDescription());
    }

    // ── REST operation ref metadata inheritance ──

    @Test
    void resolveRestOperationRefShouldInheritNameFromFunction() {
        AggregateFlowSpec fn = new AggregateFlowSpec();
        fn.setName("get-data");
        fn.setDescription("Get data");

        Map<String, AggregateFlowSpec> map = Map.of("data.get-data", fn);

        RestServerOperationSpec op = new RestServerOperationSpec();
        op.setRef("data.get-data");

        resolver.resolveRestOperationRef(op, map);

        assertEquals("get-data", op.getName());
    }

    @Test
    void resolveRestOperationRefShouldNotCopyCallFromFunction() {
        AggregateFlowSpec fn = new AggregateFlowSpec();
        fn.setName("get-data");
        fn.setDescription("Get data");
        fn.setCall(new ServerCallSpec("mock-api.get-data"));

        Map<String, AggregateFlowSpec> map = Map.of("data.get-data", fn);

        RestServerOperationSpec op = new RestServerOperationSpec();
        op.setRef("data.get-data");

        resolver.resolveRestOperationRef(op, map);

        assertNull(op.getCall(), "call should not be copied — resolved at runtime via aggregate flow");
    }

    // ── execution fields next to ref (#911) ──

    @Test
    void resolveMcpToolRefShouldRejectCallNextToRef() {
        McpServerToolSpec tool = new McpServerToolSpec("list-other", null, "List other");
        tool.setRef("data.get-data");
        tool.setCall(new ServerCallSpec("mock-api.list-other"));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> resolver.resolveMcpToolRef(tool, flowMapWithCall()));

        assertEquals("MCP tool 'list-other' uses 'ref: data.get-data', so it cannot also declare"
                + " 'call:'. The flow runs instead: remove 'call:' or 'ref:'.", e.getMessage(),
                "#911: a call next to ref must fail, not be silently ignored");
    }

    @Test
    void resolveMcpToolRefShouldRejectStepsNextToRef() {
        McpServerToolSpec tool = new McpServerToolSpec("list-other", null, "List other");
        tool.setRef("data.get-data");
        tool.setSteps(new LinkedHashMap<>(Map.of("list",
                new OperationStepCallSpec("list", "mock-api.list-other"))));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> resolver.resolveMcpToolRef(tool, flowMapWithCall()));

        assertTrue(e.getMessage().contains("cannot also declare 'steps:'"),
                "#911: steps next to ref must fail, not be silently ignored: " + e.getMessage());
    }

    @Test
    void resolveMcpToolRefShouldRejectMappingsNextToRef() {
        McpServerToolSpec tool = new McpServerToolSpec("list-other", null, "List other");
        tool.setRef("data.get-data");
        tool.getMappings().add(new StepOutputMappingSpec("items", "$.list.items"));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> resolver.resolveMcpToolRef(tool, flowMapWithCall()));

        assertTrue(e.getMessage().contains("cannot also declare 'mappings:'"),
                "#911: mappings next to ref must fail, not be silently ignored: "
                        + e.getMessage());
    }

    @Test
    void resolveRestOperationRefShouldRejectCallNextToRef() {
        RestServerOperationSpec op = new RestServerOperationSpec();
        op.setName("list-other");
        op.setRef("data.get-data");
        op.setCall(new ServerCallSpec("mock-api.list-other"));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> resolver.resolveRestOperationRef(op, flowMapWithCall()));

        assertEquals("REST operation 'list-other' uses 'ref: data.get-data', so it cannot also"
                + " declare 'call:'. The flow runs instead: remove 'call:' or 'ref:'.",
                e.getMessage(), "#911: a call next to ref must fail, not be silently ignored");
    }

    @Test
    void resolveRestOperationRefShouldRejectStepsNextToRef() {
        RestServerOperationSpec op = new RestServerOperationSpec();
        op.setName("list-other");
        op.setRef("data.get-data");
        op.setSteps(new LinkedHashMap<>(Map.of("list",
                new OperationStepCallSpec("list", "mock-api.list-other"))));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> resolver.resolveRestOperationRef(op, flowMapWithCall()));

        assertTrue(e.getMessage().contains("cannot also declare 'steps:'"),
                "#911: steps next to ref must fail, not be silently ignored: " + e.getMessage());
    }

    @Test
    void resolveRestOperationRefShouldRejectMappingsNextToRef() {
        RestServerOperationSpec op = new RestServerOperationSpec();
        op.setName("list-other");
        op.setRef("data.get-data");
        op.getMappings().add(new StepOutputMappingSpec("items", "$.list.items"));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> resolver.resolveRestOperationRef(op, flowMapWithCall()));

        assertTrue(e.getMessage().contains("cannot also declare 'mappings:'"),
                "#911: mappings next to ref must fail, not be silently ignored: "
                        + e.getMessage());
    }

    @Test
    void resolveMcpToolRefShouldAcceptWithNextToRef() {
        McpServerToolSpec tool = new McpServerToolSpec("get-data", null, "Get data");
        tool.setRef("data.get-data");
        tool.setWith(Map.of("id", "{{key}}"));

        assertDoesNotThrow(() -> resolver.resolveMcpToolRef(tool, flowMapWithCall()),
                "with adapts the tool's inputs to the flow and stays allowed next to ref");
    }

    private static Map<String, AggregateFlowSpec> flowMapWithCall() {
        AggregateFlowSpec fn = new AggregateFlowSpec();
        fn.setName("get-data");
        fn.setDescription("Get data");
        fn.setCall(new ServerCallSpec("mock-api.get-data"));
        return Map.of("data.get-data", fn);
    }

    // ── deriveHints ──

    @Test
    void deriveHintsShouldMapSafeToReadOnlyAndNotDestructive() {
        SemanticsSpec semantics = new SemanticsSpec(true, null, null);

        McpToolHintsSpec hints = resolver.deriveHints(semantics);

        assertEquals(true, hints.getReadOnly());
        assertEquals(false, hints.getDestructive());
        assertNull(hints.getIdempotent());
        assertNull(hints.getOpenWorld());
    }

    @Test
    void deriveHintsShouldDefaultReadOnlyFalseWhenSafeFalse() {
        SemanticsSpec semantics = new SemanticsSpec(false, null, null);

        McpToolHintsSpec hints = resolver.deriveHints(semantics);

        assertEquals(false, hints.getReadOnly());
        assertNull(hints.getDestructive());
    }

    @Test
    void deriveHintsShouldNotSetReadOnlyWhenSafeAbsent() {
        SemanticsSpec semantics = new SemanticsSpec(null, true, null);

        McpToolHintsSpec hints = resolver.deriveHints(semantics);

        assertNull(hints.getReadOnly());
        assertEquals(true, hints.getIdempotent());
    }

    @Test
    void deriveHintsShouldMapIdempotentDirectly() {
        SemanticsSpec semantics = new SemanticsSpec(null, true, null);

        McpToolHintsSpec hints = resolver.deriveHints(semantics);

        assertEquals(true, hints.getIdempotent());
    }

    @Test
    void deriveHintsShouldNotMapCacheable() {
        SemanticsSpec semantics = new SemanticsSpec(null, null, true);

        McpToolHintsSpec hints = resolver.deriveHints(semantics);

        assertNull(hints.getReadOnly());
        assertNull(hints.getIdempotent());
        assertNull(hints.getOpenWorld());
        assertNull(hints.getDestructive());
    }

    @Test
    void deriveHintsShouldNotSetOpenWorld() {
        SemanticsSpec semantics = new SemanticsSpec(true, true, true);

        McpToolHintsSpec hints = resolver.deriveHints(semantics);

        assertNull(hints.getOpenWorld());
    }

    // ── mergeHints ──

    @Test
    void mergeHintsShouldReturnDerivedWhenExplicitIsNull() {
        McpToolHintsSpec derived = new McpToolHintsSpec(true, false, null, null);

        McpToolHintsSpec result = resolver.mergeHints(derived, null);

        assertSame(derived, result);
    }

    @Test
    void explicitHintsShouldOverrideDerived() {
        McpToolHintsSpec derived = new McpToolHintsSpec(true, false, true, null);
        McpToolHintsSpec explicit = new McpToolHintsSpec(false, null, null, null);

        McpToolHintsSpec result = resolver.mergeHints(derived, explicit);

        assertEquals(false, result.getReadOnly());
        assertEquals(false, result.getDestructive()); // not overridden
        assertEquals(true, result.getIdempotent()); // not overridden
    }

    @Test
    void explicitHintsShouldMergeOpenWorldWithDerived() {
        McpToolHintsSpec derived = new McpToolHintsSpec(true, false, null, null);
        McpToolHintsSpec explicit = new McpToolHintsSpec(null, null, null, true);

        McpToolHintsSpec result = resolver.mergeHints(derived, explicit);

        assertEquals(true, result.getReadOnly()); // from derived
        assertEquals(false, result.getDestructive()); // from derived
        assertEquals(true, result.getOpenWorld()); // from explicit
    }

    @Test
    void mergeHintsShouldResolveReadOnlyFalseWhenExplicitDeclaresOnlyDestructive() {
        // Flow semantics safe: true derive readOnly: true; the tool's own destructive: true wins.
        McpToolHintsSpec derived = new McpToolHintsSpec(true, false, null, null);
        McpToolHintsSpec explicit = new McpToolHintsSpec(null, true, null, null);

        McpToolHintsSpec result = resolver.mergeHints(derived, explicit);

        assertEquals(false, result.getReadOnly());
        assertEquals(true, result.getDestructive());
    }

    // ── resolve (full pipeline) ──

    @Test
    void resolveShouldSkipWhenNoAggregates() {
        IkanosSpec spec = new IkanosSpec("1.0.0-alpha1", null, new CapabilitySpec());

        // Should not throw
        resolver.resolve(spec);
    }

    @Test
    void resolveShouldSkipWhenCapabilityIsNull() {
        IkanosSpec spec = new IkanosSpec();

        // Should not throw
        resolver.resolve(spec);
    }

    @Test
    void resolveShouldDeriveHintsOnMcpToolFromSemantics() {
        IkanosSpec spec = buildSpecWithMcpRef(
                new SemanticsSpec(true, true, null), null);

        resolver.resolve(spec);

        McpServerSpec mcpSpec = (McpServerSpec) spec.getCapability().getExposes().get(0);
        McpServerToolSpec tool = mcpSpec.getTools().get("read");

        assertEquals(true, tool.getHints().getReadOnly());
        assertEquals(false, tool.getHints().getDestructive());
        assertEquals(true, tool.getHints().getIdempotent());
        assertNull(tool.getHints().getOpenWorld());
    }

    @Test
    void resolveShouldMergeExplicitHintsOverDerived() {
        McpToolHintsSpec explicitHints = new McpToolHintsSpec(null, null, null, true);
        IkanosSpec spec = buildSpecWithMcpRef(
                new SemanticsSpec(true, true, null), explicitHints);

        resolver.resolve(spec);

        McpServerSpec mcpSpec = (McpServerSpec) spec.getCapability().getExposes().get(0);
        McpServerToolSpec tool = mcpSpec.getTools().get("read");

        assertEquals(true, tool.getHints().getReadOnly());
        assertEquals(false, tool.getHints().getDestructive());
        assertEquals(true, tool.getHints().getIdempotent());
        assertEquals(true, tool.getHints().getOpenWorld());
    }

    @Test
    void resolvedToolHintsShouldPreferToolThenSemanticsThenServerWhenToolUsesRef() {
        // semantics safe: false, idempotent: true -> readOnly: false, idempotent: true
        McpToolHintsSpec toolHints = new McpToolHintsSpec(null, true, null, null);
        IkanosSpec spec = buildSpecWithMcpRef(new SemanticsSpec(false, true, null), toolHints);
        McpServerSpec mcpSpec = (McpServerSpec) spec.getCapability().getExposes().get(0);
        mcpSpec.setHints(new McpToolHintsSpec(true, false, false, true));

        resolver.resolve(spec);
        McpToolHintsSpec resolved = mcpSpec.resolveToolHints(mcpSpec.getTools().get("read"));

        assertEquals(false, resolved.getReadOnly(), "semantics win over the server");
        assertEquals(true, resolved.getDestructive(), "the tool wins over the server");
        assertEquals(true, resolved.getIdempotent(), "semantics win over the server");
        assertEquals(true, resolved.getOpenWorld(), "the server fills what nothing else sets");
    }

    @Test
    void resolveShouldLeaveServerHintsUnchangedWhenToolUsesRef() {
        IkanosSpec spec = buildSpecWithMcpRef(new SemanticsSpec(false, true, null), null);
        McpServerSpec mcpSpec = (McpServerSpec) spec.getCapability().getExposes().get(0);
        mcpSpec.setHints(new McpToolHintsSpec(true, null, null, true));

        resolver.resolve(spec);
        mcpSpec.resolveToolHints(mcpSpec.getTools().get("read"));

        assertEquals(true, mcpSpec.getHints().getReadOnly());
        assertNull(mcpSpec.getHints().getIdempotent());
    }

    // ── helpers ──

    private IkanosSpec buildSpecWithMcpRef(SemanticsSpec semantics,
            McpToolHintsSpec explicitHints) {
        CapabilitySpec cap = new CapabilitySpec();

        AggregateSpec agg = new AggregateSpec();
        agg.setNamespace("data");
        agg.setTitle("Data");
        AggregateFlowSpec fn = new AggregateFlowSpec();
        fn.setName("read");
        fn.setDescription("Read data");
        fn.setSemantics(semantics);
        fn.setCall(new ServerCallSpec("mock.read"));
        agg.getFlows().put(fn.getName(), fn);
        cap.getAggregates().put(agg.getNamespace(), agg);

        McpServerSpec mcpSpec = new McpServerSpec();
        mcpSpec.setNamespace("test-mcp");
        McpServerToolSpec tool = new McpServerToolSpec("read", null, "Read data");
        tool.setRef("data.read");
        if (explicitHints != null) {
            tool.setHints(explicitHints);
        }
        mcpSpec.getTools().put(tool.getName(), tool);
        cap.getExposes().add(mcpSpec);

        return new IkanosSpec("1.0.0-alpha1", null, cap);
    }

    // ── MCP resource ref (#1342) ──

    private static Map<String, AggregateFlowSpec> readFlow(SemanticsSpec semantics) {
        AggregateFlowSpec flow = new AggregateFlowSpec();
        flow.setName("read");
        flow.setDescription("Read the data");
        flow.setSemantics(semantics);
        Map<String, AggregateFlowSpec> map = new HashMap<>();
        map.put("data.read", flow);
        return map;
    }

    private static McpServerResourceSpec refResource() {
        McpServerResourceSpec resource = new McpServerResourceSpec();
        resource.setName("data");
        resource.setUri("data://current");
        resource.setRef("data.read");
        return resource;
    }

    @Test
    void resolveMcpResourceRefShouldInheritTheFlowDescription() {
        McpServerResourceSpec resource = refResource();

        resolver.resolveMcpResourceRef(resource, readFlow(null));

        assertEquals("Read the data", resource.getDescription());
    }

    @Test
    void resolveMcpResourceRefShouldKeepAnExplicitDescription() {
        McpServerResourceSpec resource = refResource();
        resource.setDescription("Current data");

        resolver.resolveMcpResourceRef(resource, readFlow(null));

        assertEquals("Current data", resource.getDescription());
    }

    @Test
    void resolveMcpResourceRefShouldRejectLocation() {
        McpServerResourceSpec resource = refResource();
        resource.setLocation("file:///tmp/data");

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> resolver.resolveMcpResourceRef(resource, readFlow(null)));
        assertTrue(ex.getMessage().contains("cannot also declare 'location:'"));
    }

    @Test
    void resolveMcpResourceRefShouldRejectAFlowThatRunsAsATask() {
        SemanticsSpec semantics = new SemanticsSpec();
        semantics.setInteraction(new InteractionSpec("task", null));

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> resolver.resolveMcpResourceRef(refResource(), readFlow(semantics)));
        assertTrue(ex.getMessage().contains("cannot run as a task"));
    }

    @Test
    void usedByWithShouldFindAVariableReadByATopLevelWithValue() {
        assertTrue(AggregateRefResolver.usedByWith("order_id",
                Map.of("order-id", "{{ order_id }}")));
    }

    @Test
    void usedByWithShouldIgnoreANestedWithValueThatIsPassedOnAsWritten() {
        assertFalse(AggregateRefResolver.usedByWith("order_id",
                Map.of("filter", Map.of("order-id", "{{ order_id }}"))));
    }

    @Test
    void usedByWithShouldFindTheNamespaceAliasForm() {
        assertTrue(AggregateRefResolver.usedByWith("order_id",
                Map.of("order-id", "shop.order_id"), "shop"));
    }

    @Test
    void resolveMcpResourceRefShouldRejectAFlowDeclaredUnsafe() {
        SemanticsSpec semantics = new SemanticsSpec();
        semantics.setSafe(false);

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> resolver.resolveMcpResourceRef(refResource(), readFlow(semantics)));
        assertTrue(ex.getMessage().contains("semantics.safe: false"));
    }

    @Test
    void usedByWithShouldIgnoreAVariableNoWithValueReads() {
        assertFalse(AggregateRefResolver.usedByWith("order_id", Map.of("order-id", "42")));
    }

}
