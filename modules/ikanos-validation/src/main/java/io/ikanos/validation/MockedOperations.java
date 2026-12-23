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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import io.ikanos.spec.CapabilitySpec;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.OperationSpec;
import io.ikanos.spec.OutputParameterSpec;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.ContractClientSpec;
import io.ikanos.spec.consumes.http.HttpClientResourceSpec;
import io.ikanos.spec.consumes.http.HttpClientSpec;
import io.ikanos.spec.consumes.mcp.McpClientSpec;
import io.ikanos.spec.consumes.oas.OasClientSpec;
import io.ikanos.spec.consumes.sql.SqlClientSpec;

/**
 * The consumed operations whose outputs are static values (#1543). A mocked operation (every
 * output static, {@link OperationSpec#isMocked()}) sends no request: {@code ikanos serve} logs a
 * warning for each one and {@code ikanos validate} lists them. In an operation that is called
 * (some outputs are JSONPaths), a static output is a constant: a Mustache tag in it is not
 * resolved, which {@link #findWarnings(IkanosSpec)} reports.
 */
public final class MockedOperations {

    private MockedOperations() {
    }

    /**
     * @param spec the capability; {@code null} has none
     * @return {@code namespace.operation} of every mocked consumed operation the document
     *         declares inline, in declaration order
     */
    public static List<String> find(IkanosSpec spec) {
        List<String> mocked = new ArrayList<>();
        operations(spec).forEach((name, operation) -> {
            if (operation.isMocked()) {
                mocked.add(name);
            }
        });
        return mocked;
    }

    /**
     * @param name the operation, as {@code namespace.operation}
     * @return the warning {@code ikanos serve} logs for a mocked operation
     */
    public static String warning(String name) {
        return "Consumed operation '" + name + "' is mocked: every output is a static value, so"
                + " a call to it sends no request and answers those values. Write JSONPaths"
                + " ('$.field') in its outputs to call the upstream.";
    }

    /**
     * @param spec the capability; {@code null} has none
     * @return one warning per static output with a Mustache tag in an operation that is called:
     *         there the output is a constant and the tag is written as is
     */
    public static List<String> findWarnings(IkanosSpec spec) {
        List<String> warnings = new ArrayList<>();
        operations(spec).forEach((name, operation) -> {
            if (operation.isMocked()) {
                return;
            }
            for (OutputParameterSpec output : operation.getOutputParameters()) {
                if (output.isStatic() && hasTag(output.getValueNode())) {
                    warnings.add("Consumed operation '" + name + "', output '"
                            + output.getName() + "': the operation is called (another output is"
                            + " a JSONPath), so this static value is a constant and its Mustache"
                            + " tag is not resolved. Make every output static to mock the"
                            + " operation, or drop the tag.");
                }
            }
        });
        return warnings;
    }

    private static boolean hasTag(JsonNode node) {
        if (node == null) {
            return false;
        }
        if (node.isString()) {
            return node.asString().contains("{{");
        }
        for (JsonNode child : node) {
            if (hasTag(child)) {
                return true;
            }
        }
        return false;
    }

    /** Every inline consumed operation, keyed {@code namespace.operation}, in order. */
    static Map<String, OperationSpec> operations(IkanosSpec spec) {
        Map<String, OperationSpec> operations = new LinkedHashMap<>();
        CapabilitySpec capability = spec != null ? spec.getCapability() : null;
        if (capability == null || capability.getConsumes() == null) {
            return operations;
        }
        for (ClientSpec client : capability.getConsumes()) {
            String namespace = client.getNamespace();
            if (client instanceof HttpClientSpec http) {
                for (HttpClientResourceSpec resource : http.getResources().values()) {
                    resource.getOperations().forEach(
                            (name, op) -> operations.put(namespace + "." + name, op));
                }
            } else if (client instanceof McpClientSpec mcp) {
                mcp.getTools().forEach((name, op) -> operations.put(namespace + "." + name, op));
            } else if (client instanceof ContractClientSpec contract) {
                contract.operations()
                        .forEach((name, op) -> operations.put(namespace + "." + name, op));
            } else if (client instanceof SqlClientSpec sql) {
                sql.getProcedures()
                        .forEach((name, op) -> operations.put(namespace + "." + name, op));
            } else if (client instanceof OasClientSpec oas) {
                oas.getOperations()
                        .forEach((name, op) -> operations.put(namespace + "." + name, op));
            }
        }
        return operations;
    }
}
