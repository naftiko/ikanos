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
 * How the token of a caller is exchanged for one of the consumed API, with
 * {@code propagation: exchange} (#1631): the {@code tokenExchange} block of a
 * {@link ConsumedOAuth2AuthenticationSpec}, which holds the client and the token endpoint.
 *
 * <h2>Thread safety</h2>
 * Each field is held in an {@link AtomicReference}, as in the other specs.
 */
public class ConsumedTokenExchangeSpec {

    /** {@code protocol: rfc8693}, the default: OAuth 2.0 Token Exchange. */
    public static final String RFC_8693 = "rfc8693";

    /** {@code protocol: entraOnBehalfOf}: the on-behalf-of flow of Microsoft Entra ID. */
    public static final String ENTRA_ON_BEHALF_OF = "entraOnBehalfOf";

    /** {@code requestedTokenType: accessToken}, the default. */
    public static final String ACCESS_TOKEN = "accessToken";

    /** {@code requestedTokenType: jwt}. */
    public static final String JWT = "jwt";

    private final AtomicReference<String> protocol = new AtomicReference<>();
    private final AtomicReference<String> audience = new AtomicReference<>();
    private final AtomicReference<String> resource = new AtomicReference<>();
    private final AtomicReference<String> requestedTokenType = new AtomicReference<>();

    /** @return the protocol as declared, or {@code null}; see {@link #effectiveProtocol()} */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getProtocol() {
        return protocol.get();
    }

    public void setProtocol(String protocol) {
        this.protocol.set(protocol);
    }

    /** @return the protocol that applies, {@link #RFC_8693} by default */
    public String effectiveProtocol() {
        String declared = protocol.get();
        return declared != null ? declared : RFC_8693;
    }

    /** @return the logical name of the API, sent as {@code audience}, or {@code null} */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getAudience() {
        return audience.get();
    }

    public void setAudience(String audience) {
        this.audience.set(audience);
    }

    /** @return the URI of the API, sent as {@code resource}, or {@code null} */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getResource() {
        return resource.get();
    }

    public void setResource(String resource) {
        this.resource.set(resource);
    }

    /** @return the kind of token asked for, as declared, or {@code null} for an access token */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getRequestedTokenType() {
        return requestedTokenType.get();
    }

    public void setRequestedTokenType(String requestedTokenType) {
        this.requestedTokenType.set(requestedTokenType);
    }
}
