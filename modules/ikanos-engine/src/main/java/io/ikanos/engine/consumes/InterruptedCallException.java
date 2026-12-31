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

/**
 * A consumed call that a restart or a failover cut off after it was sent and before its answer
 * was recorded, and that is not idempotent: it is not sent again, since the upstream may have
 * run it, and the run fails instead. A call is idempotent when its consumed operation says so:
 * by its HTTP method or {@code idempotent}, or, for an MCP tool, by its hints or the upstream's
 * annotations.
 */
public class InterruptedCallException extends IllegalStateException {

    private static final long serialVersionUID = 1L;

    /** The failure class a journal records it under. */
    public static final String FAILURE_CLASS = "interrupted-call";

    public InterruptedCallException(String message) {
        super(message);
    }

    /** The exception in {@code error}'s cause chain, or {@code null} when there is none. */
    public static InterruptedCallException find(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof InterruptedCallException interrupted) {
                return interrupted;
            }
            if (cause.getCause() == cause) {
                break;
            }
        }
        return null;
    }

    /** The exception for the call to {@code target}, such as {@code port.book-slot}. */
    public static InterruptedCallException of(String target) {
        return new InterruptedCallException("The call to " + target
                + " was sent before the run stopped (a restart or a failover) and its answer was"
                + " not recorded. It is not idempotent, so it is not sent again: the upstream"
                + " may already have run it. Check the upstream, then call again; declare the"
                + " operation idempotent if sending it twice is safe.");
    }
}
