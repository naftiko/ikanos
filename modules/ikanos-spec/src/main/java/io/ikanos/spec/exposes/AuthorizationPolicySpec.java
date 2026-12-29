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
package io.ikanos.spec.exposes;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * Authorization Policy Specification Element ({@code authorization.policy}, #1068).
 *
 * <p>A decision that reads the request, not only the token: once the scopes and claims of its
 * {@code authorization} block pass, the engine calls a consumed operation ({@code call}) with
 * {@code with} built from the request inputs and the caller's claims ({@code {{auth.claims.*}}}),
 * and lets the call through only when {@code allow} holds on the answer. Anything else, a failed
 * call included, refuses it with a plain {@code 403}.</p>
 */
public class AuthorizationPolicySpec {

    private volatile String call;
    private volatile Map<String, Object> with;
    private volatile String allow;
    private volatile Integer timeoutMs;

    public AuthorizationPolicySpec() {}

    public AuthorizationPolicySpec(String call, Map<String, Object> with, String allow) {
        setCall(call);
        setWith(with);
        setAllow(allow);
    }

    /** @return the consumed operation that decides, {@code namespace.operation} */
    public String getCall() {
        return call;
    }

    public void setCall(String call) {
        this.call = call;
    }

    /**
     * @return the parameters of the decision call, Mustache templates over the request inputs and
     *         {@code auth.claims}, or {@code null} when none
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Map<String, Object> getWith() {
        return with;
    }

    public void setWith(Map<String, Object> with) {
        this.with = with != null ? Collections.unmodifiableMap(new LinkedHashMap<>(with)) : null;
    }

    /** @return the rule the decision's answer must meet, such as {@code $.allowed == true} */
    public String getAllow() {
        return allow;
    }

    public void setAllow(String allow) {
        this.allow = allow;
    }

    /**
     * @return how long the decision may take, in milliseconds, after which the call is refused,
     *         or {@code null} for the engine default
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Integer getTimeoutMs() {
        return timeoutMs;
    }

    public void setTimeoutMs(Integer timeoutMs) {
        this.timeoutMs = timeoutMs;
    }
}
