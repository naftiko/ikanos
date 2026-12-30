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
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.ContractClientSpec;
import io.ikanos.spec.consumes.ContractOperationSpec;
import io.ikanos.spec.consumes.http.ApiKeyAuthenticationSpec;
import io.ikanos.spec.consumes.http.AuthenticationSpec;
import io.ikanos.spec.consumes.http.HttpClientOperationSpec;
import io.ikanos.spec.consumes.http.HttpClientResourceSpec;
import io.ikanos.spec.consumes.http.HttpClientSpec;
import io.ikanos.spec.consumes.mcp.McpClientSpec;
import io.ikanos.spec.consumes.mcp.McpClientToolSpec;
import io.ikanos.spec.consumes.sql.SqlClientSpec;
import io.ikanos.spec.consumes.sql.SqlProcedureSpec;
import io.ikanos.spec.exposes.ServerSpec;
import io.ikanos.spec.exposes.rest.RestServerForwardSpec;
import io.ikanos.spec.exposes.rest.RestServerResourceSpec;
import io.ikanos.spec.exposes.rest.RestServerSpec;

/**
 * Refuses the writes a {@code consumes} entry with {@code readOnly: true} declares (#1601): an
 * HTTP operation whose method is not {@code GET}, {@code HEAD} or {@code OPTIONS}, an MCP tool
 * without {@code hints.readOnly: true}, and a SQL procedure or a gRPC, GraphQL or Smithy operation
 * with {@code readOnly: false}. A header that overrides the method of a request, sent by the entry
 * or by a REST {@code forward} to it, is refused too.
 *
 * <p>What only a contract or an upstream tells is checked by the engine: a gRPC, GraphQL or Smithy
 * operation that leaves {@code readOnly} out when the capability loads, the annotations of an MCP
 * tool at start-up or on its first call, and the method of a forwarded request when it comes.</p>
 */
public final class ReadOnlyConsumesValidator {

    private static final Set<String> READ_METHODS = Set.of("GET", "HEAD", "OPTIONS");

    /** Headers some servers take the method of a request from, whatever its own method is. */
    private static final Set<String> METHOD_OVERRIDES =
            Set.of("x-http-method-override", "x-http-method", "x-method-override");

    private ReadOnlyConsumesValidator() {
    }

    /**
     * @param method an HTTP method name, as sent
     * @return whether a read-only HTTP adapter may send it
     */
    public static boolean isReadMethod(String method) {
        return method != null && READ_METHODS.contains(method);
    }

    /**
     * @param spec the capability spec; {@code null} is a no-op
     * @throws IllegalArgumentException listing every write a read-only entry declares
     */
    public static void validate(IkanosSpec spec) {
        List<String> errors = findErrors(spec);
        if (!errors.isEmpty()) {
            throw new IllegalArgumentException(String.join("; ", errors));
        }
    }

    /**
     * @param spec the capability spec, with its consumed OpenAPI entries expanded; may be null
     * @return one message per write a read-only entry declares, in declaration order
     */
    public static List<String> findErrors(IkanosSpec spec) {
        List<String> errors = new ArrayList<>();
        if (spec == null) {
            return errors;
        }
        Set<String> readOnly = new HashSet<>();
        List<ClientSpec> clients = new ArrayList<>();
        List<ServerSpec> servers = new ArrayList<>();
        addAll(clients, spec.getConsumes());
        addAll(servers, spec.getExposes());
        if (spec.getCapability() != null) {
            addAll(clients, spec.getCapability().getConsumes());
            addAll(servers, spec.getCapability().getExposes());
        }
        for (ClientSpec client : clients) {
            if (client.readsOnly()) {
                readOnly.add(client.getNamespace());
                errors.addAll(findErrors(client));
            }
        }
        for (ServerSpec server : servers) {
            if (server instanceof RestServerSpec rest && rest.getResources() != null) {
                for (RestServerResourceSpec resource : rest.getResources().values()) {
                    RestServerForwardSpec forward = resource.getForward();
                    if (forward != null && readOnly.contains(forward.getTargetNamespace())) {
                        checkForward(forward, "REST resource '" + resource.getPath() + "' in '"
                                + rest.getNamespace() + "'", errors);
                    }
                }
            }
        }
        return errors;
    }

