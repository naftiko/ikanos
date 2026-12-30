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
package io.ikanos.engine.exposes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.data.Method;
import org.restlet.data.Reference;
import org.restlet.data.Status;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.mcp.McpServerAdapter;
import io.ikanos.engine.exposes.mcp.ProtocolDispatcher;
import io.ikanos.engine.exposes.rest.ResourceRestlet;
import io.ikanos.engine.exposes.rest.RestServerAdapter;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.exposes.rest.RestServerResourceSpec;
import io.ikanos.spec.exposes.rest.RestServerSpec;
import io.ikanos.spec.util.IkanosMappers;

/**
 * An MCP tool, a REST operation and a flow reached through {@code ref} answer typed numbers,
 * booleans, objects and multi-item arrays from their static {@code value}s (#1541).
 */
class TypedStaticValuesIntegrationTest {

    private static final ObjectMapper JSON = IkanosMappers.lenientJson();

    private static Capability capability;

    @BeforeAll
    static void load() throws Exception {
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(
                new File("src/test/resources/mocks/typed-static-values.yaml"), IkanosSpec.class);
        capability = new Capability(spec);
    }

    @Test
    void mockToolShouldAnswerTypedValues() throws Exception {
        JsonNode payload = callTool("get-ship", "{\"imo_number\":\"9321483\"}");

        assertEquals(JSON.readTree("{\"imo\":\"9321483\",\"status\":\"active\",\"crew\":12}"),
                payload.path("ship"));
        assertTrue(payload.path("tonnage").isNumber());
        assertEquals(51200, payload.path("tonnage").asInt());
        assertTrue(payload.path("active").isBoolean());
        assertEquals(3, payload.path("ports").size(), "an array keeps every item");
    }

    @Test
    void toolReferencingAMockFlowShouldAnswerTypedValues() throws Exception {
        JsonNode payload = callTool("plan-voyage", "{\"imo\":\"9321483\"}");

        assertFlowAnswer(payload);
    }

    @Test
    void mockRestOperationShouldAnswerTypedValues() throws Exception {
        JsonNode payload = get("ships", "http://localhost/ships?imo_number=9321483");

        assertEquals("9321483", payload.path("imo").asString());
        assertTrue(payload.path("tonnage").isNumber());
        assertTrue(payload.path("active").isBoolean());
        assertEquals(2, payload.path("crew").size());
        assertEquals("engineer", payload.path("crew").get(1).path("role").asString());
        assertTrue(payload.path("specs").path("length").isNumber(),
                "a nested string value on a number output answers a number");
        assertEquals(229, payload.path("specs").path("length").asInt());
    }

    @Test
    void restOperationReferencingAMockFlowShouldAnswerTypedValues() throws Exception {
        JsonNode payload = get("voyages", "http://localhost/voyages?imo=9321483");

        assertFlowAnswer(payload);
    }

    private static void assertFlowAnswer(JsonNode payload) throws Exception {
        assertEquals("V-9321483", payload.path("voyageId").asString());
        assertTrue(payload.path("days").isNumber());
        assertEquals(3, payload.path("days").asInt());
        assertTrue(payload.path("confirmed").isBoolean(),
                "a string value on a boolean output answers a boolean");
        assertEquals(JSON.readTree(
                "[{\"from\":\"NOOSL\",\"to\":\"NLRTM\"},{\"from\":\"NLRTM\",\"to\":\"SGSIN\"}]"),
                payload.path("legs"));
    }

    private static JsonNode callTool(String name, String arguments) throws Exception {
        McpServerAdapter adapter = (McpServerAdapter) capability.getServerAdapters().get(0);
        JsonNode response = new ProtocolDispatcher(adapter).dispatch(JSON.readTree(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\""
                        + name + "\",\"arguments\":" + arguments
                        + ",\"_meta\":{\"io.modelcontextprotocol/clientCapabilities\":{},"
                        + "\"io.modelcontextprotocol/protocolVersion\":\""
                        + ProtocolDispatcher.MCP_PROTOCOL_VERSION + "\"}}}"))
                .responseBody();
        assertFalse(response.path("result").path("isError").asBoolean(), response.toString());
        return JSON.readTree(response.path("result").path("content").get(0).path("text")
                .asString());
    }

    private static JsonNode get(String resourceName, String uri) throws Exception {
        RestServerAdapter adapter = (RestServerAdapter) capability.getServerAdapters().get(1);
        RestServerSpec spec = (RestServerSpec) adapter.getSpec();
        RestServerResourceSpec resource = spec.getResources().get(resourceName);
        ResourceRestlet restlet = new ResourceRestlet(capability, spec, resource);
        Request request = new Request(Method.GET, new Reference(uri));
        Response response = new Response(request);
        restlet.handle(request, response);
        assertEquals(Status.SUCCESS_OK, response.getStatus(), response.getEntityAsText());
        return JSON.readTree(response.getEntity().getText());
    }
}
