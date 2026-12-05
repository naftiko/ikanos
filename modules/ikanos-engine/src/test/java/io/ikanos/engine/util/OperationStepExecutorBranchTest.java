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
package io.ikanos.engine.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Request;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.representation.EmptyRepresentation;
import org.restlet.representation.Representation;
import org.restlet.representation.StringRepresentation;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.ikanos.Capability;
import io.ikanos.engine.consumes.ConsumedInvocation;
import io.ikanos.engine.consumes.ConsumedOperationView;
import io.ikanos.engine.consumes.http.HttpInvocation;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.OutputParameterSpec;
import io.ikanos.spec.consumes.http.HttpClientOperationSpec;
import io.ikanos.spec.util.OperationStepCallSpec;
import io.ikanos.spec.exposes.rest.RestServerOperationSpec;
import io.ikanos.spec.exposes.rest.RestServerResourceSpec;
import io.ikanos.spec.exposes.rest.RestServerSpec;
import io.ikanos.spec.util.StepOutputMappingSpec;
import io.ikanos.spec.util.VersionHelper;
import io.ikanos.spec.util.IkanosMappers;

class OperationStepExecutorBranchTest {

    private static ConsumedOperationView viewOf(HttpClientOperationSpec operation) {
        return ConsumedOperationView.of(operation, operation.getOutputMediaType(),
                operation.getMaxBinarySize());
    }

    private static final ObjectMapper YAML = IkanosMappers.lenientYaml();
    private String schemaVersion;

    @BeforeEach
    public void setUp() {
        schemaVersion = VersionHelper.getSchemaVersion();
    }

    @Test
    void findClientRequestForShouldValidateUnresolvedUriAndBodyTemplates() throws Exception {
        OperationStepExecutor executor = executorFromYaml("""
                ikanos: "%s"
                capability:
                  exposes:
                    - type: "rest"
                      address: "localhost"
                      port: 0
                      namespace: "test"
                      resources:
                        - path: "/x"
                          operations:
                            - method: "GET"
                              name: "x"
                  consumes:
                    - type: "http"
                      namespace: "svc"
                      baseUri: "https://api.example.com"
                      resources:
                        - path: "/orders/{{orderId}}"
                          name: "orders"
                          operations:
                            - method: "POST"
                              name: "create"
                              body: "{{missingBody}}"
                """.formatted(schemaVersion));

        IllegalArgumentException uriError = assertThrows(IllegalArgumentException.class,
                () -> executor.findClientRequestFor("svc", "create", Map.of()));
        assertTrue(uriError.getMessage().contains("Unresolved template parameters in URI"));

        HttpInvocation bodyContext = (HttpInvocation)
          executor.findClientRequestFor("svc", "create", Map.of("orderId", "o-1"));
        assertEquals("", bodyContext.getRequest().getEntity().getText());
    }

    @Test
    void findClientRequestForShouldSendCallerTextContainingBracesInPathParameter()
            throws Exception {
        OperationStepExecutor executor = executorFromYaml("""
                ikanos: "%s"
                capability:
                  exposes:
                    - type: "rest"
                      address: "localhost"
                      port: 0
                      namespace: "test"
                      resources:
                        - path: "/x"
                          operations:
                            - method: "GET"
                              name: "x"
                  consumes:
                    - type: "http"
                      namespace: "svc"
                      baseUri: "https://api.example.com"
                      resources:
                        - path: "/search/{{term}}"
                          name: "search"
                          operations:
                            - method: "GET"
                              name: "find"
                """.formatted(schemaVersion));

        HttpInvocation context = (HttpInvocation)
                executor.findClientRequestFor("svc", "find", Map.of("term", "{{x}}"));

        String uri = context.getRequest().getResourceRef().toString();
        assertTrue(uri.startsWith("https://api.example.com/search/"),
                "#858: braces in a caller value must not be reported as an unresolved template");
        // The value is sent as one percent-encoded path segment (GHSA-rvg4-2rxw-mc64).
        assertTrue(uri.endsWith("/search/%7B%7Bx%7D%7D"),
                "#858: the caller value must be sent, not dropped: " + uri);
    }

