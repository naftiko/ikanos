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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import io.ikanos.Capability;
import io.ikanos.engine.util.OperationStepExecutor;
import io.ikanos.spec.scripting.OperationStepScriptSpec;
import io.ikanos.spec.util.OperationStepCallSpec;
import io.ikanos.spec.util.OperationStepSpec;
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
}
