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
package io.ikanos.spec.consumes.http;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import tools.jackson.databind.annotation.JsonDeserialize;

import io.ikanos.spec.InputParameterMapDeserializer;
import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.OperationSpec;

/**
 * HTTP Operation Specification Element.
 *
 * <h2>Thread safety</h2>
 * The {@code body} field is held in an {@link AtomicReference}. This satisfies SonarQube rule
 * {@code java:S3077}.
 *
 * <h2>Query parameter names</h2>
 * {@code queryParameters} names are expanded into {@code in: query} input parameters (see
 * {@link QueryParameterNames}), whichever of {@code inputParameters} and {@code queryParameters}
 * is set first, so {@link #getInputParameters()} returns both forms. Serialization writes both
 * as declared, not the expanded entries, so a copy read back from it (an import deep-copies its
 * entry through YAML) keeps the names that the load-time check reports.
 */
public class HttpClientOperationSpec extends OperationSpec {

    /**
     * Request body definition. Accepts either:
     * <ul>
     *   <li>a plain {@link String} — treated as a raw Mustache template sent as
     *       {@code application/json} (legacy form)</li>
     *   <li>a {@link java.util.Map} with {@code type} and {@code data} fields — the structured
     *       {@code RequestBody} object defined in the Ikanos specification</li>
     * </ul>
     */
    private final AtomicReference<Object> body = new AtomicReference<>();

    /**
     * Contract-level response media type. Independent of {@code outputRawFormat}: it applies
     * equally to parsed responses (JSON, XML, YAML, TOML, INI) and to binary responses. It
     * overrides the upstream {@code Content-Type} for advertised media types but never changes how
     * the entity is parsed. See {@code blueprints/capability-binary-content.md} §4.3.1 / §4.3.2.
     */
    private final AtomicReference<String> outputMediaType = new AtomicReference<>();

    /**
     * Per-operation override of the adapter-level {@code maxBinarySize}. Accepts sized strings such
     * as {@code "512KiB"}, {@code "10MiB"}, {@code "1GiB"} (pattern
     * {@code ^\d+(\.\d+)?(B|KiB|MiB|GiB)?$}). See {@code blueprints/capability-binary-content.md}
     * §4.7 / §5.1.
     */
    private final AtomicReference<String> maxBinarySize = new AtomicReference<>();

    /**
     * Whether the operation may be sent again after a restart cut it off, or {@code null} to
     * decide by its method (RFC 9110: GET, HEAD, OPTIONS, PUT and DELETE are idempotent).
     */
    private final AtomicReference<Boolean> idempotent = new AtomicReference<>();

    /** The {@code inputParameters} as declared, before the query parameter names are added. */
    private final AtomicReference<Map<String, InputParameterSpec>> declaredInputParameters =
            new AtomicReference<>(Map.of());

    private final List<String> queryParameters = new CopyOnWriteArrayList<>();

    /**
     * The typed inputs of an operation expanded from a {@code type: oas} adapter (#1417), whose
     * defaults the engine applies and whose required inputs it checks before it sends the
     * request. Empty for a {@code type: http} operation. Never serialized: they come from the
     * contract, not from the document.
     */
    @JsonIgnore
    private final List<InputParameterSpec> contractInputs = new CopyOnWriteArrayList<>();

    public HttpClientOperationSpec() {
        this(null, null, null, null, null, null, null);
    }

    public HttpClientOperationSpec(HttpClientResourceSpec parentResource, String method, String name, String title) {
        this(parentResource, method, name, title, null, null, null);
    }

    public HttpClientOperationSpec(HttpClientResourceSpec parentResource, String method, String name, String title, String description, Object body, String outputRawFormat) {
        this(parentResource, method, name, title, description, body, outputRawFormat, null);
    }

    public HttpClientOperationSpec(HttpClientResourceSpec parentResource, String method, String name, String title, String description, Object body, String outputRawFormat, String outputSchema) {
        super(parentResource, method, name, title, description, outputRawFormat, outputSchema);
        this.body.set(body);
    }

    public Object getBody() {
        return body.get();
    }

    public void setBody(Object body) {
        this.body.set(body);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getOutputMediaType() {
        return outputMediaType.get();
    }

    public void setOutputMediaType(String outputMediaType) {
        this.outputMediaType.set(outputMediaType);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getMaxBinarySize() {
        return maxBinarySize.get();
    }

    public void setMaxBinarySize(String maxBinarySize) {
        this.maxBinarySize.set(maxBinarySize);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Boolean getIdempotent() {
        return idempotent.get();
    }

    public void setIdempotent(Boolean idempotent) {
        this.idempotent.set(idempotent);
    }

    /**
     * Whether a call to this operation may be sent twice: its {@code idempotent} when declared,
     * else by its method, per RFC 9110 (GET, HEAD, OPTIONS, PUT, DELETE). The schema requires a
     * method; one left unset is taken as GET, defensively.
     */
    public boolean effectiveIdempotent() {
        Boolean declared = idempotent.get();
        if (declared != null) {
            return declared;
        }
        String method = getMethod();
        return method == null || method.isBlank() || isIdempotentMethod(method);
    }

    /** Whether RFC 9110 makes {@code method} idempotent: GET, HEAD, OPTIONS, PUT, DELETE. */
    public static boolean isIdempotentMethod(String method) {
        return method != null && switch (method.trim().toUpperCase(java.util.Locale.ROOT)) {
            case "GET", "HEAD", "OPTIONS", "PUT", "DELETE" -> true;
            default -> false;
        };
    }

    /**
     * The declared {@code inputParameters} followed by one {@code in: query} parameter per
     * {@code queryParameters} name. Not serialized: see {@link #serializedInputParameters()}.
     */
    @Override
    @JsonIgnore
    public List<InputParameterSpec> getInputParameters() {
        return super.getInputParameters();
    }

    /** The {@code inputParameters} as declared, without the query parameter names. */
    @JsonProperty("inputParameters")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private List<InputParameterSpec> serializedInputParameters() {
        return List.copyOf(declaredInputParameters.get().values());
    }

    @Override
    @JsonProperty("inputParameters")
    @JsonDeserialize(using = InputParameterMapDeserializer.class)
    public void setInputParameters(Map<String, InputParameterSpec> params) {
        declaredInputParameters.set(new LinkedHashMap<>(params != null ? params : Map.of()));
        super.setInputParameters(
                QueryParameterNames.expand(declaredInputParameters.get(), queryParameters));
    }

    /** The {@code queryParameters} list, as declared (#987). */
    @JsonProperty("queryParameters")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public List<String> getQueryParameters() {
        return List.copyOf(queryParameters);
    }

    public void setQueryParameters(List<String> names) {
        queryParameters.clear();
        if (names != null) {
            names.stream().filter(java.util.Objects::nonNull).forEach(queryParameters::add);
        }
        super.setInputParameters(
                QueryParameterNames.expand(declaredInputParameters.get(), queryParameters));
    }

    /** @return the typed inputs of an operation expanded from a {@code type: oas} adapter */
    @JsonIgnore
    public List<InputParameterSpec> getContractInputs() {
        return List.copyOf(contractInputs);
    }

    @JsonIgnore
    public void setContractInputs(List<InputParameterSpec> inputs) {
        contractInputs.clear();
        if (inputs != null) {
            contractInputs.addAll(inputs);
        }
    }

    /**
     * @param where the operation, for the messages
     * @return one message per {@code queryParameters} name also declared in this operation's
     *         {@code inputParameters} or listed twice
     */
    public List<String> queryParameterErrors(String where) {
        return QueryParameterNames.errors(declaredInputParameters.get(), queryParameters, where);
    }

}
