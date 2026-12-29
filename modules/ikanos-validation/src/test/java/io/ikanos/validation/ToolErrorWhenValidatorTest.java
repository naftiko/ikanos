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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/** Load checks of the {@code errorWhen} of MCP tools (#1546). */
public class ToolErrorWhenValidatorTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();

    private static final String LABEL = "The errorWhen of MCP tool 'apply-command' of adapter"
            + " 'rules-mcp'";

    /** A {@code call:} tool with the given extra fields. */
    private static IkanosSpec tool(String fields) {
        return IkanosMappers.lenientYaml().readValue("""
                ikanos: "%s"
                capability:
                  exposes:
                    - type: mcp
                      port: 0
                      namespace: rules-mcp
                      tools:
                        apply-command:
                          description: Applies a command
                          call: rules.apply-command
                          outputParameters:
                            - type: object
                              mapping: "$.rows[0]"
                %s
                """.formatted(IKANOS, fields.indent(10).stripTrailing()), IkanosSpec.class);
    }

    private static void assertOneError(List<String> errors, String expected) {
        assertEquals(1, errors.size(), errors.toString());
        assertTrue(errors.get(0).contains(expected), errors.get(0));
    }

    @Test
    void findErrorsShouldAcceptAToolWithoutErrorWhen() {
        assertEquals(List.of(), ToolErrorWhenValidator.findErrors(tool("tags: [rules]")));
    }

    @Test
    void findErrorsShouldAcceptAGuardThatCompiles() {
        assertEquals(List.of(), ToolErrorWhenValidator.findErrors(
                tool("errorWhen: \"output.ok == false\"")));
        assertEquals(List.of(), ToolErrorWhenValidator.findErrors(
                tool("errorWhen: \"output == null\"")));
        assertEquals(List.of(), ToolErrorWhenValidator.findErrors(
                tool("errorWhen: \"output.refused\"")));
    }

    @Test
    void findErrorsShouldRefuseABlankGuard() {
        assertOneError(ToolErrorWhenValidator.findErrors(tool("errorWhen: \"  \"")),
                LABEL + " is blank");
    }

    @Test
    void findErrorsShouldRefuseAGuardThatIsNotCel() {
        assertOneError(ToolErrorWhenValidator.findErrors(tool("errorWhen: \"output.ok ==\"")),
                LABEL + " is not a valid CEL expression");
    }

    @Test
    void findErrorsShouldRefuseAnOutcomeThatIsNotOne() {
        assertOneError(ToolErrorWhenValidator.findErrors(
                tool("errorWhen: \"outcome.apply == 'refused'\"")),
                "compares an outcome with 'refused', which is not one");
    }

    @Test
    void findErrorsShouldRefuseAGuardOnADownloadTool() {
        assertOneError(ToolErrorWhenValidator.findErrors(tool("""
                errorWhen: "output.ok == false"
                download:
                  url: href
                """)), "cannot be declared with 'download'");
    }

    @Test
    void validateShouldThrowWithEveryError() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> ToolErrorWhenValidator.validate(tool("errorWhen: \"output.ok ==\"")));
        assertTrue(e.getMessage().startsWith(LABEL), e.getMessage());
        assertDoesNotThrow(() -> ToolErrorWhenValidator.validate(
                tool("errorWhen: \"output.ok == false\"")));
    }
}
