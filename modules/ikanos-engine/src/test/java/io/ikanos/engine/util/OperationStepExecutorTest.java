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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.data.Status;
import org.restlet.representation.StringRepresentation;
import io.ikanos.engine.consumes.http.HttpConsumedResult;
import io.ikanos.spec.OutputParameterSpec;
import io.ikanos.spec.consumes.http.HttpClientOperationSpec;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import io.ikanos.Capability;
import io.ikanos.spec.exposes.rest.RestServerSpec;
import io.ikanos.spec.scripting.OperationStepScriptSpec;
import io.ikanos.spec.util.OperationStepCallSpec;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.node.JsonNodeFactory;

import io.ikanos.validation.CallerRoot;
import io.ikanos.validation.CallerRootExposedException;
/**
 * Unit tests for {@link OperationStepExecutor}: {@code mergeWithParameters}, {@code resolveHandlerWith},
 * and script steps run without a scripting spec.
 */
public class OperationStepExecutorTest {

    @Test
    public void mergeWithShouldResolveMustacheTemplate() {
        Map<String, Object> target = new HashMap<>();
        target.put("imo", "IMO-9321483");

        Map<String, Object> with = new HashMap<>();
        with.put("imo_number", "{{imo}}");

        OperationStepExecutor.mergeWithParameters(with, target, null);

        assertEquals("IMO-9321483", target.get("imo_number"),
                "Mustache template {{imo}} should be resolved to the actual value");
    }

    @Test
    public void mergeWithShouldResolveNamespaceQualifiedReference() {
        Map<String, Object> target = new HashMap<>();
        target.put("shipImo", "IMO-9321483");

        Map<String, Object> with = new HashMap<>();
        with.put("shipImo", "shipyard-api.shipImo");

        OperationStepExecutor.mergeWithParameters(with, target, "shipyard-api");

        assertEquals("IMO-9321483", target.get("shipImo"),
                "Namespace-qualified reference shipyard-api.shipImo should resolve to actual value");
    }

    @Test
    public void mergeWithShouldReturnNullForUnresolvedNamespaceRef() {
        Map<String, Object> target = new HashMap<>();

        Map<String, Object> with = new HashMap<>();
        with.put("shipImo", "shipyard-api.shipImo");

        OperationStepExecutor.mergeWithParameters(with, target, "shipyard-api");

        assertNull(target.get("shipImo"),
                "Unresolved namespace-qualified reference should not add a null entry");
    }

    @Test
    public void mergeWithShouldPassThroughNonStringValue() {
        Map<String, Object> target = new HashMap<>();

        Map<String, Object> with = new HashMap<>();
        with.put("pageSize", 100);

        OperationStepExecutor.mergeWithParameters(with, target, null);

        assertEquals(100, target.get("pageSize"),
                "Non-string values should be passed through as-is");
    }

    @Test
    public void mergeWithShouldKeepListForWholeValuePlaceholder() {
        Map<String, Object> target = new HashMap<>();
        target.put("statuses", List.of("active", "pending"));

        Map<String, Object> with = new HashMap<>();
        with.put("status", "{{statuses}}");

        OperationStepExecutor.mergeWithParameters(with, target, null);

        assertEquals(List.of("active", "pending"), target.get("status"),
                "#880: {{statuses}} alone should pass the list, not its JSON text");
    }

    @Test
    public void mergeWithShouldKeepNumberTypeForWholeValuePlaceholder() {
        Map<String, Object> target = new HashMap<>();
        target.put("count", 5);

        Map<String, Object> with = new HashMap<>();
        with.put("n", "{{count}}");

        OperationStepExecutor.mergeWithParameters(with, target, null);

        assertEquals(5, target.get("n"));
    }

    @Test
    public void mergeWithShouldKeepBooleanTypeForWholeValuePlaceholder() {
        Map<String, Object> target = new HashMap<>();
        target.put("enabled", false);

        Map<String, Object> with = new HashMap<>();
        with.put("active", "{{enabled}}");

        OperationStepExecutor.mergeWithParameters(with, target, null);

        assertEquals(Boolean.FALSE, target.get("active"));
    }

