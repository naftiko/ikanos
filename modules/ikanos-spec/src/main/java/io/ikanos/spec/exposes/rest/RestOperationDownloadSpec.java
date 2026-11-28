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
package io.ikanos.spec.exposes.rest;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * REST Operation Download Specification Element (experimental).
 *
 * <p>Declares that an operation's mapped output describes a file the consumed API already
 * serves, such as a presigned storage URL. {@code url} names the top-level property of the mapped
 * JSON output that carries the file's absolute {@code https} URL. The operation then answers
 * {@code 303 See Other} with that URL in {@code Location}, instead of the mapped output.</p>
 */
public class RestOperationDownloadSpec {

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private volatile String url;

    public RestOperationDownloadSpec() {}

    /** @return the output property that carries the absolute https URL of the file */
    public String getUrl() {
        return url;
    }

    public void setUrl(String url) {
        this.url = url;
    }
}
