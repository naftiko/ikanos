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

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import io.ikanos.Capability;
import io.ikanos.engine.aggregates.Aggregate;
import io.ikanos.engine.aggregates.AggregateFlow;
import io.ikanos.engine.consumes.http.ConsumedAuthentication;
import io.ikanos.engine.exposes.CacheScopes;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.http.ConsumedOAuth2AuthenticationSpec;
import io.ikanos.spec.consumes.http.OAuth2AuthenticationSpec;
import io.ikanos.spec.exposes.ServerCallSpec;
import io.ikanos.spec.exposes.ServerSpec;
import io.ikanos.spec.exposes.mcp.McpServerPromptSpec;
import io.ikanos.spec.exposes.mcp.McpServerResourceSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.exposes.mcp.McpServerToolSpec;
import io.ikanos.spec.exposes.rest.RestServerOperationSpec;
import io.ikanos.spec.exposes.rest.RestServerResourceSpec;
import io.ikanos.spec.exposes.rest.RestServerSpec;
import io.ikanos.spec.util.NestedSteps;
import io.ikanos.spec.util.OperationStepCallSpec;
import io.ikanos.spec.util.OperationStepSpec;

/**
 * What reaches a consumed adapter with {@code propagation: exchange} (#1631) without a caller of
 * its own, or would hand one caller's answer to another. Refused when the capability loads, rather
 * than failing every call or, worse, sharing an access:
 *
 * <ul>
 *   <li>an entry of an exposed adapter that does not validate the token of its callers
 *       ({@code authentication: oauth2}), such as one over {@code stdio}, or does not check who
 *       it was issued for (neither {@code resource} nor {@code audience});</li>
 *   <li>a flow with {@code semantics.interaction.mode: task}, which goes on after the request of
 *       its caller ended, and may resume in another process;</li>
 *   <li>an MCP tool or resource with {@code cache};</li>
 *   <li>an MCP resource, or a REST operation, with {@code cacheScope: public}, its own or that of
 *       its adapter.</li>
 * </ul>
 *
 * <p>An entry reaches an adapter through its {@code call}, its steps at any depth, its
 * {@code forward}, the flow it references, the flows those call, and the {@code upload} of any of
 * them.</p>
 */
public final class ConsumedCallerExposure {

    private final Capability capability;
    private final Set<String> namespaces;

    private ConsumedCallerExposure(Capability capability, Set<String> namespaces) {
        this.capability = capability;
        this.namespaces = namespaces;
    }

    /**
     * @param spec       the capability's document
     * @param capability the capability, with its aggregates built
     * @throws IllegalArgumentException naming the entry, the consumed adapter and the reason
     */
    public static void validate(IkanosSpec spec, Capability capability) {
        Set<String> exchanging = exchanging(spec);
        if (exchanging.isEmpty()) {
            return;
        }
        ConsumedCallerExposure exposure = new ConsumedCallerExposure(capability, exchanging);
        exposure.refuseTasks();
        if (spec.getCapability().getExposes() != null) {
            spec.getCapability().getExposes().forEach(exposure::check);
        }
    }

    /**
     * Whether an exposed entry reaches a consumed adapter with {@code propagation: exchange}, so
     * what a call of it leaves behind is bound to the caller's token
     * ({@link io.ikanos.engine.exposes.CallerBinding}).
     *
     * @param ref   the flow the entry references, or {@code null}
     * @param call  what the entry calls, or {@code null}
     * @param steps the steps of the entry, or {@code null}
     */
    public static boolean reaches(Capability capability, String ref, ServerCallSpec call,
            Map<String, OperationStepSpec> steps) {
        IkanosSpec spec = capability == null ? null : capability.getSpec();
        if (spec == null || spec.getCapability() == null) {
            return false;
        }
        Set<String> exchanging = exchanging(spec);
        return !exchanging.isEmpty() && new ConsumedCallerExposure(capability, exchanging)
                .reached(ref, call, steps) != null;
    }

    /** {@link #reaches} for a prompt, whose {@code call} is a plain reference. */
    public static boolean promptReaches(Capability capability, McpServerPromptSpec prompt) {
        return reaches(capability, null, prompt.getCall() == null ? null
                : new ServerCallSpec(prompt.getCall()), prompt.getSteps());
    }

    /** The namespaces of the consumed adapters that exchange the caller's token. */
    private static Set<String> exchanging(IkanosSpec spec) {
        return ConsumedAuthentication.consumedClients(spec).stream()
                .filter(client -> ConsumedAuthentication.authenticationOf(client)
                        instanceof ConsumedOAuth2AuthenticationSpec oauth2
                        && oauth2.exchangesCallerToken())
                .map(ClientSpec::getNamespace).collect(Collectors.toSet());
    }

    private void refuseTasks() {
        List<Aggregate> aggregates = capability.getAggregates();
        if (aggregates == null) {
            return;
        }
        for (Aggregate aggregate : aggregates) {
            for (AggregateFlow flow : aggregate.getFlows()) {
                if (flow.getSemantics() == null || flow.getSemantics().getInteraction() == null
                        || !flow.getSemantics().getInteraction().isTask()) {
                    continue;
                }
                String reached = inFlow(flow, new HashSet<>());
                if (reached != null) {
                    throw refused("aggregate flow '" + flow.getRef() + "'", reached,
                            "a task goes on after the request of its caller, whose token is kept"
                                    + " for that request only: remove"
                                    + " semantics.interaction.mode: task");
                }
            }
        }
    }