    @Test
    public void mergeWithShouldLeaveKeyUnsetWhenWholeValueVariableIsAbsent() {
        Map<String, Object> target = new HashMap<>();
        target.put("other", "x");

        Map<String, Object> with = new HashMap<>();
        with.put("status", "{{statuses}}");

        OperationStepExecutor.mergeWithParameters(with, target, null);

        assertFalse(target.containsKey("status"));
    }

    @Test
    public void mergeWithShouldLeaveKeyUnsetWhenWholeValueVariableIsAbsentAndTargetIsEmpty() {
        Map<String, Object> target = new HashMap<>();

        Map<String, Object> with = new HashMap<>();
        with.put("status", "{{statuses}}");

        OperationStepExecutor.mergeWithParameters(with, target, null);

        assertFalse(target.containsKey("status"),
                "a call with no argument at all must not get the placeholder text as a value");
    }

    @Test
    public void mergeWithShouldRemoveCallerValueWhenWholeValueVariableIsAbsent() {
        Map<String, Object> target = new HashMap<>();
        target.put("status", "from-caller");

        Map<String, Object> with = new HashMap<>();
        with.put("status", "{{statuses}}");

        OperationStepExecutor.mergeWithParameters(with, target, null);

        assertFalse(target.containsKey("status"),
                "with: decides the key's value, so a caller value with the same name must not pass");
    }

    @Test
    public void mergeWithShouldRemoveCallerValueWhenNamespaceRefIsAbsent() {
        Map<String, Object> target = new HashMap<>();
        target.put("shipImo", "from-caller");

        Map<String, Object> with = new HashMap<>();
        with.put("shipImo", "shipyard-api.imo");

        OperationStepExecutor.mergeWithParameters(with, target, "shipyard-api");

        assertFalse(target.containsKey("shipImo"),
                "with: decides the key's value, so a caller value with the same name must not pass");
    }

    @Test
    public void mergeWithShouldRenderMixedTemplateAsText() {
        Map<String, Object> target = new HashMap<>();
        target.put("statuses", List.of("active", "pending"));

        Map<String, Object> with = new HashMap<>();
        with.put("label", "x-{{statuses}}");

        OperationStepExecutor.mergeWithParameters(with, target, null);

        assertEquals("x-[\"active\",\"pending\"]", target.get("label"));
    }

    @Test
    public void mergeWithNullShouldBeNoOp() {
        Map<String, Object> target = new HashMap<>();
        target.put("existing", "value");

        OperationStepExecutor.mergeWithParameters(null, target, null);

        assertEquals(1, target.size(), "Null 'with' map should not modify the target");
    }

    /**
     * Guard: when the request body is malformed JSON, resolveInputParametersFromRequest
     * must not propagate the parse error — it should return an empty (but non-null) map.
     * The underlying IOException is intentionally swallowed here because a bad body
     * is a client error handled at the HTTP level, not a fatal engine error.
     */
    @Test
    public void resolveInputParametersFromRequestShouldHandleMalformedJsonBody() {
        OperationStepExecutor executor = new OperationStepExecutor(null);
        Request request = new Request(Method.POST, "http://localhost/test");
        request.setEntity("{not-valid-json", MediaType.APPLICATION_JSON);

        RestServerSpec serverSpec = new RestServerSpec();
        serverSpec.setNamespace("test");

        Map<String, Object> params = executor.resolveInputParametersFromRequest(
                request, serverSpec, null, null);

        assertNotNull(params, "Map must not be null when body is malformed JSON");
    }

    /** A server-level body input that reads the three ids of the body with a JSONPath. */
    private static Map<String, Object> resolveIds(OperationStepExecutor executor) {
        Request request = new Request(Method.POST, "http://localhost/test");
        request.setEntity("{\"items\":[{\"id\":1},{\"id\":2},{\"id\":3}]}",
                MediaType.APPLICATION_JSON);
        RestServerSpec serverSpec = new RestServerSpec();
        serverSpec.setNamespace("test");
        io.ikanos.spec.InputParameterSpec ids = new io.ikanos.spec.InputParameterSpec();
        ids.setName("ids");
        ids.setIn("body");
        ids.setValue("$.items[*].id");
        serverSpec.setInputParameters(Map.of("ids", ids));
        return executor.resolveInputParametersFromRequest(request, serverSpec, null, null);
    }

