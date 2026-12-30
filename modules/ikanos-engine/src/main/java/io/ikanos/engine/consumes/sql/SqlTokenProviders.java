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
package io.ikanos.engine.consumes.sql;

import java.util.Map;
import java.util.ServiceLoader;
import io.ikanos.spec.consumes.sql.SqlAuthenticationSpec;

/** Finds the {@link SqlTokenProvider} of an {@code authentication.type}. */
final class SqlTokenProviders {

    /** The optional module of each type, for the error when it is missing. */
    static final Map<String, String> MODULES = Map.of(
            SqlAuthenticationSpec.AWS, "ikanos-sql-iam-aws",
            SqlAuthenticationSpec.GCP, "ikanos-sql-iam-gcp",
            SqlAuthenticationSpec.AZURE, "ikanos-sql-iam-azure");

    private SqlTokenProviders() {
    }

    static Iterable<SqlTokenProvider> discovered() {
        return ServiceLoader.load(SqlTokenProvider.class,
                SqlTokenProvider.class.getClassLoader());
    }

    /**
     * @param where the start of an error message
     * @throws IllegalArgumentException when the type is unknown or its module is missing
     */
    static SqlTokenProvider find(String where, String type,
            Iterable<SqlTokenProvider> providers) {
        if (type == null || !MODULES.containsKey(type)) {
            throw new IllegalArgumentException(where + " has type '" + type + "': use one of "
                    + String.join(", ", SqlAuthenticationSpec.TYPES));
        }
        for (SqlTokenProvider provider : providers) {
            if (type.equals(provider.type())) {
                return provider;
            }
        }
        throw new IllegalArgumentException(where + " " + type + " needs the " + MODULES.get(type)
                + " module on the class path (in the image, /app/lib)");
    }
}
