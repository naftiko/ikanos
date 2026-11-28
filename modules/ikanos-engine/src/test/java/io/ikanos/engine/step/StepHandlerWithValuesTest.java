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
package io.ikanos.engine.step;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import io.ikanos.Capability;
import io.ikanos.engine.util.OperationStepExecutor;
import io.ikanos.spec.scripting.OperationStepScriptSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.OperationStepCallSpec;
import io.ikanos.spec.util.OperationStepLookupSpec;
import io.ikanos.spec.util.OperationStepSpec;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.StringNode;

/**
 * A step handler receives the step's {@code with} values resolved, for every step type that has a
 * {@code with} block, and they do not leak into the parameters of later steps (#1149).
 */
class StepHandlerWithValuesTest {

    private static Capability capabilityWithHandlers(String stepName,
            AtomicReference<StepHandlerContext> seen, String otherStep,
            AtomicReference<StepHandlerContext> otherSeen) {
        Capability.Builder builder = Capability.builder()
                .loadFromClasspath("/embedding/embedding-capability.yaml")
                .stepHandler(stepName, ctx -> {
                    seen.set(ctx);
                    return StringNode.valueOf("handled");
                });
        if (otherStep != null) {
            builder.stepHandler(otherStep, ctx -> {
                otherSeen.set(ctx);
                return StringNode.valueOf("handled");
            });
        }
        return builder.build();
    }

    @Test
    void callStepHandlerShouldReceiveMustacheResolvedWithValues() {
        AtomicReference<StepHandlerContext> seen = new AtomicReference<>();
        OperationStepExecutor executor = new OperationStepExecutor(
                capabilityWithHandlers("get-ship", seen, null, null));
        OperationStepCallSpec step = new OperationStepCallSpec("get-ship", "registry.get-ship",
                Map.of("imo_number", "{{imo}}", "limit", 5));
        Map<String, Object> params = new HashMap<>(Map.of("imo", "IMO-9321483"));

        executor.executeSteps(Map.of(step.getName(), step), params);

        assertNotNull(seen.get());
        assertEquals(Map.of("imo_number", "IMO-9321483", "limit", 5), seen.get().withValues());
    }

    @Test
    void callStepHandlerShouldReceiveNamespaceReferencesResolved() {
        AtomicReference<StepHandlerContext> seen = new AtomicReference<>();
        OperationStepExecutor executor = new OperationStepExecutor(
                capabilityWithHandlers("get-ship", seen, null, null));
        OperationStepCallSpec step = new OperationStepCallSpec("get-ship", "registry.get-ship",
                Map.of("imo_number", "voyage.imo"));
        Map<String, Object> params = new HashMap<>(Map.of("imo", "IMO-9321483"));

        executor.executeSteps(Map.of(step.getName(), step), params, "voyage");

        assertEquals(Map.of("imo_number", "IMO-9321483"), seen.get().withValues());
    }

    @Test
    void scriptStepHandlerShouldReceiveResolvedWithValues() {
        AtomicReference<StepHandlerContext> seen = new AtomicReference<>();
        OperationStepExecutor executor = new OperationStepExecutor(
                capabilityWithHandlers("estimate", seen, null, null));
        OperationStepScriptSpec step = new OperationStepScriptSpec("estimate", "javascript",
                "file:///app/scripts", "estimate.js", null,
                Map.of("distance", "{{distance}}", "unit", "nm"));
        Map<String, Object> params = new HashMap<>(Map.of("distance", 420));

        executor.executeSteps(Map.of(step.getName(), step), params);

        assertNotNull(seen.get());
        assertEquals(Map.of("distance", 420, "unit", "nm"), seen.get().withValues());
    }

    @Test
    void handlerShouldStillReadResolvedWithValuesThroughInputParameter() {
        AtomicReference<StepHandlerContext> seen = new AtomicReference<>();
        OperationStepExecutor executor = new OperationStepExecutor(
                capabilityWithHandlers("get-ship", seen, null, null));
        OperationStepCallSpec step = new OperationStepCallSpec("get-ship", "registry.get-ship",
                Map.of("imo_number", "{{imo}}"));
        Map<String, Object> params = new HashMap<>(Map.of("imo", "IMO-9321483"));

        executor.executeSteps(Map.of(step.getName(), step), params);

        assertEquals("IMO-9321483", seen.get().inputParameter("imo_number"));
        assertEquals("IMO-9321483", seen.get().inputParameter("imo"));
    }