    @Test
    void findClientRequestForShouldSetStructuredBodyMediaTypes() throws Exception {
        OperationStepExecutor executor = executorFromYaml("""
                ikanos: "%s"
                capability:
                  exposes:
                    - type: "rest"
                      address: "localhost"
                      port: 0
                      namespace: "test"
                      resources:
                        - path: "/x"
                          operations:
                            - method: "GET"
                              name: "x"
                  consumes:
                    - type: "http"
                      namespace: "svc"
                      baseUri: "https://api.example.com"
                      resources:
                        - path: "/items"
                          name: "items"
                          operations:
                            - method: "POST"
                              name: "xml-op"
                              body:
                                type: "xml"
                                data:
                                  value: "{{v}}"
                            - method: "POST"
                              name: "form-op"
                              body:
                                type: "formUrlEncoded"
                                data:
                                  q: "{{v}}"
                            - method: "POST"
                              name: "sparql-op"
                              body:
                                type: "sparql"
                                data:
                                  query: "{{v}}"
                """.formatted(schemaVersion));

        Map<String, Object> params = Map.of("v", "ok");

        HttpInvocation xml =
                (HttpInvocation) executor.findClientRequestFor("svc", "xml-op", params);
        assertEquals(MediaType.APPLICATION_XML, xml.getRequest().getEntity().getMediaType());

        HttpInvocation form =
                (HttpInvocation) executor.findClientRequestFor("svc", "form-op", params);
        assertEquals(MediaType.APPLICATION_WWW_FORM,
                form.getRequest().getEntity().getMediaType());

        HttpInvocation sparql =
                (HttpInvocation) executor.findClientRequestFor("svc", "sparql-op", params);
        assertEquals("application/sparql-query",
                sparql.getRequest().getEntity().getMediaType().getName());
    }

    @Test
    void resolveInputParametersFromRequestShouldHandleInvalidJsonBody() throws Exception {
        Capability capability = capabilityFromYaml("""
                ikanos: "%s"
                capability:
                  exposes:
                    - type: "rest"
                      address: "localhost"
                      port: 0
                      namespace: "test"
                      inputParameters:
                        - name: "X-Tenant"
                          in: "header"
                          type: string
                      resources:
                        - path: "/items"
                          inputParameters:
                            - name: "q"
                              in: "query"
                              type: string
                          operations:
                            - method: "GET"
                              name: "search"
                              inputParameters:
                                - name: "itemId"
                                  in: "path"
                                  type: string
                  consumes: []
                """.formatted(schemaVersion));

        RestServerSpec serverSpec = (RestServerSpec) capability.getServerAdapters().get(0).getSpec();
        RestServerResourceSpec resourceSpec = serverSpec.getResources().values().iterator().next();
        RestServerOperationSpec operationSpec = resourceSpec.getOperations().values().iterator().next();
        OperationStepExecutor executor = new OperationStepExecutor(capability);

        Request request = new Request(Method.GET, "http://localhost/items?q=ice");
        request.getHeaders().add("X-Tenant", "acme");
        request.getAttributes().put("itemId", "i-1");
        request.setEntity(new StringRepresentation("{", MediaType.APPLICATION_JSON));

        Map<String, Object> resolved = executor.resolveInputParametersFromRequest(request,
                serverSpec, resourceSpec, operationSpec);

        assertEquals("acme", resolved.get("X-Tenant"));
        assertEquals("ice", resolved.get("q"));
        assertEquals("i-1", resolved.get("itemId"));
    }

    @Test
    void resolveInputParametersFromRequestShouldTreatABodyWithoutReaderAsAbsent()
            throws Exception {
        Capability capability = capabilityFromYaml("""
                ikanos: "%s"
                capability:
                  exposes:
                    - type: "rest"
                      address: "localhost"
                      port: 0
                      namespace: "test"
                      resources:
                        - path: "/items"
                          operations:
                            - method: "GET"
                              name: "search"
                              inputParameters:
                                - name: "q"
                                  in: "query"
                                  type: string
                  consumes: []
                """.formatted(schemaVersion));

        RestServerSpec serverSpec = (RestServerSpec) capability.getServerAdapters().get(0).getSpec();
        RestServerResourceSpec resourceSpec = serverSpec.getResources().values().iterator().next();
        RestServerOperationSpec operationSpec = resourceSpec.getOperations().values().iterator().next();

        // What Restlet builds for a request with no Content-Length and "Connection: close"
        // (issue #897): an empty entity of unknown size, so not isEmpty(), with no reader.
        Representation entity = new EmptyRepresentation();
        entity.setSize(Representation.UNKNOWN_SIZE);
        Request request = new Request(Method.GET, "http://localhost/items?q=ice");
        request.setEntity(entity);

        Map<String, Object> resolved = new OperationStepExecutor(capability)
                .resolveInputParametersFromRequest(request, serverSpec, resourceSpec,
                        operationSpec);

        assertEquals("ice", resolved.get("q"),
                "issue #897: a body without a reader must be read as no body, not fail");
    }

