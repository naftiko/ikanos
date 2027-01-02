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

import java.util.ArrayList;
import java.util.List;

import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.exposes.ServerSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.exposes.mcp.McpServerToolSpec;

/**
 * Checks the {@code errorWhen} of MCP tools (#1546): the guard under which a successful run of
 * a tool answers an error result with its output.
 *
 * <ul>
 * <li>An {@code errorWhen} that is blank, does not parse as CEL, or compares an outcome with a
 * word that is not one is an error, as a step's {@code onlyIf} is.</li>
 * <li>A tool that returns a file as a download target ({@code download}) cannot declare one: its
 * result is a link, not an output the guard could read.</li>
 * </ul>
 */
public final class ToolErrorWhenValidator {

    private ToolErrorWhenValidator() {
    }

    /**
     * @throws IllegalArgumentException naming each {@code errorWhen} the engine cannot evaluate
     */
    public static void validate(IkanosSpec spec) {
        List<String> errors = findErrors(spec);
        if (!errors.isEmpty()) {
            throw new IllegalArgumentException(String.join("; ", errors));
        }
    }

    /** The {@code errorWhen} guards the engine refuses, each with the tool it is on. */
    public static List<String> findErrors(IkanosSpec spec) {
        List<String> errors = new ArrayList<>();
        if (spec == null || spec.getCapability() == null
                || spec.getCapability().getExposes() == null) {
            return errors;
        }
        for (ServerSpec server : spec.getCapability().getExposes()) {
            if (!(server instanceof McpServerSpec mcp) || mcp.getTools() == null) {
                continue;
            }
            for (McpServerToolSpec tool : mcp.getTools().values()) {
                if (tool != null && tool.getErrorWhen() != null) {
                    check("The errorWhen of MCP tool '" + tool.getName() + "' of adapter '"
                            + mcp.getNamespace() + "'", tool, errors);
                }
            }
        }
        return errors;
    }

    static void check(String label, McpServerToolSpec tool, List<String> errors) {
        String guard = tool.getErrorWhen();
        if (guard.isBlank()) {
            errors.add(label + " is blank: write a guard, such as 'output.ok == false'.");
            return;
        }
        if (tool.getDownload() != null) {
            errors.add(label + " cannot be declared with 'download': the tool answers a file to"
                    + " download, not an output errorWhen could read.");
        }
        String error = StepGuard.parseError(guard);
        if (error != null) {
            errors.add(label + " is not a valid CEL expression: " + error);
            return;
        }
        for (String unknown : StepGuard.unknownOutcomes(guard)) {
            errors.add(label + " compares an outcome with '" + unknown + "', which is not one:"
                    + " use " + String.join(", ", StepOutcomeNames.VOCABULARY) + ".");
        }
    }
}
