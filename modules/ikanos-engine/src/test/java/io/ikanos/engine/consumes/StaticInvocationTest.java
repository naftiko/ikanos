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
package io.ikanos.engine.consumes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import io.ikanos.engine.observability.OtelTestFixtures;
import io.ikanos.engine.observability.TelemetryBootstrap;
import io.ikanos.spec.OperationSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.data.SpanData;

/**
 * The call of a mocked consumed operation answers its static outputs and marks its client span
 * with {@code ikanos.mock=true} (#1543).
 */
class StaticInvocationTest {

    private final InMemorySpanExporter spans = InMemorySpanExporter.create();

    @BeforeEach
    void setUp() {
        TelemetryBootstrap.init(OpenTelemetrySdk.builder()
                .setTracerProvider(OtelTestFixtures.tracerProvider(spans))
                .setMeterProvider(OtelTestFixtures.meterProvider(InMemoryMetricReader.create()))
                .build());
    }

    @AfterEach
    void tearDown() {
        TelemetryBootstrap.reset();
        spans.reset();
    }

    private static OperationSpec operation() throws Exception {
        return IkanosMappers.yaml().readValue("""
                name: get-ship
                outputRawFormat: xml
                outputParameters:
                  imo: { type: string, value: "{{imo_number}}" }
                  tonnage: { type: number, value: 51200 }
                """, OperationSpec.class);
    }

    @Test
    void invokeShouldAnswerTheStaticOutputsAsJson() throws Exception {
        ConsumedResult result = new StaticInvocation("registry", operation(),
                Map.of("imo_number", "9321483")).invoke();

        assertEquals(200, result.status());
        assertEquals("application/json", result.mediaType());
        assertEquals(IkanosMappers.json().readTree("{\"imo\":\"9321483\",\"tonnage\":51200}"),
                result.document());
        assertTrue(result.operation().outputParameters().isEmpty(),
                "the answer is already projected: nothing to apply again");
        assertEquals(null, result.operation().outputRawFormat(),
                "the answer is JSON whatever the operation's raw format");
    }

    @Test
    void invokeShouldMarkTheClientSpanAsAMock() throws Exception {
        new StaticInvocation("registry", operation(), Map.of()).invoke();

        List<SpanData> finished = spans.getFinishedSpanItems();
        assertEquals(1, finished.size());
        assertEquals(Boolean.TRUE,
                finished.get(0).getAttributes().get(TelemetryBootstrap.ATTR_MOCK));
    }
}
