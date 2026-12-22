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
package io.ikanos.spec.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.util.List;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SpecificationVersion;

import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.IkanosMetaSchemaFactory;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.JsonNode;

/**
 * The stateful options of a flow trigger (correlation, window, debounce, throttle): what the
 * schema accepts, the bounds it requires (B7), and how they read.
 */
class StatefulTriggerSchemaValidationTest {

    private static Schema schema;

    @BeforeAll
    static void loadSchema() throws Exception {
        InputStream schemaStream = StatefulTriggerSchemaValidationTest.class.getClassLoader()
                .getResourceAsStream("schemas/ikanos-schema.json");
        JsonNode schemaNode = IkanosMappers.json().readTree(schemaStream);
        schema = IkanosMetaSchemaFactory.getInstance(SpecificationVersion.DRAFT_2020_12)
                .getSchema(schemaNode);
    }

    private static String capability(String on) {
        return """
                ikanos: "%s"
                capability:
                  aggregates:
                    - title: Voyages
                      namespace: voyages
                      events:
                        ship-departed:
                          description: A ship left its berth
                          outputParameters:
                            imo: { type: string }
                        ship-cleared:
                          description: A ship was cleared
                          outputParameters:
                            imo: { type: string }
                      flows:
                        track:
                          description: Tracks the ships
                          on:
                %s
                          inputParameters:
                            imo: { type: string, description: The ship }
                          steps:
                            - name: noop
                              type: emit
                              event: voyages.ship-cleared
                              with: { imo: "{{imo}}" }
                  exposes:
                    - type: control
                      port: 9090
                """.formatted(VersionHelper.getSchemaVersion(), on);
    }

    private static List<Error> validate(String on) throws Exception {
        return schema.validate(IkanosMappers.yaml().readTree(capability(on)));
    }

    private static FlowTriggerSpec read(String on) {
        IkanosSpec spec = IkanosMappers.yaml().readValue(capability(on), IkanosSpec.class);
        return spec.getCapability().getAggregates().values().iterator().next().getFlows()
                .values().iterator().next().getOn();
    }

    private static final String CORRELATE = """
                            events: [voyages.ship-departed, voyages.ship-cleared]
                            correlate: "$.data.imo"
                            complete: all
                            withinMs: 60000
                            onTimeout: start
                            maxEvents: 10
                            onOverflow: drop-oldest
                            with: { imo: "$.correlation.key" }
            """;

    /** {@link #CORRELATE} without the line of {@code field}. */
    private static String without(String field) {
        return CORRELATE.lines().filter(line -> !line.strip().startsWith(field + ":"))
                .map(line -> line + "\n").reduce("", String::concat);
    }

    @Test
    void schemaShouldAcceptACorrelationAndReadIt() throws Exception {
        assertEquals(List.of(), validate(CORRELATE));
        FlowTriggerSpec on = read(CORRELATE);
        assertEquals("$.data.imo", on.getCorrelate());
        assertTrue(on.isCompleteAll());
        assertNull(on.getCompleteCount());
        assertTrue(on.startsOnTimeout());
        assertTrue(on.dropsOldest());
        assertEquals("correlate", on.getStatefulOption());

        FlowTriggerSpec counted = read(CORRELATE.replace("complete: all", "complete: { count: 2 }"));
        assertEquals(2, counted.getCompleteCount());
        assertNull(counted.getCompletePredicate());
        FlowTriggerSpec predicated = read(CORRELATE.replace("complete: all",
                "complete: \"correlation.count > 1\""));
        assertEquals("correlation.count > 1", predicated.getCompletePredicate());
        assertFalse(predicated.isCompleteAll());
    }

    @Test
    void schemaShouldRequireTheBoundsOfACorrelation() throws Exception {
        assertFalse(validate(without("withinMs")).isEmpty());
        assertFalse(validate(without("maxEvents")).isEmpty());
        assertFalse(validate(without("complete")).isEmpty());
        assertFalse(validate(CORRELATE.replace("maxEvents: 10", "maxEvents: 10001")).isEmpty());
        assertFalse(validate(CORRELATE.replace("complete: all", "complete: { count: 0 }"))
                .isEmpty());
    }

    @Test
    void schemaShouldAcceptEachWindowAndReadIt() throws Exception {
        for (String window : List.of("{ kind: tumbling, sizeMs: 1000 }",
                "{ kind: hopping, sizeMs: 1000, advanceMs: 500 }",
                "{ kind: sliding, sizeMs: 1000 }", "{ kind: session, sizeMs: 1000 }")) {
            String on = """
                            event: voyages.ship-departed
                            window: %s
                            groupBy: "$.data.imo"
                            maxEvents: 100
                            with: { imo: "$.window.key" }
                """.formatted(window);
            assertEquals(List.of(), validate(on), window);
            assertEquals("window", read(on).getStatefulOption());
        }
        FlowTriggerSpec hopping = read("""
                            event: voyages.ship-departed
                            window: { kind: hopping, sizeMs: 1000, advanceMs: 500 }
                            maxEvents: 100
                """);
        assertEquals(EventWindowSpec.HOPPING, hopping.getWindow().getKind());
        assertEquals(500L, hopping.getWindow().getAdvanceMs());
    }

    @Test
    void schemaShouldRefuseAWindowWithoutItsBoundOrWithTheWrongFields() throws Exception {
        assertFalse(validate("""
                            event: voyages.ship-departed
                            window: { kind: tumbling, sizeMs: 1000 }
                """).isEmpty(), "maxEvents is required");
        assertFalse(validate("""
                            event: voyages.ship-departed
                            window: { kind: hopping, sizeMs: 1000 }
                            maxEvents: 10
                """).isEmpty(), "a hopping window advances");
        assertFalse(validate("""
                            event: voyages.ship-departed
                            window: { kind: tumbling, sizeMs: 1000, advanceMs: 10 }
                            maxEvents: 10
                """).isEmpty(), "only a hopping window advances");
        assertFalse(validate("""
                            event: voyages.ship-departed
                            window: { kind: rolling, sizeMs: 1000 }
                            maxEvents: 10
                """).isEmpty());
    }

    @Test
    void schemaShouldAcceptDebounceAndThrottleAndRefuseCorrelationFieldsAlone() throws Exception {
        assertEquals(List.of(), validate("""
                            event: voyages.ship-departed
                            groupBy: "$.data.imo"
                            debounce: 1000
                """));
        assertEquals(List.of(), validate("""
                            event: voyages.ship-departed
                            throttle: 1000
                """));
        assertEquals("throttle", read("""
                            event: voyages.ship-departed
                            throttle: 1000
                """).getStatefulOption());
        assertFalse(validate("""
                            event: voyages.ship-departed
                            withinMs: 1000
                """).isEmpty(), "withinMs needs correlate");
    }
}
