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
package io.ikanos.engine.exposes.rest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.net.ServerSocket;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Application;
import org.restlet.Component;
import org.restlet.Request;
import org.restlet.Restlet;
import org.restlet.Response;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import org.restlet.data.Tag;
import org.restlet.representation.InputRepresentation;
import org.restlet.representation.Representation;
import org.restlet.representation.StringRepresentation;
import org.restlet.routing.Router;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.ikanos.engine.LogCapture;
import io.ikanos.Capability;
import io.ikanos.engine.consumes.http.HttpClientAdapter;
import io.ikanos.engine.consumes.http.HttpConsumedResult;
import io.ikanos.engine.util.Resolver;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.OutputParameterSpec;
import io.ikanos.spec.exposes.rest.RestServerOperationSpec;
import io.ikanos.spec.exposes.rest.RestServerForwardSpec;
import io.ikanos.spec.exposes.rest.RestServerSpec;
import io.ikanos.spec.exposes.ServerCallSpec;
import io.ikanos.spec.util.VersionHelper;
import io.ikanos.spec.util.IkanosMappers;

public class ResourceRestletTest {

  private static final ObjectMapper JSON = IkanosMappers.lenientJson();
  private static String schemaVersion;

  @BeforeEach
  public void setUp() {
    schemaVersion = VersionHelper.getSchemaVersion();
  }

  @Test
  public void handleShouldBuildMockResponseFromConstOutputParameters() throws Exception {
    Capability capability = capabilityFromYaml(minimalCapabilityYaml());
    RestServerSpec serverSpec = (RestServerSpec) capability.getServerAdapters().get(0)
        .getSpec();
    ResourceRestlet restlet = new ResourceRestlet(capability, serverSpec,
        serverSpec.getResources().values().iterator().next());

    RestServerOperationSpec operation = new RestServerOperationSpec();
    OutputParameterSpec statusOut = stringOutput("status", "ready");

    OutputParameterSpec payload = new OutputParameterSpec();
    payload.setName("payload");
    payload.setType("object");
    payload.getProperties().add(stringOutput("id", "42"));

    OutputParameterSpec tags = new OutputParameterSpec();
    tags.setName("tags");
    tags.setType("array");
    OutputParameterSpec tagItem = new OutputParameterSpec();
    tagItem.setType("string");
    tagItem.setValue("active");
    tags.setItems(tagItem);
    payload.getProperties().add(tags);

    operation.getOutputParameters().add(statusOut);
    operation.getOutputParameters().add(payload);

    Request request = new Request(Method.GET, "http://localhost/preview");
    Response response = new Response(request);

    restlet.sendMockResponse(operation, response, Map.of());

    assertEquals(Status.SUCCESS_OK, response.getStatus());
    assertNotNull(response.getEntity());

    JsonNode parsedPayload = JSON.readTree(response.getEntity().getText());
    assertEquals("ready", parsedPayload.path("status").asString());
    assertEquals("42", parsedPayload.path("payload").path("id").asString());
    assertEquals("active", parsedPayload.path("payload").path("tags").get(0).asString());
  }

  @Test
  public void handleShouldMapOutputParametersFromClientResponse() throws Exception {
    Capability capability = capabilityFromYaml(minimalCapabilityYaml());
    RestServerSpec serverSpec =
        (RestServerSpec) capability.getServerAdapters().get(0).getSpec();
    ResourceRestlet restlet = new ResourceRestlet(capability, serverSpec,
        serverSpec.getResources().values().iterator().next());

    RestServerOperationSpec operation = new RestServerOperationSpec();
    OutputParameterSpec mappedBody = new OutputParameterSpec();
    mappedBody.setType("object");
    mappedBody.setIn("body");

    OutputParameterSpec id = new OutputParameterSpec();
    id.setName("id");
    id.setType("string");
    id.setMapping("$.user.id");
    mappedBody.getProperties().add(id);

    OutputParameterSpec name = new OutputParameterSpec();
    name.setName("name");
    name.setType("string");
    name.setMapping("$.user.name");
    mappedBody.getProperties().add(name);

    operation.getOutputParameters().add(mappedBody);

    Request clientRequest = new Request(Method.GET, "http://localhost/internal");
    Response clientResponse = new Response(clientRequest);
    clientResponse.setEntity(
        "{\"user\":{\"id\":\"u-1\",\"name\":\"Alice\"}}",
        MediaType.APPLICATION_JSON);
    HttpConsumedResult handlingContext = new HttpConsumedResult(null, clientResponse);

    String mapped = restlet.mapOutputParameters(operation, handlingContext);

    JsonNode payload = JSON.readTree(mapped);
    assertEquals("u-1", payload.path("id").asString());
    assertEquals("Alice", payload.path("name").asString());
  }

  @Test
  public void handleShouldReturnNotFoundWhenNoOperationMatchesAndNoForward() throws Exception {
    Capability capability = capabilityFromYaml(minimalCapabilityYaml());
    RestServerSpec serverSpec = (RestServerSpec) capability.getServerAdapters().get(0)
        .getSpec();
    ResourceRestlet restlet = new ResourceRestlet(capability, serverSpec,
        serverSpec.getResources().values().iterator().next());

    Request request = new Request(Method.POST, "http://localhost/test");
    Response response = new Response(request);

    restlet.handle(request, response);

    assertEquals(Status.CLIENT_ERROR_NOT_FOUND, response.getStatus());
    assertEquals("Unable to handle the request. Please check the capability specification.",
        response.getEntity().getText());
  }