    private void check(ServerSpec server) {
        if (server instanceof McpServerSpec mcp) {
            for (McpServerToolSpec tool : mcp.getTools().values()) {
                check(mcp, "MCP tool '" + tool.getName() + "'",
                        reached(tool.getRef(), tool.getCall(), tool.getSteps()),
                        tool.getCache() != null, null);
            }
            for (McpServerResourceSpec resource : mcp.getResources().values()) {
                check(mcp, "MCP resource '" + resource.getName() + "'",
                        reached(resource.getRef(), resource.getCall(), resource.getSteps()),
                        resource.getCache() != null, resource.getCacheScope() != null
                                ? resource.getCacheScope() : mcp.getCacheScope());
            }
            for (McpServerPromptSpec prompt : mcp.getPrompts().values()) {
                String called = prompt.getCall() == null ? null
                        : inTarget(prompt.getCall(), new HashSet<>());
                check(mcp, "MCP prompt '" + prompt.getName() + "'",
                        called != null ? called : inSteps(prompt.getSteps(), new HashSet<>()),
                        false, null);
            }
        } else if (server instanceof RestServerSpec rest) {
            for (RestServerResourceSpec resource : rest.getResources().values()) {
                for (RestServerOperationSpec operation : resource.getOperations().values()) {
                    check(rest, "REST operation '" + operation.getName() + "' of "
                            + resource.getPath(),
                            reached(operation.getRef(), operation.getCall(),
                                    operation.getSteps()),
                            false, operation.getCacheScope() != null
                                    ? operation.getCacheScope() : rest.getCacheScope());
                }
                if (resource.getForward() != null
                        && namespaces.contains(resource.getForward().getTargetNamespace())) {
                    // A forwarded answer keeps the headers of its API, never those of cacheScope
                    check(rest, "the forward of REST resource " + resource.getPath(),
                            resource.getForward().getTargetNamespace(), false, null);
                }
            }
        }
    }

    private static void check(ServerSpec server, String entry, String reached, boolean cached,
            String cacheScope) {
        if (reached == null) {
            return;
        }
        String where = entry + " of namespace '" + server.getNamespace() + "'";
        if (!(server.getAuthentication() instanceof OAuth2AuthenticationSpec)
                || (server instanceof McpServerSpec mcp && mcp.isStdio())) {
            throw refused(where, reached, "its exposed adapter does not validate an access token"
                    + " of its callers: it needs authentication of type oauth2, over HTTP");
        }
        OAuth2AuthenticationSpec validated = (OAuth2AuthenticationSpec) server.getAuthentication();
        if (isBlank(validated.getResource()) && isBlank(validated.getAudience())) {
            throw refused(where, reached, "its exposed adapter does not check who the token of a"
                    + " caller was issued for: its authentication needs resource or audience");
        }
        if (cached) {
            throw refused(where, reached, "its cache would answer one caller with what the API"
                    + " gave another: remove cache");
        }
        if (CacheScopes.PUBLIC.equals(cacheScope)) {
            throw refused(where, reached, "cacheScope: public would let a shared cache answer one"
                    + " caller with what the API gave another: use private");
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static IllegalArgumentException refused(String entry, String reached, String why) {
        return new IllegalArgumentException(entry + " reaches consumes '" + reached
                + "', which has propagation: exchange, and " + why);
    }

    private String reached(String ref, ServerCallSpec call,
            Map<String, OperationStepSpec> steps) {
        Set<AggregateFlow> seen = new HashSet<>();
        String reached = ref == null ? null : inFlow(flow(ref), seen);
        if (reached == null && call != null && call.getOperation() != null) {
            reached = inTarget(call.getOperation(), seen);
        }
        return reached != null ? reached : inSteps(steps, seen);
    }

    private String inFlow(AggregateFlow flow, Set<AggregateFlow> seen) {
        if (flow == null || !seen.add(flow)) {
            return null;
        }
        String reached = flow.getCall() == null || flow.getCall().getOperation() == null ? null
                : inTarget(flow.getCall().getOperation(), seen);
        if (reached == null && flow.getUpload() != null) {
            for (String target : flow.getUpload().calls()) {
                reached = reached != null ? reached : inTarget(target, seen);
            }
        }
        return reached != null ? reached : inSteps(flow.getSteps(), seen);
    }

    private String inSteps(Map<String, OperationStepSpec> steps, Set<AggregateFlow> seen) {
        if (steps == null) {
            return null;
        }
        // Every step, those of tracks and sequences included, whatever their guard
        for (OperationStepSpec step : NestedSteps.all(new LinkedHashMap<>(steps))) {
            if (step instanceof OperationStepCallSpec call && call.getCall() != null) {
                String reached = inTarget(call.getCall(), seen);
                if (reached != null) {
                    return reached;
                }
            }
        }
        return null;
    }

    private String inTarget(String target, Set<AggregateFlow> seen) {
        int dot = target.indexOf('.');
        if (dot > 0 && namespaces.contains(target.substring(0, dot))) {
            return target.substring(0, dot);
        }
        return inFlow(flow(target), seen);
    }

    private AggregateFlow flow(String ref) {
        try {
            return capability.lookupFlow(ref);
        } catch (IllegalArgumentException e) {
            // Not a flow: the reference checks answer an unknown name
            return null;
        }
    }
}
