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

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import io.ikanos.engine.exposes.AccessControl;
import io.ikanos.engine.exposes.mcp.files.McpFileDownloads;
import io.ikanos.engine.util.FileInputs;
import io.ikanos.engine.util.QualifiedName;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.aggregates.AggregateFlowSpec;
import io.ikanos.spec.aggregates.AggregateSpec;
import io.ikanos.spec.exposes.AuthorizationSpec;
import io.ikanos.spec.exposes.ServerSpec;
import io.ikanos.spec.exposes.control.ControlServerSpec;
import io.ikanos.spec.exposes.control.DurabilitySpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.exposes.mcp.McpServerToolSpec;

/**
 * Warns about the state that callers without a credential share on an MCP adapter with
 * {@code authentication.required: false} (#1291).
 *
 * <p>Every such caller gets the same guest owner on the adapter
 * ({@link AgentIdentityResolver#ownerOf}): the tasks, hosted download links and hosted upload
 * slots that one of them creates through an {@code access: anonymous} tool are the guest's, so
 * any other caller without a credential who learns the task ID or the link token can use them.
 * The IDs act as bearer capabilities, as they do for the holders of one shared {@code bearer} or
 * {@code apikey} credential. This is by design, and logged once per adapter at load so the
 * author knows. The ruleset's {@code ikanos-anonymous-shared-state} reports the same.</p>
 */
public final class GuestSharedState {

    private GuestSharedState() {}

    /**
     * The warning for an adapter, or {@code null} when callers without a credential share nothing.
     *
     * @param adapter the MCP adapter
     * @param createsTasks whether an anonymous tool can create a task: it references a flow with
     *        {@code semantics.interaction.mode: task} and the capability runs in a durable mode
     * @param hostsDownloads whether binary results become download links hosted on the adapter
     * @param hostedUploadTool whether a tool takes files through upload slots hosted on the adapter
     */
    static String warning(McpServerSpec adapter, Predicate<McpServerToolSpec> createsTasks,
            boolean hostsDownloads, Predicate<McpServerToolSpec> hostedUploadTool) {
        if (!acceptsGuests(adapter)) {
            return null;
        }
        boolean tasks = false;
        boolean downloads = false;
        boolean uploads = false;
        for (McpServerToolSpec tool : adapter.getTools().values()) {
            if (tool == null || tool.getName() == null || !isAnonymous(adapter, tool)) {
                continue;
            }
            tasks |= createsTasks.test(tool);
            downloads |= hostsDownloads;
            uploads |= hostedUploadTool.test(tool);
        }
        List<String> shared = new ArrayList<>();
        if (tasks) {
            shared.add("tasks");
        }
        if (downloads) {
            shared.add("download links");
        }
        if (uploads) {
            shared.add("upload slots");
        }
        if (shared.isEmpty()) {
            return null;
        }
        String what = shared.size() == 1 ? shared.get(0)
                : String.join(", ", shared.subList(0, shared.size() - 1)) + " and "
                        + shared.get(shared.size() - 1);
        return "MCP adapter '" + adapter.getNamespace() + "' has 'authentication.required:"
                + " false', and its anonymous tools create " + what + ": every caller without"
                + " a credential shares them, as one guest owner. Their IDs act as bearer"
                + " capabilities: a caller without a credential who learns one can use it."
                + " Require a credential on these tools to keep them per caller.";
    }

    /**
     * The warnings of every MCP adapter of a document, for {@code ikanos validate}: read from the
     * document alone, so a tool whose flow is imported is not checked for tasks or file inputs.
     */
    public static List<String> findWarnings(IkanosSpec spec) {
        List<String> warnings = new ArrayList<>();
        boolean durable = isDurable(spec);
        for (ServerSpec adapter : AccessControl.exposesOf(spec)) {
            if (adapter instanceof McpServerSpec mcp) {
                boolean hostsDownloads = mcp.getFiles() != null
                        && McpFileDownloads.resendsCredential(mcp.getAuthentication());
                boolean hostsUploads = mcp.getFiles() != null
                        && mcp.getFiles().uploadsOrDefault().isHosted();
                String warning = warning(mcp, tool -> {
                    AggregateFlowSpec flow = flowOf(spec, tool.getRef());
                    return durable && flow != null && flow.getSemantics() != null
                            && flow.getSemantics().getInteraction() != null
                            && flow.getSemantics().getInteraction().isTask();
                }, hostsDownloads, tool -> {
                    if (!hostsUploads) {
                        return false;
                    }
                    AggregateFlowSpec flow = flowOf(spec, tool.getRef());
                    // A flow with its own upload takes files through the upstream's targets
                    return (flow == null || flow.getUpload() == null)
                            && (FileInputs.takesFiles(tool.getInputParameters())
                                    || (flow != null && FileInputs.takesFiles(
                                            flow.getInputParameters().values())));
                });
                if (warning != null) {
                    warnings.add(warning);
                }
            }
        }
        return warnings;
    }

    /** Whether the adapter lets a request without a credential through. */
    static boolean acceptsGuests(McpServerSpec adapter) {
        return adapter != null && !adapter.isStdio() && adapter.getAuthentication() != null
                && !adapter.getAuthentication().requiresCredential();
    }

    /** Whether a caller without a credential may call the tool. */
    private static boolean isAnonymous(McpServerSpec adapter, McpServerToolSpec tool) {
        AuthorizationSpec requirement = AccessControl.effective(adapter, tool);
        return requirement != null && requirement.isAnonymous();
    }

    /** Whether the document's control port declares a durability mode other than none. */
    private static boolean isDurable(IkanosSpec spec) {
        if (spec == null || spec.getCapability() == null) {
            return false;
        }
        for (ServerSpec adapter : spec.getCapability().getExposes()) {
            if (adapter instanceof ControlServerSpec control) {
                return control.getDurability() != null && !DurabilitySpec.MODE_NONE
                        .equals(control.getDurability().effectiveMode());
            }
        }
        return false;
    }

    /** The flow of a tool's {@code ref} in the document, or {@code null}. */
    private static AggregateFlowSpec flowOf(IkanosSpec spec, String ref) {
        QualifiedName name = ref != null ? QualifiedName.parse(ref) : null;
        if (name == null || spec.getCapability() == null
                || spec.getCapability().getAggregates() == null) {
            return null;
        }
        for (AggregateSpec aggregate : spec.getCapability().getAggregates().values()) {
            if (aggregate != null && name.namespace().equals(aggregate.getNamespace())
                    && aggregate.getFlows() != null) {
                return aggregate.getFlows().get(name.name());
            }
        }
        return null;
    }
}