  @Test
  public void handleShouldReturnBadRequestForInvalidCallFormat() throws Exception {
    Capability capability = capabilityFromYaml(minimalCapabilityYaml());
    RestServerSpec serverSpec = (RestServerSpec) capability.getServerAdapters().get(0)
        .getSpec();
    serverSpec.getResources().values().iterator().next().getOperations().values().iterator().next()
        .setCall(new ServerCallSpec("invalidCallFormat"));
    ResourceRestlet restlet = new ResourceRestlet(capability, serverSpec,
        serverSpec.getResources().values().iterator().next());

    Request request = new Request(Method.GET, "http://localhost/test");
    Response response = new Response(request);

    restlet.handle(request, response);

    assertEquals(Status.CLIENT_ERROR_BAD_REQUEST, response.getStatus());
    assertEquals("Invalid call format: invalidCallFormat", response.getEntity().getText());
  }

  @Test
  public void handleShouldReturnBadRequestWhenBodyParameterDoesNotMatchDeclaredType()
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
    RestServerSpec serverSpec = (RestServerSpec) capability.getServerAdapters().get(0)
        .getSpec();
    ResourceRestlet restlet = new ResourceRestlet(capability, serverSpec,
        serverSpec.getResources().values().iterator().next());

    Request request = new Request(Method.POST, "http://localhost/users");
    request.setEntity("{\"email\":{\"$ne\":\"\"}}", MediaType.APPLICATION_JSON);
    Response response = new Response(request);

    restlet.handle(request, response);

