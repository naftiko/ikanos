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
package io.ikanos.engine.exposes.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.Map;
import io.ikanos.engine.exposes.CallerClaims;
import org.junit.jupiter.api.Test;
import io.ikanos.spec.consumes.mcp.McpClientResourceSpec;
import io.ikanos.spec.exposes.ServerCallSpec;
import io.ikanos.spec.exposes.mcp.McpServerResourceSpec;

/**
 * Which variable of a consumed URI template a variable of an exposed resource fills, and the
 * context a forwarded completion of one of them carries.
 */
class ReExposedItemsTest {

    private static McpClientResourceSpec consumed() {
        McpClientResourceSpec read = new McpClientResourceSpec();
        read.setName("invoice");
        read.setUri("invoices://{tenant}/{id}");
        return read;
    }

    private static McpServerResourceSpec exposed(Map<String, Object> with,
            Map<String, Object> callWith) {
        McpServerResourceSpec resource = new McpServerResourceSpec();
        resource.setUri("mine://{key}/{tenant}");
        resource.setCall(new ServerCallSpec("billing.invoice", callWith));
        resource.setWith(with);
        return resource;
    }

    @Test
    void consumedVariableShouldBeTheSameNameWhenNoWithGivesIt() {
        assertEquals("tenant", ReExposedItems.consumedVariable(exposed(null, null), consumed(),
                "tenant"));
    }

    @Test
    void consumedVariableShouldFollowTheWithOfTheResource() {
        assertEquals("id", ReExposedItems.consumedVariable(
                exposed(Map.of("id", "{{key}}"), null), consumed(), "key"));
    }

    @Test
    void consumedVariableShouldFollowTheWithOfTheCall() {
        assertEquals("id", ReExposedItems.consumedVariable(
                exposed(null, Map.of("id", " {{key}} ")), consumed(), "key"));
    }

    @Test
    void consumedVariableShouldBeNullWhenTheWithGivesAnotherValue() {
        assertNull(ReExposedItems.consumedVariable(
                exposed(Map.of("tenant", "acme-{{tenant}}"), null), consumed(), "tenant"));
    }

    @Test
    void consumedVariableShouldBeNullWhenNoConsumedVariableMatches() {
        assertNull(ReExposedItems.consumedVariable(exposed(null, null), consumed(), "key"));
    }

    @Test
    void consumedVariableShouldBeNullWhenTheNameIsNoVariableOfTheResourceUri() {
        // A caller naming the placeholder of a value given from elsewhere reaches nothing
        assertNull(ReExposedItems.consumedVariable(
                exposed(Map.of("tenant", "{{auth.claims.tenant}}"), null), consumed(),
                "auth.claims.tenant"));
    }

    @Test
    void consumedContextShouldCarryTheVariableTheWithFillsFromTheCallerClaims() {
        McpServerResourceSpec resource = exposed(
                Map.of("tenant", "{{auth.claims.tenant}}", "id", "{{key}}"), null);
        resource.setUri("mine://{key}");

        Map<String, String> context = ReExposedItems.consumedContext(resource, consumed(), "id",
                Map.of("tenant", "other"),
                CallerClaims.of(Map.<String, Object>of("tenant", "acme")), "billing-mcp");

        assertEquals(Map.of("tenant", "acme"), context);
    }

    @Test
    void consumedContextShouldCarryTheVariableTheWithFillsWithAConstant() {
        McpServerResourceSpec resource = exposed(null,
                Map.of("tenant", "acme", "id", "{{key}}"));
        resource.setUri("mine://{key}");

        assertEquals(Map.of("tenant", "acme"), ReExposedItems.consumedContext(resource,
                consumed(), "id", Map.of(), null, "billing-mcp"));
    }

    @Test
    void consumedContextShouldBeNullWhenTheWithRendersNothing() {
        McpServerResourceSpec resource = exposed(
                Map.of("tenant", "{{auth.claims.tenant}}", "id", "{{key}}"), null);
        resource.setUri("mine://{key}");

        assertNull(ReExposedItems.consumedContext(resource, consumed(), "id", Map.of(),
                null, "billing-mcp"));
    }

    @Test
    void consumedContextShouldCarryTheGivenValuesOfTheVariablesTheUriFills() {
        McpServerResourceSpec resource = exposed(Map.of("id", "{{key}}"), null);

        assertEquals(Map.of("id", "INV-1"), ReExposedItems.consumedContext(resource,
                consumed(), "tenant", Map.of("key", "INV-1", "other", "x"), null,
                "billing-mcp"));
    }

    @Test
    void consumedContextShouldLeaveOutAVariableTheUriFillsWhenNotGiven() {
        McpServerResourceSpec resource = exposed(Map.of("id", "{{key}}"), null);

        assertEquals(Map.of(), ReExposedItems.consumedContext(resource, consumed(), "tenant",
                Map.of(), null, "billing-mcp"));
    }
}
