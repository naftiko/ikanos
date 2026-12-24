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
 * A lease of a {@link ClientStateStore}: the right of one owner, such as one replica, to do a
 * shared piece of work, such as refreshing an access token, until the lease expires.
 *
 * @param namespace the namespace it is taken in
 * @param name the lease's name
 * @param owner who holds it
 * @param version the version of the entry that holds it, which a renewal or a release presents
 */
public record ClientLease(String namespace, String name, String owner, long version) {

    public ClientLease {
        Objects.requireNonNull(namespace, "namespace");
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(owner, "owner");
    }
}
