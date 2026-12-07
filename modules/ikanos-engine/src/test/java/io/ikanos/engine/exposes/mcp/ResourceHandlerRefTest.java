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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.net.ServerSocket;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.restlet.Application;
import org.restlet.Component;
import org.restlet.Restlet;
import org.restlet.data.MediaType;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import org.restlet.routing.Router;
import tools.jackson.databind.ObjectMapper;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.ServerAdapter;
import io.ikanos.engine.util.OperationStepExecutor;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * MCP resources that expose an aggregate flow with {@code ref:} (#1342): the flow runs on every
 * read with the URI template variables as its inputs.
 */
class ResourceHandlerRefTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();

    /** A flow that reads one order upstream, and a resource that exposes it. */
    private static String orderCapability(int port, String resources) {
        return """
                ikanos: "%s"
                capability:
                  consumes:
                    - type: "http"
                      namespace: "shop-api"
                      baseUri: "http://localhost:%d/v1"
                      resources:
                        orders:
                          path: "/orders/{{id}}"
                          operations:
                            get-order:
                              method: "GET"
                  aggregates:
                    - namespace: "orders"
                      title: "Orders"
                      flows:
                        get-order:
                          description: "One order, by its number."
                          semantics:
                            safe: true
                          inputParameters:
                            id:
                              type: integer
                              required: true
                              description: "Order number"
                          call: "shop-api.get-order"
                        sample:
                          description: "A sample order, without any upstream."
                          outputParameters:
                            name:
                              type: string
                              value: "Sample"
                        by-number:
                          description: "An order, by its kebab-case number."
                          inputParameters:
                            order-number:
                              type: string
                              required: true
                              description: "Order number"
                          outputParameters:
                            name:
                              type: string
                              value: "Numbered"
                        by-code:
                          description: "An order, by its kebab-case integer code."
                          inputParameters:
                            order-code:
                              type: integer
                              required: true
                              description: "Order code"
                          outputParameters:
                            name:
                              type: string
                              value: "Coded"
                        by-filter:
                          description: "Orders matching a filter."
                          inputParameters:
                            filter:
                              type: object
                              description: "Filter"
                          outputParameters:
                            name:
                              type: string
                              value: "Filtered"
                        confirm:
                          description: "Asks the caller to confirm, then answers."
                          steps:
                            - name: "ask"
                              type: elicit
                              message: "Show the order?"
                              fields:
                                confirmed:
                                  type: boolean
                                  description: "Whether to show it"
                  exposes:
                    - type: "mcp"
                      address: "localhost"
                      port: 0
                      namespace: "shop"
                      resources:
                %s
                """.formatted(IKANOS, port, resources.indent(10).stripTrailing());
    }

    @Test
    void readShouldRunTheReferencedFlowWithTheTemplateVariablesAsInputs() throws Exception {
        int port = findFreePort();
        Component server = createJsonServer(port,
                Map.of("/v1/orders/42", "{\"id\":42,\"name\":\"Widget\"}"));
        server.start();
        try {
            ResourceHandler handler = handlerOf(orderCapability(port, """
                    order-name:
                      title: "Order name"
                      uri: "orders://{id}/name"
                      ref: "orders.get-order"
                      outputParameters:
                        - type: string
                          mapping: "$.name"
                    """));

            List<ResourceHandler.ResourceContent> contents = handler.read("orders://42/name");

            assertEquals(1, contents.size());
            assertEquals("\"Widget\"", contents.get(0).text);
            assertEquals("application/json", contents.get(0).mimeType);
        } finally {
            server.stop();
        }
    }

    @Test
    void readShouldFailWhenTheUpstreamAnswersAnError() throws Exception {
        int port = findFreePort();
        Component server = createJsonServer(port, Map.of());
        server.start();
        try {
            ResourceHandler handler = handlerOf(orderCapability(port, """
                    order:
                      title: "Order"
                      uri: "orders://{id}"
                      ref: "orders.get-order"
                    """));

            assertThrows(OperationStepExecutor.StepFailedException.class,
                    () -> handler.read("orders://7"));
        } finally {
            server.stop();
        }
    }

    @Test
    void readShouldRefuseATemplateValueThatIsNotOfTheInputType() throws Exception {
        ResourceHandler handler = handlerOf(orderCapability(findFreePort(), """
                order:
                  title: "Order"
                  uri: "orders://{id}"
                  ref: "orders.get-order"
                """));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> handler.read("orders://abc"));
        assertTrue(e.getMessage().contains("must be an integer"), e.getMessage());
    }

    @Test
    void readShouldReturnTheOutputOfAMockFlow() throws Exception {
        ResourceHandler handler = handlerOf(orderCapability(findFreePort(), """
                sample:
                  title: "Sample order"
                  uri: "orders://sample"
                  ref: "orders.sample"
                """));

        List<ResourceHandler.ResourceContent> contents = handler.read("orders://sample");

        assertEquals("{\"name\":\"Sample\"}", contents.get(0).text);
    }

    @Test
    void listShouldInheritTheDescriptionOfTheFlow() throws Exception {
        ResourceHandler handler = handlerOf(orderCapability(findFreePort(), """
                sample:
                  title: "Sample order"
                  uri: "orders://sample"
                  ref: "orders.sample"
                """));

        ResourceHandler.ResourceDescriptor descriptor = handler.listAll().get(0);

        assertEquals("A sample order, without any upstream.", descriptor.description());
    }

    @Test
    void flowInputsShouldReadATemplateValueAsTheDeclaredIntegerOfTheInput() throws Exception {
        Capability capability = capabilityFromYaml(orderCapability(findFreePort(), """
                order:
                  title: "Order"
                  uri: "orders://{id}"
                  ref: "orders.get-order"
                """));

        Map<String, Object> inputs = ResourceHandler.flowInputs(
                capability.lookupFlow("orders.get-order"), Map.of("id", "42"));

        assertEquals(42, inputs.get("id"));
    }

    @Test
    void loadShouldRefuseATemplateVariableThatIsNotAFlowInput() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> capabilityFromYaml(orderCapability(findFreePort(), """
                        order:
                          title: "Order"
                          uri: "orders://{number}"
                          ref: "orders.get-order"
                        """)));
        assertTrue(e.getMessage().contains("has no input 'number'"), e.getMessage());
    }

    @Test
    void loadShouldRefuseARequiredFlowInputThatTheResourceDoesNotGive() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> capabilityFromYaml(orderCapability(findFreePort(), """
                        order:
                          title: "Order"
                          uri: "orders://latest"
                          ref: "orders.get-order"
                        """)));
        assertTrue(e.getMessage().contains("input 'id' is required"), e.getMessage());
    }

    @Test
    void loadShouldAcceptARequiredFlowInputSetByWith() throws Exception {
        int port = findFreePort();
        Component server = createJsonServer(port,
                Map.of("/v1/orders/1", "{\"id\":1,\"name\":\"First\"}"));
        server.start();
        try {
            ResourceHandler handler = handlerOf(orderCapability(port, """
                    first-order:
                      title: "First order"
                      uri: "orders://first"
                      ref: "orders.get-order"
                      with:
                        id: 1
                    """));

            assertTrue(handler.read("orders://first").get(0).text.contains("First"));
        } finally {
            server.stop();
        }
    }

    @Test
    void loadShouldRefuseRefNextToCall() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> capabilityFromYaml(orderCapability(findFreePort(), """
                        order:
                          title: "Order"
                          uri: "orders://{id}"
                          ref: "orders.get-order"
                          call: "shop-api.get-order"
                        """)));
        assertTrue(e.getMessage().contains("cannot also declare 'call:'"), e.getMessage());
    }

    @Test
    void loadShouldAcceptAVariablePassedToAKebabCaseInputThroughWith() throws Exception {
        ResourceHandler handler = handlerOf(orderCapability(findFreePort(), """
                numbered:
                  title: "Numbered order"
                  uri: "orders://numbered/{order_number}"
                  ref: "orders.by-number"
                  with:
                    order-number: "{{order_number}}"
                """));

        assertEquals("{\"name\":\"Numbered\"}", handler.read("orders://numbered/7").get(0).text);
    }

    @Test
    void readShouldRefuseAValuePassedThroughWithThatIsNotOfTheInputType() throws Exception {
        ResourceHandler handler = handlerOf(orderCapability(findFreePort(), """
                coded:
                  title: "Coded order"
                  uri: "orders://coded/{order_code}"
                  ref: "orders.by-code"
                  with:
                    order-code: "{{order_code}}"
                """));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> handler.read("orders://coded/abc"));
        assertTrue(e.getMessage().contains("must be an integer"), e.getMessage());
    }

    @Test
    void flowInputsShouldReadAValuePassedThroughWithAsTheDeclaredIntegerOfTheInput()
            throws Exception {
        Capability capability = capabilityFromYaml(orderCapability(findFreePort(), """
                coded:
                  title: "Coded order"
                  uri: "orders://coded/{order_code}"
                  ref: "orders.by-code"
                  with:
                    order-code: "{{order_code}}"
                """));

        Map<String, Object> inputs = ResourceHandler.flowInputs(
                capability.lookupFlow("orders.by-code"),
                Map.of("order_code", "7", "order-code", "7"));

        assertEquals(7, inputs.get("order-code"));
    }

    @Test
    void loadShouldAcceptAVariablePassedOnByTheNamespaceAliasForm() throws Exception {
        ResourceHandler handler = handlerOf(orderCapability(findFreePort(), """
                coded:
                  title: "Coded order"
                  uri: "orders://coded/{order_code}"
                  ref: "orders.by-code"
                  with:
                    order-code: "shop.order_code"
                """));

        assertEquals("{\"name\":\"Coded\"}", handler.read("orders://coded/7").get(0).text);
    }

    @Test
    void loadShouldRefuseAVariablePassedThroughWithToAnObjectInput() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> capabilityFromYaml(orderCapability(findFreePort(), """
                        filtered:
                          title: "Filtered orders"
                          uri: "orders://filtered/{f}"
                          ref: "orders.by-filter"
                          with:
                            filter: "{{f}}"
                        """)));
        assertTrue(e.getMessage().contains("through 'with' to input 'filter'"), e.getMessage());
    }

    @Test
    void loadShouldSuggestWithForARequiredKebabCaseInput() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> capabilityFromYaml(orderCapability(findFreePort(), """
                        numbered:
                          title: "Numbered order"
                          uri: "orders://numbered"
                          ref: "orders.by-number"
                        """)));
        assertTrue(e.getMessage().contains("name it {order_number} and set"
                + " 'with: { order-number: \"{{order_number}}\" }'"), e.getMessage());
    }

    @Test
    void loadShouldRefuseATemplateVariableBoundToAnObjectInput() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> capabilityFromYaml(orderCapability(findFreePort(), """
                        filtered:
                          title: "Filtered orders"
                          uri: "orders://filtered/{filter}"
                          ref: "orders.by-filter"
                        """)));
        assertTrue(e.getMessage().contains("A URI segment can only carry a scalar"),
                e.getMessage());
    }

    @Test
    void resourceMayElicitShouldFollowTheRefToAFlowThatAsks() throws Exception {
        McpServerAdapter adapter = adapterOf(orderCapability(findFreePort(), """
                confirmed:
                  title: "Confirmed order"
                  uri: "orders://confirmed"
                  ref: "orders.confirm"
                """));

        assertTrue(adapter.resourceMayElicit("orders://confirmed"));
    }

    private static ResourceHandler handlerOf(String yaml) throws Exception {
        return adapterOf(yaml).getResourceHandler();
    }

    private static McpServerAdapter adapterOf(String yaml) throws Exception {
        Capability capability = capabilityFromYaml(yaml);
        for (ServerAdapter adapter : capability.getServerAdapters()) {
            if (adapter instanceof McpServerAdapter mcp) {
                return mcp;
            }
        }
        throw new IllegalStateException("No MCP adapter");
    }

    private static Capability capabilityFromYaml(String yaml) throws Exception {
        ObjectMapper mapper = IkanosMappers.lenientYaml();
        IkanosSpec spec = mapper.readValue(yaml, IkanosSpec.class);
        return new Capability(spec);
    }

    private static Component createJsonServer(int port, Map<String, String> pathToBody) {
        Component component = new Component();
        component.getServers().add(Protocol.HTTP, port);
        component.getDefaultHost().attach(new Application() {
            @Override
            public Restlet createInboundRoot() {
                Router router = new Router(getContext());
                pathToBody.forEach((path, body) -> router.attach(path, new Restlet() {
                    @Override
                    public void handle(org.restlet.Request request,
                            org.restlet.Response response) {
                        response.setStatus(Status.SUCCESS_OK);
                        response.setEntity(body, MediaType.APPLICATION_JSON);
                    }
                }));
                return router;
            }
        });
        return component;
    }

    private static int findFreePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
