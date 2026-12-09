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
package io.ikanos.validation;

import java.util.List;

/**
 * The outcomes a step reports, read by guards as {@code outcome.<step>}.
 */
public final class StepOutcomeNames {

    /** The template root under which the outcomes are read: {@code outcome.<step>}. */
    public static final String ROOT = "outcome";

    public static final String SUCCESS = "success";
    public static final String NOT_FOUND = "not-found";
    public static final String THROTTLED = "throttled";
    public static final String UNREACHABLE = "unreachable";
    public static final String FAILURE = "failure";

    /** Every outcome, in the order the spec lists them. */
    public static final List<String> VOCABULARY =
            List.of(SUCCESS, NOT_FOUND, THROTTLED, UNREACHABLE, FAILURE);

    /**
     * Marks the engine's own map of outcomes, under {@link #ROOT}: a guard reads
     * {@code outcome.<step>} from it only, never from an input or a step output named
     * {@code outcome}.
     */
    public interface Outcomes {
    }

    /** Whether {@code value} is the engine's own map of outcomes. */
    public static boolean isOutcomes(Object value) {
        return value instanceof Outcomes;
    }

    private StepOutcomeNames() {
    }
}