    @Test
    void resolveInputParametersFromRequestShouldRejectObjectForStringBodyParameter()
            throws Exception {
        // GHSA-6359-rp48-m9j6: a structured JSON body keeps a placeholder's JSON type, so an
        // object sent for a string parameter would reach the upstream as an object.
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> resolveBodyParameters("{\"email\":{\"$ne\":\"\"}}"));

        assertTrue(error.getMessage().contains("email"));
    }

    @Test
    void resolveInputParametersFromRequestShouldWriteNumberAsTextForStringBodyParameter()
            throws Exception {
        assertEquals("42", resolveBodyParameters("{\"email\":42}").get("email"));
    }

    @Test
    void resolveInputParametersFromRequestShouldLeaveMissingStringBodyParameterAbsent()
            throws Exception {
        // A missing body field used to fall back to the whole body, so the request body
        // became the value of a string parameter.
        assertNull(resolveBodyParameters("{\"name\":\"x\"}").get("email"));
    }

    private Map<String, Object> resolveBodyParameters(String body) throws Exception {
        Capability capability = capabilityFromYaml("""
                ikanos: "%s"
                capability:
                  exposes:
                    - type: "rest"
                      address: "localhost"
                      port: 0
                      namespace: "test"
                      resources:
                        - path: "/users"
                          operations:
                            - method: "POST"
                              name: "create"
                              inputParameters:
                                - name: "email"
                                  in: "body"
                                  type: string
                  consumes: []
                """.formatted(schemaVersion));

        RestServerSpec serverSpec = (RestServerSpec) capability.getServerAdapters().get(0).getSpec();
        RestServerResourceSpec resourceSpec = serverSpec.getResources().values().iterator().next();
        RestServerOperationSpec operationSpec = resourceSpec.getOperations().values().iterator().next();
        Request request = new Request(Method.POST, "http://localhost/users");
        request.setEntity(new StringRepresentation(body, MediaType.APPLICATION_JSON));

        return new OperationStepExecutor(capability).resolveInputParametersFromRequest(request,
                serverSpec, resourceSpec, operationSpec);
    }

    @Test
    void privateStepOutputHelpersShouldHandleNamedUnnamedAndNullInputs() throws Exception {
        OperationStepExecutor executor = executorFromYaml("""
                ikanos: "%s"
                capability:
                  exposes:
                    - type: "rest"
                      address: "localhost"
                      port: 0
                      namespace: "test"
                      resources:
                        - path: "/x"
                          operations:
                            - method: "GET"
                              name: "x"
                  consumes: []
                """.formatted(schemaVersion));

        ObjectMapper mapper = IkanosMappers.lenientJson();
        JsonNode raw = mapper.readTree("{\"id\":\"u-1\",\"name\":\"Alice\"}");

        Map<String, Object> runtime = new HashMap<>();
        executor.addStepOutputToParameters(runtime, "step1", raw);
        assertTrue(runtime.containsKey("step1"));

        executor.addStepOutputToParameters(null, "step", raw);
        executor.addStepOutputToParameters(runtime, null, raw);
        executor.addStepOutputToParameters(runtime, "step", null);

        JsonNode nullRaw = executor.resolveStepOutput(null, null);
        assertTrue(nullRaw.isNull());

        JsonNode passthrough = executor.resolveStepOutput(null, raw);
        assertEquals("u-1", passthrough.path("id").asString());

        HttpClientOperationSpec operation = new HttpClientOperationSpec();

        OutputParameterSpec named = new OutputParameterSpec();
        named.setName("userId");
        named.setType("string");
        named.setMapping("$.id");

        OutputParameterSpec unnamed = new OutputParameterSpec();
        unnamed.setType("string");
        unnamed.setMapping("$.name");

        operation.getOutputParameters().add(named);
        operation.getOutputParameters().add(unnamed);

        JsonNode projected = executor.resolveStepOutput(viewOf(operation), raw);
        assertEquals("u-1", projected.path("userId").asString());
        assertNull(projected.get("name"));
    }

    @Test
    void executeStepsShouldFailForCallStepWithoutValidCallReference() throws Exception {
        OperationStepExecutor executor = executorFromYaml("""
                ikanos: "%s"
                capability:
                  exposes:
                    - type: "rest"
                      address: "localhost"
                      port: 0
                      namespace: "test"
                      resources:
                        - path: "/x"
                          operations:
                            - method: "GET"
                              name: "x"
                  consumes: []
                """.formatted(schemaVersion));

        OperationStepCallSpec unsupported = new OperationStepCallSpec();
        unsupported.setType("custom");
        unsupported.setName("noop");

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
          () -> executor.executeSteps(Map.of(unsupported.getName(), unsupported), Map.of("a", "b")));
        assertEquals("Invalid call format: null", error.getMessage());
    }

    /**
     * Regression test for #290: namespace-qualified references in step-level WithInjector.
     *
     * When a step has {@code with: {voyageId: "shipyard-tools.voyageId"}}, the qualified reference
     * should be resolved to the caller's argument value "VOY-2026-042", not passed as a literal.
     *
     * This test captures the parameters actually passed to findClientRequestFor. Before the fix,
     * the namespace is not propagated to step execution, so the literal string
     * "shipyard-tools.voyageId" is used instead of the resolved value.
     */
    @Test
    void executeStepsShouldResolveNamespaceQualifiedReferencesInStepWith() throws Exception {
        Capability capability = capabilityFromYaml("""
                ikanos: "%s"
                capability:
                  exposes:
                    - type: "rest"
                      address: "localhost"
                      port: 0
                      namespace: "test"
                      resources:
                        - path: "/x"
                          operations:
                            - method: "GET"
                              name: "x"
                  consumes:
                    - type: "http"
                      namespace: "registry"
                      baseUri: "http://localhost:19999"
                      resources:
                        - path: "/voyages/{{voyageId}}"
                          name: "voyage"
                          operations:
                            - method: "GET"
                              name: "get-voyage"
                              inputParameters:
                                - name: "voyageId"
                                  in: "path"
                """.formatted(schemaVersion));

        // Subclass that captures parameters at the point of HTTP request construction
        class CapturingExecutor extends OperationStepExecutor {
            Map<String, Object> capturedParams;

            CapturingExecutor(Capability cap) {
                super(cap);
            }

            @Override
            public ConsumedInvocation findClientRequestFor(String clientNamespace,
                    String clientOpName, Map<String, Object> parameters) {
                capturedParams = new HashMap<>(parameters);
                return super.findClientRequestFor(clientNamespace, clientOpName, parameters);
            }
        }

        CapturingExecutor executor = new CapturingExecutor(capability);

        OperationStepCallSpec step = new OperationStepCallSpec();
        step.setType("call");
        step.setName("get-voyage");
        step.setCall("registry.get-voyage");
        step.setWith(Map.of("voyageId", "shipyard-tools.voyageId"));

        // The HTTP call will fail (no server), but parameters are captured before the call
        try {
            executor.executeSteps(Map.of(step.getName(), step), Map.of("voyageId", "VOY-2026-042"),
                    "shipyard-tools");
        } catch (RuntimeException expected) {
            // HTTP connection failure expected
        }

        assertNotNull(executor.capturedParams,
                "Parameters should have been captured before HTTP call");
        assertEquals("VOY-2026-042", executor.capturedParams.get("voyageId"),
                "Namespace-qualified reference 'shipyard-tools.voyageId' should resolve to "
                        + "the caller's argument value, not be passed as a literal string");
    }

    /**
     * Regression test for #329 — Bug 1: resolveStepOutput must augment array elements
     * with projected fields instead of collapsing the array.
     *
     * When a consumed operation (e.g. list-ships) declares an outputParameter that renames
     * a field (imo_number → imo-number), the projection must iterate over each element of
     * the array and add the renamed field while preserving the original fields. Before the
     * fix, the method applied the mapping to the array root, producing { "imo-number": null }.
     */
    @Test
    void resolveStepOutputShouldAugmentArrayElementsWithProjectedFields() throws Exception {
        OperationStepExecutor executor = executorFromYaml("""
                ikanos: "%s"
                capability:
                  exposes:
                    - type: "rest"
                      address: "localhost"
                      port: 0
                      namespace: "test"
                      resources:
                        - path: "/x"
                          operations:
                            - method: "GET"
                              name: "x"
                  consumes: []
                """.formatted(schemaVersion));

        ObjectMapper mapper = IkanosMappers.lenientJson();
        JsonNode raw = mapper.readTree("""
                [
                  {"imo_number": "IMO-123", "vessel_name": "Star", "flag_code": "NO"},
                  {"imo_number": "IMO-456", "vessel_name": "Dawn", "flag_code": "SG"}
                ]
                """);

        HttpClientOperationSpec operation = new HttpClientOperationSpec();

        OutputParameterSpec renamed = new OutputParameterSpec();
        renamed.setName("imo-number");
        renamed.setType("string");
        renamed.setMapping("$.imo_number");

        operation.getOutputParameters().add(renamed);

        JsonNode result = executor.resolveStepOutput(viewOf(operation), raw);

        assertTrue(result.isArray(), "result must remain an array");
        assertEquals(2, result.size(), "array must keep both elements");

        assertEquals("IMO-123", result.get(0).path("imo-number").asString(),
                "projected field must be present on first element");
        assertEquals("Star", result.get(0).path("vessel_name").asString(),
                "original fields must be preserved on first element");
        assertEquals("NO", result.get(0).path("flag_code").asString(),
                "original fields must be preserved on first element");

        assertEquals("IMO-456", result.get(1).path("imo-number").asString(),
                "projected field must be present on second element");
        assertEquals("Dawn", result.get(1).path("vessel_name").asString(),
                "original fields must be preserved on second element");
    }

    /**
     * Regression test for #329 — Bug 2: resolveStepMappings must support dot-notation
     * in target to create nested objects.
     *
     * When a mapping uses "route.from" as target, the result must contain a nested
     * "route" object with a "from" field, rather than a flat "route.from" key.
     */
    @Test
    void resolveStepMappingsShouldCreateNestedObjectsFromDotNotation() throws Exception {
        OperationStepExecutor executor = executorFromYaml("""
                ikanos: "%s"
                capability:
                  exposes:
                    - type: "rest"
                      address: "localhost"
                      port: 0
                      namespace: "test"
                      resources:
                        - path: "/x"
                          operations:
                            - method: "GET"
                              name: "x"
                  consumes: []
                """.formatted(schemaVersion));

        ObjectMapper mapper = IkanosMappers.lenientJson();
        StepExecutionContext stepContext = new StepExecutionContext();
        stepContext.storeStepOutput("voyage", mapper.readTree("""
                {"departurePort": "Oslo", "arrivalPort": "Singapore", "status": "planned"}
                """));
        stepContext.storeStepOutput("ship", mapper.readTree("""
                {"vessel_name": "Northern Star", "vessel_type": "cargo", "flag_code": "NO"}
                """));

        List<StepOutputMappingSpec> mappings = List.of(
                new StepOutputMappingSpec("status", "$.voyage.status"),
                new StepOutputMappingSpec("route.from", "$.voyage.departurePort"),
                new StepOutputMappingSpec("route.to", "$.voyage.arrivalPort"),
                new StepOutputMappingSpec("ship.name", "$.ship.vessel_name"),
                new StepOutputMappingSpec("ship.type", "$.ship.vessel_type"),
                new StepOutputMappingSpec("ship.flag", "$.ship.flag_code"));

        String result = executor.resolveStepMappings(mappings, stepContext);
        JsonNode json = mapper.readTree(result);

        assertEquals("planned", json.path("status").asString(),
                "flat mapping must still work");
        assertTrue(json.path("route").isObject(),
                "dot-notation must create a nested object");
        assertEquals("Oslo", json.path("route").path("from").asString());
        assertEquals("Singapore", json.path("route").path("to").asString());
        assertTrue(json.path("ship").isObject(),
                "dot-notation must create a nested object for ship");
        assertEquals("Northern Star", json.path("ship").path("name").asString());
        assertEquals("cargo", json.path("ship").path("type").asString());
        assertEquals("NO", json.path("ship").path("flag").asString());
    }

    /**
     * A run whose mappings all resolve to nothing (the steps that produce them were skipped by
     * their guard) still answers the declared shape, with every declared parameter {@code null},
     * so an advertised {@code outputSchema} holds; with no named output declared there is no
     * shape to answer and the caller falls back to the last result.
     */
    @Test
    void resolveStepMappingsShouldAnswerTheDeclaredShapeWithNullsWhenNoMappingResolves()
            throws Exception {
        OperationStepExecutor executor = executorFromYaml("""
                ikanos: "%s"
                capability:
                  exposes:
                    - type: "rest"
                      address: "localhost"
                      port: 0
                      namespace: "test"
                      resources:
                        - path: "/x"
                          operations:
                            - method: "GET"
                              name: "x"
                  consumes: []
                """.formatted(schemaVersion));

        ObjectMapper mapper = IkanosMappers.lenientJson();
        StepExecutionContext stepContext = new StepExecutionContext();
        stepContext.storeStepOutput("ship", mapper.readTree("{\"found\": false}"));
        List<StepOutputMappingSpec> mappings = List.of(
                new StepOutputMappingSpec("name", "$.crew.name"),
                new StepOutputMappingSpec("details", "$.crew.details"));
        OutputParameterSpec details = new OutputParameterSpec("details", "object", null, null);
        details.getProperties().add(new OutputParameterSpec("size", "number", null, null));
        List<OutputParameterSpec> declared =
                List.of(new OutputParameterSpec("name", "string", null, null), details);

        String result = executor.resolveStepMappings(mappings, declared, stepContext);

        assertEquals(mapper.readTree("{\"name\": null, \"details\": null}"),
                mapper.readTree(result));
        assertNull(executor.resolveStepMappings(mappings, stepContext),
                "no output declared: no shape to answer");
        assertNull(executor.resolveStepMappings(mappings,
                List.of(new OutputParameterSpec(null, "object", null, null)), stepContext),
                "no named output declared: no shape to answer");
    }

    /**
     * Regression test for #746: a step mapping must resolve array indexing through JSONPath,
     * as {@code outputParameters[].mapping} does, instead of silently resolving to null.
     */
    @Test
    void resolveJsonPathFromStepContextShouldReturnElementWhenPathHasArrayIndex()
            throws Exception {
        JsonNode resolved = minimalExecutor().resolveJsonPathFromStepContext(
                "$.list-records.records[1].id", contextWith(RECORDS));

        assertNotNull(resolved, "#746: records[1] must not silently resolve to null");
        assertEquals(2, resolved.asInt());
    }

    @Test
    void resolveJsonPathFromStepContextShouldIndexOutputWhenStepOutputIsArrayRoot()
            throws Exception {
        JsonNode resolved = minimalExecutor().resolveJsonPathFromStepContext(
                "$.list-records[0].id", contextWith("""
                        [{"id": 1}, {"id": 2}]
                        """));

        assertNotNull(resolved, "#746: a step name followed by [0] must index the step output");
        assertEquals(1, resolved.asInt());
    }

    @Test
    void resolveJsonPathFromStepContextShouldReturnArrayWhenPathHasWildcard() throws Exception {
        JsonNode resolved = minimalExecutor().resolveJsonPathFromStepContext(
                "$.list-records.records[*].id", contextWith(RECORDS));

        assertNotNull(resolved, "#746: a JSONPath wildcard must resolve");
        assertEquals(IkanosMappers.json().readTree("[1, 2]"), resolved);
    }

    @Test
    void resolveJsonPathFromStepContextShouldReturnNullWhenIndexIsOutOfRange() throws Exception {
        assertNull(minimalExecutor().resolveJsonPathFromStepContext(
                "$.list-records.records[5].id", contextWith(RECORDS)));
    }

    @Test
    void resolveJsonPathFromStepContextShouldReturnNullWhenFieldIsMissing() throws Exception {
        assertNull(minimalExecutor().resolveJsonPathFromStepContext(
                "$.list-records.missing", contextWith(RECORDS)));
    }

    @Test
    void resolveJsonPathFromStepContextShouldReturnNullWhenStepIsUnknown() throws Exception {
        assertNull(minimalExecutor().resolveJsonPathFromStepContext(
                "$.unknown-step.records[0].id", contextWith(RECORDS)));
    }

    @Test
    void resolveJsonPathFromStepContextShouldReturnJsonNullWhenFieldIsExplicitNull()
            throws Exception {
        JsonNode resolved = minimalExecutor().resolveJsonPathFromStepContext(
                "$.list-records.flag", contextWith("""
                        {"flag": null}
                        """));

        assertNotNull(resolved,
                "an explicit JSON null is a resolved value, not a missing path");
        assertTrue(resolved.isNull());
    }

    @Test
    void resolveStepMappingsShouldEmitNullWhenMappedFieldIsExplicitNull() throws Exception {
        String result = minimalExecutor().resolveStepMappings(
                List.of(new StepOutputMappingSpec("flag", "$.list-records.flag")),
                contextWith("""
                        {"flag": null}
                        """));

        assertNotNull(result,
                "a mapping to an explicit JSON null must not make the mapped output vanish");
        assertEquals(IkanosMappers.json().readTree("{\"flag\": null}"),
                IkanosMappers.json().readTree(result));
    }

    @Test
    void resolveJsonPathFromStepContextShouldReturnWholeStepOutputWhenNoFieldPath()
            throws Exception {
        StepExecutionContext stepContext = contextWith(RECORDS);

        assertEquals(stepContext.getStepOutput("list-records"),
                minimalExecutor().resolveJsonPathFromStepContext("$.list-records", stepContext));
    }

    /** An upstream object of about 10 KB, as one step or call returns it. */
    private static String tenKilobyteObject() {
        StringBuilder json = new StringBuilder("{\"ships\": [");
        for (int i = 0; i < 400; i++) {
            json.append(i == 0 ? "" : ",").append("{\"imo\": \"IMO-").append(1_000_000 + i)
                    .append("\"}");
        }
        return json.append("]}").toString();
    }

    /**
     * The fan-out of step mapping sets: entries that each place one upstream value under its own
     * target (a set of many paths listed by many entries expands to paths times uses of them).
     * The tree shares the value, but shaping copies it and serializing writes it once per target.
     */
    @Test
    void resolveStepMappingsShouldFailWhenTheMappedResultWouldExceedTheBound() throws Exception {
        StepExecutionContext stepContext = new StepExecutionContext();
        stepContext.storeStepOutput("list-ships",
                IkanosMappers.json().readTree(tenKilobyteObject()));
        List<StepOutputMappingSpec> mappings = new java.util.ArrayList<>();
        for (int i = 0; i < 2_000; i++) {
            mappings.add(new StepOutputMappingSpec("out.t" + i, "$.list-ships"));
        }
        OutputParameterSpec out = IkanosMappers.json().readValue(
                "{\"name\": \"out\", \"type\": \"object\"}", OutputParameterSpec.class);

        java.io.IOException error = assertThrows(java.io.IOException.class,
                () -> minimalExecutor().resolveStepMappings(mappings, List.of(out), stepContext));

        assertTrue(error.getMessage().contains("too many targets"), error.getMessage());
    }

    @Test
    void resolveStepMappingsShouldKeepAResultWithinTheBound() throws Exception {
        StepExecutionContext stepContext = new StepExecutionContext();
        stepContext.storeStepOutput("list-ships",
                IkanosMappers.json().readTree(tenKilobyteObject()));
        List<StepOutputMappingSpec> mappings = new java.util.ArrayList<>();
        for (int i = 0; i < 100; i++) {
            mappings.add(new StepOutputMappingSpec("out.t" + i, "$.list-ships"));
        }

        String result = minimalExecutor().resolveStepMappings(mappings, stepContext);

        assertNotNull(result);
        assertTrue(result.length() > 100 * 5_000, "every target holds its copy");
    }

    /** The call-mode mapper: an object output whose properties each map the whole answer. */
    @Test
    void applyOutputMappingsShouldFailWhenTheMappedResultWouldExceedTheBound() throws Exception {
        StringBuilder properties = new StringBuilder();
        for (int i = 0; i < 2_000; i++) {
            properties.append(i == 0 ? "" : ",").append("\"p").append(i)
                    .append("\": {\"type\": \"object\", \"mapping\": \"$\"}");
        }
        OutputParameterSpec output = IkanosMappers.json().readValue(
                "{\"type\": \"object\", \"properties\": {" + properties + "}}",
                OutputParameterSpec.class);

        java.io.IOException error = assertThrows(java.io.IOException.class,
                () -> minimalExecutor().applyOutputMappings(tenKilobyteObject(),
                        List.of(output)));

        assertTrue(error.getMessage().contains("too many targets"), error.getMessage());
    }

    /**
     * The same fan-out with a field path: each entry gets its own copy of what it selects, so the
     * result shares no node, and it is still refused as it is built.
     */
    @Test
    void resolveStepMappingsShouldFailWhenEntriesCopyAFieldPastTheBound() throws Exception {
        StepExecutionContext stepContext = new StepExecutionContext();
        stepContext.storeStepOutput("list-ships",
                IkanosMappers.json().readTree(tenKilobyteObject()));
        List<StepOutputMappingSpec> mappings = new java.util.ArrayList<>();
        for (int i = 0; i < 2_000; i++) {
            mappings.add(new StepOutputMappingSpec("out.t" + i, "$.list-ships.ships"));
        }

        java.io.IOException error = assertThrows(java.io.IOException.class,
                () -> minimalExecutor().resolveStepMappings(mappings, stepContext));

        assertTrue(error.getMessage().contains("too many targets"), error.getMessage());
    }

    /** The call-mode mapper with a field path: each property gets its own copy. */
    @Test
    void applyOutputMappingsShouldFailWhenPropertiesCopyAFieldPastTheBound() throws Exception {
        StringBuilder properties = new StringBuilder();
        for (int i = 0; i < 2_000; i++) {
            properties.append(i == 0 ? "" : ",").append("\"p").append(i)
                    .append("\": {\"type\": \"array\", \"mapping\": \"$.ships\"}");
        }
        OutputParameterSpec output = IkanosMappers.json().readValue(
                "{\"type\": \"object\", \"properties\": {" + properties + "}}",
                OutputParameterSpec.class);

        java.io.IOException error = assertThrows(java.io.IOException.class,
                () -> minimalExecutor().applyOutputMappings(tenKilobyteObject(),
                        List.of(output)));

        assertTrue(error.getMessage().contains("too many targets"), error.getMessage());
    }

    /** A consumed output projection whose named outputs each copy a field path. */
    @Test
    void resolveStepOutputShouldFailWhenOutputsCopyAFieldPastTheBound() throws Exception {
        HttpClientOperationSpec operation = new HttpClientOperationSpec();
        for (int i = 0; i < 2_000; i++) {
            OutputParameterSpec named = new OutputParameterSpec();
            named.setName("p" + i);
            named.setType("array");
            named.setMapping("$.ships");
            operation.getOutputParameters().add(named);
        }
        JsonNode raw = IkanosMappers.json().readTree(tenKilobyteObject());

        java.io.UncheckedIOException error = assertThrows(java.io.UncheckedIOException.class,
                () -> minimalExecutor().resolveStepOutput(viewOf(operation), raw));

        assertTrue(error.getMessage().contains("too many targets"), error.getMessage());
    }

    private static final String RECORDS = """
            {"records": [{"id": 1}, {"id": 2}]}
            """;

    private static StepExecutionContext contextWith(String listRecordsOutput) {
        StepExecutionContext stepContext = new StepExecutionContext();
        stepContext.storeStepOutput("list-records",
                IkanosMappers.json().readTree(listRecordsOutput));
        return stepContext;
    }

    private OperationStepExecutor minimalExecutor() throws Exception {
        return executorFromYaml("""
                ikanos: "%s"
                capability:
                  exposes:
                    - type: "rest"
                      address: "localhost"
                      port: 0
                      namespace: "test"
                      resources:
                        - path: "/x"
                          operations:
                            - method: "GET"
                              name: "x"
                  consumes: []
                """.formatted(schemaVersion));
    }

    private static OperationStepExecutor executorFromYaml(String yaml) throws Exception {
        return new OperationStepExecutor(capabilityFromYaml(yaml));
    }

    private static Capability capabilityFromYaml(String yaml) throws Exception {
        IkanosSpec spec = YAML.readValue(yaml, IkanosSpec.class);
        return new Capability(spec);
    }
}


