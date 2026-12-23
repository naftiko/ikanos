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
package io.ikanos.engine.util;

import io.ikanos.spec.exposes.control.JsonPathManagementSpec;

/**
 * The work one JSONPath evaluation may do (#1462): the nodes it reads, counted as the
 * evaluation reads a property, an array element, or the keys or elements of a node it scans, and
 * the values it returns. A deep scan ({@code ..}) or a filter otherwise walks a whole document,
 * however large, and a scan nested in a scan multiplies that walk.
 *
 * <p>The limits of a capability are its control port's {@code management.jsonPath}
 * ({@link #of}), {@link #DEFAULT} without one. The step executor binds them to the current thread
 * ({@link #bind}) around each mapping it evaluates, so the static evaluation of a mapping
 * ({@link #current}) reads them however deep it is called; the runner of flows submitted through
 * code mode binds lower ones.</p>
 *
 * @param maxNodes most nodes the evaluation may read
 * @param maxResults most values the evaluation may return
 */
public record JsonPathLimits(int maxNodes, int maxResults) {

    /**
     * The limits of a capability without {@code management.jsonPath}: one million nodes and one
     * hundred thousand values, far above what a mapping of an ordinary answer reads, and low
     * enough that a runaway scan stops within a fraction of a second.
     */
    public static final JsonPathLimits DEFAULT = new JsonPathLimits(
            JsonPathManagementSpec.DEFAULT_MAX_NODES, JsonPathManagementSpec.DEFAULT_MAX_RESULTS);

    /** The limits bound to the current thread, {@code null} outside any binding. */
    private static final ThreadLocal<JsonPathLimits> CURRENT = new ThreadLocal<>();

    public JsonPathLimits {
        if (maxNodes < 1 || maxResults < 1) {
            throw new IllegalArgumentException("JSONPath limits must be positive");
        }
    }

    /**
     * The limits a control port declares.
     *
     * @param spec its {@code management.jsonPath}; {@code null} when it declares none
     * @return those limits, or {@link #DEFAULT}
     * @throws IllegalArgumentException when a limit is not positive
     */
    public static JsonPathLimits of(JsonPathManagementSpec spec) {
        if (spec == null) {
            return DEFAULT;
        }
        try {
            return new JsonPathLimits(spec.getMaxNodes(), spec.getMaxResults());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("management.jsonPath on the control port: "
                    + "maxNodes and maxResults must be positive", e);
        }
    }

    /**
     * @param cap the limits not to pass, such as the engine's
     * @return these limits, each lowered to {@code cap}'s where {@code cap} is lower
     */
    public JsonPathLimits within(JsonPathLimits cap) {
        if (maxNodes <= cap.maxNodes && maxResults <= cap.maxResults) {
            return this;
        }
        return new JsonPathLimits(Math.min(maxNodes, cap.maxNodes),
                Math.min(maxResults, cap.maxResults));
    }

    /** @return the limits bound to the current thread, {@link #DEFAULT} outside any binding */
    public static JsonPathLimits current() {
        JsonPathLimits bound = CURRENT.get();
        return bound != null ? bound : DEFAULT;
    }

    /**
     * Binds {@code limits} to the current thread until the returned scope closes, which restores
     * the limits bound before.
     *
     * @param limits the limits of the evaluations to come on this thread
     * @return the scope, to close in a {@code try}-with-resources
     */
    public static Scope bind(JsonPathLimits limits) {
        JsonPathLimits previous = CURRENT.get();
        CURRENT.set(limits);
        return () -> {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        };
    }

    /** The scope returned by {@link #bind}. */
    @FunctionalInterface
    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }
}