    /**
     * @param client a consumed entry
     * @return one message per write it declares, empty unless it is {@code readOnly: true}
     */
    public static List<String> findErrors(ClientSpec client) {
        List<String> errors = new ArrayList<>();
        if (!client.readsOnly()) {
            return errors;
        }
        String where = "consumes '" + client.getNamespace() + "' is readOnly: true, but ";
        if (client instanceof HttpClientSpec http) {
            checkHttp(http, where, errors);
        } else if (client instanceof McpClientSpec mcp) {
            for (McpClientToolSpec tool : mcp.getTools().values()) {
                if (tool.getHints() == null
                        || !Boolean.TRUE.equals(tool.getHints().getReadOnly())) {
                    errors.add(where + "its tool '" + tool.getName() + "' does not declare"
                            + " hints.readOnly: true");
                }
            }
        } else if (client instanceof SqlClientSpec sql) {
            for (SqlProcedureSpec procedure : sql.getProcedures().values()) {
                if (Boolean.FALSE.equals(procedure.getReadOnly())) {
                    errors.add(where + "its procedure '" + procedure.getName()
                            + "' declares readOnly: false");
                }
            }
        } else if (client instanceof ContractClientSpec contract) {
            // Every input of these entries is a header, sent under its own name
            for (InputParameterSpec input : contract.getInputParameters()) {
                checkHeader(input.getName(), where + "the adapter", errors);
            }
            checkApiKey(contract.getAuthentication(), where, errors);
            for (ContractOperationSpec operation : contract.operations().values()) {
                if (Boolean.FALSE.equals(operation.getReadOnly())) {
                    errors.add(where + "its operation '" + operation.getName()
                            + "' declares readOnly: false");
                }
            }
        }
        return errors;
    }

    private static void checkHttp(HttpClientSpec http, String where, List<String> errors) {
        checkInputs(http.getInputParameters(), where + "the adapter", errors);
        checkApiKey(http.getAuthentication(), where, errors);
        if (http.getResources() == null) {
            return;
        }
        for (HttpClientResourceSpec resource : http.getResources().values()) {
            checkInputs(resource.getInputParameters(),
                    where + "its resource '" + resource.getName() + "'", errors);
            if (resource.getOperations() == null) {
                continue;
            }
            for (HttpClientOperationSpec operation : resource.getOperations().values()) {
                String name = where + "its operation '" + operation.getName() + "'";
                if (!isReadMethod(operation.getMethod())) {
                    errors.add(name + " uses " + operation.getMethod()
                            + ": only GET, HEAD and OPTIONS read");
                }
                checkInputs(operation.getInputParameters(), name, errors);
            }
        }
    }

    private static void checkInputs(List<InputParameterSpec> inputs, String where,
            List<String> errors) {
        if (inputs == null) {
            return;
        }
        for (InputParameterSpec input : inputs) {
            String name = input.getWireName() != null && !input.getWireName().isBlank()
                    ? input.getWireName() : input.getName();
            if ("header".equalsIgnoreCase(input.getIn())) {
                checkHeader(name, where, errors);
            }
        }
    }

    private static void checkApiKey(AuthenticationSpec authentication, String where,
            List<String> errors) {
        if (authentication instanceof ApiKeyAuthenticationSpec apiKey
                && !apiKey.isQueryPlacement()) {
            checkHeader(apiKey.getKey(), where + "its authentication", errors);
        }
    }

    private static void checkHeader(String name, String where, List<String> errors) {
        if (overridesMethod(name)) {
            errors.add(where + " sends the header '" + name
                    + "', which can turn a read into a write");
        }
    }

    private static void checkForward(RestServerForwardSpec forward, String where,
            List<String> errors) {
        Set<String> headers = new LinkedHashSet<>(forward.getTrustedHeaders());
        headers.addAll(forward.getIdentityHeaders().keySet());
        for (String header : headers) {
            if (overridesMethod(header)) {
                errors.add(where + " forwards the header '" + header + "', which can turn a read"
                        + " into a write, but consumes '" + forward.getTargetNamespace()
                        + "' is readOnly: true");
            }
        }
    }

    private static boolean overridesMethod(String header) {
        return header != null && METHOD_OVERRIDES.contains(header.trim().toLowerCase(Locale.ROOT));
    }

    private static <T> void addAll(List<T> to, List<T> from) {
        if (from != null) {
            to.addAll(from);
        }
    }
}