    @Test
    public void resolveInputParametersFromRequestShouldReadABodyJsonPathWithinTheDefaults() {
        assertEquals(List.of(1, 2, 3), resolveIds(new OperationStepExecutor(null)).get("ids"));
    }

    @Test
    public void resolveInputParametersFromRequestShouldFailPastTheJsonPathLimitsOfTheExecutor() {
        OperationStepExecutor executor = new OperationStepExecutor(null) {
            @Override
            public JsonPathLimits jsonPathLimits() {
                return new JsonPathLimits(1_000_000, 2);
            }
        };
        assertThrows(JsonPathLimitException.class, () -> resolveIds(executor),
                "a scan past the limits fails the call rather than reading as absent");
        assertEquals(JsonPathLimits.DEFAULT, JsonPathLimits.current(), "the scope is closed");
    }

    @Test
    public void mergeWithShouldTreatNamespaceRefAsLiteralWhenNamespaceIsNull() {
        Map<String, Object> target = new HashMap<>();
        target.put("voyageId", "VOY-2026-042");

        Map<String, Object> with = new HashMap<>();
        with.put("voyageId", "shipyard-tools.voyageId");

        OperationStepExecutor.mergeWithParameters(with, target, null);

        assertEquals("shipyard-tools.voyageId", target.get("voyageId"),
                "Without namespace, qualified reference should be treated as Mustache literal");
    }

    @Test
    public void mergeWithShouldRefuseANamespaceReferenceToTheCallerRoot() {
        // #998: an alias of the root would let {{who}} send every claim of the token
        Map<String, Object> target = new HashMap<>();
        target.put(Resolver.CALLER_ROOT,
                new CallerRoot(Map.of("claims", Map.of("sub", "alice"))));

        Map<String, Object> with = new HashMap<>();
        with.put("who", "shipyard-api." + Resolver.CALLER_ROOT);

        org.junit.jupiter.api.Assertions.assertThrows(CallerRootExposedException.class,
                () -> OperationStepExecutor.mergeWithParameters(with, target, "shipyard-api"));
        assertNull(target.get("who"));
    }

    @Test
    public void resolveHandlerWithShouldResolveCallStepWithAsForItsRequest() {
        OperationStepCallSpec step = new OperationStepCallSpec("get-ship", "registry.get-ship",
                Map.of("imo_number", "{{imo}}", "gone", "{{missing}}"));
        Map<String, Object> parameters = new HashMap<>(Map.of("imo", "IMO-9321483"));

        Map<String, Object> resolved =
                OperationStepExecutor.resolveHandlerWith(step, parameters, null, null);

        assertEquals(Map.of("imo_number", "IMO-9321483"), resolved);
        assertEquals("IMO-9321483", parameters.get("imo_number"));
        assertFalse(parameters.containsKey("gone"));
    }

    @Test
    public void resolveHandlerWithShouldResolveScriptStepWithAgainstStepOutputs() {
        StepExecutionContext stepContext = new StepExecutionContext();
        stepContext.storeStepOutput("findPort",
                JsonNodeFactory.instance.objectNode().put("code", "NLRTM"));
        OperationStepScriptSpec step = new OperationStepScriptSpec("estimate", "javascript",
                "file:///app/scripts", "estimate.js", null, Map.of("port", "{{findPort.code}}"));
        Map<String, Object> parameters = new HashMap<>();

        Map<String, Object> resolved =
                OperationStepExecutor.resolveHandlerWith(step, parameters, stepContext, null);

        assertEquals(Map.of("port", "NLRTM"), resolved);
        assertEquals(Map.of("port", "NLRTM"), parameters,
                "only the with values are added, not the step outputs");
    }

