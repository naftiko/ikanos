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
package io.ikanos.spec.openapi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import io.swagger.v3.core.util.Yaml;
import io.swagger.v3.core.util.Yaml31;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.SpecVersion;
import io.swagger.v3.oas.models.parameters.Parameter;
import io.swagger.v3.oas.models.security.SecurityScheme;
import io.ikanos.spec.CapabilitySpec;
import io.ikanos.spec.InfoSpec;
import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.OutputParameterSpec;
import io.ikanos.spec.consumes.http.ApiKeyAuthenticationSpec;
import io.ikanos.spec.consumes.http.AuthenticationSpec;
import io.ikanos.spec.consumes.http.BasicAuthenticationSpec;
import io.ikanos.spec.consumes.http.BearerAuthenticationSpec;
import io.ikanos.spec.consumes.http.DigestAuthenticationSpec;
import io.ikanos.spec.consumes.http.OAuth2AuthenticationSpec;
import io.ikanos.spec.exposes.AuthorizationSpec;
import io.ikanos.spec.exposes.ServerTlsSpec;
import io.ikanos.spec.exposes.rest.RestServerOperationSpec;
import io.ikanos.spec.exposes.rest.RestServerResourceSpec;
import io.ikanos.spec.exposes.rest.RestServerSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.JsonNode;


public class OasExportBuilderTest {

    private static final String TYPES_KEPT = "#876: the 3.1 export must keep every schema type";

    private OasExportBuilder builder;

    @BeforeEach
    void setUp() {
        builder = new OasExportBuilder();
    }

    // ── Cache-Control (#1021) ──

    @Test
    void documentCacheControlShouldDescribeTheHeaderOnASuccessfulGet() {
        RestServerSpec rest = new RestServerSpec(null, 8080, "demo");
        rest.setTtlMs(300_000);
        rest.setCacheScope("public");
        io.swagger.v3.oas.models.Operation operation = operationWith200();

        builder.documentCacheControl(rest, operation("GET"), operation);

        assertTrue(operation.getResponses().get("200").getHeaders().get("Cache-Control")
                .getDescription().contains("`public, max-age=300`"));
    }

    @Test
    void documentCacheControlShouldDescribeNoStoreForAZeroTtl() {
        RestServerSpec rest = new RestServerSpec(null, 8080, "demo");
        RestServerOperationSpec get = operation("GET");
        get.setTtlMs(0);
        io.swagger.v3.oas.models.Operation operation = operationWith200();

        builder.documentCacheControl(rest, get, operation);

        assertTrue(operation.getResponses().get("200").getHeaders().get("Cache-Control")
                .getDescription().contains("`no-store`"));
    }

    @Test
    void documentCacheControlShouldSayAnAutoScopeIsDerived() {
        RestServerSpec rest = new RestServerSpec(null, 8080, "demo");
        rest.setTtlMs(60_000);
        rest.setCacheScope("auto");
        io.swagger.v3.oas.models.Operation operation = operationWith200();

        builder.documentCacheControl(rest, operation("GET"), operation);

        assertTrue(operation.getResponses().get("200").getHeaders().get("Cache-Control")
                .getDescription().contains("derived by the engine"));
    }

    @Test
    void documentCacheControlShouldAddNothingToAWrite() {
        RestServerSpec rest = new RestServerSpec(null, 8080, "demo");
        rest.setTtlMs(60_000);
        io.swagger.v3.oas.models.Operation operation = operationWith200();

        builder.documentCacheControl(rest, operation("POST"), operation);

        assertNull(operation.getResponses().get("200").getHeaders());
    }

    @Test
    void documentCacheControlShouldAddNothingWhenNoTtlIsSet() {
        RestServerSpec rest = new RestServerSpec(null, 8080, "demo");
        io.swagger.v3.oas.models.Operation operation = operationWith200();

        builder.documentCacheControl(rest, operation("GET"), operation);

        assertNull(operation.getResponses().get("200").getHeaders());
    }

    private static RestServerOperationSpec operation(String method) {
        RestServerOperationSpec op = new RestServerOperationSpec();
        op.setMethod(method);
        return op;
    }

    private static io.swagger.v3.oas.models.Operation operationWith200() {
        return new io.swagger.v3.oas.models.Operation().responses(
                new io.swagger.v3.oas.models.responses.ApiResponses().addApiResponse("200",
                        new io.swagger.v3.oas.models.responses.ApiResponse().description("OK")));
    }

    // ── Info mapping ──

    @Test
    void buildShouldMapInfoLabelToTitle() {
        IkanosSpec spec = minimalSpec("My API", "A test API");
        OasExportResult result = builder.build(spec, null);

        assertEquals("My API", result.getOpenApi().getInfo().getTitle());
        assertEquals("A test API", result.getOpenApi().getInfo().getDescription());
    }

    @Test
    void buildShouldUseDefaultTitleWhenNoDisplay() {
        IkanosSpec spec = minimalSpec(null, null);
        OasExportResult result = builder.build(spec, null);

        assertEquals("ikanos Capability", result.getOpenApi().getInfo().getTitle());
        assertTrue(result.getWarnings().stream()
                .anyMatch(w -> w.contains("No info.title")));
    }

    // ── Server mapping ──

    @Test
    void buildShouldWarnWhenThePortComesFromABinding() throws Exception {
        IkanosSpec spec = io.ikanos.spec.util.IkanosMappers.yaml().readValue("""
                capability:
                  exposes:
                    - type: rest
                      address: localhost
                      port: "{{PORT}}"
                      namespace: api
                """, IkanosSpec.class);

        OasExportResult result = builder.build(spec, null);

        assertEquals("http://localhost", result.getOpenApi().getServers().get(0).getUrl());
        assertTrue(result.getWarnings().stream().anyMatch(w -> w.contains("{{PORT}}")),
                result.getWarnings().toString());
    }

