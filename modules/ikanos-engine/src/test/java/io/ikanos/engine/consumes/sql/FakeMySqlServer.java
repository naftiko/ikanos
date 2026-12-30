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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import io.ikanos.engine.consumes.http.TestPki;

/**
 * A MySQL server with TLS, which asks for the password with {@code mysql_clear_password} as the
 * managed databases do for a token. It refuses every login, or takes the first one only.
 */
final class FakeMySqlServer extends FakeDatabaseServer {

    private static final int CLIENT_SSL = 0x0800;
    // LONG_PASSWORD, CONNECT_WITH_DB, PROTOCOL_41, TRANSACTIONS, SECURE_CONNECTION, PLUGIN_AUTH
    private static final int CAPABILITIES = 0x1 | 0x8 | 0x200 | 0x2000 | 0x8000 | 0x80000;

    private static final byte[] OK = {0, 0, 0, 2, 0, 0, 0};
    private static final byte[] END = {(byte) 0xFE, 0, 0, 2, 0};

    /** What the drivers ask for when they connect; {@code 1} for any other variable. */
    private static final Map<String, String> VARIABLES = Map.of("max_allowed_packet", "67108864",
            "wait_timeout", "28800", "character_set", "utf8mb4", "collation",
            "utf8mb4_general_ci", "system_time_zone", "UTC", "time_zone", "SYSTEM", "sql_mode",
            "STRICT_TRANS_TABLES", "isolation", "REPEATABLE-READ", "init_connect", "");

    private final boolean quoteThePassword;
    private final boolean takeTheFirst;
    private final String plugin;

    /**
     * @param certificate the server's certificate, or {@code null} for a server without TLS
     * @param quoteThePassword whether the refusal quotes the password
     */
    FakeMySqlServer(TestPki.Issued certificate, boolean quoteThePassword) throws Exception {
        this(certificate, quoteThePassword, false, "caching_sha2_password");
    }

    private FakeMySqlServer(TestPki.Issued certificate, boolean quoteThePassword,
            boolean takeTheFirst, String plugin) throws Exception {
        super(certificate);
        this.quoteThePassword = quoteThePassword;
        this.takeTheFirst = takeTheFirst;
        this.plugin = plugin;
    }

    /**
     * @return a server whose token has expired after the first login, and which never answers a
     *     statement that names {@code sleep}
     */
    static FakeMySqlServer takingOneLogin(TestPki.Issued certificate) throws Exception {
        return new FakeMySqlServer(certificate, false, true, "caching_sha2_password");
    }

    /** @return a server that asks for the password in clear in its greeting already */
    static FakeMySqlServer askingAtOnce(TestPki.Issued certificate) throws Exception {
        return new FakeMySqlServer(certificate, false, false, "mysql_clear_password");
    }

    @Override
    void serve(Socket client) throws IOException {
        write(client.getOutputStream(), 0, greeting());
        byte[] answer = read(client.getInputStream());
        Socket session = client;
        int sequence = 2;
        if (hasTls() && (answer[1] & (CLIENT_SSL >> 8)) != 0) {
            session = secure(client);
            answer = read(session.getInputStream());
            sequence = 3;
        }
        String login = new String(answer, StandardCharsets.ISO_8859_1);
        int token = login.indexOf("db.example.com");
        if (token >= 0) {
            passwords().add(login.substring(token, login.indexOf('\0', token)));
            return;
        }
        ByteArrayOutputStream change = new ByteArrayOutputStream();
        change.write(0xFE);
        change.writeBytes("mysql_clear_password\0".getBytes(StandardCharsets.US_ASCII));
        change.writeBytes("12345678901234567890\0".getBytes(StandardCharsets.US_ASCII));
        write(session.getOutputStream(), sequence, change.toByteArray());
        byte[] password = read(session.getInputStream());
        String text = new String(password, 0, Math.max(0, password.length - 1),
                StandardCharsets.UTF_8);
        boolean first;
        synchronized (this) {
            first = passwords().isEmpty();
            passwords().add(text);
        }
        if (takeTheFirst && first) {
            write(session.getOutputStream(), sequence + 2, OK);
            answer(session);
            return;
        }
        ByteArrayOutputStream refusal = new ByteArrayOutputStream();
        refusal.write(0xFF);
        refusal.write(1045 & 0xFF);
        refusal.write(1045 >> 8);
        refusal.writeBytes(("#28000Access denied" + (quoteThePassword ? " for " + text : ""))
                .getBytes(StandardCharsets.UTF_8));
        write(session.getOutputStream(), sequence + 2, refusal.toByteArray());
        read(session.getInputStream());
    }