    @Test
    public void resolveHandlerWithShouldReturnNullWithoutWithBlock() {
        OperationStepCallSpec step = new OperationStepCallSpec("get-ship", "registry.get-ship");

        assertNull(OperationStepExecutor.resolveHandlerWith(step, new HashMap<>(), null, null));
    }

    // ── Script steps without management.scripting (#1148) ──────────────────

    private static String scriptsLocationUri() {
        String uri = new File("src/test/resources/scripts").toURI().toString();
        return uri.startsWith("file:///") ? uri : uri.replace("file:/", "file:///");
    }

    private static Capability capabilityWithoutControlPort() {
        Capability capability = Capability.builder()
                .loadFromClasspath("/embedding/embedding-capability.yaml")
                .build();
        assertNull(capability.getScriptingSpec(),
                "the fixture must not declare management.scripting");
        return capability;
    }

    @Test
    void scriptStepShouldRunWhenNoControlPortDeclaresScripting() {
        OperationStepExecutor executor = new OperationStepExecutor(capabilityWithoutControlPort());
        OperationStepScriptSpec step = new OperationStepScriptSpec(
                "transform", "javascript", scriptsLocationUri(), "simple-transform.js");

        OperationStepExecutor.StepExecutionResult result =
                executor.executeSteps(Map.of(step.getName(), step), new HashMap<>());

        // The engine tests run scripts on EchoScriptRuntime, which returns what it was handed
        JsonNode output = result.stepContext.getStepOutput("transform");
        assertNotNull(output);
        assertEquals("simple-transform.js", output.get("main").asString());
    }

    /**
     * The script runtimes are optional modules (#748): a capability without a script step must
     * not load them.
     */
    @Test
    void scriptExecutorShouldNotBeCreatedBeforeTheFirstScriptStep() {
        OperationStepExecutor executor = new OperationStepExecutor(capabilityWithoutControlPort());

        assertFalse(executor.isScriptExecutorCreated(),
                "constructing the executor must not load the optional scripting runtimes");

        OperationStepScriptSpec step = new OperationStepScriptSpec(
                "transform", "javascript", scriptsLocationUri(), "simple-transform.js");
        executor.executeSteps(Map.of(step.getName(), step), new HashMap<>());

        assertTrue(executor.isScriptExecutorCreated());
    }

    @Test
    void scriptStepShouldRunWhenExecutorHasNoCapability() {
        OperationStepExecutor executor = new OperationStepExecutor(null);
        OperationStepScriptSpec step = new OperationStepScriptSpec(
                "transform", "javascript", scriptsLocationUri(), "simple-transform.js");

        OperationStepExecutor.StepExecutionResult result =
                executor.executeSteps(Map.of(step.getName(), step), new HashMap<>());

        assertEquals("simple-transform.js", result.stepContext.getStepOutput("transform")
                .get("main").asString());
    }

    @Test
    void scriptStepShouldGetTheDefaultStatementLimitWhenNoControlPortDeclaresScripting() {
        OperationStepExecutor executor = new OperationStepExecutor(capabilityWithoutControlPort());
        OperationStepScriptSpec step = new OperationStepScriptSpec(
                "transform", "javascript", scriptsLocationUri(), "simple-transform.js");

        OperationStepExecutor.StepExecutionResult result =
                executor.executeSteps(Map.of(step.getName(), step), new HashMap<>());

        assertEquals(100_000, result.stepContext.getStepOutput("transform")
                .get("statementLimit").asLong());
    }

    // ── mapOperationOutput (#1321) ──────────────────────────────────────────────────────────────

    private static HttpConsumedResult httpResult(String outputRawFormat, Status status,
            String body, MediaType type, OutputParameterSpec... outputParameters) {
        HttpClientOperationSpec operation = new HttpClientOperationSpec();
        operation.setName("get-ship");
        operation.setOutputRawFormat(outputRawFormat);
        operation.getOutputParameters().addAll(List.of(outputParameters));
        Response response = new Response(new Request());
        response.setStatus(status);
        if (body != null) {
            response.setEntity(new StringRepresentation(body, type));
        }
        return new HttpConsumedResult(operation, response);
    }