    @Test
    void buildShouldMapAddressAndPort() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);
        rest.setAddress("localhost");
        rest.setPort(8080);

        OasExportResult result = builder.build(spec, null);

        assertEquals("http://localhost:8080",
                result.getOpenApi().getServers().get(0).getUrl());
    }

    @Test
    void buildShouldNormalizeWildcardAddress() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);
        rest.setAddress("0.0.0.0");
        rest.setPort(3000);

        OasExportResult result = builder.build(spec, null);

        assertEquals("http://localhost:3000",
                result.getOpenApi().getServers().get(0).getUrl());
    }

    // ── Paths ──

    @Test
    void buildShouldCreatePathsFromResources() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);
        addResource(rest, resourceWithOperation("/pets", "pets",
                "GET", "list-pets", "List all pets"));
        addResource(rest, resourceWithOperation("/stores", "stores",
                "GET", "list-stores", "List stores"));

        OasExportResult result = builder.build(spec, null);

        assertNotNull(result.getOpenApi().getPaths().get("/pets"));
        assertNotNull(result.getOpenApi().getPaths().get("/stores"));
    }

    @Test
    void buildShouldMapOperationIdAndTags() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);
        addResource(rest, resourceWithOperation("/pets", "pets",
                "GET", "list-pets", "List all pets"));

        OasExportResult result = builder.build(spec, null);

        Operation op = result.getOpenApi().getPaths().get("/pets").getGet();
        assertEquals("list-pets", op.getOperationId());
        assertEquals(List.of("pets"), op.getTags());
    }

    // ── Parameters ──

    @Test
    void buildShouldMapQueryParameters() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);
        RestServerResourceSpec resource = resourceWithOperation("/pets", "pets",
                "GET", "list-pets", null);

        InputParameterSpec param = new InputParameterSpec();
        param.setName("limit");
        param.setIn("query");
        param.setType("number");
        param.setRequired(false);
        firstOp(resource).setInputParameters(Map.of(param.getName(), param));
        addResource(rest, resource);

        OasExportResult result = builder.build(spec, null);

        Operation op = result.getOpenApi().getPaths().get("/pets").getGet();
        assertEquals(1, op.getParameters().size());
        assertEquals("limit", op.getParameters().get(0).getName());
        assertEquals("query", op.getParameters().get(0).getIn());
    }

    @Test
    void buildShouldMarkRestParameterRequiredWhenRequiredIsNotDeclared() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);
        RestServerResourceSpec resource = resourceWithOperation("/pets", "pets",
                "GET", "list-pets", null);

        // A REST exposed parameter cannot declare `required`: it keeps the previous default
        // (required) when exported, unlike an MCP tool input (#977).
        InputParameterSpec param = new InputParameterSpec();
        param.setName("species");
        param.setIn("query");
        param.setType("string");
        firstOp(resource).setInputParameters(Map.of(param.getName(), param));
        addResource(rest, resource);

        OasExportResult result = builder.build(spec, null);

        Operation op = result.getOpenApi().getPaths().get("/pets").getGet();
        assertTrue(op.getParameters().get(0).getRequired());
    }

    @Test
    void buildShouldListRestBodyParameterAsRequiredWhenRequiredIsNotDeclared() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);
        RestServerResourceSpec resource = resourceWithOperation("/pets", "pets",
                "POST", "create-pet", null);

        InputParameterSpec nameParam = new InputParameterSpec();
        nameParam.setName("name");
        nameParam.setIn("body");
        nameParam.setType("string");
        firstOp(resource).setInputParameters(Map.of(nameParam.getName(), nameParam));
        addResource(rest, resource);

        OasExportResult result = builder.build(spec, null);

        @SuppressWarnings("unchecked")
        List<String> required = (List<String>) result.getOpenApi().getPaths().get("/pets")
                .getPost().getRequestBody().getContent().get("application/json").getSchema()
                .getRequired();
        assertEquals(List.of("name"), required);
    }

    @Test
    void buildShouldInheritResourceInputsInEveryOperation() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);
        RestServerResourceSpec resource = resourceWithOperation("/pets/{{petId}}", "pet",
                "GET", "get-pet", null);
        InputParameterSpec petId = input("petId", "path", "Pet identifier.");
        resource.setInputParameters(Map.of(petId.getName(), petId));
        InputParameterSpec fields = input("fields", "query", "Fields to return.");
        firstOp(resource).setInputParameters(Map.of(fields.getName(), fields));
        addResource(rest, resource);

        Operation op = builder.build(spec, null).getOpenApi().getPaths().get("/pets/{petId}")
                .getGet();

        assertEquals(2, op.getParameters().size());
        assertEquals("petId", op.getParameters().get(0).getName());
        assertEquals("path", op.getParameters().get(0).getIn());
        assertEquals("fields", op.getParameters().get(1).getName());
    }

    @Test
    void buildShouldLetAnOperationInputOverrideTheResourceInputOfTheSameName() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);
        RestServerResourceSpec resource = resourceWithOperation("/pets/{{petId}}", "pet",
                "GET", "get-pet", null);
        InputParameterSpec inherited = input("petId", "path", "Inherited.");
        resource.setInputParameters(Map.of(inherited.getName(), inherited));
        InputParameterSpec own = input("petId", "path", "Declared by the operation.");
        firstOp(resource).setInputParameters(Map.of(own.getName(), own));
        addResource(rest, resource);

        Operation op = builder.build(spec, null).getOpenApi().getPaths().get("/pets/{petId}")
                .getGet();

        assertEquals(1, op.getParameters().size());
        assertEquals("Declared by the operation.", op.getParameters().get(0).getDescription());
    }

    @Test
    void buildShouldMapBodyParametersToRequestBody() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);
        RestServerResourceSpec resource = resourceWithOperation("/pets", "pets",
                "POST", "create-pet", null);

        InputParameterSpec nameParam = new InputParameterSpec();
        nameParam.setName("name");
        nameParam.setIn("body");
        nameParam.setType("string");
        nameParam.setRequired(true);
        firstOp(resource).setInputParameters(Map.of(nameParam.getName(), nameParam));
        addResource(rest, resource);

        OasExportResult result = builder.build(spec, null);

        Operation op = result.getOpenApi().getPaths().get("/pets").getPost();
        assertNotNull(op.getRequestBody());
        assertNotNull(op.getRequestBody().getContent().get("application/json"));
    }

    // ── Responses ──

    @Test
    void buildShouldMap200ResponseFromOutputParameters() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);
        RestServerResourceSpec resource = resourceWithOperation("/pets", "pets",
                "GET", "list-pets", null);

        OutputParameterSpec outParam = new OutputParameterSpec();
        outParam.setName("id");
        outParam.setType("number");
        firstOp(resource).getOutputParameters().add(outParam);
        addResource(rest, resource);

        OasExportResult result = builder.build(spec, null);

        Operation op = result.getOpenApi().getPaths().get("/pets").getGet();
        assertNotNull(op.getResponses().get("200"));
        assertNotNull(op.getResponses().get("200").getContent());
    }

    @Test
    void buildShouldDocumentA202OnAnOperationThatAsksForInput() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);
        RestServerResourceSpec asking = resourceWithOperation("/confirm", "confirm", "POST",
                "confirm", null);
        java.util.LinkedHashMap<String, io.ikanos.spec.util.OperationStepSpec> steps =
                new java.util.LinkedHashMap<>();
        steps.put("confirm", new io.ikanos.spec.util.OperationStepElicitSpec("confirm",
                "Confirm?", Map.of("ok", Map.of("type", "boolean"))));
        firstOp(asking).setSteps(steps);
        addResource(rest, asking);
        addResource(rest, resourceWithOperation("/pets", "pets", "GET", "list-pets", null));

        OasExportResult result = builder.build(spec, null);

        Operation confirm = result.getOpenApi().getPaths().get("/confirm").getPost();
        assertNotNull(confirm.getResponses().get("202"));
        assertNotNull(confirm.getResponses().get("202").getHeaders().get("Location"));
        Operation list = result.getOpenApi().getPaths().get("/pets").getGet();
        assertNull(list.getResponses().get("202"), "An operation that never asks has no 202");
    }

    @Test
    void buildShouldDocumentA303WithLocationOnAnOperationThatDeclaresDownload() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);
        RestServerResourceSpec exports = resourceWithOperation("/exports", "exports", "GET",
                "export-orders", null);
        io.ikanos.spec.exposes.rest.RestOperationDownloadSpec download =
                new io.ikanos.spec.exposes.rest.RestOperationDownloadSpec();
        download.setUrl("url");
        firstOp(exports).setDownload(download);
        addResource(rest, exports);
        addResource(rest, resourceWithOperation("/pets", "pets", "GET", "list-pets", null));

        OasExportResult result = builder.build(spec, null);

        Operation export = result.getOpenApi().getPaths().get("/exports").getGet();
        assertNotNull(export.getResponses().get("303"));
        assertEquals("uri", export.getResponses().get("303").getHeaders().get("Location")
                .getSchema().getFormat());
        assertNotNull(export.getResponses().get("303").getHeaders().get("Cache-Control"));
        Operation list = result.getOpenApi().getPaths().get("/pets").getGet();
        assertNull(list.getResponses().get("303"), "An operation without download has no 303");
    }

    @Test
    void buildShouldDocumentNo303OnADownloadOperationThatAsks() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);
        RestServerResourceSpec asking = resourceWithOperation("/exports", "exports", "GET",
                "export-orders", null);
        java.util.LinkedHashMap<String, io.ikanos.spec.util.OperationStepSpec> steps =
                new java.util.LinkedHashMap<>();
        steps.put("confirm", new io.ikanos.spec.util.OperationStepElicitSpec("confirm",
                "Export?", Map.of("ok", Map.of("type", "boolean"))));
        firstOp(asking).setSteps(steps);
        io.ikanos.spec.exposes.rest.RestOperationDownloadSpec download =
                new io.ikanos.spec.exposes.rest.RestOperationDownloadSpec();
        download.setUrl("url");
        firstOp(asking).setDownload(download);
        addResource(rest, asking);

        OasExportResult result = builder.build(spec, null);

        Operation export = result.getOpenApi().getPaths().get("/exports").getGet();
        assertNull(export.getResponses().get("303"),
                "An operation that asks answers through rounds, never with a redirect");
        assertNotNull(export.getResponses().get("202"));
    }

    @Test
    void buildShouldDocumentNoStoreOnlyOnTheAnswersOfAnOperationThatAsks() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);
        rest.setTtlMs(60_000);
        rest.setCacheScope("public");
        java.util.LinkedHashMap<String, io.ikanos.spec.util.OperationStepSpec> steps =
                new java.util.LinkedHashMap<>();
        steps.put("confirm", new io.ikanos.spec.util.OperationStepElicitSpec("confirm",
                "Confirm?", Map.of("ok", Map.of("type", "boolean"))));
        RestServerResourceSpec cached = resourceWithOperation("/cached", "cached", "GET",
                "cached", null);
        firstOp(cached).setSteps(steps);
        addResource(rest, cached);
        RestServerResourceSpec written = resourceWithOperation("/written", "written", "POST",
                "written", null);
        firstOp(written).setSteps(steps);
        addResource(rest, written);

        OasExportResult result = builder.build(spec, null);

        for (Operation asking : List.of(
                result.getOpenApi().getPaths().get("/cached").getGet(),
                result.getOpenApi().getPaths().get("/written").getPost())) {
            asking.getResponses().forEach((status, response) -> {
                io.swagger.v3.oas.models.headers.Header cacheControl =
                        response.getHeaders() == null ? null
                                : response.getHeaders().get("Cache-Control");
                if ("202".equals(status)) {
                    assertNotNull(cacheControl, "The 202 says it is never stored");
                    assertTrue(cacheControl.getDescription().contains("`no-store`"),
                            cacheControl.getDescription());
                } else {
                    assertNull(cacheControl, status
                            + ": an operation that asks never sends the ordinary policy");
                }
            });
        }
    }

    @Test
    void buildShouldDocumentA202OnAnOperationThatReachesAConsumedToolThatMayAsk()
            throws Exception {
        IkanosSpec spec = io.ikanos.spec.util.IkanosMappers.yaml().readValue("""
                ikanos: "%s"
                info:
                  title: Test
                  description: Consumed MCP questions over REST
                capability:
                  consumes:
                  - type: mcp
                    namespace: customs
                    endpoint: https://customs.example.com/mcp
                    tools:
                      declare: { description: Declare, mayElicit: true }
                      lookup: { description: Look up }
                  aggregates:
                  - namespace: departure
                    flows:
                      declare:
                        description: Declare through a singleton call
                        call: customs.declare
                  exposes:
                  - type: rest
                    address: localhost
                    port: 8080
                    namespace: departures
                    resources:
                      steps:
                        path: /steps
                        operations:
                          steps:
                            method: POST
                            steps:
                              - {name: declare, type: call, what: customs.declare }
                      single:
                        path: /single
                        operations:
                          single: { method: POST, call: customs.declare }
                      flow:
                        path: /flow
                        operations:
                          flow: { method: POST, ref: departure.declare }
                      lookup:
                        path: /lookup
                        operations:
                          lookup: { method: GET, call: customs.lookup }
                """.formatted(VersionHelper.getSchemaVersion()), IkanosSpec.class);

        OasExportResult result = builder.build(spec, null);

        for (String path : new String[] {"/steps", "/single", "/flow"}) {
            assertNotNull(result.getOpenApi().getPaths().get(path).getPost().getResponses()
                    .get("202"), path);
        }
        assertNull(result.getOpenApi().getPaths().get("/lookup").getGet().getResponses()
                .get("202"), "A tool that never asks gives no 202");
    }

    @Test
    void buildShouldMap204ResponseWhenNoOutputParameters() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);
        addResource(rest, resourceWithOperation("/pets/{petId}", "pets",
                "DELETE", "delete-pet", null));

        OasExportResult result = builder.build(spec, null);

        Operation op = result.getOpenApi().getPaths().get("/pets/{petId}").getDelete();
        assertNotNull(op.getResponses().get("204"));
    }

    @Test
    void buildShouldMapNestedObjectOutputParameters() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);
        RestServerResourceSpec resource = resourceWithOperation("/pets/{petId}", "pets",
                "GET", "get-pet", null);

        OutputParameterSpec address = new OutputParameterSpec();
        address.setName("address");
        address.setType("object");
        OutputParameterSpec street = new OutputParameterSpec();
        street.setName("street");
        street.setType("string");
        address.getProperties().add(street);

        firstOp(resource).getOutputParameters().add(address);
        addResource(rest, resource);

        OasExportResult result = builder.build(spec, null);

        assertNotNull(result.getOpenApi().getPaths().get("/pets/{petId}").getGet()
                .getResponses().get("200"));
    }

    // ── Security ──

    @Test
    void buildShouldMapBearerAuthentication() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);
        addResource(rest, resourceWithOperation("/pets", "pets",
                "GET", "list-pets", null));
        BearerAuthenticationSpec bearer = new BearerAuthenticationSpec();
        bearer.setToken("{{TOKEN}}");
        rest.setAuthentication(bearer);

        OasExportResult result = builder.build(spec, null);

        assertNotNull(result.getOpenApi().getComponents());
        SecurityScheme scheme = result.getOpenApi().getComponents()
                .getSecuritySchemes().get("bearerAuth");
        assertEquals(SecurityScheme.Type.HTTP, scheme.getType());
        assertEquals("bearer", scheme.getScheme());
    }

    @Test
    void buildShouldMapBasicAuthentication() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);
        addResource(rest, resourceWithOperation("/pets", "pets",
                "GET", "list-pets", null));
        BasicAuthenticationSpec basic = new BasicAuthenticationSpec();
        basic.setUsername("user");
        basic.setPassword("pass".toCharArray());
        rest.setAuthentication(basic);

        OasExportResult result = builder.build(spec, null);

        SecurityScheme scheme = result.getOpenApi().getComponents()
                .getSecuritySchemes().get("basicAuth");
        assertEquals("basic", scheme.getScheme());
    }

    @Test
    void buildShouldMapApiKeyAuthentication() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);
        addResource(rest, resourceWithOperation("/pets", "pets",
                "GET", "list-pets", null));
        ApiKeyAuthenticationSpec apiKey = new ApiKeyAuthenticationSpec();
        apiKey.setKey("X-API-Key");
        apiKey.setPlacement("header");
        rest.setAuthentication(apiKey);

        OasExportResult result = builder.build(spec, null);

        SecurityScheme scheme = result.getOpenApi().getComponents()
                .getSecuritySchemes().get("apiKeyAuth");
        assertEquals(SecurityScheme.Type.APIKEY, scheme.getType());
        assertEquals("X-API-Key", scheme.getName());
    }

    @Test
    void buildShouldMapOauth2AuthenticationWithClientCredentialsFlow() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);
        addResource(rest, resourceWithOperation("/pets", "pets",
                "GET", "list-pets", null));
        OAuth2AuthenticationSpec oauth2 = new OAuth2AuthenticationSpec();
        oauth2.setAuthorizationServerUri("https://auth.example.com");
        oauth2.setTokenEndpoint("https://auth.example.com/oauth/token");
        oauth2.setScopes(List.of("read:pets", "write:pets"));
        rest.setAuthentication(oauth2);

        OasExportResult result = builder.build(spec, null);

        SecurityScheme scheme = result.getOpenApi().getComponents()
                .getSecuritySchemes().get("oauth2Auth");
        assertEquals(SecurityScheme.Type.OAUTH2, scheme.getType());
        assertNotNull(scheme.getFlows());
        assertNotNull(scheme.getFlows().getClientCredentials());
        assertEquals("https://auth.example.com/oauth/token",
                scheme.getFlows().getClientCredentials().getTokenUrl());
        assertTrue(scheme.getFlows().getClientCredentials().getScopes().containsKey("read:pets"));
        assertTrue(scheme.getFlows().getClientCredentials().getScopes().containsKey("write:pets"));
        assertTrue(result.getWarnings().stream()
                .noneMatch(w -> w.contains("tokenEndpoint")));
    }

    @Test
    void buildShouldFallbackToAuthorizationServerUriWhenTokenEndpointMissing() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);
        addResource(rest, resourceWithOperation("/pets", "pets",
                "GET", "list-pets", null));
        OAuth2AuthenticationSpec oauth2 = new OAuth2AuthenticationSpec();
        oauth2.setAuthorizationServerUri("https://auth.example.com");
        oauth2.setScopes(List.of("read:pets"));
        rest.setAuthentication(oauth2);

        OasExportResult result = builder.build(spec, null);

        SecurityScheme scheme = result.getOpenApi().getComponents()
                .getSecuritySchemes().get("oauth2Auth");
        assertEquals("https://auth.example.com",
                scheme.getFlows().getClientCredentials().getTokenUrl());
        assertTrue(result.getWarnings().stream()
                .anyMatch(w -> w.contains("No tokenEndpoint set")));
    }

    @Test
    void buildShouldNotSetScopesOnFlowWhenNull() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);
        addResource(rest, resourceWithOperation("/pets", "pets",
                "GET", "list-pets", null));
        OAuth2AuthenticationSpec oauth2 = new OAuth2AuthenticationSpec();
        oauth2.setTokenEndpoint("https://auth.example.com/oauth/token");
        rest.setAuthentication(oauth2);

        OasExportResult result = builder.build(spec, null);

        SecurityScheme scheme = result.getOpenApi().getComponents()
                .getSecuritySchemes().get("oauth2Auth");
        assertEquals(SecurityScheme.Type.OAUTH2, scheme.getType());
        assertNull(scheme.getFlows().getClientCredentials().getScopes(),
                "Scopes should not be set when source scopes are null");
    }

    @Test
    void buildShouldSetDocumentLevelSecurityForOauth2() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);
        addResource(rest, resourceWithOperation("/pets", "pets",
                "GET", "list-pets", null));
        OAuth2AuthenticationSpec oauth2 = new OAuth2AuthenticationSpec();
        oauth2.setTokenEndpoint("https://auth.example.com/oauth/token");
        rest.setAuthentication(oauth2);

        OasExportResult result = builder.build(spec, null);

        assertNotNull(result.getOpenApi().getSecurity());
        assertFalse(result.getOpenApi().getSecurity().isEmpty());
        assertTrue(result.getOpenApi().getSecurity().get(0).containsKey("oauth2Auth"));
    }

    @Test
    void buildShouldNotRequireRecognizedScopesWhenAdapterDeclaresNoAuthorization() {
        // #999: authentication.scopes only lists the scopes the adapter recognizes
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = oauth2Rest(spec);
        addResource(rest, resourceWithOperation("/pets", "pets",
                "GET", "list-pets", null));

        OasExportResult result = builder.build(spec, null);

        assertEquals(List.of(), result.getOpenApi().getSecurity().get(0).get("oauth2Auth"));
    }

    @Test
    void buildShouldRequireAdapterAuthorizationScopesInDocumentSecurity() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = oauth2Rest(spec);
        rest.setAuthorization(new AuthorizationSpec(List.of("read:pets"), null));
        addResource(rest, resourceWithOperation("/pets", "pets",
                "GET", "list-pets", null));

        OasExportResult result = builder.build(spec, null);

        assertEquals(List.of("read:pets"),
                result.getOpenApi().getSecurity().get(0).get("oauth2Auth"));
        assertNull(result.getOpenApi().getPaths().get("/pets").getGet().getSecurity(),
                "An operation that inherits the adapter's authorization needs no security of its own");
    }

    @Test
    void buildShouldSetOperationSecurityFromItsResourceAuthorization() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = oauth2Rest(spec);
        RestServerResourceSpec pets = resourceWithOperation("/pets", "pets",
                "GET", "list-pets", null);
        pets.setAuthorization(new AuthorizationSpec(List.of("read:pets"), null));
        addResource(rest, pets);

        OasExportResult result = builder.build(spec, null);

        assertEquals(List.of("read:pets"), result.getOpenApi().getPaths().get("/pets").getGet()
                .getSecurity().get(0).get("oauth2Auth"));
    }

    @Test
    void buildShouldSetOperationSecurityFromItsOwnAuthorizationOverItsResource() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = oauth2Rest(spec);
        RestServerResourceSpec pets = resourceWithOperation("/pets", "pets",
                "POST", "add-pet", null);
        pets.setAuthorization(new AuthorizationSpec(List.of("read:pets"), null));
        firstOp(pets).setAuthorization(new AuthorizationSpec(List.of("write:pets"),
                Map.of("roles", List.of("editor"))));
        addResource(rest, pets);

        OasExportResult result = builder.build(spec, null);

        assertEquals(List.of("write:pets"), result.getOpenApi().getPaths().get("/pets")
                .getPost().getSecurity().get(0).get("oauth2Auth"));
    }

    // ── Edge cases ──

    @Test
    void buildShouldWarnAndSkipOauth2WhenBothTokenUrlAndIssuerAreNull() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);
        addResource(rest, resourceWithOperation("/pets", "pets",
                "GET", "list-pets", null));
        OAuth2AuthenticationSpec oauth2 = new OAuth2AuthenticationSpec();
        rest.setAuthentication(oauth2);

        OasExportResult result = builder.build(spec, null);

        assertNull(result.getOpenApi().getComponents().getSecuritySchemes(),
                "No security scheme should be added when both are missing");
        assertNull(result.getOpenApi().getSecurity(),
                "No document-level security should be added when both are missing");
        assertTrue(result.getWarnings().stream()
                .anyMatch(w -> w.contains("both are missing")));
    }

    @Test
    void buildShouldWarnAndSkipOauth2WhenBothTokenUrlAndIssuerAreBlank() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);
        addResource(rest, resourceWithOperation("/pets", "pets",
                "GET", "list-pets", null));
        OAuth2AuthenticationSpec oauth2 = new OAuth2AuthenticationSpec();
        oauth2.setTokenEndpoint("   ");
        oauth2.setAuthorizationServerUri("   ");
        rest.setAuthentication(oauth2);

        OasExportResult result = builder.build(spec, null);

        assertNull(result.getOpenApi().getComponents().getSecuritySchemes(),
                "No security scheme should be added when both are blank");
        assertTrue(result.getWarnings().stream()
                .anyMatch(w -> w.contains("both are missing")));
    }

    @Test
    void buildShouldWarnWhenNoRestAdapter() {
        IkanosSpec spec = new IkanosSpec();
        spec.setCapability(new CapabilitySpec());

        OasExportResult result = builder.build(spec, null);

        assertTrue(result.getWarnings().stream()
                .anyMatch(w -> w.contains("No REST adapter")));
    }

    @Test
    void buildShouldFindRestAdapterByNamespace() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);
        rest.setNamespace("my-api");
        addResource(rest, resourceWithOperation("/data", "data",
                "GET", "get-data", null));

        OasExportResult result = builder.build(spec, "my-api");

        assertNotNull(result.getOpenApi().getPaths().get("/data"));
    }

    // ── OAS 3.1 export ──

    @Test
    void buildShouldSetOpenapi30VersionByDefault() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);
        addResource(rest, resourceWithOperation("/pets", "pets",
                "GET", "list-pets", null));

        OasExportResult result = builder.build(spec, null);

        assertEquals("3.0.3", result.getOpenApi().getOpenapi());
    }

    @Test
    void buildShouldSetOpenapi31VersionWhenRequested() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);
        addResource(rest, resourceWithOperation("/pets", "pets",
                "GET", "list-pets", null));

        OasExportResult result = builder.build(spec, null, SpecVersion.V31);

        assertEquals("3.1.0", result.getOpenApi().getOpenapi());
        assertEquals(SpecVersion.V31, result.getOpenApi().getSpecVersion());
    }

    @Test
    void buildWithV31ShouldProduceReparsableSpec() {
        IkanosSpec spec = minimalSpec("Test 31", "OAS 3.1 test");
        RestServerSpec rest = getRestServer(spec);
        addResource(rest, resourceWithOperation("/items", "items",
                "GET", "list-items", "List all items"));

        OasExportResult result = builder.build(spec, null, SpecVersion.V31);

        String yaml = io.swagger.v3.core.util.Yaml31.pretty(result.getOpenApi());
        assertNotNull(yaml);
        assertTrue(yaml.contains("openapi: 3.1.0") || yaml.contains("openapi: \"3.1.0\""));
    }

    @Test
    void buildShouldSerializeSchemaTypesWhenSpecVersionIs31() {
        JsonNode get = exportTypedPetsOperation(SpecVersion.V31);

        assertEquals("number", get.at("/parameters/0/schema/type").asText(), TYPES_KEPT);
        JsonNode body = get.at("/responses/200/content/application~1json/schema");
        assertEquals("object", body.at("/type").asText(), TYPES_KEPT);
        assertEquals("object", body.at("/properties/address/type").asText(), TYPES_KEPT);
        assertEquals("string", body.at("/properties/address/properties/street/type").asText(),
                TYPES_KEPT);
    }

    @Test
    void buildShouldOmitTypesKeywordWhenSpecVersionIs30() {
        JsonNode get = exportTypedPetsOperation(SpecVersion.V30);

        assertEquals("number", get.at("/parameters/0/schema/type").asText());
        assertTrue(get.at("/parameters/0/schema/types").isMissingNode(),
                "#876: the 3.0 export must not contain the 3.1-only types keyword");
        assertEquals("string", get.at("/responses/200/content/application~1json/schema"
                + "/properties/address/properties/street/type").asText());
    }

    @Test
    void buildShouldSerializeRequestBodyTypesWhenSpecVersionIs31() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);
        RestServerResourceSpec resource = resourceWithOperation("/pets", "pets",
                "POST", "create-pet", null);

        InputParameterSpec nameParam = new InputParameterSpec();
        nameParam.setName("name");
        nameParam.setIn("body");
        nameParam.setType("string");
        firstOp(resource).setInputParameters(Map.of(nameParam.getName(), nameParam));
        addResource(rest, resource);

        JsonNode schema = toYamlTree(builder.build(spec, null, SpecVersion.V31))
                .at("/paths/~1pets/post/requestBody/content/application~1json/schema");

        assertEquals("object", schema.at("/type").asText(), TYPES_KEPT);
        assertEquals("string", schema.at("/properties/name/type").asText(), TYPES_KEPT);
    }

    @Test
    void buildShouldSerializeResponseContentTypesWhenSpecVersionIs31() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);

        RestServerResourceSpec resource = new RestServerResourceSpec();
        resource.setPath("/photos/{id}");
        resource.setName("photo");
        RestServerOperationSpec op = new RestServerOperationSpec();
        op.setMethod("GET");
        op.setName("get-photo");

        io.ikanos.spec.exposes.rest.RestResponseContentSpec binary =
                new io.ikanos.spec.exposes.rest.RestResponseContentSpec(Boolean.TRUE);
        io.ikanos.spec.exposes.rest.RestResponseContentSpec inline =
                new io.ikanos.spec.exposes.rest.RestResponseContentSpec();
        inline.setSchema(Map.of("type", "object"));
        io.ikanos.spec.exposes.rest.RestResponseSpec resp =
                new io.ikanos.spec.exposes.rest.RestResponseSpec();
        resp.setDescription("Photo");
        resp.setContent(Map.of("image/jpeg", binary, "application/json", inline));
        op.setResponses(Map.of("200", resp));

        resource.setOperations(Map.of(op.getName(), op));
        addResource(rest, resource);

        JsonNode content = toYamlTree(builder.build(spec, null, SpecVersion.V31))
                .at("/paths/~1photos~1{id}/get/responses/200/content");

        assertEquals("string", content.at("/image~1jpeg/schema/type").asText(), TYPES_KEPT);
        assertEquals("binary", content.at("/image~1jpeg/schema/format").asText());
        assertEquals("object", content.at("/application~1json/schema/type").asText(),
                TYPES_KEPT);
    }

    private JsonNode exportTypedPetsOperation(SpecVersion specVersion) {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);
        RestServerResourceSpec resource = resourceWithOperation("/pets", "pets",
                "GET", "list-pets", null);

        InputParameterSpec param = new InputParameterSpec();
        param.setName("limit");
        param.setIn("query");
        param.setType("number");
        firstOp(resource).setInputParameters(Map.of(param.getName(), param));

        OutputParameterSpec address = new OutputParameterSpec();
        address.setName("address");
        address.setType("object");
        OutputParameterSpec street = new OutputParameterSpec();
        street.setName("street");
        street.setType("string");
        address.getProperties().add(street);
        firstOp(resource).getOutputParameters().add(address);
        addResource(rest, resource);

        return toYamlTree(builder.build(spec, null, specVersion)).at("/paths/~1pets/get");
    }

    private static JsonNode toYamlTree(OasExportResult result) {
        OpenAPI openApi = result.getOpenApi();
        String yaml = openApi.getSpecVersion() == SpecVersion.V31
                ? Yaml31.pretty(openApi)
                : Yaml.pretty(openApi);
        return IkanosMappers.lenientYaml().readTree(yaml);
    }

    // ── B2: Additional branch-coverage tests ──

    @Test
    void buildShouldWarnWhenCapabilityIsNull() {
        IkanosSpec spec = new IkanosSpec();

        OasExportResult result = builder.build(spec, null);

        assertTrue(result.getWarnings().stream()
                .anyMatch(w -> w.contains("No capability")));
    }

    @Test
    void buildShouldWarnWhenExposesIsEmpty() {
        IkanosSpec spec = new IkanosSpec();
        CapabilitySpec cap = new CapabilitySpec();
        spec.setCapability(cap);

        OasExportResult result = builder.build(spec, null);

        assertTrue(result.getWarnings().stream()
                .anyMatch(w -> w.contains("No REST adapter")));
    }

    @Test
    void buildShouldWarnWhenNoRestAdapterMatchesNamespace() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);
        rest.setNamespace("api-v1");

        OasExportResult result = builder.build(spec, "api-v2");

        assertTrue(result.getWarnings().stream()
                .anyMatch(w -> w.contains("api-v2")));
    }

    @Test
    void buildShouldUseDefaultTitleWhenInfoIsNull() {
        IkanosSpec spec = new IkanosSpec();
        CapabilitySpec cap = new CapabilitySpec();
        RestServerSpec rest = new RestServerSpec("localhost", 8080, null);
        addResource(rest, resourceWithOperation("/data", "data", "GET", "get", null));
        cap.getExposes().add(rest);
        spec.setCapability(cap);

        OasExportResult result = builder.build(spec, null);

        assertEquals("ikanos Capability", result.getOpenApi().getInfo().getTitle());
        assertTrue(result.getWarnings().stream()
                .anyMatch(w -> w.contains("No info.title")));
    }

    @Test
    void buildShouldUseLocalhostWhenAddressIsNull() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);
        rest.setAddress(null);
        addResource(rest, resourceWithOperation("/data", "data", "GET", "get", null));

        OasExportResult result = builder.build(spec, null);

        assertEquals("http://localhost:8080", result.getOpenApi().getServers().get(0).getUrl());
    }

    @Test
    void buildShouldOmitPortWhenZero() {
        IkanosSpec spec = new IkanosSpec();
        spec.setInfo(new InfoSpec("Test", null, null, null));
        CapabilitySpec cap = new CapabilitySpec();
        RestServerSpec rest = new RestServerSpec("myhost", 0, null);
        addResource(rest, resourceWithOperation("/data", "data", "GET", "get", null));
        cap.getExposes().add(rest);
        spec.setCapability(cap);

        OasExportResult result = builder.build(spec, null);

        assertEquals("http://myhost", result.getOpenApi().getServers().get(0).getUrl());
    }

    @Test
    void buildShouldUseHttpsWhenTheAdapterDeclaresTls() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);
        rest.setTls(new ServerTlsSpec("{{TLS_CERTIFICATE}}", "{{TLS_PRIVATE_KEY}}"));
        addResource(rest, resourceWithOperation("/data", "data", "GET", "get", null));

        OasExportResult result = builder.build(spec, null);

        assertEquals("https://localhost:8080", result.getOpenApi().getServers().get(0).getUrl());
    }

    @Test
    void buildShouldUseResourceNameAsPathWhenPathIsNull() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);
        RestServerResourceSpec resource = new RestServerResourceSpec();
        resource.setName("widgets");
        resource.setPath(null);
        RestServerOperationSpec op = new RestServerOperationSpec();
        op.setMethod("GET");
        op.setName("list");
        resource.setOperations(Map.of(op.getName(), op));
        addResource(rest, resource);

        OasExportResult result = builder.build(spec, null);

        assertNotNull(result.getOpenApi().getPaths().get("/widgets"));
    }

    @Test
    void buildShouldConvertMustachePathSegmentsToOpenApi() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);
        addResource(rest, resourceWithOperation("/users/{{userId}}", "users",
                "GET", "get-user", null));

        OasExportResult result = builder.build(spec, null);

        assertNotNull(result.getOpenApi().getPaths().get("/users/{userId}"));
    }

    @Test
    void buildShouldDerivePathParametersFromTemplateWhenUndeclared() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);
        addResource(rest, resourceWithOperation("/ships/{{imo}}/crew/{{crew-id}}", "crew",
                "GET", "get-crew-member", null));

        OasExportResult result = builder.build(spec, null);

        Operation op = result.getOpenApi().getPaths().get("/ships/{imo}/crew/{crew-id}").getGet();
        assertNotNull(op.getParameters(),
                "#978: OpenAPI requires a parameter for every {name} of the path");
        assertEquals(List.of("imo", "crew-id"),
                op.getParameters().stream().map(p -> p.getName()).toList());
        assertTrue(op.getParameters().stream()
                .allMatch(p -> "path".equals(p.getIn()) && Boolean.TRUE.equals(p.getRequired())
                        && "string".equals(p.getSchema().getType())));
    }

    @Test
    void buildShouldKeepDeclaredPathParameterInsteadOfDerivingIt() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);
        RestServerResourceSpec resource = resourceWithOperation("/ships/{{imo}}", "ships",
                "GET", "get-ship", null);
        InputParameterSpec imo = new InputParameterSpec();
        imo.setName("imo");
        imo.setIn("path");
        imo.setType("number");
        imo.setDescription("IMO number of the ship");
        firstOp(resource).setInputParameters(Map.of("imo", imo));
        addResource(rest, resource);

        OasExportResult result = builder.build(spec, null);

        Operation op = result.getOpenApi().getPaths().get("/ships/{imo}").getGet();
        assertEquals(1, op.getParameters().size(),
                "#978: a declared path parameter should not be exported a second time");
        assertEquals("IMO number of the ship", op.getParameters().get(0).getDescription());
        assertEquals("number", op.getParameters().get(0).getSchema().getType());
    }

    @Test
    void buildShouldUseResourceLevelPathParameterDeclaration() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);
        RestServerResourceSpec resource = resourceWithOperation("/ships/{{imo}}", "ships",
                "GET", "get-ship", null);
        InputParameterSpec imo = new InputParameterSpec();
        imo.setName("imo");
        imo.setIn("path");
        imo.setType("string");
        imo.setDescription("IMO number of the ship");
        resource.setInputParameters(Map.of("imo", imo));
        addResource(rest, resource);

        OasExportResult result = builder.build(spec, null);

        Operation op = result.getOpenApi().getPaths().get("/ships/{imo}").getGet();
        assertEquals(1, op.getParameters().size());
        assertEquals("IMO number of the ship", op.getParameters().get(0).getDescription(),
                "#978: a path variable declared on the resource keeps its description");
    }

    @Test
    void buildShouldUseResourceLevelPathParameterDeclarationForUriTemplatePath() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);
        RestServerResourceSpec resource = resourceWithOperation("/ships/{imo}", "ships",
                "GET", "get-ship", null);
        InputParameterSpec imo = new InputParameterSpec();
        imo.setName("imo");
        imo.setIn("path");
        imo.setDescription("IMO number of the ship");
        resource.setInputParameters(Map.of("imo", imo));
        addResource(rest, resource);

        OasExportResult result = builder.build(spec, null);

        Operation op = result.getOpenApi().getPaths().get("/ships/{imo}").getGet();
        assertNotNull(op.getParameters(),
                "#978: a single-brace {imo} variable also needs its path parameter");
        assertEquals(1, op.getParameters().size());
        assertEquals("IMO number of the ship", op.getParameters().get(0).getDescription());
    }

    @Test
    void buildShouldDerivePathParameterFromUriTemplatePathWhenUndeclared() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);
        addResource(rest, resourceWithOperation("/ships/{imo}", "ships", "GET", "get-ship",
                null));

        OasExportResult result = builder.build(spec, null);

        Operation op = result.getOpenApi().getPaths().get("/ships/{imo}").getGet();
        assertNotNull(op.getParameters(),
                "#978: OpenAPI requires a parameter for every {name} of the path");
        assertEquals(List.of("imo"), op.getParameters().stream().map(p -> p.getName()).toList());
    }

    @Test
    void buildShouldExportDeclaredPathParameterAsRequired() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);
        RestServerResourceSpec resource = resourceWithOperation("/ships/{{imo}}", "ships",
                "GET", "get-ship", null);
        InputParameterSpec imo = new InputParameterSpec();
        imo.setName("imo");
        imo.setIn("path");
        imo.setRequired(false);
        firstOp(resource).setInputParameters(Map.of("imo", imo));
        addResource(rest, resource);

        OasExportResult result = builder.build(spec, null);

        Operation op = result.getOpenApi().getPaths().get("/ships/{imo}").getGet();
        assertTrue(op.getParameters().get(0).getRequired(),
                "#978: OpenAPI requires every path parameter to be required");
    }

    @Test
    void buildShouldMapAllHttpMethods() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);

        RestServerResourceSpec resource = new RestServerResourceSpec();
        resource.setPath("/items");
        resource.setName("items");
        RestServerOperationSpec get = new RestServerOperationSpec();
        get.setMethod("GET"); get.setName("get");
        RestServerOperationSpec post = new RestServerOperationSpec();
        post.setMethod("POST"); post.setName("post");
        RestServerOperationSpec put = new RestServerOperationSpec();
        put.setMethod("PUT"); put.setName("put");
        RestServerOperationSpec delete = new RestServerOperationSpec();
        delete.setMethod("DELETE"); delete.setName("delete");
        RestServerOperationSpec patch = new RestServerOperationSpec();
        patch.setMethod("PATCH"); patch.setName("patch");
        RestServerOperationSpec head = new RestServerOperationSpec();
        head.setMethod("HEAD"); head.setName("head");
        RestServerOperationSpec options = new RestServerOperationSpec();
        options.setMethod("OPTIONS"); options.setName("options");
        resource.setOperations(Map.of("get", get, "post", post, "put", put, "delete", delete, "patch", patch, "head", head, "options", options));
        addResource(rest, resource);

        OasExportResult result = builder.build(spec, null);

        PathItem pathItem = result.getOpenApi().getPaths().get("/items");
        assertNotNull(pathItem.getGet());
        assertNotNull(pathItem.getPost());
        assertNotNull(pathItem.getPut());
        assertNotNull(pathItem.getDelete());
        assertNotNull(pathItem.getPatch());
        assertNotNull(pathItem.getHead());
        assertNotNull(pathItem.getOptions());
    }

    @Test
    void buildShouldMapDigestAuthentication() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);
        DigestAuthenticationSpec digest = new DigestAuthenticationSpec();
        digest.setUsername("user");
        digest.setPassword("pass".toCharArray());
        rest.setAuthentication(digest);
        addResource(rest, resourceWithOperation("/data", "data", "GET", "get", null));

        OasExportResult result = builder.build(spec, null);

        SecurityScheme scheme = result.getOpenApi().getComponents()
                .getSecuritySchemes().get("digestAuth");
        assertNotNull(scheme);
        assertEquals(SecurityScheme.Type.HTTP, scheme.getType());
        assertEquals("digest", scheme.getScheme());
    }

    @Test
    void buildShouldWarnOnUnsupportedAuthType() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);
        // Use a concrete auth type that isn't explicitly handled
        rest.setAuthentication(new AuthenticationSpec() {});
        addResource(rest, resourceWithOperation("/data", "data", "GET", "get", null));

        OasExportResult result = builder.build(spec, null);

        assertTrue(result.getWarnings().stream()
                .anyMatch(w -> w.contains("Unsupported authentication type")));
    }

    /**
     * #840: an apikey without placement is read from a header, so the exported scheme says so.
     * OpenAPI requires {@code in} on an apiKey scheme; this test used to expect none.
     */
    @Test
    void buildShouldMapApiKeyAuthWithNullPlacementToAHeader() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);
        ApiKeyAuthenticationSpec apiKey = new ApiKeyAuthenticationSpec();
        apiKey.setKey("X-Token");
        apiKey.setPlacement(null);
        rest.setAuthentication(apiKey);
        addResource(rest, resourceWithOperation("/data", "data", "GET", "get", null));

        OasExportResult result = builder.build(spec, null);

        SecurityScheme scheme = result.getOpenApi().getComponents()
                .getSecuritySchemes().get("apiKeyAuth");
        assertNotNull(scheme);
        assertEquals(SecurityScheme.In.HEADER, scheme.getIn());
    }

    @Test
    void buildShouldMapArrayOutputWithNullItems() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);

        RestServerResourceSpec resource = new RestServerResourceSpec();
        resource.setPath("/data");
        resource.setName("data");
        RestServerOperationSpec op = new RestServerOperationSpec();
        op.setMethod("GET");
        op.setName("get");
        OutputParameterSpec arrayParam = new OutputParameterSpec();
        arrayParam.setName("tags");
        arrayParam.setType("array");
        arrayParam.setItems(null);
        op.getOutputParameters().add(arrayParam);
        resource.setOperations(Map.of(op.getName(), op));
        addResource(rest, resource);

        OasExportResult result = builder.build(spec, null);

        Operation operation = result.getOpenApi().getPaths().get("/data").getGet();
        assertNotNull(operation.getResponses().get("200"));
    }

    @Test
    void buildShouldMapOperationWithoutNameOrDescription() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);

        RestServerResourceSpec resource = new RestServerResourceSpec();
        resource.setPath("/data");
        resource.setName(null);
        RestServerOperationSpec op = new RestServerOperationSpec();
        op.setMethod("GET");
        op.setName(null);
        op.setDescription(null);
        resource.setOperations(Map.of("unnamed", op));
        addResource(rest, resource);

        OasExportResult result = builder.build(spec, null);

        Operation operation = result.getOpenApi().getPaths().get("/data").getGet();
        assertNull(operation.getOperationId());
        assertNull(operation.getTags());
    }

    @Test
    void buildShouldMapBodyParameterWithRequiredFields() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);

        RestServerResourceSpec resource = new RestServerResourceSpec();
        resource.setPath("/data");
        resource.setName("data");
        RestServerOperationSpec op = new RestServerOperationSpec();
        op.setMethod("POST");
        op.setName("create");
        InputParameterSpec bodyParam = new InputParameterSpec();
        bodyParam.setName("title");
        bodyParam.setIn("body");
        bodyParam.setType("string");
        bodyParam.setRequired(true);
        op.setInputParameters(Map.of("title", bodyParam));
        resource.setOperations(Map.of(op.getName(), op));
        addResource(rest, resource);

        OasExportResult result = builder.build(spec, null);

        Operation operation = result.getOpenApi().getPaths().get("/data").getPost();
        assertNotNull(operation.getRequestBody());
        @SuppressWarnings("unchecked")
        List<String> required = (List<String>) operation.getRequestBody().getContent()
                .get("application/json").getSchema().getRequired();
        assertTrue(required.contains("title"));
    }

    @Test
    void buildShouldMapInputParameterWithDefaultInAsQuery() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);

        RestServerResourceSpec resource = new RestServerResourceSpec();
        resource.setPath("/data");
        resource.setName("data");
        RestServerOperationSpec op = new RestServerOperationSpec();
        op.setMethod("GET");
        op.setName("list");
        InputParameterSpec param = new InputParameterSpec();
        param.setName("filter");
        param.setIn(null);
        param.setType("string");
        op.setInputParameters(Map.of("filter", param));
        resource.setOperations(Map.of(op.getName(), op));
        addResource(rest, resource);

        OasExportResult result = builder.build(spec, null);

        assertEquals("query", result.getOpenApi().getPaths().get("/data")
                .getGet().getParameters().get(0).getIn());
    }

    // ── Binary response contracts (capability-binary-content.md §7.4) ──

    @Test
    void buildShouldExportBinaryResponseAsStringFormatBinary() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);

        RestServerResourceSpec resource = new RestServerResourceSpec();
        resource.setPath("/photos/{id}/image");
        resource.setName("photo-image");
        RestServerOperationSpec op = new RestServerOperationSpec();
        op.setMethod("GET");
        op.setName("get-image");

        io.ikanos.spec.exposes.rest.RestResponseContentSpec content =
                new io.ikanos.spec.exposes.rest.RestResponseContentSpec(Boolean.TRUE);
        io.ikanos.spec.exposes.rest.RestResponseSpec resp =
                new io.ikanos.spec.exposes.rest.RestResponseSpec();
        resp.setDescription("Original image bytes");
        resp.setContent(Map.of("image/jpeg", content));
        op.setResponses(Map.of("200", resp));

        resource.setOperations(Map.of(op.getName(), op));
        addResource(rest, resource);

        OasExportResult result = builder.build(spec, null);

        Operation operation =
                result.getOpenApi().getPaths().get("/photos/{id}/image").getGet();
        var apiResponse = operation.getResponses().get("200");
        assertNotNull(apiResponse);
        assertEquals("Original image bytes", apiResponse.getDescription());
        var media = apiResponse.getContent().get("image/jpeg");
        assertNotNull(media, "binary media type must be preserved exactly");
        assertEquals("string", media.getSchema().getType());
        assertEquals("binary", media.getSchema().getFormat());
        assertNull(operation.getResponses().get("200").getContent().get("application/json"),
                "binary responses must not be collapsed to application/json");
    }

    @Test
    void buildShouldExportBinaryResponseFromResponseBinaryShorthand() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerSpec rest = getRestServer(spec);

        RestServerResourceSpec resource = new RestServerResourceSpec();
        resource.setPath("/contracts/{id}/pdf");
        resource.setName("contract-pdf");
        RestServerOperationSpec op = new RestServerOperationSpec();
        op.setMethod("GET");
        op.setName("get-pdf");

        io.ikanos.spec.exposes.rest.RestResponseBinarySpec shorthand =
                new io.ikanos.spec.exposes.rest.RestResponseBinarySpec();
        shorthand.setMediaType("application/pdf");
        shorthand.setDescription("Signed contract PDF");
        op.setResponseBinary(shorthand);

        resource.setOperations(Map.of(op.getName(), op));
        addResource(rest, resource);

        OasExportResult result = builder.build(spec, null);

        Operation operation =
                result.getOpenApi().getPaths().get("/contracts/{id}/pdf").getGet();
        var apiResponse = operation.getResponses().get("200");
        assertNotNull(apiResponse, "responseBinary defaults to status 200");
        var media = apiResponse.getContent().get("application/pdf");
        assertNotNull(media);
        assertEquals("string", media.getSchema().getType());
        assertEquals("binary", media.getSchema().getFormat());
    }

    // ── Input types ──

    private io.swagger.v3.oas.models.parameters.Parameter exportQueryParameter(String type) {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerResourceSpec resource = resourceWithOperation("/ships", "ships",
                "GET", "search", null);
        InputParameterSpec param = new InputParameterSpec();
        param.setName("p");
        param.setIn("query");
        param.setType(type);
        firstOp(resource).setInputParameters(Map.of("p", param));
        addResource(getRestServer(spec), resource);
        return builder.build(spec, null).getOpenApi().getPaths().get("/ships").getGet()
                .getParameters().get(0);
    }

    @Test
    void buildShouldExportAnIntegerParameterAsInteger() {
        assertEquals("integer", exportQueryParameter("integer").getSchema().getType());
    }

    @Test
    void buildShouldGiveAnArrayParameterItsItems() {
        assertNotNull(exportQueryParameter("array").getSchema().getItems(),
                "OpenAPI 3.0 requires items on an array");
    }

    @Test
    void buildShouldExportAnObjectQueryParameterAsJsonContent() {
        io.swagger.v3.oas.models.parameters.Parameter parameter = exportQueryParameter("object");

        assertNull(parameter.getSchema());
        assertEquals("object",
                parameter.getContent().get("application/json").getSchema().getType());
    }

    @Test
    void buildShouldConvertAHyphenatedPathPlaceholder() {
        IkanosSpec spec = minimalSpec("Test", null);
        addResource(getRestServer(spec), resourceWithOperation("/crew/{{ship-id}}", "crew",
                "GET", "list-crew", null));

        OasExportResult result = builder.build(spec, null);

        assertNotNull(result.getOpenApi().getPaths().get("/crew/{ship-id}"),
                result.getOpenApi().getPaths().keySet().toString());
    }

    // ── Inputs inherited from an aggregate flow (#1039) ──

    /** The Reusable Definitions design's §6.2 example, plus a search and a create operation. */
    private static final String REF_CAPABILITY = """
            ikanos: "%s"
            capability:
              aggregates:
                - namespace: fleet
                  flows:
                    get-ship:
                      inputParameters:
                        imo:
                          type: string
                          required: true
                          description: IMO number of the ship
                    search-ships:
                      inputParameters:
                        flag:
                          type: string
                          default: "NO"
                    register-ship:
                      inputParameters:
                        imo:
                          type: string
                          required: true
                        name:
                          type: string
              exposes:
                - type: rest
                  port: 8080
                  namespace: fleet-api
                  resources:
                    ship:
                      path: "/ships/{imo}"
                      operations:
                        get:
                          method: GET
                          ref: fleet.get-ship
                    ships:
                      path: /ships
                      operations:
                        search:
                          method: GET
                          ref: fleet.search-ships
                        register:
                          method: POST
                          ref: fleet.register-ship
                    own:
                      path: /own
                      operations:
                        get:
                          method: GET
                          ref: fleet.get-ship
                          inputParameters:
                            code:
                              in: query
                              type: string
            """.formatted(VersionHelper.getSchemaVersion());

    private OpenAPI exportRefCapability() {
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(REF_CAPABILITY, IkanosSpec.class);
        return builder.build(spec, null).getOpenApi();
    }

    @Test
    void buildShouldExportAFlowInputNamedInThePathAsARequiredPathParameter() {
        Operation op = exportRefCapability().getPaths().get("/ships/{imo}").getGet();

        assertNotNull(op.getParameters(), "the §6.2 example must export the flow's imo");
        assertEquals(1, op.getParameters().size());
        assertEquals("imo", op.getParameters().get(0).getName());
        assertEquals("path", op.getParameters().get(0).getIn());
        assertTrue(op.getParameters().get(0).getRequired());
        assertEquals("IMO number of the ship", op.getParameters().get(0).getDescription());
    }

    @Test
    void buildShouldExportAnOptionalFlowInputAsAnOptionalQueryParameterForGet() {
        Operation op = exportRefCapability().getPaths().get("/ships").getGet();

        assertEquals(1, op.getParameters().size());
        assertEquals("flag", op.getParameters().get(0).getName());
        assertEquals("query", op.getParameters().get(0).getIn());
        assertFalse(op.getParameters().get(0).getRequired(),
                "a flow input is optional unless it declares required: true");
        assertEquals("NO", op.getParameters().get(0).getSchema().getDefault(),
                "the default tools/list advertises, which the operation applies too");
    }

    @Test
    void buildShouldExportFlowInputsAsJsonBodyMembersForPost() {
        Operation op = exportRefCapability().getPaths().get("/ships").getPost();

        assertNull(op.getParameters());
        @SuppressWarnings("rawtypes")
        io.swagger.v3.oas.models.media.Schema body =
                op.getRequestBody().getContent().get("application/json").getSchema();
        assertEquals(List.of("imo", "name"), List.copyOf(body.getProperties().keySet()));
        assertEquals(List.of("imo"), body.getRequired());
    }

    @Test
    void buildShouldExportOnlyTheOperationsOwnInputsWhenItDeclaresSome() {
        Operation op = exportRefCapability().getPaths().get("/own").getGet();

        assertEquals(1, op.getParameters().size());
        assertEquals("code", op.getParameters().get(0).getName());
    }

    // ── File inputs (experimental, #1044) ──

    private static final String FILE_CAPABILITY = """
            ikanos: "%s"
            capability:
              aggregates:
                - namespace: documents
                  flows:
                    import-report:
                      inputParameters:
                        report:
                          type: file
                          accept: ["application/pdf", "text/csv", ".csv"]
                          maxSize: 50MiB
                          required: true
                          description: The report to import
                        label:
                          type: string
              exposes:
                - type: rest
                  port: 8080
                  namespace: documents-api
                  resources:
                    reports:
                      path: /reports
                      operations:
                        import:
                          method: POST
                          ref: documents.import-report
            """.formatted(VersionHelper.getSchemaVersion());

    private Operation exportFileOperation() {
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(FILE_CAPABILITY, IkanosSpec.class);
        return builder.build(spec, null).getOpenApi().getPaths().get("/reports").getPost();
    }

    @Test
    void buildShouldExportABodyWithAFileInputAsMultipartFormData() {
        Operation op = exportFileOperation();

        assertNull(op.getRequestBody().getContent().get("application/json"));
        @SuppressWarnings("rawtypes")
        io.swagger.v3.oas.models.media.Schema body = op.getRequestBody().getContent()
                .get("multipart/form-data").getSchema();
        assertEquals(List.of("report", "label"), List.copyOf(body.getProperties().keySet()));
        assertEquals(List.of("report"), body.getRequired());
    }

    @Test
    void buildShouldExportAFileInputAsABinaryPartWithItsAcceptedTypes() {
        io.swagger.v3.oas.models.media.MediaType multipart = exportFileOperation()
                .getRequestBody().getContent().get("multipart/form-data");

        io.swagger.v3.oas.models.media.Schema<?> report =
                (io.swagger.v3.oas.models.media.Schema<?>) multipart.getSchema().getProperties()
                        .get("report");
        assertEquals("string", report.getType());
        assertEquals("binary", report.getFormat());
        assertEquals("application/pdf, text/csv",
                multipart.getEncoding().get("report").getContentType(),
                "dot-prefixed extensions have no media type to list");
    }

    @Test
    void buildInputSchemaShouldGiveAnArrayItsItems() {
        InputParameterSpec ids = input("ids", "array");
        ids.setItems(input(null, "string"));

        io.swagger.v3.oas.models.media.Schema<?> schema = builder.buildInputSchema(ids);

        assertEquals("array", schema.getType());
        assertEquals("string", schema.getItems().getType());
    }

    @Test
    void buildInputSchemaShouldKeepIntegerTypeAndBounds() {
        InputParameterSpec limit = input("limit", "integer");
        limit.setMinimum(1);
        limit.setMaximum(100);

        io.swagger.v3.oas.models.media.Schema<?> schema = builder.buildInputSchema(limit);

        assertEquals("integer", schema.getType());
        assertEquals(0, new java.math.BigDecimal("1").compareTo(schema.getMinimum()));
        assertEquals(0, new java.math.BigDecimal("100").compareTo(schema.getMaximum()));
    }

    @Test
    void buildInputSchemaShouldKeepEnumAndFormat() {
        InputParameterSpec status = input("status", "string");
        status.getEnumeration().addAll(List.of("active", "laid-up"));
        InputParameterSpec since = input("since", "string");
        since.setFormat("date");

        assertEquals(List.of("active", "laid-up"), builder.buildInputSchema(status).getEnum());
        assertEquals("date", builder.buildInputSchema(since).getFormat());
    }

    @Test
    void buildInputSchemaShouldKeepObjectPropertiesAndRequiredNames() {
        InputParameterSpec filter = input("filter", "object");
        filter.getProperties().add(input("flag", "string"));
        filter.getProperties().add(input("tonnage", "number"));
        filter.getRequired().add("flag");
        filter.setAdditionalProperties(false);

        io.swagger.v3.oas.models.media.Schema<?> schema = builder.buildInputSchema(filter);

        assertEquals(List.of("flag", "tonnage"), List.copyOf(schema.getProperties().keySet()));
        assertEquals("number", schema.getProperties().get("tonnage").getType());
        assertEquals(List.of("flag"), schema.getRequired());
        assertEquals(Boolean.FALSE, schema.getAdditionalProperties());
    }

    @Test
    void buildInputSchemaShouldTypeNumericAndBooleanEnumValues() {
        InputParameterSpec level = input("level", "integer");
        level.getEnumeration().addAll(List.of("1", "2"));
        InputParameterSpec ratio = input("ratio", "number");
        ratio.getEnumeration().add("0.5");
        InputParameterSpec active = input("active", "boolean");
        active.getEnumeration().add("true");

        assertEquals(List.of(java.math.BigInteger.ONE, java.math.BigInteger.TWO),
                builder.buildInputSchema(level).getEnum());
        assertEquals(List.of(new java.math.BigDecimal("0.5")),
                builder.buildInputSchema(ratio).getEnum());
        assertEquals(List.of(Boolean.TRUE), builder.buildInputSchema(active).getEnum());
    }

    @Test
    void buildInputSchemaShouldKeepTheDefaultWithItsType() {
        InputParameterSpec limit = input("limit", "integer");
        limit.setDefaultValue(tools.jackson.databind.node.JsonNodeFactory.instance.numberNode(10));
        InputParameterSpec filter = input("filter", "object");
        filter.setDefaultValue(IkanosMappers.json().readTree("{\"flag\":\"NO\"}"));

        assertEquals(10, builder.buildInputSchema(limit).getDefault());
        assertEquals(java.util.Map.of("flag", "NO"), builder.buildInputSchema(filter).getDefault());
        assertNull(builder.buildInputSchema(input("name", "string")).getDefault());
    }

    private static InputParameterSpec input(String name, String type) {
        InputParameterSpec input = new InputParameterSpec();
        input.setName(name);
        input.setType(type);
        return input;
    }

    @Test
    void buildShouldWarnWhenTheFlowOfARefOperationIsNotDeclaredInline() {
        IkanosSpec spec = minimalSpec("Test", null);
        RestServerResourceSpec resource = resourceWithOperation("/ships/{{imo}}", "ship",
                "GET", "get-ship", null);
        firstOp(resource).setRef("fleet.get-ship");
        addResource(getRestServer(spec), resource);

        OasExportResult result = builder.build(spec, null);

        // No flow input; only the required string path parameter every variable gets (#978)
        List<Parameter> params =
                result.getOpenApi().getPaths().get("/ships/{imo}").getGet().getParameters();
        assertEquals(1, params.size());
        assertEquals("imo", params.get(0).getName());
        assertEquals("path", params.get(0).getIn());
        assertEquals("string", params.get(0).getSchema().getType());
        assertTrue(result.getWarnings().stream().anyMatch(w -> w.contains("fleet.get-ship")),
                result.getWarnings().toString());
    }

    // ── Utility methods ──

    private IkanosSpec minimalSpec(String title, String description) {
        IkanosSpec spec = new IkanosSpec();
        spec.setIkanos("1.0.0-alpha1");
        if (title != null || description != null) {
            spec.setInfo(new InfoSpec(title, description, null, null));
        }
        CapabilitySpec capability = new CapabilitySpec();
        RestServerSpec rest = new RestServerSpec("localhost", 8080, null);
        capability.getExposes().add(rest);
        spec.setCapability(capability);
        return spec;
    }

    private RestServerSpec getRestServer(IkanosSpec spec) {
        return (RestServerSpec) spec.getCapability().getExposes().get(0);
    }

    private RestServerResourceSpec resourceWithOperation(String path, String name,
            String method, String opName, String description) {
        RestServerResourceSpec resource = new RestServerResourceSpec();
        resource.setPath(path);
        resource.setName(name);

        RestServerOperationSpec op = new RestServerOperationSpec();
        op.setMethod(method);
        op.setName(opName);
        op.setDescription(description);
        resource.setOperations(Map.of(op.getName(), op));

        return resource;
    }

    private static InputParameterSpec input(String name, String in, String description) {
        InputParameterSpec param = new InputParameterSpec();
        param.setName(name);
        param.setIn(in);
        param.setType("string");
        param.setDescription(description);
        return param;
    }

    /** Add a resource to a RestServerSpec using the Map API. */
    /** The REST adapter of the spec, authenticated with OAuth 2.1 and two recognized scopes. */
    private RestServerSpec oauth2Rest(IkanosSpec spec) {
        RestServerSpec rest = getRestServer(spec);
        OAuth2AuthenticationSpec oauth2 = new OAuth2AuthenticationSpec();
        oauth2.setTokenEndpoint("https://auth.example.com/oauth/token");
        oauth2.setScopes(List.of("read:pets", "write:pets"));
        rest.setAuthentication(oauth2);
        return rest;
    }

    private static void addResource(RestServerSpec rest, RestServerResourceSpec resource) {
        rest.getResources().put(resource.getName(), resource);
    }

    /** Return the first (and typically only) operation of a resource. */
    private static RestServerOperationSpec firstOp(RestServerResourceSpec resource) {
        return resource.getOperations().values().iterator().next();
    }

}
