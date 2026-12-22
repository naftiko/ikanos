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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

/** The equality an {@code await} step's {@code match} is indexed through (plan item 22). */
class AwaitMatchTest {

    @Test
    void ofShouldFindTheEqualityBetweenTheEventAndAKnownValue() {
        assertEquals(new AwaitMatch("event.data.imo", "imo"),
                AwaitMatch.of("event.data.imo == imo"));
        assertEquals(new AwaitMatch("event.data.imo", "get_ship.imo"),
                AwaitMatch.of("get_ship.imo == event.data.imo"));
        assertEquals(new AwaitMatch("event.data.imo", "imo"),
                AwaitMatch.of("(event.data.status != 'x') && (event.data.imo == imo)"));
        assertEquals(new AwaitMatch("event.data.code", "'a&&b' + imo"),
                AwaitMatch.of("event.data.code == 'a&&b' + imo"));
    }

    @Test
    void ofShouldFindNoneWhereNoEqualityHasToHold() {
        assertNull(AwaitMatch.of("event.data.imo == imo || imo == ''"));
        assertNull(AwaitMatch.of("!(event.data.imo == imo)"));
        assertNull(AwaitMatch.of("event.data.imo != imo"));
        assertNull(AwaitMatch.of("event.data.imo == event.data.name"));
        assertNull(AwaitMatch.of("imo == 'IMO1'"));
        assertNull(AwaitMatch.of("event.data.flag"));
        assertNull(AwaitMatch.of("event.data.imo <= imo"));
        assertNull(AwaitMatch.of("event.data.imo == "));
    }
}
