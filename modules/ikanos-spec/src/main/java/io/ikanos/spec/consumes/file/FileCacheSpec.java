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
package io.ikanos.spec.consumes.file;

import java.util.concurrent.atomic.AtomicReference;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * When a {@code type: file} entry reads a file again instead of answering from its cache of parsed
 * content (#74).
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class FileCacheSpec {

    /** Re-read when the file's modified time or size changed, checked on each call (default). */
    public static final String ON_CHANGE = "onChange";

    /** Re-read once the cached content is older than {@code ttl}. */
    public static final String TTL = "ttl";

    /** Read once, when the capability loads (or on the first call of a file it did not know). */
    public static final String ON_LOAD = "onLoad";

    /** Read on every call: nothing is cached. */
    public static final String NEVER = "never";

    private final AtomicReference<String> refresh = new AtomicReference<>();
    private final AtomicReference<String> ttl = new AtomicReference<>();

    /** @return the refresh policy, or {@code null} for {@link #ON_CHANGE} */
    public String getRefresh() {
        return refresh.get();
    }

    public void setRefresh(String refresh) {
        this.refresh.set(refresh);
    }

    /** @return the ISO 8601 duration of a {@code ttl} policy, such as {@code PT5M} */
    public String getTtl() {
        return ttl.get();
    }

    public void setTtl(String ttl) {
        this.ttl.set(ttl);
    }
}
