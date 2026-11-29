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
package io.ikanos.engine.consumes;

import java.io.IOException;
import org.restlet.data.Status;
import org.restlet.representation.Representation;

/**
 * Optional capability of a {@link ConsumedResult} whose body is natively a Restlet
 * {@link Representation}.
 *
 * <p>The REST exposer uses it to forward an unmapped upstream body byte for byte, keeping its
 * media type, character set and encodings, and to copy the upstream status as received. Results
 * that do not implement it are forwarded from {@link ConsumedResult#text()} with
 * {@link ConsumedResult#mediaType()} and {@link Status#valueOf(int)}.</p>
 */
public interface RestletBackedResult {

    /** @return the body to forward, reflecting any read already memoized; may be {@code null} */
    Representation restletEntity();

    /** @return the upstream status as received; may be {@code null} */
    Status restletStatus();

    /**
     * The body as a representation that streams it from the upstream as it is sent, without
     * buffering it (#1206), or {@code null} when it cannot: the body is absent, or was already read
     * (by a step, a mapping or the journal). Reading past {@code maxBytes} fails with a
     * {@link io.ikanos.engine.util.OperationStepExecutor.BinarySizeExceededException}, which
     * aborts the answer once it is under way. Once streamed, the body cannot be read again.
     *
     * @param maxBytes the cap in bytes
     * @throws io.ikanos.engine.util.OperationStepExecutor.BinarySizeExceededException when the
     *         upstream advertises a size above {@code maxBytes}, before anything is read; the body
     *         is released first
     * @throws IOException if the body cannot be opened
     */
    default Representation restletStream(long maxBytes) throws IOException {
        return null;
    }
}
