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

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * Files Specification Element (experimental), common to the exposed adapters that opt into
 * files: the MCP adapter ({@code McpFilesSpec}, which adds its own settings) and the REST adapter
 * (this class as it is). {@code allowedOrigins} restricts where the URLs the adapter hands out
 * with no credential may point: the {@code credentials: omit} targets of MCP, the
 * {@code Location} of a REST {@code download} redirect.
 */
public class FilesSpec {

    /** The origins that such URLs may point to; empty for any. */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private final List<String> allowedOrigins = new CopyOnWriteArrayList<>();

    public FilesSpec() {}

    /**
     * @return the origins that the URLs the adapter hands out may point to, as written; empty
     *         when the block does not restrict them
     */
    public List<String> getAllowedOrigins() {
        return allowedOrigins;
    }

    public void setAllowedOrigins(List<String> allowedOrigins) {
        this.allowedOrigins.clear();
        if (allowedOrigins != null) {
            this.allowedOrigins.addAll(allowedOrigins);
        }
    }
}
