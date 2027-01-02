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

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The files of the TLS settings a cloud login accepts: the certificate authority to trust, and the
 * certificate of the client.
 *
 * <p>They must be on this machine. Connector/J and the MariaDB driver open a URL there, whatever
 * its protocol, so another machine could name the authority that the server is checked with. A
 * path does the same on Windows when it starts with the name of a machine. A folder that the
 * system mounted from elsewhere cannot be told from here.</p>
 */
final class SqlTokenFiles {

    /** How the driver reads the setting. */
    private enum Form {
        PATH("a path"), URL("a file: URL"), EITHER("a path or a file: URL"),
        /** The MariaDB driver takes the certificate itself too. */
        CERTIFICATE("a path, a file: URL or a PEM certificate");

        private final String text;

        Form(String text) {
            this.text = text;
        }
    }

    private static final Map<SqlTokenDriver, Map<String, Form>> FILES = Map.of(
            SqlTokenDriver.POSTGRESQL, Map.of("sslrootcert", Form.PATH, "sslcert", Form.PATH,
                    "sslkey", Form.PATH),
            SqlTokenDriver.MYSQL, Map.of("trustCertificateKeyStoreUrl", Form.URL,
                    "clientCertificateKeyStoreUrl", Form.URL),
            SqlTokenDriver.MARIADB, Map.of("serverSslCert", Form.CERTIFICATE, "trustStore",
                    Form.EITHER, "keyStore", Form.EITHER),
            SqlTokenDriver.SQLSERVER, Map.of("trustStore", Form.PATH));

    /** The settings that say how to read a store. */
    private static final List<String> TYPES = List.of("trustCertificateKeyStoreType",
            "clientCertificateKeyStoreType", "trustStoreType", "keyStoreType");

    /**
     * The types that read the file. Others leave it aside: {@code Windows-ROOT} is the public
     * authorities of the system, and Connector/J uses those of the JVM when the type is empty.
     */
    private static final List<String> FILE_TYPES = List.of("PKCS12", "JKS", "BCFKS");

    /** Two letters or more: one is a Windows drive. */
    private static final Pattern SCHEME = Pattern.compile("^([A-Za-z][A-Za-z0-9+.-]+):");

    private static final Pattern FILE_URL = Pattern.compile("(?i)^file:(?://(?:localhost)?(?=/))?"
            + "([^?#]*)$");

    private SqlTokenFiles() {}

    /**
     * @param where the start of an error message
     * @param properties the settings, under the names of the driver
     * @throws IllegalArgumentException when one does not name a local file; it quotes no value
     */
    static void requireLocal(String where, SqlTokenDriver driver,
            Map<String, String> properties) {
        FILES.get(driver).forEach((name, form) -> {
            String value = properties.get(name);
            if (value != null && !isLocal(value, form)) {
                throw new IllegalArgumentException(where + " needs a local file in '" + name
                        + "': " + form.text + ", on this machine");
            }
        });
        for (String name : TYPES) {
            String value = properties.get(name);
            if (value != null && FILE_TYPES.stream().noneMatch(value::equalsIgnoreCase)) {
                throw new IllegalArgumentException(where + " needs the type of a file in '" + name
                        + "': " + String.join(", ", FILE_TYPES));
            }
        }
    }

    private static boolean isLocal(String value, Form form) {
        if (value.isBlank()) {
            return false;
        }
        if (form == Form.CERTIFICATE && value.startsWith("-----")) {
            return true;
        }
        // Java reads both as separators on Windows
        String path = value.replace('\\', '/');
        Matcher scheme = SCHEME.matcher(path);
        if (!scheme.find()) {
            return form != Form.URL && !path.startsWith("//") && !path.startsWith("/??/");
        }
        Matcher file = FILE_URL.matcher(path);
        if (form == Form.PATH || !"file".equals(scheme.group(1).toLowerCase(Locale.ROOT))
                || !file.matches()) {
            return false;
        }
        // Java takes "/./" and "/x/.." out of the path, which can leave a machine name in front
        String decoded = JdbcUrl.percentDecoded(file.group(1)).replace('\\', '/');
        return !decoded.isBlank() && !decoded.contains("//") && !decoded.contains("/??/");
    }
}
