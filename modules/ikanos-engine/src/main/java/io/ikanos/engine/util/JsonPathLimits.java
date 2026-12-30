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

/**
 * The work one JSONPath evaluation may do (#1462): the nodes it reads, counted as the
 * evaluation reads a property, an array element, or the keys or elements of a node it scans, and
 * the values it returns. A deep scan ({@code ..}) or a filter otherwise walks a whole document,
 * however large, and a scan nested in a scan multiplies that walk.
 *
 * @param maxNodes most nodes the evaluation may read
 * @param maxResults most values the evaluation may return
 */
public record JsonPathLimits(int maxNodes, int maxResults) {

    /**
     * The limits of every mapping: one million nodes and one hundred thousand values, far above
     * what a mapping of an ordinary answer reads, and low enough that a runaway scan stops
     * within a fraction of a second.
     */
    public static final JsonPathLimits DEFAULT = new JsonPathLimits(1_000_000, 100_000);

    public JsonPathLimits {
        if (maxNodes < 1 || maxResults < 1) {
            throw new IllegalArgumentException("JSONPath limits must be positive");
        }
    }
}
