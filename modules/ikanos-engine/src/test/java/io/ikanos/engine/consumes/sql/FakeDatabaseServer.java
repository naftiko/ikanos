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

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import io.ikanos.engine.consumes.http.TestPki;

/**
 * A server that plays the login of a database over TLS, with the certificate of the test, and
 * keeps the passwords or tokens it gets.
 */
abstract class FakeDatabaseServer implements AutoCloseable {

    private final ServerSocket socket;
    private final SSLContext tls;
    private final List<String> passwords = new CopyOnWriteArrayList<>();
    private final List<Socket> clients = new CopyOnWriteArrayList<>();

    /** @param certificate the server's certificate, or {@code null} for a server without TLS */
    FakeDatabaseServer(TestPki.Issued certificate) throws Exception {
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

    final int port() {
        return socket.getLocalPort();
    }

    /** @return the passwords or tokens the clients sent, in clear */
    final List<String> passwords() {
        return passwords;
    }

    final boolean hasTls() {
        return tls != null;
    }

    /** Take the TLS handshake of the client. */
    final SSLSocket secure(Socket client) throws IOException {
        SSLSocket secured = (SSLSocket) tls.getSocketFactory().createSocket(client, null,
                client.getPort(), true);
        secured.setUseClientMode(false);
        // The one version every driver here can use, old or new
        secured.setEnabledProtocols(new String[] {"TLSv1.2"});
        secured.startHandshake();
        return secured;
    }

    private void accept() {
        while (!socket.isClosed()) {
            try {
                Socket client = socket.accept();
                clients.add(client);
                Thread.ofVirtual().start(() -> {
                    try (client) {
                        serve(client);
                    } catch (IOException gone) {
                        // the client left, as it does when it refuses the certificate
                    }
                });
            } catch (IOException closed) {
                return;
            }
        }
    }

    abstract void serve(Socket client) throws IOException;

    static byte[] read(InputStream in, int length) throws IOException {
        byte[] bytes = new byte[length];
        new DataInputStream(in).readFully(bytes);
        return bytes;
    }

    @Override
    public final void close() throws IOException {
        socket.close();
        for (Socket client : clients) {
            client.close();
        }
    }
}
