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
import java.io.PushbackInputStream;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import io.ikanos.engine.consumes.http.TestPki;

/**
 * The login of a SQL Server that takes an access token, and refuses it. It speaks both ways TDS
 * uses TLS: the handshake inside TDS packets, and a connection that is TLS from its first byte
 * ({@code encrypt=strict}).
 */
final class FakeSqlServer extends FakeDatabaseServer {

    private static final int PRELOGIN = 0x12;
    private static final int REPLY = 0x04;

    FakeSqlServer(TestPki.Issued certificate) throws Exception {
        super(certificate);
    }

    @Override
    void serve(Socket client) throws IOException {
        PushbackInputStream in = new PushbackInputStream(client.getInputStream());
        int first = in.read();
        in.unread(first);
        Socket session;
        if (first == 0x16 && !hasTls()) {
            write(client.getOutputStream(), REPLY, prelogin());
            return;
        }
        if (first == 0x16) {
            session = secure(new Tunnel(client, in, client.getOutputStream()));
            message(session.getInputStream());
            write(session.getOutputStream(), REPLY, prelogin());
        } else {
            message(in);
            write(client.getOutputStream(), REPLY, prelogin());
            if (hasTls()) {
                Flight flight = new Flight(client.getOutputStream());
                Tunnel tunnel = new Tunnel(client, new Unwrapped(in, flight), flight);
                session = secure(tunnel);
                flight.send();
                tunnel.input = in;
                tunnel.output = client.getOutputStream();
            } else {
                session = new Tunnel(client, in, client.getOutputStream());
            }
        }
        byte[] login = message(session.getInputStream());
        String token = token(login);
        if (token != null) {
            passwords().add(token);
        }
        write(session.getOutputStream(), REPLY, refusal());
        session.getInputStream().read();
    }

    /** @return the token of a LOGIN7 message: the federated authentication feature */
    private static String token(byte[] login) {
        ByteBuffer data = ByteBuffer.wrap(login).order(ByteOrder.LITTLE_ENDIAN);
        int at = data.getInt(data.getShort(56) & 0xFFFF);
        while ((login[at] & 0xFF) != 0xFF) {
            int length = data.getInt(at + 1);
            if (login[at] == 2) {
                return new String(login, at + 10, data.getInt(at + 6),
                        StandardCharsets.UTF_16LE);
            }
            at += 5 + length;
        }
        return null;
    }

    private byte[] prelogin() {
        // VERSION, ENCRYPTION (required, or not supported) and FEDAUTHREQUIRED, with their places
        return new byte[] {0, 0, 16, 0, 6, 1, 0, 22, 0, 1, 6, 0, 23, 0, 1, (byte) 0xFF,
            16, 0, 0, 0, 0, 0, (byte) (hasTls() ? 3 : 2), 1};
    }

    private static byte[] refusal() {
        byte[] text = "Login failed".getBytes(StandardCharsets.UTF_16LE);
        ByteBuffer reply = ByteBuffer.allocate(256).order(ByteOrder.LITTLE_ENDIAN);
        reply.put((byte) 0xAA).putShort((short) (4 + 1 + 1 + 2 + text.length + 1 + 1 + 4));
        reply.putInt(18456).put((byte) 1).put((byte) 14).putShort((short) (text.length / 2))
                .put(text).put((byte) 0).put((byte) 0).putInt(1);
        reply.put((byte) 0xFD).putShort((short) 2).putShort((short) 0).putLong(0);
        byte[] bytes = new byte[reply.position()];
        reply.flip().get(bytes);
        return bytes;
    }

    /** Read the packets of one message. */
    private static byte[] message(InputStream in) throws IOException {
        ByteArrayOutputStream whole = new ByteArrayOutputStream();
        byte[] header;
        do {
            header = read(in, 8);
            whole.writeBytes(read(in, ((header[2] & 0xFF) << 8 | header[3] & 0xFF) - 8));
        } while ((header[1] & 1) == 0);
        return whole.toByteArray();
    }

    private static void write(OutputStream out, int type, byte[] payload) throws IOException {
        byte[] packet = new byte[payload.length + 8];
        packet[0] = (byte) type;
        packet[1] = 1;
        packet[2] = (byte) (packet.length >> 8);
        packet[3] = (byte) packet.length;
        packet[6] = 1;
        System.arraycopy(payload, 0, packet, 8, payload.length);
        out.write(packet);
        out.flush();
    }

    /** The bytes inside the packets. */
    private static final class Unwrapped extends InputStream {

        private final InputStream in;
        private final Flight flight;
        private byte[] packet = new byte[0];
        private int at;

        Unwrapped(InputStream in, Flight flight) {
            this.in = in;
            this.flight = flight;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xFF;
        }

        @Override
        public int read(byte[] into, int offset, int length) throws IOException {
            if (at == packet.length) {
                flight.send();
                packet = message(in);
                at = 0;
            }
            int count = Math.min(length, packet.length - at);
            System.arraycopy(packet, at, into, offset, count);
            at += count;
            return count;
        }
    }

    /** Keeps what the handshake writes, and sends it as one message when it waits for more. */
    private static final class Flight extends ByteArrayOutputStream {

        private final OutputStream out;

        Flight(OutputStream out) {
            this.out = out;
        }

        void send() throws IOException {
            if (count > 0) {
                FakeSqlServer.write(out, PRELOGIN, toByteArray());
                reset();
            }
        }
    }

    /** A connected socket with other streams, replaced once the handshake is over. */
    private static final class Tunnel extends Socket {

        private final Socket socket;
        private InputStream input;
        private OutputStream output;

        Tunnel(Socket socket, InputStream input, OutputStream output) {
            this.socket = socket;
            this.input = input;
            this.output = output;
        }

        @Override
        public InputStream getInputStream() {
            return new InputStream() {
                @Override
                public int read() throws IOException {
                    return input.read();
                }

                @Override
                public int read(byte[] into, int offset, int length) throws IOException {
                    return input.read(into, offset, length);
                }
            };
        }

        @Override
        public OutputStream getOutputStream() {
            return new OutputStream() {
                @Override
                public void write(int b) throws IOException {
                    output.write(b);
                }

                @Override
                public void write(byte[] bytes, int offset, int length) throws IOException {
                    output.write(bytes, offset, length);
                }

                @Override
                public void flush() throws IOException {
                    output.flush();
                }
            };
        }

        @Override
        public boolean isConnected() {
            return true;
        }

        @Override
        public int getPort() {
            return socket.getPort();
        }

        @Override
        public java.net.InetAddress getInetAddress() {
            return socket.getInetAddress();
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }
}
