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
package io.ikanos.engine.consumes.file;

import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import io.ikanos.engine.consumes.ConsumedInvocation;
import io.ikanos.engine.consumes.ConsumedOperationView;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.engine.consumes.Outcome;
import io.ikanos.engine.observability.OtelNullSafety;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;

/**
 * One prepared file operation (#74): the path is resolved and checked, nothing is read or written
 * until {@link #invoke()}.
 *
 * <p>The client span is named after the action ({@code READ}, {@code LIST}, {@code WRITE},
 * {@code APPEND}) and targets the adapter's {@code location}, as written in the capability; its
 * attributes carry the path relative to it, never the resolved absolute path, nor the
 * content.</p>
 */
final class FileInvocation extends ConsumedInvocation {

    static final AttributeKey<String> ATTR_FILE_ACTION = AttributeKey.stringKey("ikanos.file.action");
    static final AttributeKey<String> ATTR_FILE_PATH = AttributeKey.stringKey("ikanos.file.path");

    private final FileClientAdapter adapter;
    private final FileClientAdapter.Operation operation;
    private final Path file;
    private final String relativePath;
    private final ConsumedOperationView view;
    private final Map<String, Object> parameters;
    private final FileBodies.Body body;

    FileInvocation(FileClientAdapter adapter, FileClientAdapter.Operation operation, Path file,
            String relativePath, Map<String, Object> parameters, FileBodies.Body body) {
        this.adapter = adapter;
        this.operation = operation;
        this.file = file;
        this.relativePath = relativePath;
        this.view = operation.view(relativePath);
        this.parameters = parameters;
        this.body = body;
    }

    /** @return the resolved file or directory (for tests) */
    Path file() {
        return file;
    }

    /** @return the path relative to the location */
    String relativePath() {
        return relativePath;
    }

    @Override
    public String namespace() {
        return adapter.getNamespace();
    }

    @Override
    public ConsumedOperationView operation() {
        return view;
    }

    @Override
    protected ClientSpanDescriptor spanDescriptor() {
        return new ClientSpanDescriptor(operation.action().toUpperCase(Locale.ROOT),
                adapter.location());
    }

    @Override
    protected ConsumedResult doInvoke() {
        Span span = Span.current();
        span.setAttribute(OtelNullSafety.nonNullStringKey(ATTR_FILE_ACTION), operation.action());
        span.setAttribute(OtelNullSafety.nonNullStringKey(ATTR_FILE_PATH), relativePath);
        return adapter.execute(operation, view, file, relativePath, body);
    }

    /**
     * Mark the span as failed on an error. The HTTP status attribute the default sets would
     * mislabel a file operation.
     */
    @Override
    protected void annotateSpan(Span span, ConsumedResult result) {
        if (result.outcome() != Outcome.SUCCESS) {
            span.setStatus(StatusCode.ERROR, "status " + result.status());
        }
    }
}
