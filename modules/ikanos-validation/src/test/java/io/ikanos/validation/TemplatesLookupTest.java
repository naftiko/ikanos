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
package io.ikanos.validation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Names in a template resolve on maps, lists and arrays only, never through reflection on other
 * values (#1461).
 */
class TemplatesLookupTest {

    @Test
    void resolveMustacheTemplateShouldRenderNothingWhenATagNamesAMethodOfAString() {
        assertEquals("[]", Templates.resolveMustacheTemplate("[{{param.length}}]",
                Map.of("param", "value")));
    }

    @Test
    void resolveMustacheTemplateShouldRenderNothingWhenATagNamesAMethodOfAList() {
        assertEquals("[]", Templates.resolveMustacheTemplate("[{{step.items.size}}]",
                Map.of("step", Map.of("items", List.of("a", "b")))));
    }

    @Test
    void resolveJsonTemplateShouldRenderNothingWhenATagNamesAMethodOfANumber() {
        assertEquals("{\"x\":\"\"}", Templates.resolveJsonTemplate(
                "{\"x\":\"{{n.longValue}}\"}",
                Map.of("n", 42)));
    }

    @Test
    void lookupVariableShouldFindNothingWhenANameIsAMethodOfAString() {
        assertNull(Templates.lookupVariable("param.bytes", Map.of("param", "value")));
    }

    @Test
    void resolveValueShouldFindNothingWhenANameIsAMethodOfAString() {
        assertNull(Templates.resolveValue("{{param.length}}", Map.of("param", "value")));
    }

    @Test
    void resolveMustacheTemplateShouldReadNestedMapsWhenATagNamesAField() {
        assertEquals("CREW-1", Templates.resolveMustacheTemplate("{{step.id}}",
                Map.of("step", Map.of("id", "CREW-1"))));
    }

    @Test
    void resolveMustacheTemplateShouldReadListIndexesWhenATagNamesAnIndex() {
        assertEquals("b", Templates.resolveMustacheTemplate("{{step.items.1}}",
                Map.of("step", Map.of("items", List.of("a", "b")))));
    }

    @Test
    void resolveMustacheTemplateShouldIterateWhenASectionNamesAList() {
        assertEquals("a,b,", Templates.resolveMustacheTemplate(
                "{{#step.items}}{{.}},{{/step.items}}",
                Map.of("step", Map.of("items", List.of("a", "b")))));
    }
}
