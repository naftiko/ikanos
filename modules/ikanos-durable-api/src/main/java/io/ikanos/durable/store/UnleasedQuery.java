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
package io.ikanos.durable.store;

import java.util.Objects;

/**
 * Which of the executions no replica runs {@link ExecutionIndex#listUnleased(UnleasedQuery,
 * java.time.Instant, int)} lists.
 *
 * @param status their status
 * @param key a label they have
 * @param value the value of that label, or {@code null} for any
 * @param specDigest the spec {@code spec} compares theirs with, or {@code null} for all
 * @param spec whether they are pinned to {@code specDigest}, or to any other
 * @param withUpdates whether only those with updates waiting in the inbox are listed, as
 *        {@link ExecutionIndex#listUnleasedWithUpdates} does
 * @param after the last execution of the page before, or {@code null} for the first page
 */
public record UnleasedQuery(ExecutionStatus status, String key, String value, String specDigest,
        Spec spec, boolean withUpdates, ExecutionRecord after) {

    /** How the spec an execution is pinned to compares with the one asked. */
    public enum Spec {
        SAME, OTHER
    }

    public UnleasedQuery {
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(key, "key");
        if (specDigest != null) {
            Objects.requireNonNull(spec, "spec");
        }
    }

    /** Every execution with {@code status} and a label {@code key} that no replica runs. */
    public static UnleasedQuery of(ExecutionStatus status, String key) {
        return new UnleasedQuery(status, key, null, null, null, false, null);
    }

    /** Those among them whose label has {@code value}. */
    public UnleasedQuery labelled(String value) {
        return new UnleasedQuery(status, key, value, specDigest, spec, withUpdates, after);
    }

    /** Those among them pinned to the spec {@code digest}. */
    public UnleasedQuery ofSpec(String digest) {
        return new UnleasedQuery(status, key, value, digest, Spec.SAME, withUpdates, after);
    }

    /** Those among them pinned to another spec than {@code digest}. */
    public UnleasedQuery ofOtherSpecs(String digest) {
        return new UnleasedQuery(status, key, value, digest, Spec.OTHER, withUpdates, after);
    }

    /** Those among them with updates delivered and not yet acknowledged. */
    public UnleasedQuery havingUpdates() {
        return new UnleasedQuery(status, key, value, specDigest, spec, true, after);
    }

    /** Those among them listed after {@code previous}: the next page. */
    public UnleasedQuery following(ExecutionRecord previous) {
        return new UnleasedQuery(status, key, value, specDigest, spec, withUpdates, previous);
    }

    /** Whether it keeps {@code execution}, its status, lease and updates aside. */
    boolean keeps(ExecutionRecord execution) {
        return (value == null || value.equals(execution.labels().get(key)))
                && (specDigest == null
                        || specDigest.equals(execution.specDigest()) == (spec == Spec.SAME))
                && (after == null || ExecutionIndex.OLDEST_FIRST.compare(execution, after) > 0);
    }
}