    private void answer(Socket session) throws IOException {
        while (true) {
            byte[] command = read(session.getInputStream());
            if (command[0] == 1) {
                return;
            }
            String sql = new String(command, 1, command.length - 1, StandardCharsets.UTF_8)
                    .replaceAll("/\\*.*?\\*/", "").trim();
            if (sql.contains("sleep")) {
                continue;
            }
            if (command[0] == 3 && sql.toLowerCase(Locale.ROOT).startsWith("select")) {
                variables(session.getOutputStream(), sql.substring(6).split(","));
            } else {
                write(session.getOutputStream(), 1, OK);
            }
        }
    }

    /** Answer {@code select @@name as alias, …} with one row. */
    private static void variables(OutputStream out, String[] columns) throws IOException {
        int sequence = 1;
        write(out, sequence++, new byte[] {(byte) columns.length});
        List<String> values = new ArrayList<>();
        for (String column : columns) {
            String[] named = column.trim().split("(?i)\\s+as\\s+");
            values.add(VARIABLES.entrySet().stream()
                    .filter(entry -> named[0].contains(entry.getKey()))
                    .max(Map.Entry.comparingByKey(java.util.Comparator.comparingInt(
                            String::length))).map(Map.Entry::getValue).orElse("1"));
            ByteArrayOutputStream definition = new ByteArrayOutputStream();
            for (String part : List.of("def", "", "", "", named[named.length - 1], "")) {
                text(definition, part);
            }
            // utf8mb4, 1024 bytes, VARCHAR
            definition.writeBytes(new byte[] {12, 45, 0, 0, 4, 0, 0, (byte) 0xFD, 0, 0, 0, 0,
                0});
            write(out, sequence++, definition.toByteArray());
        }
        write(out, sequence++, END);
        ByteArrayOutputStream row = new ByteArrayOutputStream();
        values.forEach(value -> text(row, value));
        write(out, sequence++, row.toByteArray());
        write(out, sequence, END);
    }

    private static void text(ByteArrayOutputStream into, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        into.write(bytes.length);
        into.writeBytes(bytes);
    }

    private byte[] greeting() {
        int capabilities = CAPABILITIES | (hasTls() ? CLIENT_SSL : 0);
        ByteArrayOutputStream greeting = new ByteArrayOutputStream();
        greeting.write(10);
        greeting.writeBytes("8.0.40\0".getBytes(StandardCharsets.US_ASCII));
        greeting.writeBytes(new byte[] {1, 0, 0, 0});
        greeting.writeBytes("abcdefgh\0".getBytes(StandardCharsets.US_ASCII));
        greeting.write(capabilities & 0xFF);
        greeting.write(capabilities >> 8 & 0xFF);
        greeting.write(45);
        greeting.writeBytes(new byte[] {2, 0});
        greeting.write(capabilities >> 16 & 0xFF);
        greeting.write(capabilities >> 24 & 0xFF);
        greeting.write(21);
        greeting.writeBytes(new byte[10]);
        greeting.writeBytes("ijklmnopqrst\0".getBytes(StandardCharsets.US_ASCII));
        greeting.writeBytes((plugin + "\0").getBytes(StandardCharsets.US_ASCII));
        return greeting.toByteArray();
    }

    private static void write(OutputStream out, int sequence, byte[] payload)
            throws IOException {
        byte[] packet = new byte[payload.length + 4];
        packet[0] = (byte) payload.length;
        packet[1] = (byte) (payload.length >> 8);
        packet[2] = (byte) (payload.length >> 16);
        packet[3] = (byte) sequence;
        System.arraycopy(payload, 0, packet, 4, payload.length);
        out.write(packet);
        out.flush();
    }

    private static byte[] read(InputStream in) throws IOException {
        byte[] header = read(in, 4);
        return read(in, (header[0] & 0xFF) | (header[1] & 0xFF) << 8 | (header[2] & 0xFF) << 16);
    }
}