    assertEquals(Status.CLIENT_ERROR_BAD_REQUEST, response.getStatus(),
        "A type mismatch is the caller's error, not a server error");
  }

  @Test
  public void mapOutputParametersShouldReturnNullWhenClientEntityIsMissing() throws Exception {
    Capability capability = capabilityFromYaml(minimalCapabilityYaml());
    RestServerSpec serverSpec = (RestServerSpec) capability.getServerAdapters().get(0)
        .getSpec();
    ResourceRestlet restlet = new ResourceRestlet(capability, serverSpec,
        serverSpec.getResources().values().iterator().next());

    RestServerOperationSpec operation = new RestServerOperationSpec();
    OutputParameterSpec body = new OutputParameterSpec();
    body.setType("string");
    body.setIn("body");
    body.setMapping("$.id");
    operation.getOutputParameters().add(body);

    String nullContext = restlet.mapOutputParameters(operation, null);
    assertNull(nullContext);

    HttpConsumedResult context = new HttpConsumedResult(null,
        new Response(new Request(Method.GET, "http://localhost/internal")));
    String noEntity = restlet.mapOutputParameters(operation, context);
    assertNull(noEntity);
  }

  @Test
  public void mapOutputParametersShouldAnswerJsonNullWhenTheBodyMappingFindsNothing()
      throws Exception {
    Capability capability = capabilityFromYaml(minimalCapabilityYaml());
    RestServerSpec serverSpec = (RestServerSpec) capability.getServerAdapters().get(0)
        .getSpec();
    ResourceRestlet restlet = new ResourceRestlet(capability, serverSpec,
        serverSpec.getResources().values().iterator().next());
    RestServerOperationSpec operation = new RestServerOperationSpec();
    OutputParameterSpec firstRow = new OutputParameterSpec();
    firstRow.setType("object");
    firstRow.setIn("body");
    firstRow.setMapping("$.rows[0]");
    operation.getOutputParameters().add(firstRow);
    Response clientResponse = new Response(new Request(Method.GET, "http://localhost/internal"));
    clientResponse.setEntity("{\"rows\":[],\"rowCount\":0}", MediaType.APPLICATION_JSON);

    String mapped = restlet.mapOutputParameters(operation,
        new HttpConsumedResult(null, clientResponse));

    assertEquals("null", mapped);
  }

  @Test
  public void sendResponseShouldAnswerNullRatherThanTheRawDocumentWhenTheMappingFindsNothing()
      throws Exception {
    Capability capability = capabilityFromYaml(minimalCapabilityYaml());
    RestServerSpec serverSpec = (RestServerSpec) capability.getServerAdapters().get(0)
        .getSpec();
    ResourceRestlet restlet = new ResourceRestlet(capability, serverSpec,
        serverSpec.getResources().values().iterator().next());
    RestServerOperationSpec operation = new RestServerOperationSpec();
    OutputParameterSpec firstRow = new OutputParameterSpec();
    firstRow.setType("object");
    firstRow.setIn("body");
    firstRow.setMapping("$.rows[0]");
    operation.getOutputParameters().add(firstRow);
    Response clientResponse = new Response(new Request(Method.GET, "http://localhost/internal"));
    clientResponse.setEntity("{\"rows\":[],\"rowCount\":0}", MediaType.APPLICATION_JSON);
    Response response = new Response(new Request(Method.GET, "http://localhost/test"));

    restlet.sendResponse(operation, response, new HttpConsumedResult(null, clientResponse));

    assertEquals("null", response.getEntity().getText(),
        "The raw document never reaches the caller (#1547)");
    assertEquals(MediaType.APPLICATION_JSON, response.getEntity().getMediaType());
  }

  @Test
  public void sendStepFailedShouldAnswerTheStatusTheAdapterChoseForTheCaller() throws Exception {
    Capability capability = capabilityFromYaml(minimalCapabilityYaml());
    RestServerSpec serverSpec = (RestServerSpec) capability.getServerAdapters().get(0)
        .getSpec();
    ResourceRestlet restlet = new ResourceRestlet(capability, serverSpec,
        serverSpec.getResources().values().iterator().next());
    Response response = new Response(new Request(Method.POST, "http://localhost/test"));

    restlet.sendStepFailed(response,
        io.ikanos.engine.util.OperationStepExecutor.StepFailedException.restored(
            "Step 'add' failed with HTTP 409: The call conflicts with a database constraint"),
        "Call failed");

    assertEquals(Status.CLIENT_ERROR_CONFLICT, response.getStatus());
    assertTrue(response.getEntity().getText()
        .startsWith("The call conflicts with a database constraint (reference: "),
        response.getEntity().getText());
  }

  @Test
  public void sendStepFailedShouldAnswerATimeoutWithGatewayTimeout() throws Exception {
    Capability capability = capabilityFromYaml(minimalCapabilityYaml());
    RestServerSpec serverSpec = (RestServerSpec) capability.getServerAdapters().get(0)
        .getSpec();
    ResourceRestlet restlet = new ResourceRestlet(capability, serverSpec,
        serverSpec.getResources().values().iterator().next());
    Response response = new Response(new Request(Method.GET, "http://localhost/test"));

    restlet.sendStepFailed(response,
        io.ikanos.engine.util.OperationStepExecutor.StepFailedException.restored(
            "Step 'read' failed with HTTP 504: The database call timed out"),
        "Call failed");

    assertEquals(Status.SERVER_ERROR_GATEWAY_TIMEOUT, response.getStatus());
    assertNull(response.getRetryAfter(), "No Retry-After the engine could not keep");
  }

  @Test
  public void sendStepFailedShouldAnswerBadGatewayForAnUpstreamHttpError() throws Exception {
    Capability capability = capabilityFromYaml(minimalCapabilityYaml());
    RestServerSpec serverSpec = (RestServerSpec) capability.getServerAdapters().get(0)
        .getSpec();
    ResourceRestlet restlet = new ResourceRestlet(capability, serverSpec,
        serverSpec.getResources().values().iterator().next());
    Response response = new Response(new Request(Method.GET, "http://localhost/test"));

    restlet.sendStepFailed(response,
        io.ikanos.engine.util.OperationStepExecutor.StepFailedException.restored(
            "Step 'get' failed with HTTP 409"),
        "Call failed");

    assertEquals(Status.SERVER_ERROR_BAD_GATEWAY, response.getStatus());
    assertTrue(response.getEntity().getText().startsWith("An upstream call failed"));
  }

  @Test
  public void canBuildMockResponseShouldCheckNestedConstValues() throws Exception {
    Capability capability = capabilityFromYaml(minimalCapabilityYaml());
    RestServerSpec serverSpec = (RestServerSpec) capability.getServerAdapters().get(0)
        .getSpec();
    ResourceRestlet restlet = new ResourceRestlet(capability, serverSpec,
        serverSpec.getResources().values().iterator().next());

    RestServerOperationSpec noOutput = new RestServerOperationSpec();
    assertFalse(restlet.canBuildMockResponse(noOutput));

    RestServerOperationSpec nestedConst = new RestServerOperationSpec();
    OutputParameterSpec root = new OutputParameterSpec();
    root.setName("payload");
    root.setType("object");
    OutputParameterSpec child = new OutputParameterSpec();
    child.setName("status");
    child.setType("string");
    child.setValue("ok");
    root.getProperties().add(child);
    nestedConst.getOutputParameters().add(root);

    assertTrue(restlet.canBuildMockResponse(nestedConst));
  }

  @Test
  public void buildMockValueShouldHandleObjectArrayAndPrimitiveFallback() throws Exception {
    ObjectMapper mapper = IkanosMappers.lenientJson();

    OutputParameterSpec objectParam = new OutputParameterSpec();
    objectParam.setType("object");
    OutputParameterSpec field = new OutputParameterSpec();
    field.setName("status");
    field.setType("string");
    field.setValue("ok");
    objectParam.getProperties().add(field);

    JsonNode objectNode = Resolver.buildMockValue(objectParam, mapper, Map.of());
    assertEquals("ok", objectNode.path("status").asString());

    OutputParameterSpec arrayParam = new OutputParameterSpec();
    arrayParam.setType("array");
    OutputParameterSpec item = new OutputParameterSpec();
    item.setType("string");
    item.setValue("v");
    arrayParam.setItems(item);

    JsonNode arrayNode = Resolver.buildMockValue(arrayParam, mapper, Map.of());
    assertTrue(arrayNode.isArray());
    assertEquals("v", arrayNode.get(0).asString());

    OutputParameterSpec primitiveNoConst = new OutputParameterSpec();
    primitiveNoConst.setType("string");
    JsonNode primitive = Resolver.buildMockValue(primitiveNoConst, mapper, Map.of());
    assertTrue(primitive.isNull());
  }

  @Test
  public void copyTrustedHeadersShouldSkipMissingAndHandleNullTrustedList() throws Exception {
    Capability capability = capabilityFromYaml(minimalCapabilityYaml());
    RestServerSpec serverSpec = (RestServerSpec) capability.getServerAdapters().get(0)
        .getSpec();
    ResourceRestlet restlet = new ResourceRestlet(capability, serverSpec,
        serverSpec.getResources().values().iterator().next());

    Request from = new Request(Method.GET, "http://localhost/source");
    from.getHeaders().add("X-Trace", "abc");
    Request to = new Request(Method.GET, "http://localhost/target");

    restlet.copyTrustedHeaders(from, to, List.of("X-Trace", "X-Missing"));
    assertEquals("abc", to.getHeaders().getFirstValue("X-Trace", true));
    assertNull(to.getHeaders().getFirstValue("X-Missing", true));

    Request toNoop = new Request(Method.GET, "http://localhost/noop");
    restlet.copyTrustedHeaders(from, toNoop, null);
    assertNull(toNoop.getHeaders().getFirstValue("X-Trace", true));
  }

  @Test
  public void isTrustedHeaderShouldBeFalseWhenAuthorizationIsNotListed() {
    assertFalse(ResourceRestlet.isTrustedHeader(List.of("Accept"), "Authorization"),
        "#1010: Authorization must not be forwarded when it is not a trusted header");
  }

  @Test
  public void isTrustedHeaderShouldBeFalseWhenTheTrustedListIsNull() {
    assertFalse(ResourceRestlet.isTrustedHeader(null, "Authorization"),
        "#1010: with no trustedHeaders, Authorization must not be forwarded");
  }

  @Test
  public void isTrustedHeaderShouldBeTrueWhenAuthorizationIsListedInAnyCase() {
    assertTrue(ResourceRestlet.isTrustedHeader(List.of("authorization"), "Authorization"),
        "#1010: header names are case-insensitive");
  }

  @Test
  public void copyTrustedHeadersShouldSetConditionWhenIfNoneMatchIsTrusted() throws Exception {
    Capability capability = capabilityFromYaml(minimalCapabilityYaml());
    RestServerSpec serverSpec = (RestServerSpec) capability.getServerAdapters().get(0)
        .getSpec();
    ResourceRestlet restlet = new ResourceRestlet(capability, serverSpec,
        serverSpec.getResources().values().iterator().next());

    Request from = new Request(Method.GET, "http://localhost/source");
    from.getHeaders().add("If-None-Match", "\"v1\"");
    Request to = new Request(Method.GET, "http://localhost/target");

    restlet.copyTrustedHeaders(from, to, List.of("If-None-Match"));

    assertEquals(List.of(Tag.parse("\"v1\"")),
        to.getConditions().getNoneMatch(),
        "#1001: Restlet 3 only sends If-None-Match from the request conditions, never from a raw "
            + "header");
  }

  @Test
  public void copyTrustedHeadersShouldSetAcceptedMediaTypesWhenAcceptIsTrusted() throws Exception {
    Capability capability = capabilityFromYaml(minimalCapabilityYaml());
    RestServerSpec serverSpec = (RestServerSpec) capability.getServerAdapters().get(0)
        .getSpec();
    ResourceRestlet restlet = new ResourceRestlet(capability, serverSpec,
        serverSpec.getResources().values().iterator().next());

    Request from = new Request(Method.GET, "http://localhost/source");
    from.getHeaders().add("accept", "application/json");
    Request to = new Request(Method.GET, "http://localhost/target");

    restlet.copyTrustedHeaders(from, to, List.of("Accept"));

    assertEquals(MediaType.APPLICATION_JSON,
        to.getClientInfo().getAcceptedMediaTypes().get(0).getMetadata(),
        "#1001: Restlet 3 only sends Accept from the client info, never from a raw header");
  }

  @Test
  public void copyTrustedHeadersShouldJoinEveryOccurrenceWhenHeaderIsRepeated() throws Exception {
    Capability capability = capabilityFromYaml(minimalCapabilityYaml());
    RestServerSpec serverSpec = (RestServerSpec) capability.getServerAdapters().get(0)
        .getSpec();
    ResourceRestlet restlet = new ResourceRestlet(capability, serverSpec,
        serverSpec.getResources().values().iterator().next());

    Request from = new Request(Method.GET, "http://localhost/source");
    from.getHeaders().add("Cache-Control", "no-cache");
    from.getHeaders().add("Cache-Control", "max-age=0");
    Request to = new Request(Method.GET, "http://localhost/target");

    restlet.copyTrustedHeaders(from, to, List.of("Cache-Control"));

    assertEquals(2, to.getCacheDirectives().size(),
        "every Cache-Control line the caller sent must be forwarded, not only the first");
  }

  @Test
  public void copyTrustedHeadersShouldJoinCookieLinesWithSemicolonWhenCookieIsRepeated()
      throws Exception {
    Capability capability = capabilityFromYaml(minimalCapabilityYaml());
    RestServerSpec serverSpec = (RestServerSpec) capability.getServerAdapters().get(0)
        .getSpec();
    ResourceRestlet restlet = new ResourceRestlet(capability, serverSpec,
        serverSpec.getResources().values().iterator().next());

    Request from = new Request(Method.GET, "http://localhost/source");
    from.getHeaders().add("Cookie", "a=1");
    from.getHeaders().add("Cookie", "b=2");
    Request to = new Request(Method.GET, "http://localhost/target");

    restlet.copyTrustedHeaders(from, to, List.of("Cookie"));

    assertEquals(2, to.getCookies().size(), to.getCookies().toString());
  }

  @Test
  public void copyTrustedHeadersShouldForwardEachLineWhenCustomHeaderIsRepeated()
      throws Exception {
    ResourceRestlet restlet = minimalRestlet();
    Request from = new Request(Method.GET, "http://localhost/source");
    from.getHeaders().add("X-Request-Id", "a");
    from.getHeaders().add("X-Request-Id", "b");
    Request to = new Request(Method.GET, "http://localhost/target");

    restlet.copyTrustedHeaders(from, to, List.of("X-Request-Id"));

    assertEquals(List.of("a", "b"),
        List.of(to.getHeaders().getValuesArray("X-Request-Id", true)),
        "a custom header is not known to be a list, so each line is forwarded as sent");
  }

  @Test
  public void copyTrustedHeadersShouldUseFirstValueWhenAuthorizationIsRepeated()
      throws Exception {
    ResourceRestlet restlet = minimalRestlet();
    Request from = new Request(Method.GET, "http://localhost/source");
    from.getHeaders().add("Authorization", "Bearer a");
    from.getHeaders().add("Authorization", "Bearer b");
    Request to = new Request(Method.GET, "http://localhost/target");

    restlet.copyTrustedHeaders(from, to, List.of("Authorization"));

    assertEquals("Bearer a", to.getChallengeResponse().getIdentifier(),
        "Authorization holds one credential: joining lines would forge 'Bearer a, Bearer b'");
  }

  @Test
  public void copyTrustedHeadersShouldUseFirstValueWhenAccessControlRequestMethodIsRepeated()
      throws Exception {
    ResourceRestlet restlet = minimalRestlet();
    Request from = new Request(Method.OPTIONS, "http://localhost/source");
    from.getHeaders().add("Access-Control-Request-Method", "PUT");
    from.getHeaders().add("Access-Control-Request-Method", "DELETE");
    Request to = new Request(Method.OPTIONS, "http://localhost/target");

    restlet.copyTrustedHeaders(from, to, List.of("Access-Control-Request-Method"));

    assertEquals(Method.PUT, to.getAccessControlRequestMethod());
  }

  @Test
  public void copyTrustedHeadersShouldDropRangeWhenListedBeforeAnIfRangeThatCannotBeParsed()
      throws Exception {
    ResourceRestlet restlet = minimalRestlet();
    Request from = new Request(Method.GET, "http://localhost/source");
    from.getHeaders().add("If-Range", "v1");
    from.getHeaders().add("Range", "bytes=0-9");
    Request to = new Request(Method.GET, "http://localhost/target");

    restlet.copyTrustedHeaders(from, to, List.of("Range", "If-Range"));

    assertTrue(to.getRanges().isEmpty(),
        "the declaration order of trustedHeaders must not bring back the Range");
  }

  @Test
  public void adapterRangeInputShouldNotBringBackTheRangeOfARefusedTrustedIfRange()
      throws Exception {
    ResourceRestlet restlet = minimalRestlet();
    Request from = new Request(Method.GET, "http://localhost/source");
    from.getHeaders().add("If-Range", "v1");
    Request to = new Request(Method.GET, "http://localhost/target");
    restlet.copyTrustedHeaders(from, to, List.of("If-Range"));

    io.ikanos.spec.consumes.http.HttpClientSpec spec =
        new io.ikanos.spec.consumes.http.HttpClientSpec("test", "http://localhost", null);
    io.ikanos.spec.InputParameterSpec range = new io.ikanos.spec.InputParameterSpec();
    range.setName("Range");
    range.setIn("header");
    range.setValue("bytes=0-9");
    spec.setInputParameters(Map.of("Range", range));
    // Adapter headers go through the Resolver since #1070
    io.ikanos.engine.util.Resolver.resolveInputParametersToRequest(to,
        spec.getInputParameters(), new java.util.HashMap<>());

    assertTrue(to.getRanges().isEmpty(),
        "an adapter input must not reintroduce a Range whose If-Range was refused");
  }

  @Test
  public void copyTrustedHeadersShouldDropRangeWhenIfRangeCannotBeParsedOnGet()
      throws Exception {
    ResourceRestlet restlet = minimalRestlet();
    Request from = new Request(Method.GET, "http://localhost/source");
    from.getHeaders().add("If-Range", "v1");
    from.getHeaders().add("Range", "bytes=0-9");
    Request to = new Request(Method.GET, "http://localhost/target");

    restlet.copyTrustedHeaders(from, to, List.of("If-Range", "Range"));

    assertTrue(to.getRanges().isEmpty(),
        "without its If-Range, a Range could return part of a changed representation");
  }

  @Test
  public void copyTrustedHeadersShouldSetVerbatimAuthorizationWhenAuthorizationIsTrusted()
      throws Exception {
    Capability capability = capabilityFromYaml(minimalCapabilityYaml());
    RestServerSpec serverSpec = (RestServerSpec) capability.getServerAdapters().get(0)
        .getSpec();
    ResourceRestlet restlet = new ResourceRestlet(capability, serverSpec,
        serverSpec.getResources().values().iterator().next());

    Request from = new Request(Method.GET, "http://localhost/source");
    from.getHeaders().add("Authorization", "Token abc");
    Request to = new Request(Method.GET, "http://localhost/target");

    restlet.copyTrustedHeaders(from, to, List.of("Authorization"));

    assertNotNull(to.getChallengeResponse(),
        "#1001: a trusted Authorization must be copied by copyTrustedHeaders itself");
    assertEquals("Token abc", to.getChallengeResponse().getIdentifier());
  }

  @Test
  public void copyTrustedHeadersShouldRefuseUnquotedIfMatchWhenMethodIsPut() throws Exception {
    Capability capability = capabilityFromYaml(minimalCapabilityYaml());
    RestServerSpec serverSpec = (RestServerSpec) capability.getServerAdapters().get(0)
        .getSpec();
    ResourceRestlet restlet = new ResourceRestlet(capability, serverSpec,
        serverSpec.getResources().values().iterator().next());

    Request from = new Request(Method.PUT, "http://localhost/source");
    from.getHeaders().add("If-Match", "v1");
    Request to = new Request(Method.PUT, "http://localhost/target");

    assertThrows(IllegalArgumentException.class,
        () -> restlet.copyTrustedHeaders(from, to, List.of("If-Match")),
        "a PUT whose If-Match cannot be parsed must not go out as an unconditional write");
  }

  @Test
  public void copyTrustedHeadersShouldSkipUnquotedIfNoneMatchWhenMethodIsGet() throws Exception {
    Capability capability = capabilityFromYaml(minimalCapabilityYaml());
    RestServerSpec serverSpec = (RestServerSpec) capability.getServerAdapters().get(0)
        .getSpec();
    ResourceRestlet restlet = new ResourceRestlet(capability, serverSpec,
        serverSpec.getResources().values().iterator().next());

    Request from = new Request(Method.GET, "http://localhost/source");
    from.getHeaders().add("If-None-Match", "v1");
    Request to = new Request(Method.GET, "http://localhost/target");

    restlet.copyTrustedHeaders(from, to, List.of("If-None-Match"));

    assertTrue(to.getConditions().getNoneMatch().isEmpty(),
        "a safe request goes out without the invalid condition, as RFC 9110 lets a server "
            + "ignore it");
  }

  @Test
  public void handleFromForwardSpecShouldAnswerBadRequestWhenAdapterPreconditionIsInvalid()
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
                        - path: "/proxy/{{path}}"
                          forward:
                            targetNamespace: up
                  consumes:
                    - type: "http"
                      namespace: "up"
                      baseUri: "http://localhost:9/v1"
                      inputParameters:
                        If-Match:
                          in: header
                          value: "\\"ok\\""
                """.formatted(schemaVersion));
    // The load-time check passed; a value that cannot be parsed now reaches Resolver in forward
    // mode, outside copyTrustedHeaders
    ((HttpClientAdapter) capability.getClientAdapters().get(0)).getHttpClientSpec()
        .getInputParameters().get(0).setValue("v1");
    RestServerSpec serverSpec = (RestServerSpec) capability.getServerAdapters().get(0)
        .getSpec();
    ResourceRestlet restlet = new ResourceRestlet(capability, serverSpec,
        serverSpec.getResources().values().iterator().next());
    Request request = new Request(Method.PUT, "http://localhost/proxy/items/1");
    request.getAttributes().put("path", "items/1");
    Response response = new Response(request);

    assertTrue(restlet.handleFromForwardSpec(request, response));

    assertEquals(Status.CLIENT_ERROR_BAD_REQUEST, response.getStatus(),
        "#1001: an invalid precondition on a forwarded write is bad input, not a server error");
  }

  @Test
  public void capabilityShouldRefuseTrustedHeaderTheConnectorSets() {
    String yaml = """
                ikanos: "%s"
                capability:
                  exposes:
                    - type: "rest"
                      address: "localhost"
                      port: 0
                      namespace: "test"
                      resources:
                        - path: "/proxy/{{path}}"
                          forward:
                            targetNamespace: up
                            trustedHeaders:
                              - Host
                  consumes:
                    - type: "http"
                      namespace: "up"
                      baseUri: "http://localhost:9/v1"
                """.formatted(schemaVersion);

    IllegalArgumentException error = assertThrows(
        IllegalArgumentException.class, () -> capabilityFromYaml(yaml),
        "#1001: a trusted header the engine can never send must fail at load time, "
            + "not be dropped on every request");
    assertTrue(error.getMessage().contains("Host"), error.getMessage());
  }

  @Test
  public void sendResponseShouldFallbackToRawEntityAndHandleMappingExceptions() throws Exception {
    Capability capability = capabilityFromYaml(minimalCapabilityYaml());
    RestServerSpec serverSpec = (RestServerSpec) capability.getServerAdapters().get(0)
        .getSpec();
    ResourceRestlet restlet = new ResourceRestlet(capability, serverSpec,
        serverSpec.getResources().values().iterator().next());

    Request clientRequest = new Request(Method.GET, "http://localhost/internal");
    Response clientResponse = new Response(clientRequest);
    clientResponse.setEntity("{\"id\":\"u-1\"}", MediaType.APPLICATION_JSON);
    HttpConsumedResult handlingContext = new HttpConsumedResult(null, clientResponse);

    RestServerOperationSpec rawOperation = new RestServerOperationSpec();
    Response rawResponse = new Response(new Request(Method.GET, "http://localhost/test"));
    restlet.sendResponse(rawOperation, rawResponse, handlingContext);
    assertEquals("{\"id\":\"u-1\"}", rawResponse.getEntity().getText());

    // Unsupported output format triggers mapping exception path.
    RestServerOperationSpec failingOperation = new RestServerOperationSpec();
    OutputParameterSpec output = new OutputParameterSpec();
    output.setType("string");
    output.setIn("body");
    output.setMapping("$.id");
    failingOperation.getOutputParameters().add(output);

    // Set unsupported format on the client operation (where the fix now reads it from)
    io.ikanos.spec.consumes.http.HttpClientOperationSpec failingClientOp =
        new io.ikanos.spec.consumes.http.HttpClientOperationSpec();
    failingClientOp.setOutputRawFormat("INI");

    Request failingClientRequest = new Request(Method.GET, "http://localhost/internal");
    Response failingClientResponse = new Response(failingClientRequest);
    failingClientResponse.setEntity("{\"id\":\"u-1\"}", MediaType.APPLICATION_JSON);
    HttpConsumedResult failingContext =
        new HttpConsumedResult(failingClientOp, failingClientResponse);

    Response errorResponse = new Response(new Request(Method.GET, "http://localhost/test"));
    restlet.sendResponse(failingOperation, errorResponse, failingContext);
    assertEquals(Status.SERVER_ERROR_INTERNAL, errorResponse.getStatus());
    assertTrue(errorResponse.getEntity().getText().contains("Failed to map output parameters"));
  }

  @Test
  public void inOrDefaultShouldFallbackToBody() throws Exception {
    Capability capability = capabilityFromYaml(minimalCapabilityYaml());
    RestServerSpec serverSpec = (RestServerSpec) capability.getServerAdapters().get(0)
        .getSpec();
    ResourceRestlet restlet = new ResourceRestlet(capability, serverSpec,
        serverSpec.getResources().values().iterator().next());

    OutputParameterSpec explicit = new OutputParameterSpec();
    explicit.setIn("header");

    assertEquals("body", restlet.inOrDefault(null));
    assertEquals("body", restlet.inOrDefault(new OutputParameterSpec()));
    assertEquals("header", restlet.inOrDefault(explicit));
  }

  @Test
  public void handleShouldForwardRequestAndPropagateTrustedHeaders() throws Exception {
    int port = findFreePort();
    Component upstream = createHeaderEchoServer(port);
    upstream.start();

    try {
      Capability capability = capabilityFromYaml("""
              ikanos: "%s"
              capability:
                exposes:
                  - type: "rest"
                    address: "localhost"
                    port: 0
                    namespace: "test"
                    resources:
                      - path: "/proxy"
                        operations: []
                consumes:
                  - type: "http"
                    namespace: "upstream"
                    baseUri: "http://localhost:%d"
                    resources:
                      - path: "/echo"
                        name: "echo"
                        operations:
                          - method: "GET"
                            name: "get"
              """.formatted(schemaVersion, port));

      RestServerSpec serverSpec = (RestServerSpec) capability.getServerAdapters().get(0)
          .getSpec();
      serverSpec.getResources().values().iterator().next().getOperations().clear();

      RestServerForwardSpec forward = new RestServerForwardSpec();
      forward.setTargetNamespace("upstream");
      forward.getTrustedHeaders().add("X-Trace");
      serverSpec.getResources().values().iterator().next().setForward(forward);

      ResourceRestlet restlet = new ResourceRestlet(capability, serverSpec,
          serverSpec.getResources().values().iterator().next());

      Request request = new Request(Method.GET, "http://localhost/proxy");
      request.getAttributes().put("path", "echo");
      request.getHeaders().add("X-Trace", "abc-123");
      Response response = new Response(request);

      restlet.handle(request, response);

      assertEquals(Status.SUCCESS_OK, response.getStatus());
      assertEquals("abc-123", response.getEntity().getText());
    } finally {
      upstream.stop();
    }
  }

  private static Component createHeaderEchoServer(int port) throws Exception {
    Component component = new Component();
    component.getServers().add(Protocol.HTTP, port);
    component.getDefaultHost().attach(new Application() {
      @Override
      public Restlet createInboundRoot() {
        Router router = new Router(getContext());
        router.attach("/echo", new Restlet() {
          @Override
          public void handle(Request request, Response response) {
            String trace = request.getHeaders().getFirstValue("X-Trace", true);
            response.setStatus(Status.SUCCESS_OK);
            response.setEntity(trace != null ? trace : "", MediaType.TEXT_PLAIN);
          }
        });
        return router;
      }
    });
    return component;
  }

  private static int findFreePort() throws Exception {
    try (ServerSocket socket = new ServerSocket(0)) {
      return socket.getLocalPort();
    }
  }

  @Test
  public void buildMockValueShouldResolveMustacheTemplatesInValue() throws Exception {
    ObjectMapper mapper = IkanosMappers.lenientJson();

    OutputParameterSpec param = new OutputParameterSpec();
    param.setName("greeting");
    param.setType("string");
    param.setValue("Hello, {{name}}!");

    Map<String, Object> inputParameters = Map.of("name", "Alice");
    JsonNode node = Resolver.buildMockValue(param, mapper, inputParameters);
    assertEquals("Hello, Alice!", node.asString());
  }

  private static ResourceRestlet minimalRestlet() throws Exception {
    Capability capability = capabilityFromYaml(minimalCapabilityYaml());
    RestServerSpec serverSpec = (RestServerSpec) capability.getServerAdapters().get(0)
        .getSpec();
    return new ResourceRestlet(capability, serverSpec,
        serverSpec.getResources().values().iterator().next());
  }

  private static Capability capabilityFromYaml(String yaml) throws Exception {
    ObjectMapper mapper = IkanosMappers.lenientYaml();
    IkanosSpec spec = mapper.readValue(yaml, IkanosSpec.class);
    return new Capability(spec);
  }

  private static String minimalCapabilityYaml() {
    return """
                ikanos: "%s"
                capability:
                  exposes:
                    - type: "rest"
                      address: "localhost"
                      port: 0
                      namespace: "test"
                      resources:
                        - path: "/test"
                          operations:
                            - method: "GET"
                              name: "test"
                  consumes: []
                """.formatted(schemaVersion);
  }

  @Test
  public void mapOutputParametersShouldHonorClientOperationOutputRawFormat() throws Exception {
    Capability capability = capabilityFromYaml(minimalCapabilityYaml());
    RestServerSpec serverSpec = (RestServerSpec) capability.getServerAdapters().get(0)
        .getSpec();
    ResourceRestlet restlet = new ResourceRestlet(capability, serverSpec,
        serverSpec.getResources().values().iterator().next());

    // Server operation does NOT declare outputRawFormat (it lives on the consumed side)
    RestServerOperationSpec operation = new RestServerOperationSpec();
    OutputParameterSpec mappedBody = new OutputParameterSpec();
    mappedBody.setType("array");
    mappedBody.setIn("body");
    mappedBody.setMapping("$.user");

    OutputParameterSpec itemSpec = new OutputParameterSpec();
    itemSpec.setType("object");
    OutputParameterSpec idProp = new OutputParameterSpec();
    idProp.setName("id");
    idProp.setType("string");
    idProp.setMapping("$.id");
    itemSpec.getProperties().add(idProp);
    OutputParameterSpec nameProp = new OutputParameterSpec();
    nameProp.setName("name");
    nameProp.setType("string");
    nameProp.setMapping("$.name");
    itemSpec.getProperties().add(nameProp);
    mappedBody.setItems(itemSpec);
    operation.getOutputParameters().add(mappedBody);

    // Client operation declares outputRawFormat: xml
    io.ikanos.spec.consumes.http.HttpClientOperationSpec clientOp =
        new io.ikanos.spec.consumes.http.HttpClientOperationSpec();
    clientOp.setOutputRawFormat("xml");

    String xml = "<root><user><id>1</id><name>Alice</name></user>"
        + "<user><id>2</id><name>Bob</name></user></root>";

    Request clientRequest = new Request(Method.GET, "http://localhost/internal");
    Response clientResponse = new Response(clientRequest);
    clientResponse.setEntity(xml, MediaType.APPLICATION_XML);
    HttpConsumedResult handlingContext = new HttpConsumedResult(clientOp, clientResponse);

    String mapped = restlet.mapOutputParameters(operation, handlingContext);

    // Without the fix, this throws JsonParseException because the XML is parsed as JSON
    assertNotNull(mapped, "XML response should be mapped successfully");
    JsonNode payload = JSON.readTree(mapped);
    assertTrue(payload.isArray(), "Result should be an array");
    assertEquals(2, payload.size());
    assertEquals("1", payload.get(0).path("id").asString());
    assertEquals("Alice", payload.get(0).path("name").asString());
    assertEquals("2", payload.get(1).path("id").asString());
    assertEquals("Bob", payload.get(1).path("name").asString());
  }

  private static final String SENSITIVE_DETAIL = "jdbc:postgresql://internal-db:5432/orders";
  private static final Pattern UUID_PATTERN = Pattern
      .compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

  @Test
  public void sendErrorShouldNotIncludeExceptionDetailInBody() throws Exception {
    ResourceRestlet restlet = newRestlet();
    Response response = new Response(new Request(Method.GET, "http://localhost/preview"));

    restlet.sendError(response, Status.SERVER_ERROR_INTERNAL, "Something failed", "Context",
        new IllegalStateException(SENSITIVE_DETAIL, new java.io.IOException("root cause")));

    String body = response.getEntity().getText();
    assertFalse(body.contains(SENSITIVE_DETAIL), body);
    assertFalse(body.contains("IllegalStateException"), body);
    assertFalse(body.contains("java.lang"), body);
    assertFalse(body.contains("root cause"), body);
    assertFalse(body.contains("\tat "), body);
  }

  @Test
  public void sendErrorShouldSetStatusAndPublicMessage() throws Exception {
    ResourceRestlet restlet = newRestlet();
    Response response = new Response(new Request(Method.GET, "http://localhost/preview"));

    restlet.sendError(response, Status.CLIENT_ERROR_BAD_REQUEST, "Invalid request", "Context",
        new IllegalArgumentException(SENSITIVE_DETAIL));

    assertEquals(Status.CLIENT_ERROR_BAD_REQUEST, response.getStatus());
    assertEquals(MediaType.TEXT_PLAIN, response.getEntity().getMediaType());
    assertTrue(response.getEntity().getText().startsWith("Invalid request"));
  }

  @Test
  public void sendErrorShouldLogFullDetailUnderTheCorrelationIdReturnedToTheCaller()
      throws Exception {
    ResourceRestlet restlet = newRestlet();
    Response response = new Response(new Request(Method.GET, "http://localhost/preview"));
    LogCapture logs = new LogCapture();

    try {
      restlet.sendError(response, Status.SERVER_ERROR_INTERNAL, "Something failed", "Context",
          new IllegalStateException(SENSITIVE_DETAIL));

      var matcher = UUID_PATTERN.matcher(response.getEntity().getText());
      assertTrue(matcher.find(), "expected a correlation id in the body");
      String correlationId = matcher.group();

      assertTrue(logs.messages().stream()
          .anyMatch(m -> m.contains(correlationId) && m.contains(SENSITIVE_DETAIL)),
          "expected a log entry with both the id and the detail");
      assertTrue(logs.events().stream().anyMatch(e -> e.getThrowableProxy() != null),
          "expected the stack trace to be logged");
    } finally {
      logs.close();
    }
  }

  private ResourceRestlet newRestlet() throws Exception {
    Capability capability = capabilityFromYaml(minimalCapabilityYaml());
    RestServerSpec serverSpec = (RestServerSpec) capability.getServerAdapters().get(0).getSpec();
    return new ResourceRestlet(capability, serverSpec,
        serverSpec.getResources().values().iterator().next());
  }

  private static OutputParameterSpec stringOutput(String name, String value) {
    OutputParameterSpec spec = new OutputParameterSpec();
    spec.setName(name);
    spec.setType("string");
    spec.setValue(value);
    return spec;
  }

  @Test
  void aRoundShouldKeepTheTextualBodiesMcpResourcesReadAsText() {
    for (String type : new String[] {"application/yaml", "application/x-yaml",
        "application/vnd.shipyard+yaml", "application/json", "application/problem+json",
        "application/xml", "text/csv"}) {
      assertTrue(ResourceRestlet.isText(MediaType.valueOf(type)), type);
    }
    for (String type : new String[] {"image/png", "application/octet-stream",
        "application/pdf"}) {
      assertFalse(ResourceRestlet.isText(MediaType.valueOf(type)), type);
    }
  }

  // #954: a forwarded body takes the caller's Content-Length when Restlet left its size unknown,
  // so that it is not sent chunked to S3 or MinIO, which refuse an unsized body.

  private static Request inbound(Representation entity, String contentLength) {
    Request request = new Request(Method.PUT, "http://localhost/files/a.csv");
    request.setEntity(entity);
    if (contentLength != null) {
      request.getHeaders().add("Content-Length", contentLength);
    }
    return request;
  }

  private static Representation unsized() {
    return new InputRepresentation(new java.io.ByteArrayInputStream(new byte[5]));
  }

  @Test
  public void sizedShouldTakeTheSizeFromTheContentLengthWhenUnknown() {
    assertEquals(5, ResourceRestlet.sized(inbound(unsized(), "5")).getSize());
  }

  @Test
  public void sizedShouldKeepAnAlreadyKnownSize() {
    assertEquals(3,
        ResourceRestlet.sized(inbound(new StringRepresentation("abc"), "10")).getSize());
  }

  @Test
  public void sizedShouldLeaveTheSizeUnknownWithoutAContentLength() {
    assertEquals(Representation.UNKNOWN_SIZE,
        ResourceRestlet.sized(inbound(unsized(), null)).getSize());
  }

  @Test
  public void sizedShouldLeaveTheSizeUnknownWhenTheContentLengthIsMalformed() {
    assertEquals(Representation.UNKNOWN_SIZE,
        ResourceRestlet.sized(inbound(unsized(), "five")).getSize());
  }

  @Test
  public void sizedShouldLeaveTheSizeUnknownWhenTheContentLengthIsNegative() {
    assertEquals(Representation.UNKNOWN_SIZE,
        ResourceRestlet.sized(inbound(unsized(), "-1")).getSize());
  }

  @Test
  public void sizedShouldReturnNoEntityWhenTheRequestHasNone() {
    assertNull(ResourceRestlet.sized(inbound(null, "5")));
  }
}