    @Test
    void withValuesShouldNotLeakIntoLaterSteps() {
        AtomicReference<StepHandlerContext> first = new AtomicReference<>();
        AtomicReference<StepHandlerContext> second = new AtomicReference<>();
        OperationStepExecutor executor = new OperationStepExecutor(
                capabilityWithHandlers("get-ship", first, "get-port", second));
        OperationStepCallSpec getShip = new OperationStepCallSpec("get-ship",
                "registry.get-ship", Map.of("imo_number", "{{imo}}"));
        OperationStepCallSpec getPort = new OperationStepCallSpec("get-port",
                "registry.get-port", Map.of("port", "{{port}}"));
        LinkedHashMap<String, OperationStepSpec> steps = new LinkedHashMap<>();
        steps.put(getShip.getName(), getShip);
        steps.put(getPort.getName(), getPort);
        Map<String, Object> params = new HashMap<>(Map.of("imo", "IMO-9321483", "port", "NOOSL"));

        executor.executeSteps(steps, params);

        assertEquals(Map.of("port", "NOOSL"), second.get().withValues());
        assertFalse(second.get().inputParameters().containsKey("imo_number"),
                "get-ship's with values are not parameters of get-port");
        assertTrue(second.get().inputParameters().containsKey("imo"));
    }

    @Test
    void stepWithoutWithShouldGiveEmptyWithValues() {
        AtomicReference<StepHandlerContext> seen = new AtomicReference<>();
        OperationStepExecutor executor = new OperationStepExecutor(
                capabilityWithHandlers("get-ship", seen, null, null));
        OperationStepCallSpec step = new OperationStepCallSpec("get-ship", "registry.get-ship");

        executor.executeSteps(Map.of(step.getName(), step), new HashMap<>());

        assertTrue(seen.get().withValues().isEmpty());
    }

    @Test
    void callStepHandlerShouldNotReceiveWithKeyWhoseValueIsAbsent() {
        AtomicReference<StepHandlerContext> seen = new AtomicReference<>();
        OperationStepExecutor executor = new OperationStepExecutor(
                capabilityWithHandlers("get-ship", seen, null, null));
        OperationStepCallSpec step = new OperationStepCallSpec("get-ship", "registry.get-ship",
                Map.of("imo", "{{missing}}"));
        Map<String, Object> params = new HashMap<>(Map.of("imo", "IMO-9321483"));

        executor.executeSteps(Map.of(step.getName(), step), params);

        assertFalse(seen.get().withValues().containsKey("imo"));
        assertNull(seen.get().inputParameter("imo"),
                "the absent value removes the key, as for the call step's request");
    }

    @Test
    void scriptStepHandlerShouldResolveWithValuesFromLookupOutputs() {
        AtomicReference<StepHandlerContext> seen = new AtomicReference<>();
        ArrayNode ports = IkanosMappers.json().createArrayNode();
        ports.addObject().put("name", "Oslo").put("code", "NOOSL");
        ports.addObject().put("name", "Rotterdam").put("code", "NLRTM");
        Capability capability = Capability.builder()
                .loadFromClasspath("/embedding/embedding-capability.yaml")
                .stepHandler("listPorts", ctx -> ports)
                .stepHandler("estimate", ctx -> {
                    seen.set(ctx);
                    return StringNode.valueOf("handled");
                })
                .build();
        OperationStepExecutor executor = new OperationStepExecutor(capability);
        OperationStepCallSpec listPorts =
                new OperationStepCallSpec("listPorts", "registry.list-ports");
        OperationStepLookupSpec findPort = new OperationStepLookupSpec("findPort", "listPorts",
                "name", "{{port_name}}", List.of("code"));
        OperationStepScriptSpec estimate = new OperationStepScriptSpec("estimate", "javascript",
                "file:///app/scripts", "estimate.js", null, Map.of("port", "{{findPort.code}}"));
        LinkedHashMap<String, OperationStepSpec> steps = new LinkedHashMap<>();
        steps.put(listPorts.getName(), listPorts);
        steps.put(findPort.getName(), findPort);
        steps.put(estimate.getName(), estimate);
        Map<String, Object> params = new HashMap<>(Map.of("port_name", "Rotterdam"));

        executor.executeSteps(steps, params);

        assertNotNull(seen.get());
        assertEquals(Map.of("port", "NLRTM"), seen.get().withValues());
        assertEquals("NLRTM", seen.get().inputParameter("port"));
        assertFalse(seen.get().inputParameters().containsKey("findPort"),
                "a lookup output is only in stepOutputs()");
        assertNotNull(seen.get().stepOutput("findPort"));
    }
}
