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
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.ikanos.spec.OperationSpec;
import io.ikanos.spec.consumes.DelimitedSpec;

/**
 * One operation on a file or a directory of a {@code type: file} entry (#74), called as
 * {@code <namespace>.<operation>} like a consumed HTTP operation.
 *
 * <p>Its {@code action} replaces the HTTP method: {@code read} one file, {@code list} a directory,
 * {@code write} (create or replace) or {@code append} to a file. The output fields are those of a
 * consumed HTTP operation, reused unchanged: {@code outputRawFormat} (optional here: the extension
 * decides when it is absent), {@code outputSchema}, {@code outputMediaType}, {@code maxBinarySize}
 * and {@code outputParameters}, plus the shared {@code delimited} and {@code charset}. A write
 * takes a {@code body}, in the HTTP request body forms {@code json}, {@code text}, {@code binary}
 * or a raw string. The inherited {@code method} is unused.</p>
 */
public class FileOperationSpec extends OperationSpec {

    /** Read one file. */
    public static final String READ = "read";

    /** List the files of a directory. */
    public static final String LIST = "list";

    /** Create or replace a file. */
    public static final String WRITE = "write";

    /** Add to the end of a file, creating it when absent. */
    public static final String APPEND = "append";

    private final AtomicReference<String> action = new AtomicReference<>();
    private final AtomicReference<String> glob = new AtomicReference<>();
    private final AtomicReference<String> maxSize = new AtomicReference<>();
    private final AtomicReference<String> outputMediaType = new AtomicReference<>();
    private final AtomicReference<String> maxBinarySize = new AtomicReference<>();
    private final AtomicReference<DelimitedSpec> delimited = new AtomicReference<>();
    private final AtomicReference<String> charset = new AtomicReference<>();
    private final AtomicReference<Object> body = new AtomicReference<>();

    public FileOperationSpec() {
        super();
    }

    /** @return {@code read} (when absent), {@code list}, {@code write} or {@code append} */
    public String getAction() {
        return action.get();
    }

    public void setAction(String action) {
        this.action.set(action);
    }

    /** @return the declared action, {@link #READ} when absent */
    @JsonIgnore
    public String effectiveAction() {
        String declared = action.get();
        return declared == null || declared.isBlank() ? READ : declared;
    }

    /** @return whether the action creates or changes a file */
    @JsonIgnore
    public boolean isWrite() {
        String declared = effectiveAction();
        return WRITE.equals(declared) || APPEND.equals(declared);
    }

    /** @return the file name pattern of a {@code list}, or {@code null} for every file */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getGlob() {
        return glob.get();
    }

    public void setGlob(String glob) {
        this.glob.set(glob);
    }

    /** @return the size cap of this operation, or {@code null} for the adapter's */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getMaxSize() {
        return maxSize.get();
    }

    public void setMaxSize(String maxSize) {
        this.maxSize.set(maxSize);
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

    /** @return the dialect of a delimited file, or {@code null} for the format's own */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public DelimitedSpec getDelimited() {
        return delimited.get();
    }

    public void setDelimited(DelimitedSpec delimited) {
        this.delimited.set(delimited);
    }

    /** @return the character set of a text file, or {@code null} for UTF-8 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getCharset() {
        return charset.get();
    }

    public void setCharset(String charset) {
        this.charset.set(charset);
    }

    /**
     * @return the content a {@code write} or {@code append} puts in the file: a request body
     *         object ({@code type} and {@code data}) or a raw string; {@code null} otherwise
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Object getBody() {
        return body.get();
    }

    public void setBody(Object body) {
        this.body.set(body);
    }
}
