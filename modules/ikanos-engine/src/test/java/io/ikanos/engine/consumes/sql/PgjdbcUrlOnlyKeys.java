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
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.postgresql.Driver;
import org.postgresql.PGProperty;

/**
 * Asks the pgjdbc on the classpath which keys it reads differently in the URL query and as
 * driver properties, so that the list of keys kept in the URL follows the driver.
 */
final class PgjdbcUrlOnlyKeys {

    private static final String URL = "jdbc:postgresql://db:5432/erp";

    private PgjdbcUrlOnlyKeys() {
    }

    static Set<String> read() {
        Set<String> keys = new TreeSet<>();
        for (PGProperty property : PGProperty.values()) {
            keys.add(property.getName());
        }
        // Read from the URL, never declared as properties
        keys.addAll(Set.of("host", "port", "dbname"));
        Set<String> differing = new TreeSet<>();
        for (String key : keys) {
            Properties asProperty = new Properties();
            asProperty.setProperty(key, "7");
            if (!parsed(URL + "?" + key + "=7", new Properties())
                    .equals(parsed(URL, asProperty))) {
                differing.add(key);
            }
        }
        return differing;
    }

    private static Map<String, String> parsed(String url, Properties defaults) {
        Properties properties = Driver.parseURL(url, defaults);
        Map<String, String> parsed = new TreeMap<>();
        if (properties == null) {
            parsed.put("", "refused");
            return parsed;
        }
        properties.stringPropertyNames().forEach(name -> parsed.put(name,
                properties.getProperty(name)));
        return parsed;
    }
}
