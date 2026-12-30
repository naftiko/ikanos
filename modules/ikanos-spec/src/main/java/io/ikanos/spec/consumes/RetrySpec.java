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
package io.ikanos.spec.consumes;

import com.fasterxml.jackson.annotation.JsonInclude;

/** The {@code resiliency.retry} of a consumed adapter: how many times a call may be sent. */
public class RetrySpec {

    /** The bounds of {@code maxAttempts}, as the schema has them. */
    public static final int MIN_ATTEMPTS = 2;
    public static final int MAX_ATTEMPTS = 5;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private volatile Integer maxAttempts;

    /** @return how many times a call may be sent, the first one included; required */
    public Integer getMaxAttempts() {
        return maxAttempts;
    }

    public void setMaxAttempts(Integer maxAttempts) {
        this.maxAttempts = maxAttempts;
    }
}
