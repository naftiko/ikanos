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
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import io.ikanos.engine.consumes.http.TestPki;

/**
 * The login of a MySQL server with TLS, which asks for the password with
 * {@code mysql_clear_password} as the managed databases do for a token, keeps what it gets, and
 * refuses the login.
 */
final class FakeMySqlServer implements AutoCloseable {

    private static final int CLIENT_SSL = 0x0800;
    // LONG_PASSWORD, CONNECT_WITH_DB, PROTOCOL_41, TRANSACTIONS, SECURE_CONNECTION, PLUGIN_AUTH
    private static final int CAPABILITIES = 0x1 | 0x8 | 0x200 | 0x2000 | 0x8000 | 0x80000;

    private final ServerSocket socket;
    private final SSLContext tls;
    private final List<String> passwords = new CopyOnWriteArrayList<>();
    private final boolean quoteThePassword;

    /**
     * @param certificate the server's certificate, or {@code null} for a server without TLS
     * @param quoteThePassword whether the refusal quotes the password
     */
    FakeMySqlServer(TestPki.Issued certificate, boolean quoteThePassword) throws Exception {
        this.quoteThePassword = quoteThePassword;
        this.tls = certificate == null ? null : tls(certificate);
        this.socket = new ServerSocket(0, 50, InetAddress.getByName("localhost"));
        Thread.ofVirtual().start(this::accept);
    }

    private static SSLContext tls(TestPki.Issued certificate) throws Exception {
        KeyStore keys = KeyStore.getInstance("PKCS12");
        keys.load(null, null);
        keys.setKeyEntry("server", certificate.keys().getPrivate(), new char[0],
                new Certificate[] {certificate.certificate()});
        KeyManagerFactory managers = KeyManagerFactory.getInstance(
                KeyManagerFactory.getDefaultAlgorithm());
        managers.init(keys, new char[0]);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(managers.getKeyManagers(), null, null);
        return context;
    }

    int port() {
        return socket.getLocalPort();
    }

    /** @return the passwords the clients sent, in clear */
    List<String> passwords() {
        return passwords;
    }

    private void accept() {
        while (!socket.isClosed()) {
            try {
                Socket client = socket.accept();
                Thread.ofVirtual().start(() -> serve(client));
            } catch (IOException closed) {
                return;
            }
        }
    }

    private void serve(Socket client) {
        try (client) {
            write(client.getOutputStream(), 0, greeting());
            byte[] answer = read(client.getInputStream());
            Socket session = client;
            int sequence = 2;
            if (tls != null && (answer[1] & (CLIENT_SSL >> 8)) != 0) {
                SSLSocket secured = (SSLSocket) tls.getSocketFactory().createSocket(client, null,
                        client.getPort(), true);
                secured.setUseClientMode(false);
                secured.startHandshake();
                read(secured.getInputStream());
                session = secured;
                sequence = 3;
            }
            ByteArrayOutputStream change = new ByteArrayOutputStream();
            change.write(0xFE);
            change.writeBytes("mysql_clear_password\0".getBytes(StandardCharsets.US_ASCII));
            change.writeBytes("12345678901234567890\0".getBytes(StandardCharsets.US_ASCII));
            write(session.getOutputStream(), sequence, change.toByteArray());
            byte[] password = read(session.getInputStream());
            String text = new String(password, 0, Math.max(0, password.length - 1),
                    StandardCharsets.UTF_8);
            passwords.add(text);
            ByteArrayOutputStream refusal = new ByteArrayOutputStream();
            refusal.write(0xFF);
            refusal.write(1045 & 0xFF);
            refusal.write(1045 >> 8);
            refusal.writeBytes(("#28000Access denied" + (quoteThePassword ? " for " + text : ""))
                    .getBytes(StandardCharsets.UTF_8));
            write(session.getOutputStream(), sequence + 2, refusal.toByteArray());
            read(session.getInputStream());
        } catch (IOException gone) {
            // the client left, as it does when it refuses the certificate
        }
    }

    private byte[] greeting() {
        int capabilities = CAPABILITIES | (tls != null ? CLIENT_SSL : 0);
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
        greeting.writeBytes("caching_sha2_password\0".getBytes(StandardCharsets.US_ASCII));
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
        DataInputStream data = new DataInputStream(in);
        int length = data.readUnsignedByte() | data.readUnsignedByte() << 8
                | data.readUnsignedByte() << 16;
        data.readUnsignedByte();
        byte[] payload = new byte[length];
        data.readFully(payload);
        return payload;
    }

    @Override
    public void close() throws IOException {
        socket.close();
    }
}
