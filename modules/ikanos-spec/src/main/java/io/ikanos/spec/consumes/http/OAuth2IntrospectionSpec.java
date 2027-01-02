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

import java.util.concurrent.atomic.AtomicReference;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * The {@code introspection} block of an exposed {@code oauth2} authentication, used with
 * {@code tokenValidation: introspection} (RFC 7662): the credentials the engine authenticates
 * with at the authorization server's introspection endpoint, an optional override of that
 * endpoint, and how long an active answer is cached.
 *
 * <h2>Thread safety</h2>
 * Each field is held in an {@link AtomicReference} (SonarQube rule {@code java:S3077}).
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class OAuth2IntrospectionSpec {

    /** The cache TTL when {@code cacheTtl} is not declared. */
    public static final String DEFAULT_CACHE_TTL = "PT1M";

    private final AtomicReference<String> clientId = new AtomicReference<>();
    private final AtomicReference<String> clientSecret = new AtomicReference<>();
    private final AtomicReference<String> endpoint = new AtomicReference<>();
    private final AtomicReference<String> cacheTtl = new AtomicReference<>();

    public String getClientId() {
        return clientId.get();
    }

    public void setClientId(String clientId) {
        this.clientId.set(clientId);
    }

    /** The client secret, a {@code binds} reference such as {@code {{IDP_CLIENT_SECRET}}}. */
    public String getClientSecret() {
        return clientSecret.get();
    }

    public void setClientSecret(String clientSecret) {
        this.clientSecret.set(clientSecret);
    }

    /**
     * The introspection endpoint, or {@code null} to use the {@code introspection_endpoint} of the
     * authorization server metadata (RFC 8414).
     */
    public String getEndpoint() {
        return endpoint.get();
    }

    public void setEndpoint(String endpoint) {
        this.endpoint.set(endpoint);
    }

    /** How long an active answer is cached, an ISO 8601 duration, or {@code null}. */
    public String getCacheTtl() {
        return cacheTtl.get();
    }

    public void setCacheTtl(String cacheTtl) {
        this.cacheTtl.set(cacheTtl);
    }

    /** The declared {@code cacheTtl}, or {@value #DEFAULT_CACHE_TTL}. */
    public String cacheTtlOrDefault() {
        String declared = cacheTtl.get();
        return declared != null ? declared : DEFAULT_CACHE_TTL;
    }

}
