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
package io.ikanos.client.s3;

import java.io.IOException;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.exception.SdkException;
import io.ikanos.engine.consumes.ConsumedOperationView;

/**
 * Maps a failed S3 call to the nearest HTTP status, at the source, as the SQL adapter maps a
 * SQLState.
 *
 * <ul>
 *   <li>404 (NoSuchKey, NoSuchBucket): 404, the caller named an object that is not there;</li>
 *   <li>412 (PreconditionFailed): 412;</li>
 *   <li>429 and 503 (SlowDown): 503, the service throttles;</li>
 *   <li>any other answer (400, 401, 403 AccessDenied, SignatureDoesNotMatch, 409, 5xx): 502, a
 *       problem for the operator, not the caller;</li>
 *   <li>no answer (a refused connection, a timeout, an unknown host): 502, step outcome
 *       {@code unreachable};</li>
 *   <li>no request at all (no credentials found, a request the SDK refuses): 502, without that
 *       outcome, so a retry on {@code unreachable} does not hide a misconfiguration.</li>
 * </ul>
 *
 * <p>The reason is generic and the cause handed on to telemetry carries the service's error code
 * and request ID only: an S3 message can quote a key or a bucket.</p>
 */
final class S3Failures {

    /** The step outcome of a call that got no answer. */
    static final String UNREACHABLE = "unreachable";

    private S3Failures() {
    }

    /** @return the HTTP-equivalent status of a service answer */
    static int status(int serviceStatus) {
        return switch (serviceStatus) {
            case 404 -> 404;
            case 412 -> 412;
            case 429, 503 -> 503;
            default -> 502;
        };
    }

    static String reason(int status) {
        return switch (status) {
            case 404 -> "The object or the bucket does not exist";
            case 412 -> "A precondition of the call failed";
            case 413 -> "The object is larger than allowed";
            case 503 -> "The object store is busy";
            default -> "The object store call failed";
        };
    }

    /**
     * @param operation the operation's view
     * @param e what the SDK threw
     * @return the failed result
     */
    static S3ConsumedResult of(ConsumedOperationView operation, SdkException e) {
        if (e instanceof AwsServiceException service) {
            int status = status(service.statusCode());
            return S3ConsumedResult.failure(operation, status, reason(status),
                    new S3ClientException(describe(service)), null);
        }
        IOException io = ioCause(e);
        if (io != null) {
            return S3ConsumedResult.failure(operation, 502, reason(502),
                    new S3ClientException("no answer from the object store ("
                            + io.getClass().getSimpleName() + ")"), UNREACHABLE);
        }
        // Nothing was sent, or nothing could be: no credentials found, a request the SDK
        // refused. A problem for the operator, never a transient one
        return S3ConsumedResult.failure(operation, 502, reason(502),
                new S3ClientException(isMissingCredentials(e)
                        ? "no credentials: the AWS credential chain found none"
                        : "the call failed before reaching the object store ("
                                + e.getClass().getSimpleName() + ")"), null);
    }

    /** @return the first I/O failure in the cause chain, or {@code null} */
    static IOException ioCause(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof IOException io) {
                return io;
            }
        }
        return null;
    }

    private static boolean isMissingCredentials(SdkException e) {
        String message = e.getMessage();
        return message != null && message.startsWith("Unable to load credentials");
    }

    /** @return the status, error code and request ID of an answer, never its message */
    static String describe(AwsServiceException e) {
        String code = e.awsErrorDetails() != null ? e.awsErrorDetails().errorCode() : null;
        return "status " + e.statusCode() + (code != null ? ", error code " + code : "")
                + (e.requestId() != null ? ", request ID " + e.requestId() : "");
    }

    /** The sanitized cause of a failed call, recorded in telemetry. */
    static final class S3ClientException extends Exception {

        private static final long serialVersionUID = 1L;

        S3ClientException(String message) {
            super(message);
        }
    }
}
