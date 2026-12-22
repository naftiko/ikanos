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

import static org.junit.jupiter.api.Assertions.assertFalse;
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
import io.ikanos.spec.util.OperationStepAwaitSpec;
import io.ikanos.spec.util.IkanosMetaSchemaFactory;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.JsonNode;

/** The {@code onTimeout} of an {@code await} step (plan item 22, D6): what the schema accepts. */
class AwaitStepSchemaValidationTest {

    private static Schema schema;

    @BeforeAll
    static void loadSchema() throws Exception {
        InputStream schemaStream = AwaitStepSchemaValidationTest.class.getClassLoader()
                .getResourceAsStream("schemas/ikanos-schema.json");
        JsonNode schemaNode = IkanosMappers.json().readTree(schemaStream);
        schema = IkanosMetaSchemaFactory.getInstance(SpecificationVersion.DRAFT_2020_12)
                .getSchema(schemaNode);
    }

    private static String capability(String onTimeout) {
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
                      flows:
                        clear:
                          description: Clears a departed ship
                          on:
                            event: voyages.ship-departed
                            with: { imo: "$.data.imo" }
                          inputParameters:
                            imo: { type: string, description: The ship }
                          steps:
                            - name: wait-berth
                              type: await
                              event: voyages.ship-departed
                              match: "event.data.imo == imo"
                              timeoutMs: 60000
                %s
                  exposes:
                    - type: control
                      port: 9090
                """.formatted(VersionHelper.getSchemaVersion(), onTimeout == null ? ""
                : "              onTimeout: " + onTimeout);
    }

    private static List<Error> validate(String onTimeout) throws Exception {
        return schema.validate(IkanosMappers.yaml().readTree(capability(onTimeout)));
    }

    @Test
    void schemaShouldAcceptOnTimeoutFailOrContinueAndReadIt() throws Exception {
        assertTrue(validate(null).isEmpty(), validate(null).toString());
        assertTrue(validate("fail").isEmpty(), validate("fail").toString());
        assertTrue(validate("continue").isEmpty(), validate("continue").toString());
        IkanosSpec spec = IkanosMappers.yaml().readValue(capability("continue"),
                IkanosSpec.class);
        OperationStepAwaitSpec step = (OperationStepAwaitSpec) spec.getCapability()
                .getAggregates().values().iterator().next().getFlows().values().iterator()
                .next().getSteps().values().iterator().next();
        assertTrue(step.continuesOnTimeout());
    }

    @Test
    void schemaShouldRefuseAnotherOnTimeout() throws Exception {
        assertFalse(validate("retry").isEmpty());
    }
}