    private static OutputParameterSpec named(String name, String mapping) {
        return new OutputParameterSpec(name, "string", null, mapping);
    }

    private static final ObjectMapper JSON = IkanosMappers.json();

    @Test
    void mapOperationOutputShouldProjectTheNamedOutputParameters() throws Exception {
        String mapped = new OperationStepExecutor(null).mapOperationOutput(httpResult(null,
                Status.SUCCESS_OK, "{\"imo\": \"1\", \"vessel\": {\"name\": \"Sea Eagle\"}}",
                MediaType.APPLICATION_JSON, named("name", "$.vessel.name")));

        assertEquals(JSON.readTree("{\"name\": \"Sea Eagle\"}"), JSON.readTree(mapped));
    }

    @Test
    void mapOperationOutputShouldMapANonJsonOutputRawFormat() throws Exception {
        String mapped = new OperationStepExecutor(null).mapOperationOutput(httpResult("xml",
                Status.SUCCESS_OK, "<ship><imo>1</imo><name>Sea Eagle</name></ship>",
                MediaType.APPLICATION_XML, named("name", "$.name")));

        assertEquals(JSON.readTree("{\"name\": \"Sea Eagle\"}"), JSON.readTree(mapped));
    }

    @Test
    void mapOperationOutputShouldKeepArrayElementsAndAddTheNamedFields() throws Exception {
        String mapped = new OperationStepExecutor(null).mapOperationOutput(httpResult(null,
                Status.SUCCESS_OK, "[{\"id\": \"1\", \"n\": \"a\"}, {\"id\": \"2\", \"n\": \"b\"}]",
                MediaType.APPLICATION_JSON, named("label", "$.n")));

        assertEquals(JSON.readTree("[{\"id\": \"1\", \"n\": \"a\", \"label\": \"a\"},"
                + " {\"id\": \"2\", \"n\": \"b\", \"label\": \"b\"}]"), JSON.readTree(mapped));
    }

    @Test
    void mapOperationOutputShouldReturnNullForAnArrayOfScalars() {
        assertNull(new OperationStepExecutor(null).mapOperationOutput(httpResult(null,
                Status.SUCCESS_OK, "[\"a\", \"b\"]", MediaType.APPLICATION_JSON,
                named("count", "$.length()"))), "scalar elements cannot take the named fields");
    }

    @Test
    void mapOperationOutputShouldReturnNullForAnArrayMixingScalarsAndObjects() {
        assertNull(new OperationStepExecutor(null).mapOperationOutput(httpResult(null,
                Status.SUCCESS_OK, "[{\"n\": \"a\"}, \"b\"]", MediaType.APPLICATION_JSON,
                named("label", "$.n"))));
    }

    @Test
    void mapOperationOutputShouldReturnNullForABodyThatIsNotADocument() {
        assertNull(new OperationStepExecutor(null).mapOperationOutput(httpResult(null,
                Status.SUCCESS_OK, "plain text, not JSON", MediaType.TEXT_PLAIN,
                named("name", "$.name"))), "the raw text goes out");
    }

    @Test
    void mapOperationOutputShouldReturnNullWithoutABody() {
        assertNull(new OperationStepExecutor(null).mapOperationOutput(httpResult(null,
                Status.SUCCESS_OK, null, null, named("name", "$.name"))));
    }

    @Test
    void mapOperationOutputShouldReturnNullWhenTheOperationDeclaresNoOutputParameters() {
        assertNull(new OperationStepExecutor(null).mapOperationOutput(httpResult(null,
                Status.SUCCESS_OK, "{\"name\": \"Sea Eagle\"}", MediaType.APPLICATION_JSON)));
    }

    @Test
    void mapOperationOutputShouldReturnNullForAFailedCall() {
        assertNull(new OperationStepExecutor(null).mapOperationOutput(httpResult(null,
                Status.SERVER_ERROR_INTERNAL, "{\"name\": \"boom\"}",
                MediaType.APPLICATION_JSON, named("name", "$.name"))), "an error body is not mapped");
    }
}
