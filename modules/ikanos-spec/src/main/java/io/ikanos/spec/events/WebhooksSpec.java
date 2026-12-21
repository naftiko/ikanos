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
package io.ikanos.spec.events;

import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * The inbound webhook endpoint of a consumed adapter ({@code consumes[].webhooks}): the port and
 * path the upstream sends to, how each delivery is verified, and how the endpoint is registered
 * upstream. Its {@code publicUrl} and {@code verification.secrets} render from the bindings
 * alone.
 *
 * <p>Declared and validated only: the engine refuses to load a capability that uses one until
 * it runs MCP Events.</p>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class WebhooksSpec {

    private volatile Integer port;
    private volatile String path;
    private volatile String publicUrl;
    private volatile Verification verification;
    private volatile Registration register;
    private volatile Call unregister;

    public Integer getPort() { return port; }
    public void setPort(Integer port) { this.port = port; }

    public String getPath() { return path; }
    public void setPath(String path) { this.path = path; }

    public String getPublicUrl() { return publicUrl; }
    public void setPublicUrl(String publicUrl) { this.publicUrl = publicUrl; }

    public Verification getVerification() { return verification; }
    public void setVerification(Verification verification) { this.verification = verification; }

    public Registration getRegister() { return register; }
    public void setRegister(Registration register) { this.register = register; }

    public Call getUnregister() { return unregister; }
    public void setUnregister(Call unregister) { this.unregister = unregister; }

    /** How a delivery is verified: a signature with one of the secrets, and a signed time. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class Verification {

        /** The preset used when {@code preset} is absent. */
        public static final String DEFAULT_PRESET = "standard-webhooks";
        /** The tolerance used when {@code toleranceMs} is absent: 5 minutes. */
        public static final long DEFAULT_TOLERANCE_MS = 300_000L;

        private volatile String preset;
        private volatile String header;
        private volatile String algorithm;
        private volatile String signedContent;
        private volatile String timestamp;
        private volatile Long toleranceMs;
        private volatile List<String> secrets;

        public String getPreset() { return preset; }
        public void setPreset(String preset) { this.preset = preset; }

        public String getHeader() { return header; }
        public void setHeader(String header) { this.header = header; }

        public String getAlgorithm() { return algorithm; }
        public void setAlgorithm(String algorithm) { this.algorithm = algorithm; }

        /** @return the CEL expression that gives the signed text ({@code custom}) */
        public String getSignedContent() { return signedContent; }
        public void setSignedContent(String signedContent) { this.signedContent = signedContent; }

        /** @return the CEL expression that gives the signed time in seconds ({@code custom}) */
        public String getTimestamp() { return timestamp; }
        public void setTimestamp(String timestamp) { this.timestamp = timestamp; }

        public Long getToleranceMs() { return toleranceMs; }
        public void setToleranceMs(Long toleranceMs) { this.toleranceMs = toleranceMs; }

        /** @return the secrets a signature may be made with; empty when none */
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        public List<String> getSecrets() { return secrets != null ? secrets : List.of(); }
        public void setSecrets(List<String> secrets) {
            this.secrets = secrets != null ? List.copyOf(secrets) : null;
        }
    }

    /** A call to an operation of a consumed adapter, made to manage the endpoint. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class Call {

        private volatile String call;
        private volatile Map<String, Object> with;

        /** @return the operation, as {@code namespace.operation} */
        public String getCall() { return call; }
        public void setCall(String call) { this.call = call; }

        public Map<String, Object> getWith() { return with; }
        public void setWith(Map<String, Object> with) {
            this.with = with != null ? Map.copyOf(with) : null;
        }
    }

    /** Registers the endpoint upstream, unless {@code exists} finds it registered. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class Registration extends Call {

        private volatile Exists exists;

        public Exists getExists() { return exists; }
        public void setExists(Exists exists) { this.exists = exists; }
    }

    /** Lists the registrations ({@code call}) and finds the endpoint among them ({@code match}). */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class Exists extends Call {

        private volatile String match;

        /** @return the guard over {@code result} and {@code publicUrl} */
        public String getMatch() { return match; }
        public void setMatch(String match) { this.match = match; }
    }
}
