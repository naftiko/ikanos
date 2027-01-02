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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

public class StoredSubscriptionTest {

    private static final Instant CREATED = Instant.parse("2026-07-28T08:00:00Z");
    private static final Instant EXPIRES = CREATED.plusSeconds(3600);

    private static StoredSubscription subscription(byte[] value, String cursor) {
        return new StoredSubscription("sub-1", "ship-departed", value, EXPIRES, CREATED, cursor);
    }

    @Test
    void subscriptionShouldNotExposeItsValueArray() {
        byte[] bytes = {1, 2, 3};
        StoredSubscription subscription = subscription(bytes, null);
        bytes[0] = 9;
        subscription.value()[1] = 9;

        assertArrayEquals(new byte[] {1, 2, 3}, subscription.value());
    }

    @Test
    void subscriptionsShouldCompareTheirValueByContentAndTheirCursor() {
        StoredSubscription one = subscription(new byte[] {1}, "c1");
        StoredSubscription same = subscription(new byte[] {1}, "c1");

        assertEquals(one, same);
        assertEquals(one.hashCode(), same.hashCode());
        assertNotEquals(one, subscription(new byte[] {2}, "c1"));
        assertNotEquals(one, subscription(new byte[] {1}, "c2"));
    }

    @Test
    void subscriptionShouldHaveNoCursorUnlessOneWasSavedApart() {
        assertNull(new StoredSubscription("sub-1", "ship-departed", new byte[0], null, CREATED)
                .cursor());
    }

    @Test
    void subscriptionTextShouldNotShowItsValue() {
        assertEquals("StoredSubscription[id=sub-1, name=ship-departed]",
                subscription(new byte[] {42}, "c1").toString());
    }

    @Test
    void unsupportedStoreShouldRefuseEveryCallSayingWhy() {
        SubscriptionStore store = SubscriptionStore.unsupported("no subscriptions here");

        assertTrue(store.features().isEmpty());
        for (Executable call : List.<Executable>of(
                () -> store.get("sub-1"),
                () -> store.put(subscription(new byte[0], null)),
                () -> store.updateCursor("sub-1", "replica-1", "c1"),
                () -> store.delete("sub-1"),
                () -> store.list("ship-departed"),
                () -> store.claim("sub-1", "replica-1", Duration.ofMinutes(5)),
                () -> store.purgeExpired(EXPIRES))) {
            assertEquals("no subscriptions here",
                    assertThrows(UnsupportedOperationException.class, call).getMessage());
        }
    }
}
