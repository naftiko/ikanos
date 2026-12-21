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
package io.ikanos.spec.consumes;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;
import io.ikanos.spec.consumes.http.HttpClientSpec;
import io.ikanos.spec.consumes.mcp.McpClientSpec;
import io.ikanos.spec.consumes.graphql.GraphqlClientSpec;
import io.ikanos.spec.consumes.grpc.GrpcClientSpec;
import io.ikanos.spec.consumes.async.AsyncClientSpec;
import io.ikanos.spec.consumes.kafka.KafkaClientSpec;
import io.ikanos.spec.consumes.oas.OasClientSpec;
import io.ikanos.spec.consumes.smithy.SmithyClientSpec;
import io.ikanos.spec.consumes.sql.SqlClientSpec;

/**
 * Registry of {@code consumes} types known to the spec module.
 *
 * <p>{@code http}, {@code mcp} and {@code sql} are core types, registered statically so that
 * loading them never depends on service discovery. Additional types are discovered once, lazily,
 * through {@link ClientSpecType} providers. A provider that claims an already registered type is
 * rejected.</p>
 */
public final class ClientSpecTypes {

    /** The built-in consumed HTTP type. */
    public static final String HTTP = "http";

    /** The built-in consumed MCP type. */
    public static final String MCP = McpClientSpec.TYPE;

    /** The built-in consumed SQL (JDBC) type. */
    public static final String SQL = SqlClientSpec.TYPE;

    /** The built-in consumed gRPC type; its runtime is the optional ikanos-client-grpc module. */
    public static final String GRPC = GrpcClientSpec.TYPE;

    /** The built-in consumed GraphQL type; its runtime is the optional ikanos-client-graphql. */
    public static final String GRAPHQL = GraphqlClientSpec.TYPE;

    /** The built-in consumed Smithy type; its runtime is the optional ikanos-client-smithy. */
    public static final String SMITHY = SmithyClientSpec.TYPE;

    /**
     * The built-in consumed OpenAPI type; expanded into a {@code type: http} adapter when the
     * capability loads, so it has no runtime of its own.
     */
    public static final String OAS = OasClientSpec.TYPE;

    /** The built-in consumed Kafka type; its runtime is the optional ikanos-client-kafka. */
    public static final String KAFKA = KafkaClientSpec.TYPE;

    /**
     * The built-in consumed AsyncAPI type; expanded into the adapter of its server's protocol
     * when the capability loads, so it has no runtime of its own.
     */
    public static final String ASYNC = AsyncClientSpec.TYPE;

    /** The types expanded into another adapter type at load, which no client adapter runs. */
    public static final Set<String> EXPANDED_AT_LOAD = Set.of(OAS, ASYNC);

    private static volatile Map<String, Class<? extends ClientSpec>> registry;

    private ClientSpecTypes() {
    }

    /**
     * Resolve the spec class for a {@code type} value.
     *
     * @param type the {@code type} value; {@code null} resolves to {@link #HTTP}
     * @return the spec class, or {@code null} when the type is not registered
     */
    public static Class<? extends ClientSpec> resolve(String type) {
        return registry().get(type == null ? HTTP : type);
    }

    /** @return the registered type names, in registration order */
    public static Set<String> registeredTypes() {
        return registry().keySet();
    }

    private static Map<String, Class<? extends ClientSpec>> registry() {
        Map<String, Class<? extends ClientSpec>> current = registry;
        if (current == null) {
            synchronized (ClientSpecTypes.class) {
                current = registry;
                if (current == null) {
                    current = load(ServiceLoader.load(ClientSpecType.class,
                            ClientSpecType.class.getClassLoader()));
                    registry = current;
                }
            }
        }
        return current;
    }

    /**
     * Build a registry from the built-in type plus the given providers. Package-private for tests.
     *
     * @throws IllegalStateException when two providers claim the same type
     */
    static Map<String, Class<? extends ClientSpec>> load(Iterable<ClientSpecType> providers) {
        Map<String, Class<? extends ClientSpec>> map = new LinkedHashMap<>();
        map.put(HTTP, HttpClientSpec.class);
        map.put(MCP, McpClientSpec.class);
        map.put(SQL, SqlClientSpec.class);
        map.put(GRPC, GrpcClientSpec.class);
        map.put(GRAPHQL, GraphqlClientSpec.class);
        map.put(SMITHY, SmithyClientSpec.class);
        map.put(OAS, OasClientSpec.class);
        map.put(KAFKA, KafkaClientSpec.class);
        map.put(ASYNC, AsyncClientSpec.class);
        for (ClientSpecType provider : providers) {
            String type = provider.type();
            if (type == null || type.isBlank()) {
                throw new IllegalStateException(
                        "ClientSpecType provider " + provider.getClass().getName()
                                + " declares no type");
            }
            if (map.containsKey(type)) {
                throw new IllegalStateException("Duplicate consumes type '" + type
                        + "' registered by " + provider.getClass().getName());
            }
            map.put(type, provider.specClass());
        }
        return Collections.unmodifiableMap(map);
    }
}
