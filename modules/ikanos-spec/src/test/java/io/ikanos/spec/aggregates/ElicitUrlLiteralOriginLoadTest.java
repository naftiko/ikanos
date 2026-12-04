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
package io.ikanos.spec.aggregates;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.OperationStepElicitSpec;
import io.ikanos.spec.util.VersionHelper;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

/** A URL mode {@code elicit} step whose scheme or host reads a value fails to load. */
class ElicitUrlLiteralOriginLoadTest {

    private static final ObjectMapper MAPPER =
            IkanosMappers.yamlBuilder().findAndAddModules().build();

    private static String capability(String url) {
        return """
                ikanos: "%s"
                capability:
                  exposes: []
                  consumes: []
                  aggregates:
                    billing:
                      flows:
                        pay:
                          description: Add a payment method
                          steps:
                            - name: payment
                              type: elicit
                              mode: url
                              message: Add a payment method.
                              url: "%s"
                              check:
                                type: call
                                what: payments.get-setup-status
                              outputParameters:
                                paymentMethodId:
                                  type: string
                """.formatted(VersionHelper.getSchemaVersion(), url);
    }

    @Test
    void aTemplateThatReadsTheHostShouldFailToLoad() {
        Exception e = assertThrows(Exception.class, () -> MAPPER.readValue(
                capability("https://{{tenant_host}}/setup"), IkanosSpec.class));
        assertTrue(causes(e).contains("scheme and host"), causes(e));
    }

    /** The messages of an exception and its causes: the loader wraps what a setter throws. */
    private static String causes(Throwable e) {
        StringBuilder text = new StringBuilder();
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            text.append(cause.getMessage()).append('\n');
        }
        return text.toString();
    }

    @Test
    void aTemplateThatReadsTheSchemeShouldFailToLoad() {
        assertThrows(Exception.class, () -> MAPPER.readValue(
                capability("{{scheme}}://billing.example.com/setup"), IkanosSpec.class));
    }

    @Test
    void valuesAfterTheHostShouldLoad() throws Exception {
        IkanosSpec spec = MAPPER.readValue(
                capability("https://billing.example.com/setup/{{elicitation.id}}?u={{user}}"),
                IkanosSpec.class);
        OperationStepElicitSpec step = (OperationStepElicitSpec) spec.getCapability()
                .getAggregates().get("billing").getFlows().get("pay").getSteps().get("payment");
        assertEquals("https://billing.example.com/setup/{{elicitation.id}}?u={{user}}",
                step.getUrl());
    }

    @Test
    void theHelperShouldAcceptAUrlWithoutValueAndARefusedHostWithAPort() {
        assertDoesNotThrow(() -> OperationStepElicitSpec
                .requireLiteralOrigin("https://billing.example.com:8443/setup"));
        assertThrows(IllegalArgumentException.class, () -> OperationStepElicitSpec
                .requireLiteralOrigin("https://billing.example.com:{{port}}/setup"));
    }
}
